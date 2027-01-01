#!/usr/bin/env python3
"""EventConductor chaos campaign: one cell = one deployment shape (mode x store), a seeded workload covering every
feature, random failures of every component while it runs, then a drain and a reconciliation of every process
against the outcome its scenario predicts.

  python3 campaign.py run --cell embedded-postgres --seed 7 --minutes 8 --rate 2
  python3 campaign.py matrix --seed 7 --minutes 8 --rate 2        # every cell, one after another
  python3 campaign.py soak --minutes 60 --rate 4                   # kafka-postgres, more nodes, longer

Standard library only. Needs docker (compose v2) and the images build.sh makes. Writes reports/<cell>-<seed>.json
and .md. Exit 0 = every invariant held.
"""
import argparse
import base64
import json
import os
import random
import secrets
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone

HERE = os.path.dirname(os.path.abspath(__file__))
MODULE = os.path.dirname(HERE)
REPO = os.path.dirname(os.path.dirname(MODULE))
REPORTS = os.path.join(MODULE, "reports")
MESSAGE_WAIT_S = 120  # the timeout of c-message's wait
TERMINAL = {"COMPLETED", "ERROR", "COMPENSATED", "COMPENSATION_FAILED", "CANCELLED"}
ROLLED_BACK = {"COMPENSATED", "COMPENSATION_FAILED"}


def settled(rec, status):
    """Whether the process has reached its end. A failed saga reads ERROR while its compensations run, so where a rollback
    is expected ERROR is not the end yet: it is waited for, up to the drain's limit, and is a failure after it."""
    return status in TERMINAL and not (status == "ERROR" and rec.get("expect") in ROLLED_BACK)


# The engine's own "at work" set (StepExecutionStatus.keepsTheProcessInFlight, the purge's STEP_AT_WORK, the
# stalled-process query), plus REVIEW_REQUIRED. CREATED is not in it on purpose: it is a step laid out ahead and
# never dispatched (an END after a failure, a CHOICE branch not taken). Nothing counts it as in flight, and a retry
# of a process in ERROR resumes from those CREATED steps, so cancelling them at the terminal transition would be wrong.
LIVE_STEP = {"PENDING", "RUNNING", "AWAITING_RETRY", "WAITING_ON_LOCK", "REVIEW_REQUIRED"}

DBS = {
    "postgres": {"image": "postgres:17-alpine", "port": 5432,
                 "env": {"POSTGRES_DB": "workflow", "POSTGRES_USER": "workflow", "POSTGRES_PASSWORD": "secret"},
                 "url": "jdbc:postgresql://toxiproxy:15432/workflow", "driver": "org.postgresql.Driver",
                 "dialect": "org.hibernate.dialect.PostgreSQLDialect",
                 "health": ["CMD-SHELL", "pg_isready -U workflow -d workflow"]},
    "mariadb": {"image": "mariadb:11.8", "port": 3306, "command": ["--transaction-isolation=READ-COMMITTED", "--max-connections=500"],
                "env": {"MARIADB_DATABASE": "workflow", "MARIADB_USER": "workflow", "MARIADB_PASSWORD": "secret",
                        "MARIADB_ROOT_PASSWORD": "root"},
                "url": "jdbc:mariadb://toxiproxy:15432/workflow", "driver": "org.mariadb.jdbc.Driver",
                "dialect": "org.hibernate.dialect.MariaDBDialect",
                "health": ["CMD-SHELL", "healthcheck.sh --connect --innodb_initialized"]},
    "oracle": {"image": "gvenzl/oracle-free:23-slim-faststart", "port": 1521,
               "env": {"ORACLE_PASSWORD": "root", "APP_USER": "workflow", "APP_USER_PASSWORD": "secret"},
               "url": "jdbc:oracle:thin:@//toxiproxy:15432/FREEPDB1", "driver": "oracle.jdbc.OracleDriver",
               "dialect": "org.hibernate.dialect.OracleDialect",
               "health": ["CMD-SHELL", "healthcheck.sh"]},
    "mongo": {"image": "mongo:8.0", "port": 27017, "env": {},
              "health": ["CMD-SHELL", "mongosh --quiet --eval 'db.runCommand({ping: 1}).ok'"]},
}

CELLS = {
    "embedded-h2": {"mode": "embedded", "db": "h2", "nodes": 1},
    "embedded-postgres": {"mode": "embedded", "db": "postgres", "nodes": 2},
    "embedded-mariadb": {"mode": "embedded", "db": "mariadb", "nodes": 2},
    "embedded-oracle": {"mode": "embedded", "db": "oracle", "nodes": 2},
    "embedded-mongo": {"mode": "embedded", "db": "mongo", "nodes": 2},
    "kafka-postgres": {"mode": "kafka", "db": "postgres", "nodes": 2},
    "kafka-mariadb": {"mode": "kafka", "db": "mariadb", "nodes": 2},
    "kafka-oracle": {"mode": "kafka", "db": "oracle", "nodes": 2},
}

# Every cell has a twin with the security features on and enforced: <cell>-secure.
CELLS.update({f"{k}-secure": {**v, "secure": True} for k, v in list(CELLS.items())})
BASE_CELLS = [k for k in CELLS if not k.endswith("-secure")]

# Throwaway credentials, new for every run; export CHAOS_ADMIN_PASSWORD first to pick one (to query a --keep stack).
os.environ.setdefault("CHAOS_ADMIN_PASSWORD", secrets.token_urlsafe(18))
os.environ.setdefault("CHAOS_KEYCLOAK_ADMIN_PASSWORD", secrets.token_urlsafe(18))
ADMIN = ("admin", os.environ["CHAOS_ADMIN_PASSWORD"])


# ------------------------------------------------------------------------------------------------ compose

# The Java remote workers, one per worker-remote delivery; each goes through a Toxiproxy proxy of its own, so a fault
# can drop its connections mid-task or cut its stream. The Python SDK worker (worker{n}) is the long-poll one in
# Python: the SDK has no SSE or gRPC delivery.
JAVA_WORKERS = [
    {"name": "jpoll", "delivery": "polling", "port": 18201},
    {"name": "jsse", "delivery": "sse", "port": 18202},
    {"name": "jgrpc", "delivery": "grpc", "port": 18203},
]


def keypair(name):
    """An EC P-256 key (PKCS#8 PEM) and its public key, made once per campaign checkout under reports/.keys."""
    d = os.path.join(REPORTS, ".keys")
    os.makedirs(d, exist_ok=True)
    priv, pub = os.path.join(d, f"{name}.pem"), os.path.join(d, f"{name}.pub.pem")
    if not os.path.exists(priv):
        subprocess.run(["openssl", "genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:P-256", "-out", priv],
                       check=True, capture_output=True)
        subprocess.run(["openssl", "pkey", "-in", priv, "-pubout", "-out", pub], check=True, capture_output=True)
    return open(priv).read(), open(pub).read()


ENGINE_ISSUER = "eventconductor-chaos"
KC_ISSUER = "http://keycloak:8080/realms/chaos"


def secure_engine_env(mode):
    """The security features on, checks enforced (guides/security-defaults.md)."""
    engine_key, _ = keypair("engine")
    _, tw_pub = keypair("testworker")
    env = {
        # task signing and envelopes: one key for every replica, or one refuses what another signs
        "WORKFLOW_SECURITY_SIGNING_ENABLED": "true",
        "WORKFLOW_SECURITY_SIGNING_ISSUER": ENGINE_ISSUER,
        "WORKFLOW_SECURITY_SIGNING_KEYS_CHAOS2026": engine_key,
        "WORKFLOW_SECURITY_TASKASSERTIONS_ENABLED": "true",
        # bearer tokens from Keycloak, verified by the engine itself
        "WORKFLOW_SECURITY_JWT_ISSUERURI": KC_ISSUER,
        "WORKFLOW_SECURITY_CLAIMS_SUBJECT": "preferred_username",
        # on-behalf-of: the engine exchanges its initiator token at Keycloak (engine mode)
        "WORKFLOW_SECURITY_INITIATORTOKENS_ENABLED": "true",
        "WORKFLOW_SECURITY_INITIATORTOKENS_AUDIENCE": KC_ISSUER,
        "WORKFLOW_SECURITY_TOKENEXCHANGE_TOKENURI": KC_ISSUER + "/protocol/openid-connect/token",
        "WORKFLOW_SECURITY_TOKENEXCHANGE_CLIENTID": "ec-engine",
        "WORKFLOW_SECURITY_TOKENEXCHANGE_CLIENTSECRET": "ec-engine-secret",
        "WORKFLOW_SECURITY_TOKENEXCHANGE_ALLOWEDAUDIENCES": "orders-api",
    }
    if mode == "kafka":
        env.update({
            "WORKFLOW_SECURITY_INBOUND_MODE": "enforce",
            "WORKFLOW_SECURITY_INBOUND_PRODUCERS_TESTWORKER_PUBLICKEYS_TW2026": tw_pub,
            "SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUERURI": KC_ISSUER,
        })
    return env


def compose_file(cell, spec, soak=False):
    mode, db, nodes = spec["mode"], spec["db"], spec["nodes"]
    services, volumes = {}, {}
    services["toxiproxy"] = {"image": "ghcr.io/shopify/toxiproxy:2.12.0", "ports": ["18474:8474"]}
    services["target"] = {"image": "ec-chaos-py:local", "command": ["python", "-u", "/campaign/target.py"],
                          "ports": ["18099:8099"]}
    if db != "h2":
        d = DBS[db]
        svc = {"image": d["image"], "environment": d["env"],
               "healthcheck": {"test": d["health"], "interval": "5s", "timeout": "5s", "retries": 120}}
        if "command" in d:
            svc["command"] = d["command"]
        if db == "oracle":
            svc["shm_size"] = "1g"
            # the documented DBA grant (DBMS_LOCK), run once when the database is created
            svc["volumes"] = [f"{os.path.join(HERE, 'oracle-init')}:/container-entrypoint-initdb.d:ro"]
        services["db"] = svc
    kafka_bootstrap = None
    if mode == "kafka":
        brokers = []
        for i in (1, 2, 3):
            services[f"kafka{i}"] = {
                "image": "docker.redpanda.com/redpandadata/redpanda:v25.2.1",
                "hostname": f"kafka{i}",
                "command": ["redpanda", "start", "--smp", "1", "--memory", "700M", "--overprovisioned",
                            "--node-id", str(i - 1),
                            "--kafka-addr", "internal://0.0.0.0:9092,proxied://0.0.0.0:9093",
                            "--advertise-kafka-addr", f"internal://kafka{i}:9092,proxied://toxiproxy:{19190 + i}",
                            "--rpc-addr", "0.0.0.0:33145", "--advertise-rpc-addr", f"kafka{i}:33145",
                            "--seeds", "kafka1:33145,kafka2:33145,kafka3:33145",
                            "--set", "redpanda.default_topic_replications=3",
                            "--set", "redpanda.auto_create_topics_enabled=true"],
                "healthcheck": {"test": ["CMD-SHELL", "rpk cluster health | grep -q 'Healthy:.*true'"],
                                "interval": "5s", "timeout": "5s", "retries": 60}}
            brokers.append(f"toxiproxy:{19190 + i}")
        kafka_bootstrap = ",".join(brokers)
    secure = spec.get("secure", False)
    if secure:
        services["keycloak"] = {
            "image": "quay.io/keycloak/keycloak:26.4",
            "command": ["start-dev", "--features=token-exchange,admin-fine-grained-authz:v1",
                        "--hostname=http://keycloak:8080", "--health-enabled=true"],
            "environment": {"KC_BOOTSTRAP_ADMIN_USERNAME": "admin",
                            "KC_BOOTSTRAP_ADMIN_PASSWORD": os.environ["CHAOS_KEYCLOAK_ADMIN_PASSWORD"]},
            "ports": ["18080:8080"],
            "healthcheck": {"test": ["CMD-SHELL", "exec 3<>/dev/tcp/127.0.0.1/9000 && echo -e 'GET /health/ready HTTP/1.1\\r\\nhost: x\\r\\nConnection: close\\r\\n\\r\\n' >&3 && grep -q UP <&3"],
                            "interval": "5s", "retries": 60}}
    for n in range(1, nodes + 1):
        env = {"SERVER_PORT": "8080", "SPRING_JPA_OPEN_IN_VIEW": os.environ.get("CHAOS_OPEN_IN_VIEW", "false"),
               "JAVA_TOOL_OPTIONS": "-Xmx640m -XX:+ExitOnOutOfMemoryError"}
        if secure:
            env.update(secure_engine_env(mode))
        if mode == "embedded":
            env.update({"WORKFLOW_DEFINITIONS_DIRS": "/defs", "API_KEY": "chaos", "WORKER_KEY": "chaos-worker",
                        "HTTP_TOPICS": "downstream,hwork",
                        "HTTP_ALLOWED_HOSTS": "target", "WORKFLOW_HTTP_CONNECTIONS_TARGET_BASEURL": "http://target:8099",
                        "WORKFLOW_HTTP_CONNECTIONS_TARGET_READTIMEOUT": "PT5S"})
            if db == "h2":
                env.update({"WORKFLOW_PERSISTENCE": "jpa", "DB_URL": "jdbc:h2:file:/data/workflow;WRITE_DELAY=0"})
                volumes["h2data"] = {}
            elif db == "mongo":
                env.update({"SPRING_PROFILES_ACTIVE": "mongo",
                            "MONGO_URI": "mongodb://toxiproxy:15432/workflow?serverSelectionTimeoutMS=10000&connectTimeoutMS=5000&socketTimeoutMS=30000"})
            else:
                d = DBS[db]
                env.update({"WORKFLOW_PERSISTENCE": "jpa", "DB_URL": d["url"], "DB_USERNAME": "workflow",
                            "DB_PASSWORD": "secret"})
            image = "ec-chaos-engine:local"
        else:
            d = DBS[db]
            env.update({"WORKFLOW_MODE": "kafka", "WORKFLOW_PERSISTENCE": "jpa", "DB_URL": d["url"],
                        "DB_USERNAME": "workflow", "DB_PASSWORD": "secret", "DB_DRIVER": d["driver"],
                        "JPA_DIALECT": d["dialect"], "DDL_AUTO": "none", "KAFKA_BROKERS": kafka_bootstrap,
                        "SECURITY_USER": ADMIN[0], "SECURITY_PASSWORD": ADMIN[1], "DB_POOL_SIZE": "20",
                        "WORKFLOW_DEFINITIONS_DIRS": "/defs", "KAFKA_MIN_PARTITIONS": "6",
                        "WORKFLOW_WORKERS_HTTP_ENABLED": "true", "WORKFLOW_WORKERS_HTTP_TOPICS": "hwork,ework",
                        "WORKFLOW_WORKERS_GRPC_ENABLED": "true", "WORKFLOW_WORKERS_GRPC_PORT": "9095",
                        "LOADER_PATH": "/grpc",
                        "WORKFLOW_WORKERS_HTTP_APIKEYS_CHAOSWORKER": "chaos-worker",
                        "WORKFLOW_HTTP_ALLOWEDHOSTS": "target",
                        "WORKFLOW_HTTP_CONNECTIONS_TARGET_BASEURL": "http://target:8099",
                        "WORKFLOW_HTTP_CONNECTIONS_TARGET_READTIMEOUT": "PT5S",
                        "WORKFLOW_EVENTS_DESTINATIONS_BOOKINGS_TOPIC": "chaos-bookings",
                        "WORKFLOW_MESSAGEAPI_APIKEY": "chaos"})
            image = "ec-chaos-orchestrator:local"
        svc = {"image": image, "environment": env, "ports": [f"{18100 + n}:8080"],
               "volumes": [f"{os.path.join(HERE, 'defs')}:/defs:ro"],
               # Docker's default rotation keeps ~100 MB, about the last 50 minutes of a soak engine: keep it all.
               "logging": {"driver": "local", "options": {"max-size": "200m", "max-file": "10"}}}
        if mode == "kafka":
            svc["volumes"].append(f"{os.path.join(MODULE, 'extras', 'target', 'libs', 'grpc')}:/grpc:ro")
        if db == "oracle":
            svc["environment"]["LOADER_PATH"] = ",".join(
                x for x in (svc["environment"].get("LOADER_PATH"), "/drivers") if x)
            svc["volumes"].append(f"{os.path.join(MODULE, 'extras', 'target', 'libs', 'oracle')}:/drivers:ro")
        if db == "h2":
            svc["volumes"].append("h2data:/data")
        deps = {"toxiproxy": {"condition": "service_started"}}
        if db != "h2":
            deps["db"] = {"condition": "service_healthy"}
        if secure:
            deps["keycloak"] = {"condition": "service_healthy"}
        if mode == "kafka":
            for i in (1, 2, 3):
                deps[f"kafka{i}"] = {"condition": "service_healthy"}
        svc["depends_on"] = deps
        services[f"engine{n}"] = svc
        services[f"worker{n}"] = {
            "image": "ec-chaos-py:local", "command": ["python", "-u", "/campaign/worker.py"],
            "environment": {"ENGINE_URL": f"http://engine{n}:8080", "WORKER_KEY": "chaos-worker",
                            "TOPICS": "downstream,hwork" if mode == "embedded" else "hwork",
                            "CONCURRENCY": "24" if soak else "12", "LEASE_MS": "15000",
                            **({"ASSERTIONS": "enforce", "JWKS_URL": f"http://engine{n}:8080/workflow/.well-known/jwks.json",
                                "ASSERTION_ISSUER": ENGINE_ISSUER} if secure else {})}}
    for jw in JAVA_WORKERS:
        n = 1 + (JAVA_WORKERS.index(jw) % nodes)
        jenv = {"WORKER_ID": jw["name"], "DELIVERY": jw["delivery"], "WORKER_KEY": "chaos-worker",
                "ENGINE_URL": f"http://toxiproxy:{jw['port']}" if jw["delivery"] != "grpc" else f"http://engine{n}:8080",
                "TOPICS": "hwork" if mode == "embedded" else "hwork,ework",
                "ENGINE_HEADERS": "X-Api-Key=chaos" + (
                    ";Authorization=Basic " + base64.b64encode(f"{ADMIN[0]}:{ADMIN[1]}".encode()).decode()
                    if mode == "kafka" else ""),
                "CONCURRENCY": "8", "LEASE": "15s", "JAVA_TOOL_OPTIONS": "-Xmx256m"}
        if jw["delivery"] == "grpc":
            jenv["GRPC_TARGET"] = f"toxiproxy:{jw['port']}"
        if secure:
            jenv.update({"EVENTCONDUCTOR_WORKER_TASKASSERTIONS_MODE": "enforce",
                         "EVENTCONDUCTOR_WORKER_TASKASSERTIONS_JWKSURI": f"http://engine{n}:8080/workflow/.well-known/jwks.json",
                         "EVENTCONDUCTOR_WORKER_TASKASSERTIONS_ISSUER": ENGINE_ISSUER})
        services[jw["name"]] = {"image": "ec-chaos-java-worker:local", "environment": jenv,
                                "volumes": [f"{os.path.join(HERE, 'defs')}:/defs:ro"],
                                "depends_on": {"toxiproxy": {"condition": "service_started"}}}
    if mode == "kafka":
        # The Kafka test workers count a task's deliveries to play failuresBeforeSuccess. With the in-memory store
        # each replica counts its own, so a rebalance (a test worker killed) restarts the count on the other replica
        # and a step told to fail twice fails four times, exhausting its retries. They share one store instead: a
        # PostgreSQL of their own, outside the cell's database and its faults.
        services["twdb"] = {"image": "postgres:17-alpine",
                            "environment": {"POSTGRES_DB": "tw", "POSTGRES_USER": "tw", "POSTGRES_PASSWORD": "tw"},
                            "healthcheck": {"test": ["CMD-SHELL", "pg_isready -U tw -d tw"], "interval": "3s",
                                            "timeout": "3s", "retries": 30}}
        for w in range(1, (3 if soak else 2) + 1):
            services[f"testworker{w}"] = {
                "image": "ec-chaos-testworker:local",
                "environment": {"KAFKA_BROKERS": kafka_bootstrap, "WORKER_PERSISTENCE": "jpa",
                                "DB_URL": "jdbc:postgresql://twdb:5432/tw", "DB_USERNAME": "tw", "DB_PASSWORD": "tw",
                                "DB_DRIVER": "org.postgresql.Driver", "JPA_DIALECT": "org.hibernate.dialect.PostgreSQLDialect",
                                "DDL_AUTO": "update", "WORKER_TASK_DURATION": "50ms",
                                "JAVA_TOOL_OPTIONS": "-Xmx384m",
                                **({"WORKFLOW_SECURITY_SIGNING_ENABLED": "true", "WORKFLOW_SECURITY_SIGNING_ISSUER": "testworker",
                                    "WORKFLOW_SECURITY_SIGNING_KEYS_TW2026": keypair("testworker")[0]} if secure else {})},
                "depends_on": {**{f"kafka{i}": {"condition": "service_healthy"} for i in (1, 2, 3)},
                               "twdb": {"condition": "service_healthy"}}}
    doc = {"name": f"ecchaos-{cell}", "services": services}
    if volumes:
        doc["volumes"] = volumes
    return doc


def sh(*args, check=True, quiet=True, timeout=600):
    r = subprocess.run(list(args), capture_output=True, text=True, timeout=timeout)
    if check and r.returncode != 0:
        raise RuntimeError(f"{' '.join(args)} -> {r.returncode}: {r.stderr[-2000:]}")
    return r.stdout


def fetch_images(file, attempts=4, pause=15):
    """Downloads what the cell needs and this machine does not have. A download that is cut is tried again: it says nothing
    about the engine. The images built from this checkout (:local) are never downloaded."""
    with open(file) as f:
        images = sorted({s["image"] for s in json.load(f)["services"].values() if not s["image"].endswith(":local")})
    for image in images:
        for attempt in range(1, attempts + 1):
            try:
                if sh("docker", "image", "ls", "-q", image).strip():
                    break
                sh("docker", "pull", "-q", image)
                break
            except (RuntimeError, subprocess.TimeoutExpired) as e:
                if attempt == attempts:
                    raise
                print(f"download of {image} failed, attempt {attempt} of {attempts}: {str(e)[-200:]}", flush=True)
                time.sleep(pause * attempt)


class Stack:
    def __init__(self, cell, spec, soak=False):
        self.cell, self.spec = cell, spec
        self.project = f"ecchaos-{cell}"
        self.file = os.path.join(REPORTS, f".compose-{cell}.json")
        os.makedirs(REPORTS, exist_ok=True)
        with open(self.file, "w") as f:
            json.dump(compose_file(cell, spec, soak), f, indent=1)

    def compose(self, *args, **kw):
        return sh("docker", "compose", "-p", self.project, "-f", self.file, *args, **kw)

    def container(self, service):
        return f"{self.project}-{service}-1"

    def up(self):
        self.compose("down", "-v", "--remove-orphans", check=False)
        # Infra first, then the proxies, then the engines (they need the proxies to reach the store).
        infra = ["toxiproxy", "target"] + (["db"] if self.spec["db"] != "h2" else [])
        if self.spec["mode"] == "kafka":
            infra += ["kafka1", "kafka2", "kafka3"]
        if self.spec.get("secure"):
            infra += ["keycloak"]
        fetch_images(self.file)
        self.compose("up", "-d", "--wait", *infra, timeout=900)
        self.proxies()
        if self.spec.get("secure"):
            import keycloak_setup
            self.keycloak_steps = keycloak_setup.setup(engine_issuer=ENGINE_ISSUER)
        self.compose("up", "-d", timeout=900)

    def proxies(self):
        tp = Toxi()
        if self.spec["db"] != "h2":
            tp.create("db", "0.0.0.0:15432", f"db:{DBS[self.spec['db']]['port']}")
        if self.spec["mode"] == "kafka":
            for i in (1, 2, 3):
                tp.create(f"kafka{i}", f"0.0.0.0:{19190 + i}", f"kafka{i}:9093")
        for k, jw in enumerate(JAVA_WORKERS):
            n = 1 + (k % self.spec["nodes"])
            tp.create(jw["name"], f"0.0.0.0:{jw['port']}", f"engine{n}:{9095 if jw['delivery'] == 'grpc' else 8080}")

    def down(self):
        self.compose("down", "-v", "--remove-orphans", check=False, timeout=900)

    def logs(self, path):
        """One file per container next to <path> (<label>.logs/<service>.log), each its first 3 MB and last 7 MB:
        how it came up and how it ended. <path> itself lists them."""
        folder = path[:-4] + ".logs" if path.endswith(".log") else path + ".d"
        os.makedirs(folder, exist_ok=True)
        lines = []
        for svc in st_services(self):
            r = subprocess.run(["docker", "logs", "--timestamps", self.container(svc)], capture_output=True, timeout=300)
            text = (r.stdout + r.stderr).decode(errors="replace")
            cap = 400_000_000 if svc.startswith("engine") else 10_000_000
            if len(text) > cap:
                text = text[:cap * 3 // 10] + "\n... [cut: %d bytes] ...\n" % (len(text) - cap) + text[-(cap * 7 // 10):]
            with open(os.path.join(folder, f"{svc}.log"), "w") as f:
                f.write(text)
            lines.append(f"{svc}: {len(text)} bytes")
        with open(path, "w") as f:
            f.write("\n".join(lines) + "\n")


class Toxi:
    base = "http://localhost:18474"

    def _req(self, method, path, body=None):
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(self.base + path, data=data, method=method,
                                     headers={"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=10) as r:
                return r.read()
        except urllib.error.HTTPError as e:
            if e.code not in (404, 409):
                raise

    def create(self, name, listen, upstream):
        self._req("DELETE", f"/proxies/{name}")
        self._req("POST", "/proxies", {"name": name, "listen": listen, "upstream": upstream, "enabled": True})

    def enable(self, name, on):
        self._req("POST", f"/proxies/{name}", {"enabled": on})

    def toxic(self, proxy, kind, attrs, toxicity=1.0):
        self._req("POST", f"/proxies/{proxy}/toxics",
                  {"name": f"{kind}", "type": kind, "stream": "downstream", "toxicity": toxicity, "attributes": attrs})

    def clear(self, proxy):
        self._req("DELETE", f"/proxies/{proxy}/toxics/latency")
        self._req("DELETE", f"/proxies/{proxy}/toxics/timeout")
        self._req("DELETE", f"/proxies/{proxy}/toxics/reset_peer")
        self._req("DELETE", f"/proxies/{proxy}/toxics/limit_data")
        self.enable(proxy, True)


# ------------------------------------------------------------------------------------------------ engine API

class Api:
    def __init__(self, spec):
        self.nodes = [f"http://localhost:{18100 + n}/workflow/api" for n in range(1, spec["nodes"] + 1)]
        self.headers = {"X-Api-Key": "chaos"}
        if spec["mode"] == "kafka":
            # the standalone app's filter chain wants an identity too (Basic), the engine API its key
            token = base64.b64encode(f"{ADMIN[0]}:{ADMIN[1]}".encode()).decode()
            self.headers["Authorization"] = f"Basic {token}"
        self.rr = 0
        self.lock = threading.Lock()

    def call(self, method, path, body=None, headers=None, tries=6, timeout=15):
        """Any node will do: a node that is down or refuses is skipped. Returns (status, json|None)."""
        last = None
        for attempt in range(tries):
            with self.lock:
                self.rr += 1
                base = self.nodes[self.rr % len(self.nodes)]
            data = json.dumps(body).encode() if body is not None else None
            h = {"Content-Type": "application/json", "Accept": "application/json", **self.headers, **(headers or {})}
            h = {k: v for k, v in h.items() if v is not None}
            req = urllib.request.Request(base + path, data=data, method=method, headers=h)
            try:
                with urllib.request.urlopen(req, timeout=timeout) as r:
                    raw = r.read()
                    try:
                        return r.status, (json.loads(raw) if raw else None)
                    except ValueError:  # a 2xx with a body that is not JSON is still a 2xx (and must not be re-sent)
                        return r.status, {"raw": raw[:500].decode(errors="replace")}
            except urllib.error.HTTPError as e:
                raw = e.read()
                if e.code in (502, 503, 504, 500) and attempt < tries - 1:
                    last = (e.code, raw[:300])
                    time.sleep(0.5 + attempt)
                    continue
                try:
                    return e.code, json.loads(raw) if raw else None
                except ValueError:
                    return e.code, {"raw": raw[:500].decode(errors="replace")}
            except Exception as e:  # connection refused, timeout, reset
                last = (None, repr(e))
                time.sleep(0.5 + attempt)
        return None, {"error": str(last)}


# ------------------------------------------------------------------------------------------------ scenarios

def tc(**tasks):
    return json.dumps({"default": {"durationMs": 30}, "tasks": tasks})


ERR = {"outcome": "ERROR", "reason": "chaos says no"}
FLAKY = {"failuresBeforeSuccess": 2}


def scenarios(mode):
    s = [
        # name, weight, definition, variables, expected status, must-complete, must-not-complete, action
        ("linear-ok", 3, "c-linear", {"TEST_CONFIG": tc()}, "COMPLETED", {"a", "b", "c"}, set(), None),
        ("linear-retry", 2, "c-linear", {"TEST_CONFIG": tc(a=FLAKY, b=FLAKY)}, "COMPLETED", {"a", "b", "c"}, set(), None),
        ("saga-compensate", 2, "c-saga", {"TEST_CONFIG": tc(ship=ERR)}, "COMPENSATED", {"charge", "hold", "refund", "release"}, {"ship"}, None),
        ("saga-comp-failed", 1, "c-saga", {"TEST_CONFIG": tc(ship=ERR, refund=ERR)}, "COMPENSATION_FAILED", {"release"}, {"ship"}, None),
        ("saga-fallback", 1, "c-saga-fallback", {"TEST_CONFIG": tc(ship=ERR, refund=ERR)}, "COMPENSATED", {"charge", "refund-by-hand"}, {"ship"}, None),
        ("group-ok", 1, "c-group", {"TEST_CONFIG": tc()}, "COMPLETED", {"hold-room", "charge-deposit", "confirm"}, {"offer-alternatives", "release-room"}, None),
        ("group-fail", 2, "c-group", {"TEST_CONFIG": tc(confirm=ERR)}, "COMPLETED", {"offer-alternatives", "release-room", "refund-deposit"}, {"confirm"}, None),
        ("choice-suite", 1, "c-choice", {"TEST_CONFIG": tc(), "roomType": "suite"}, "COMPLETED", {"suite", "confirm"}, {"standard"}, None),
        ("choice-standard", 1, "c-choice", {"TEST_CONFIG": tc(), "roomType": "double"}, "COMPLETED", {"standard", "confirm"}, {"suite"}, None),
        ("fork", 2, "c-fork", {"TEST_CONFIG": tc()}, "COMPLETED", {"flight", "hotel", "car", "itinerary"}, set(), None),
        ("timer", 1, "c-timer", {"TEST_CONFIG": tc()}, "COMPLETED", {"after"}, set(), None),
        ("message", 2, "c-message", {"TEST_CONFIG": tc()}, "COMPLETED", {"wait", "confirm"}, set(), "message"),
        ("message-timeout", 1, "c-message-timeout", {}, "ERROR", set(), {"end"}, None),
        ("usertask", 1, "c-usertask", {"TEST_CONFIG": tc()}, "COMPLETED", {"approve", "after"}, set(), "usertask"),
        ("http", 2, "c-http", {"TEST_CONFIG": tc(), "amount": "120"}, "COMPLETED", {"charge", "confirm"}, set(), None),
        ("child", 1, "c-parent", {"TEST_CONFIG": tc()}, "COMPLETED", {"spawn", "after"}, set(), None),
        ("continue-as-new", 1, "c-can", {"TEST_CONFIG": tc(), "count": "0"}, "COMPLETED", {"tick"}, set(), None),
        ("updates", 1, "c-updates", {"TEST_CONFIG": tc()}, "COMPLETED", {"reserve", "awaitShipping", "ship"}, {"release"}, "updates"),
        ("cancel", 1, "c-cancel", {"TEST_CONFIG": tc()}, "CANCELLED", {"prepare"}, {"end"}, "cancel"),
        ("fix-and-retry", 2, "c-fixable", {"TEST_CONFIG": tc(validate=ERR)}, "COMPLETED", {"validate", "book"}, set(), "fix"),
    ]
    if mode == "kafka":
        s.append(("publish", 1, "c-publish", {"TEST_CONFIG": tc()}, "COMPLETED", {"confirm", "announce"}, set(), None))
    return s


def secure_scenarios():
    return [
        # started by alice with her Keycloak token: the process runs for her, and its HTTP call goes on her behalf
        ("obo", 2, "c-obo", {"amount": "30"}, "COMPLETED", {"lookup"}, set(), None),
        ("linear-as-alice", 1, "c-linear", {"TEST_CONFIG": tc()}, "COMPLETED", {"a", "b", "c", "e"}, set(), None),
    ]


class UserTokens:
    """alice's access token from Keycloak, refreshed well before it expires."""

    def __init__(self):
        self.token, self.at, self.lock = None, 0, threading.Lock()

    def get(self):
        with self.lock:
            if not self.token or time.time() - self.at > 600:
                import keycloak_setup
                self.token, self.at = keycloak_setup.user_token(), time.time()
            return self.token


class Run:
    def __init__(self, cell, spec, seed, minutes, rate, drain_minutes, faults=True, label=None):
        self.cell, self.spec, self.seed = cell, spec, seed
        self.minutes, self.rate, self.drain = minutes, rate, drain_minutes
        self.burst = 0
        self.faults_on = faults
        self.label = label or f"{cell}-s{seed}"
        self.rng = random.Random(seed)
        self.api = Api(spec)
        self.scen = scenarios(spec["mode"]) + (secure_scenarios() if spec.get("secure") else [])
        self.user_tokens = UserTokens() if spec.get("secure") else None
        self.procs = {}          # businessKey -> record
        self.lock = threading.Lock()
        self.fault_log = []
        self.create_errors = Counter()
        self.stop_load = threading.Event()
        self.stop_chaos = threading.Event()
        self.pool = ThreadPoolExecutor(max_workers=48)

    # -- load --------------------------------------------------------------------------------------
    def pick(self):
        total = sum(x[1] for x in self.scen)
        r = self.rng.uniform(0, total)
        for x in self.scen:
            r -= x[1]
            if r <= 0:
                return x
        return self.scen[-1]

    def load(self):
        n = 0
        start = time.time()
        end = start + self.minutes * 60
        next_burst, in_burst, extra = start + 60, 0, 0
        while time.time() < end:
            sc = self.pick()
            n += 1
            key = f"{self.label}-{sc[0]}-{n}"
            rec = {"key": key, "scenario": sc[0], "definition": sc[2], "expect": sc[4], "must": sorted(sc[5]),
                   "mustNot": sorted(sc[6]), "action": sc[7], "id": None, "acked": False, "createStatus": None,
                   "actionDone": sc[7] is None, "actionLog": []}
            with self.lock:
                self.procs[key] = rec
            self.pool.submit(self.create, rec, dict(sc[3]))
            if self.burst and time.time() >= next_burst:
                # A burst: this many starts at once, once a minute, on top of the steady rate.
                in_burst, next_burst = self.burst, next_burst + 60
            if in_burst:
                in_burst, extra = in_burst - 1, extra + 1
                continue
            target = start + (n - extra) / self.rate
            delay = target - time.time()
            if delay > 0:
                time.sleep(delay)
        self.stop_load.set()

    def create(self, rec, variables):
        headers = None
        if rec["scenario"] in ("obo", "linear-as-alice"):
            try:
                headers = {"Authorization": f"Bearer {self.user_tokens.get()}", "X-Api-Key": None}
            except Exception as e:
                rec["createStatus"] = f"no token: {e!r}"[:200]
                self.create_errors["no-user-token"] += 1
                return
        status, body = self.api.call("POST", "/processes", {"definitionId": rec["definition"], "businessKey": rec["key"],
                                                            "variables": variables}, headers=headers, tries=8)
        rec["createStatus"] = status
        if status in (200, 201) and body:
            rec["id"], rec["acked"] = body.get("id"), True
            return
        if status == 409:
            # Keys are unique per run, so a 409 is an earlier try of this same start whose answer was lost (the
            # engine created the process, then the connection or the database went away). Adopt it by its key so
            # the reconciler still checks it; before, these processes dropped out of every invariant.
            found, existing = self.api.call("GET", f"/processes/by-key?businessKey={rec['key']}", tries=4)
            if found == 200 and existing and existing.get("definitionId", rec["definition"]) == rec["definition"]:
                rec["id"], rec["acked"] = existing.get("id"), True
                self.create_errors["409-adopted"] += 1
                return
        self.create_errors[str(status)] += 1

    # -- the driver's part in each scenario ---------------------------------------------------------
    def steps(self, pid):
        status, body = self.api.call("GET", f"/processes/{pid}/steps", tries=2)
        return body if status == 200 and isinstance(body, list) else None

    def process(self, rec):
        if rec["scenario"] == "continue-as-new" or not rec["id"]:
            status, body = self.api.call("GET", f"/processes/by-key?businessKey={rec['key']}", tries=2)
            if status == 200 and body:
                if not rec["id"]:
                    rec["id"] = body.get("id")
                return body
            return None
        status, body = self.api.call("GET", f"/processes/{rec['id']}", tries=2)
        return body if status == 200 else None

    def waiting(self, rec, step_id):
        steps = self.steps(rec["id"]) or []
        for s in steps:
            # CREATED is a step the engine laid out ahead, not yet reached: an update or a cancel aimed at it
            # would be refused (409) or would cut the steps before it short
            if s.get("stepId") == step_id and s.get("status") in ("PENDING", "RUNNING"):
                return s
        return None

    def act(self, rec):
        a = rec["action"]
        p = self.process(rec)
        if not p:
            return
        st = p.get("status")
        if a == "message":
            if self.waiting(rec, "wait"):
                code, _ = self.api.call("POST", "/messages", {"messageName": "payment-received", "correlationKey": rec["key"],
                                                              "variables": {"paidBy": "driver"}}, tries=2)
                rec["actionLog"].append(f"message {code}")
                rec.setdefault("messageSentAt", time.time())
                if code is not None and 200 <= code < 300:
                    rec.setdefault("messageAckedAt", time.time())
            if st in TERMINAL or not self.waiting(rec, "wait") and self.done_step(rec, "wait"):
                rec["actionDone"] = True
        elif a == "usertask":
            s = self.waiting(rec, "approve")
            if s:
                code, _ = self.api.call("POST", f"/processes/{rec['id']}/steps/{s['id']}/complete",
                                        {"variables": {"approved": "true"}, "reason": "chaos campaign approves"}, tries=2)
                rec["actionLog"].append(f"complete {code}")
            if st in TERMINAL or self.done_step(rec, "approve"):
                rec["actionDone"] = True
        elif a == "updates":
            if self.waiting(rec, "awaitShipping"):
                # The same key while an attempt's outcome is unknown (lost answer, engine down); a refused one (409:
                # not accepted in the process's state then) is remembered under its key, so the next try gets a new one.
                n = rec.setdefault("updKey", 0)
                c1, _ = self.api.call("POST", f"/processes/{rec['id']}/updates/changeAddress", {"address": "Calle Mayor 1"},
                                      headers={"Idempotency-Key": f"{rec['key']}-addr-{n}"}, tries=2)
                # The approval resumes the step, after which no address change is accepted: send it only once the
                # change is known to be in. (The soak sent it after a change whose answer was lost, and then reported
                # the address the driver never got in as an update the engine did not apply.)
                # A 202 is not that: it is recorded, and still has to be applied or refused. The next round asks again
                # with the same key, and gets the 200 once it is.
                c2 = None
                if c1 == 200:
                    c2, _ = self.api.call("POST", f"/processes/{rec['id']}/updates/approveShipping", {"by": "chaos"},
                                          headers={"Idempotency-Key": f"{rec['key']}-ok-{n}"}, tries=2)
                if 409 in (c1, c2):
                    rec["updKey"] = n + 1
                if len(rec["actionLog"]) < 20:
                    rec["actionLog"].append(f"updates {c1}/{c2}")
            if st in TERMINAL or self.done_step(rec, "awaitShipping"):
                rec["actionDone"] = True
        elif a == "cancel":
            if st == "CANCELLED":
                rec["actionDone"] = True
            elif self.waiting(rec, "wait"):
                code, _ = self.api.call("POST", f"/processes/{rec['id']}/cancel", {}, tries=2)
                rec["actionLog"].append(f"cancel {code}")
        elif a == "fix":
            if st == "ERROR":
                # Odd keys are fixed one by one; even ones wait for the batch operations at drain time.
                if rec.get("batch") is None:
                    rec["batch"] = int(rec["key"].rsplit("-", 1)[-1]) % 2 == 0
                if not rec["batch"] or self.stop_load.is_set() and rec.get("batchTried"):
                    c1, _ = self.api.call("POST", f"/processes/{rec['id']}/variables",
                                          {"set": {"TEST_CONFIG": tc()}, "reason": "chaos campaign fixes the config"}, tries=2)
                    c2, _ = self.api.call("POST", f"/processes/{rec['id']}/retry", {}, tries=2)
                    rec["actionLog"].append(f"fix {c1}/{c2}")
            elif st == "COMPLETED":
                rec["actionDone"] = True

    def done_step(self, rec, step_id):
        return any(s.get("stepId") == step_id and s.get("status") == "COMPLETED" for s in (self.steps(rec["id"]) or []))

    def actor(self):
        # Acting is a few REST calls per process. One thread walking the list in turn fell behind at soak volume
        # (21,600 processes at 6/s): 1,026 message processes timed out (120 s) before the driver ever got to them,
        # and the reconciler reported the driver's lateness as the engine's. So: a pool, one act in flight per process.
        pool = ThreadPoolExecutor(max_workers=24)
        in_flight = set()
        flight_lock = threading.Lock()

        def run(rec):
            try:
                self.act(rec)
            except Exception as e:  # keep going: the reconciler reports what never happened
                rec["actionLog"].append(f"exception {e!r}"[:200])
            finally:
                with flight_lock:
                    in_flight.discard(rec["key"])

        adopted = False
        while not (self.stop_load.is_set() and adopted and self.all_actions_done()) and not self.stop_actor.is_set():
            if self.stop_load.is_set() and not adopted:
                adopted = self.adopt_unanswered()
            with self.lock:
                todo = [r for r in self.procs.values() if r["acked"] and not r["actionDone"]]
            for rec in todo:
                with flight_lock:
                    if rec["key"] in in_flight:
                        continue
                    in_flight.add(rec["key"])
                pool.submit(run, rec)
            time.sleep(1.5)
        pool.shutdown(wait=False, cancel_futures=True)

    def adopt_unanswered(self):
        """A create whose answer was lost may have made its process. Once the load ends, look for it, so the driver
        does its part there too: before, the reconciler found such a process at the very end and expected a
        cancel nobody had sent. Returns whether every lookup got an answer."""
        with self.lock:
            unanswered = [r for r in self.procs.values() if not r["acked"] and r["action"]]
        answered = True
        for r in unanswered:
            code, p = self.api.call("GET", f"/processes/by-key?businessKey={r['key']}", tries=2)
            if code == 200 and p and p.get("id"):
                r["id"], r["acked"], r["lateAck"] = p["id"], True, True
            elif code != 404:
                answered = False
        return answered

    def all_actions_done(self):
        with self.lock:
            return all(r["actionDone"] or not r["acked"] for r in self.procs.values())

    def batch_fix(self):
        """Batch operations: SET_VARIABLES then RETRY on every ERROR process of c-fixable."""
        out = {}
        f = {"definitionId": "c-fixable", "status": ["ERROR"]}
        for kind, body in (("SET_VARIABLES", {"type": "SET_VARIABLES", "filter": f, "variables": {"TEST_CONFIG": tc()},
                                               "reason": "chaos campaign batch fix"}),
                           ("RETRY", {"type": "RETRY", "filter": f, "reason": "chaos campaign batch retry"})):
            code, b = self.api.call("POST", "/batch-operations", body, tries=4)
            out[kind] = {"create": code, "matched": (b or {}).get("matched")}
            bid = (b or {}).get("id")
            for _ in range(120):
                if not bid:
                    break
                c, bb = self.api.call("GET", f"/batch-operations/{bid}", tries=2)
                if c == 200 and bb and bb.get("status") in ("COMPLETED", "FAILED", "CANCELLED"):
                    out[kind].update({k: bb.get(k) for k in ("status", "processed", "succeeded", "failed", "skipped")})
                    break
                time.sleep(1)
        with self.lock:
            for r in self.procs.values():
                if r["action"] == "fix":
                    r["batchTried"] = True
        return out

    # -- chaos ---------------------------------------------------------------------------------------
    def chaos(self):
        mode, db, nodes = self.spec["mode"], self.spec["db"], self.spec["nodes"]
        tp = Toxi()
        kinds = ["kill-engine", "pause-engine", "kill-worker", "kill-java-worker", "freeze-java-worker",
                 "worker-conn-drop", "worker-conn-cut"]
        if db != "h2":
            kinds += ["kill-db", "db-partition", "db-latency", "db-reset"]
        if mode == "kafka":
            kinds += ["kill-broker", "broker-partition", "broker-latency", "kill-testworker"]
        self.rng_chaos = random.Random(self.seed * 7919 + 1)
        rng = self.rng_chaos
        time.sleep(15)
        while not self.stop_chaos.is_set():
            kind = rng.choice(kinds)
            t0 = time.time()
            try:
                detail = self.fault(kind, rng, tp, nodes)
            except Exception as e:
                detail = f"fault failed: {e!r}"[:300]
            self.fault_log.append({"t": round(t0 - self.t_start, 1), "kind": kind, "detail": detail,
                                   "took": round(time.time() - t0, 1)})
            self.stop_chaos.wait(rng.expovariate(1 / 12.0))

    def fault(self, kind, rng, tp, nodes):
        st = self.stack
        if kind == "kill-engine":
            n = rng.randint(1, nodes)
            sh("docker", "kill", st.container(f"engine{n}"), check=False)
            down = rng.uniform(3, 20)
            self.stop_chaos.wait(down)
            sh("docker", "start", st.container(f"engine{n}"), check=False)
            return f"engine{n} killed, down {down:.0f}s"
        if kind == "pause-engine":
            n = rng.randint(1, nodes)
            sh("docker", "pause", st.container(f"engine{n}"), check=False)
            d = rng.uniform(2, 12)
            self.stop_chaos.wait(d)
            sh("docker", "unpause", st.container(f"engine{n}"), check=False)
            return f"engine{n} frozen {d:.0f}s"
        if kind == "kill-worker":
            n = rng.randint(1, nodes)
            sh("docker", "kill", st.container(f"worker{n}"), check=False)
            d = rng.uniform(1, 15)
            self.stop_chaos.wait(d)
            sh("docker", "start", st.container(f"worker{n}"), check=False)
            return f"worker{n} killed, down {d:.0f}s"
        if kind == "kill-java-worker":
            # killed while holding leases: the engine must hand its tasks to another worker when they lapse
            jw = rng.choice(JAVA_WORKERS)["name"]
            sh("docker", "kill", st.container(jw), check=False)
            d = rng.uniform(1, 20)
            self.stop_chaos.wait(d)
            sh("docker", "start", st.container(jw), check=False)
            return f"{jw} killed, down {d:.0f}s"
        if kind == "freeze-java-worker":
            # alive but silent past its 15s lease: the task goes to another worker; its late reply must be refused
            jw = rng.choice(JAVA_WORKERS)["name"]
            sh("docker", "pause", st.container(jw), check=False)
            d = rng.uniform(5, 30)
            self.stop_chaos.wait(d)
            sh("docker", "unpause", st.container(jw), check=False)
            return f"{jw} frozen {d:.0f}s"
        if kind == "worker-conn-drop":
            # connections reset mid-request/mid-stream: replies, heartbeats and stream pushes lost in flight
            jw = rng.choice(JAVA_WORKERS)["name"]
            tp.toxic(jw, "reset_peer", {"timeout": rng.randint(0, 3000)}, toxicity=rng.choice([0.2, 0.5, 1.0]))
            d = rng.uniform(3, 15)
            self.stop_chaos.wait(d)
            tp.clear(jw)
            return f"{jw} connections reset ({d:.0f}s)"
        if kind == "worker-conn-cut":
            # the worker's path to the engine gone: long-polls fail, the SSE / gRPC stream must reconnect
            jw = rng.choice(JAVA_WORKERS)["name"]
            tp.enable(jw, False)
            d = rng.uniform(3, 25)
            self.stop_chaos.wait(d)
            tp.enable(jw, True)
            return f"{jw} cut off {d:.0f}s"
        if kind == "kill-testworker":
            ws = [s for s in st_services(st) if s.startswith("testworker")]
            w = rng.choice(ws)
            sh("docker", "kill", st.container(w), check=False)
            d = rng.uniform(1, 15)
            self.stop_chaos.wait(d)
            sh("docker", "start", st.container(w), check=False)
            return f"{w} killed, down {d:.0f}s"
        if kind == "kill-db":
            sh("docker", "kill", st.container("db"), check=False)
            d = rng.uniform(3, 15)
            self.stop_chaos.wait(d)
            sh("docker", "start", st.container("db"), check=False)
            return f"db killed, down {d:.0f}s (+ recovery)"
        if kind == "db-partition":
            tp.enable("db", False)
            d = rng.uniform(3, 20)
            self.stop_chaos.wait(d)
            tp.enable("db", True)
            return f"db unreachable {d:.0f}s"
        if kind == "db-latency":
            ms = rng.choice([100, 300, 800, 2000])
            tp.toxic("db", "latency", {"latency": ms, "jitter": ms // 2})
            d = rng.uniform(10, 30)
            self.stop_chaos.wait(d)
            tp.clear("db")
            return f"db +{ms}ms for {d:.0f}s"
        if kind == "db-reset":
            tp.toxic("db", "reset_peer", {"timeout": rng.randint(0, 2000)}, toxicity=rng.choice([0.1, 0.3]))
            d = rng.uniform(5, 15)
            self.stop_chaos.wait(d)
            tp.clear("db")
            return f"db connections reset ({d:.0f}s)"
        if kind == "kill-broker":
            i = rng.randint(1, 3)
            sh("docker", "kill", st.container(f"kafka{i}"), check=False)
            d = rng.uniform(5, 25)
            self.stop_chaos.wait(d)
            sh("docker", "start", st.container(f"kafka{i}"), check=False)
            return f"kafka{i} killed, down {d:.0f}s"
        if kind == "broker-partition":
            i = rng.randint(1, 3)
            tp.enable(f"kafka{i}", False)
            d = rng.uniform(5, 20)
            self.stop_chaos.wait(d)
            tp.enable(f"kafka{i}", True)
            return f"kafka{i} unreachable {d:.0f}s"
        if kind == "broker-latency":
            ms = rng.choice([100, 500, 1500])
            for i in (1, 2, 3):
                tp.toxic(f"kafka{i}", "latency", {"latency": ms, "jitter": ms // 3})
            d = rng.uniform(10, 25)
            self.stop_chaos.wait(d)
            for i in (1, 2, 3):
                tp.clear(f"kafka{i}")
            return f"brokers +{ms}ms for {d:.0f}s"
        return "?"

    def heal(self):
        tp = Toxi()
        for p in (["db"] if self.spec["db"] != "h2" else []) + ([f"kafka{i}" for i in (1, 2, 3)] if self.spec["mode"] == "kafka" else []):
            try:
                tp.clear(p)
            except Exception:
                pass
        for s in st_services(self.stack):
            sh("docker", "unpause", self.stack.container(s), check=False)
            sh("docker", "start", self.stack.container(s), check=False)

    # -- the run -------------------------------------------------------------------------------------
    def wait_ready(self, timeout=600):
        end = time.time() + timeout
        while time.time() < end:
            ok = 0
            for base in self.api.nodes:
                try:
                    req = urllib.request.Request(base.replace("/workflow/api", "/actuator/health"))
                    with urllib.request.urlopen(req, timeout=3) as r:
                        ok += r.status == 200
                except Exception:
                    pass
            if ok == len(self.api.nodes):
                # and the definitions are there
                code, _ = self.api.call("GET", "/processes?definitionId=c-linear&size=1", tries=1)
                if code == 200:
                    return True
            time.sleep(3)
        raise RuntimeError("engines not ready")

    def execute(self, keep=False):
        self.stack = Stack(self.cell, self.spec, soak=getattr(self, "soak", False))
        t_up = time.time()
        self.stack.up()
        self.wait_ready()
        self.startup_s = round(time.time() - t_up)
        self.t_start = time.time()
        self.stop_actor = threading.Event()
        threads = [threading.Thread(target=self.load, daemon=True), threading.Thread(target=self.actor, daemon=True)]
        if self.faults_on:
            threads.append(threading.Thread(target=self.chaos, daemon=True))
        for t in threads:
            t.start()
        threads[0].join()
        self.stop_chaos.set()
        if self.faults_on:
            threads[2].join(timeout=120)
        self.heal()
        self.load_s = round(time.time() - self.t_start)
        # drain: let the engines settle, then the batch fix, then wait for everything to end
        time.sleep(20)
        self.wait_ready(timeout=300)
        self.pool.shutdown(wait=True)
        self.batch = self.batch_fix()
        drain_end = time.time() + self.drain * 60
        while time.time() < drain_end:
            live = self.count_live()
            if live == 0 and self.all_actions_done():
                break
            time.sleep(10)
        self.drain_s = round(time.time() - self.t_start - self.load_s)
        self.stop_actor.set()
        threads[1].join(timeout=30)
        report = self.reconcile()
        self.stack.logs(os.path.join(REPORTS, f"{self.label}.log"))
        if not keep:
            self.stack.down()
        else:
            print(f"[{self.label}] stack kept; engine Basic credentials admin:{ADMIN[1]}", flush=True)
        return report

    def count_live(self):
        with self.lock:
            recs = [r for r in self.procs.values() if r["acked"]]
        def live(some):
            count = 0
            for r in some:
                p = self.process(r)
                if not p or not settled(r, p.get("status")):
                    count += 1
            return count

        # A sample tells that some are left, never that none is: an event the database went away under is delivered
        # again after a minute, and the engines must still be there.
        return (live(random.sample(recs, 2000)) if len(recs) > 2000 else 0) or live(recs)

    # -- reconciliation --------------------------------------------------------------------------------
    @staticmethod
    def message_came_late(rec, steps):
        """Whether no message was accepted (2xx) within c-message's 120 s wait, whose clock starts with the step. The
        engines' containers run in UTC on this machine's clock. An accepted message still has to reach the step
        through the broker, so the last seconds do not count either."""
        acked = rec.get("messageAckedAt")
        if not acked:
            return True
        started = next((s.get("startedAt") for s in steps if s.get("stepId") == "wait" and s.get("startedAt")), None)
        if not started:
            return False
        at = datetime.fromisoformat(started.replace("Z", "+00:00"))
        if at.tzinfo is None:
            at = at.replace(tzinfo=timezone.utc)
        return acked - at.timestamp() > MESSAGE_WAIT_S - 5

    def reconcile(self):
        fails = defaultdict(list)
        per_scenario = defaultdict(Counter)
        served = Counter()
        warns = defaultdict(list)
        with self.lock:
            recs = list(self.procs.values())

        def check(r):
            if not r["acked"]:
                # created or not? a create whose answer was lost may still have made it
                p = self.process(r)
                if p:
                    r["acked"], r["id"] = True, p["id"]
                    r["lateAck"] = True
                else:
                    per_scenario[r["scenario"]]["not-accepted"] += 1
                    return
            p = self.process(r)
            if not p:
                fails["R1 lost: acknowledged process not found"].append(r["key"])
                return
            st = p.get("status")
            per_scenario[r["scenario"]][st] += 1
            steps = self.steps(p["id"]) or []
            if st not in TERMINAL and not (r["action"] == "cancel" and not any(
                    a.startswith("cancel 2") for a in r["actionLog"])):
                # with where it stands: every step's status and attempt, and the process id to look it up by
                where = " ".join(f"{s_['stepId']}:{s_.get('status')}/{s_.get('attemptCount')}" for s_ in steps)
                fails["R2/R3 not terminal after drain"].append(f"{r['key']} {st} id={p['id']} [{where}]")
            if st != r["expect"] and r["scenario"] == "message" and st == "ERROR" and self.message_came_late(r, steps):
                # no message the engine had accepted while the step waited: the driver's lateness, not the engine's
                warns["H the driver got no message accepted before the wait timed out (harness throughput)"].append(r["key"])
            elif st != r["expect"] and r["action"] == "cancel" and st not in TERMINAL and not any(
                    a.startswith("cancel 2") for a in r["actionLog"]):
                warns["H the driver got no cancel accepted (harness throughput)"].append(r["key"])
            elif st != r["expect"]:
                # with why: the failed steps and what they said, so a report alone can be read without the stack
                why = [f"{s_['stepId']}:" + "|".join(str(v)[:160] for k, v in s_.items()
                                                    if v and ("error" in k.lower() or "reason" in k.lower()))
                       for s_ in steps if s_.get("status") in ("ERROR", "FAILED")]
                fails["R7 outcome differs from the prediction"].append(
                    f"{r['key']} {st} (expected {r['expect']})" + (f" {why[:2]}" if why else ""))
            parents = {s.get("parentExecutionId") for s in steps if s.get("parentExecutionId")}
            # a forEach (a compensation runs as one too) is its aggregate plus one execution per item
            done = Counter(s["stepId"] for s in steps if s.get("status") == "COMPLETED"
                           and not s.get("superseded") and s["id"] not in parents)
            for s_ in steps:
                if s_.get("status") != "COMPLETED" or s_.get("parentExecutionId") is None and s_["id"] in parents:
                    continue
                if s_.get("workerId"):
                    served[transport_of(s_["workerId"])] += 1
                elif ACTION_TOPICS.get((p.get("definitionId"), s_["stepId"])) == "downstream" and self.spec["mode"] == "kafka":
                    served["kafka"] += 1       # the Kafka test worker reports no worker id
                elif ACTION_TOPICS.get((p.get("definitionId"), s_["stepId"])) == "ework" and self.spec["mode"] == "embedded":
                    served["embedded"] += 1    # in-process: no worker id either
            for sid, n in done.items():
                if n > 1:
                    fails["R4 a step completed twice"].append(f"{r['key']} {sid} x{n}")
            if st == r["expect"]:
                for sid in r["must"]:
                    if not done.get(sid):
                        fails["R7b a step that must complete did not"].append(f"{r['key']} {sid}")
                for sid in r["mustNot"]:
                    if done.get(sid):
                        fails["R7c a step that must not complete did"].append(f"{r['key']} {sid}")
            if st in TERMINAL:
                live = [s["stepId"] + ":" + s["status"] for s in steps if s.get("status") in LIVE_STEP]
                if live:
                    warns["R3b live step executions under a terminal process"].append(f"{r['key']} {st} {live}")
            vars_ = p.get("variables") or {}
            if r["scenario"] == "http" and st == "COMPLETED" and vars_.get("chargeId") != f"ch-{r['key']}":
                fails["F http output not mapped"].append(f"{r['key']} chargeId={vars_.get('chargeId')}")
            if r["scenario"] == "continue-as-new" and st == "COMPLETED" and str(vars_.get("count")) != "3":
                fails["F continue-as-new count"].append(f"{r['key']} count={vars_.get('count')}")
            if r["scenario"] == "updates" and st == "COMPLETED" and (vars_.get("address") != "Calle Mayor 1" or vars_.get("approvedBy") != "chaos"):
                fails["F updates not applied"].append(f"{r['key']} {vars_.get('address')}/{vars_.get('approvedBy')}")
            if r["scenario"] == "child" and st == "COMPLETED":
                c, kids = self.api.call("GET", f"/processes/{p['id']}/children?size=5", tries=2)
                items = (kids or {}).get("content", kids) if isinstance(kids, (dict, list)) else []
                if c == 200 and isinstance(items, list) and not any(k.get("status") == "COMPLETED" for k in items):
                    fails["F child not completed"].append(r["key"])
            if r["scenario"].startswith("linear") and st == "COMPLETED" and self.spec["mode"] == "embedded" \
                    and vars_.get("servedBy") != "embedded":
                fails["F the in-process (embedded) Java handler did not serve step e"].append(r["key"])
            if r["scenario"] in ("obo", "linear-as-alice"):
                who = (p.get("initiator") or {}).get("subject")
                if who != "alice":
                    fails["S a process started with alice's token does not run for her"].append(f"{r['key']} initiator={p.get('initiator')}")
            if self.spec.get("secure"):
                pass
            elif self.spec["mode"] == "kafka" and not p.get("initiator"):
                warns["S no initiator recorded on an authenticated start"].append(r["key"])

        with ThreadPoolExecutor(max_workers=16) as ex:
            list(ex.map(check, recs))
        try:
            with urllib.request.urlopen("http://localhost:18099/stats", timeout=5) as resp:
                target = json.loads(resp.read())
        except Exception as e:
            target = {"error": repr(e)}
        # Every worker transport must have done real work in the run, faults and all.
        expected = ["python-longpoll", "java-longpoll", "java-sse", "java-grpc"] + (
            ["kafka"] if self.spec["mode"] == "kafka" else ["embedded"])
        for t in expected:
            if not served.get(t):
                fails["T a worker transport served no task"].append(t)
        # On behalf of alice: the target got a Keycloak token for orders-api.
        for r in recs:
            if r["scenario"] == "obo" and r.get("acked"):
                claims = (target.get("obo") or {}).get(r["key"])
                if not claims:
                    fails["S no on-behalf-of token reached the target"].append(r["key"])
                elif claims.get("iss") != KC_ISSUER or "orders-api" not in (claims.get("aud") if isinstance(claims.get("aud"), list) else [claims.get("aud")]):
                    fails["S the on-behalf-of token is not Keycloak's for orders-api"].append(f"{r['key']} {claims}")
        if self.spec.get("secure"):
            sample = next(iter((target.get("obo") or {}).values()), None)
            warns["S sample on-behalf-of token claims (info)"].append(json.dumps(sample)[:300])
        # One charge per process, retried or not, must carry one idempotency key.
        for key, ks in (target.get("keysPerCharge") or {}).items():
            if len(ks) > 1:
                fails["F an HTTP call's retries changed its idempotency key"].append(f"{key} {ks[:3]}")
            elif ks == [""]:
                warns["F an HTTP call sent no Idempotency-Key header"].append(key)
        # D: nothing the engines consumed was parked on the dead-letter topic. An event parked during a fault is an
        # outage taken for a defective event (the process may still recover, by the stalled sweep or a re-send, but
        # the event itself was lost). Read from the engines' logs, which name every park.
        for svc in [n for n in st_services(self.stack) if n.startswith("engine")]:
            r_ = subprocess.run(["docker", "logs", self.stack.container(svc)], capture_output=True, timeout=300)
            for line in (r_.stdout + r_.stderr).decode(errors="replace").splitlines():
                if "Parking unprocessable event" in line:
                    fails["D an event was parked on the dead-letter topic"].append(f"{svc}: {line.split('dead-letter topic: ', 1)[-1][:200]}")
        acked = sum(1 for r in recs if r["acked"])
        report = {
            "cell": self.cell, "label": self.label, "seed": self.seed, "spec": self.spec,
            "minutes": self.minutes, "rate": self.rate, "faults": self.faults_on,
            "startupSeconds": self.startup_s, "loadSeconds": self.load_s, "drainSeconds": self.drain_s,
            "submitted": len(recs), "acknowledged": acked, "createErrors": dict(self.create_errors),
            "perScenario": {k: dict(v) for k, v in sorted(per_scenario.items())},
            "failures": {k: {"count": len(v), "sample": sorted(v)[:15]} for k, v in fails.items()},
            "warnings": {k: {"count": len(v), "sample": sorted(v)[:10]} for k, v in warns.items()},
            "faultsInjected": len(self.fault_log), "faultKinds": dict(Counter(f["kind"] for f in self.fault_log)),
            "faultLog": self.fault_log, "batch": getattr(self, "batch", None),
            "httpTarget": {"keys": len(target.get("calls", {})), "calls": sum(target.get("calls", {}).values()) if "calls" in target else None},
            "servedByTransport": dict(served),
            "verdict": "PASS" if not fails else "FAIL",
        }
        with open(os.path.join(REPORTS, f"{self.label}.json"), "w") as f:
            json.dump(report, f, indent=1)
        with open(os.path.join(REPORTS, f"{self.label}.procs.json"), "w") as f:
            json.dump(recs, f)
        return report


def action_topics():
    """(definitionId, stepId) -> topic of every ACTION step in the definitions (a light parse: no YAML library)."""
    import re
    out = {}
    for name in os.listdir(os.path.join(HERE, "defs")):
        text = open(os.path.join(HERE, "defs", name)).read()
        did = re.search(r"^id:\s*([\w-]+)", text, re.M).group(1)
        for item in re.split(r"\n  - ", text.split("steps:", 1)[-1]):
            sid = re.search(r"\bid:\s*([\w-]+)", item)
            if sid and re.search(r"\btype:\s*ACTION\b", item):
                topic = re.search(r"\btopic:\s*([\w-]+)", item)
                out[(did, sid.group(1))] = topic.group(1) if topic else "downstream"
    return out


ACTION_TOPICS = action_topics()


def transport_of(worker_id):
    """The transport a step execution's workerId names (the workers are named by delivery)."""
    w = worker_id.lower()
    for prefix, name in (("jpoll", "java-longpoll"), ("jsse", "java-sse"), ("jgrpc", "java-grpc")):
        if w.startswith(prefix):
            return name
    if w.startswith("py-") or "eventconductor-worker" in w or w.startswith("python"):
        return "python-longpoll"
    if "embedded" in w or "in-process" in w:
        return "embedded"
    return "kafka" if "worker" in w or "test" in w else "other:" + w[:24]


def st_services(stack):
    with open(stack.file) as f:
        return list(json.load(f)["services"].keys())


def summary(rep):
    lines = [f"{rep['label']}: {rep['verdict']}  submitted={rep['submitted']} acked={rep['acknowledged']} "
             f"faults={rep['faultsInjected']} {rep['faultKinds']} load={rep['loadSeconds']}s drain={rep['drainSeconds']}s",
             f"  served by transport: {rep.get('servedByTransport')}"]
    for k, v in rep["failures"].items():
        lines.append(f"  FAIL {k}: {v['count']}  e.g. {v['sample'][:3]}")
    for k, v in rep["warnings"].items():
        lines.append(f"  warn {k}: {v['count']}  e.g. {v['sample'][:2]}")
    return "\n".join(lines)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("command", choices=["run", "matrix", "soak", "compose", "list", "summarize"])
    ap.add_argument("path", nargs="?")
    ap.add_argument("--cell", default="embedded-postgres")
    ap.add_argument("--cells", default=",".join(BASE_CELLS))
    ap.add_argument("--seed", type=int, default=1)
    ap.add_argument("--minutes", type=float, default=8)
    ap.add_argument("--rate", type=float, default=2)
    ap.add_argument("--drain", type=float, default=10)
    ap.add_argument("--nodes", type=int, default=0)
    ap.add_argument("--burst", type=int, default=0, help="starts sent at once, once a minute")
    ap.add_argument("--no-faults", action="store_true")
    ap.add_argument("--keep", action="store_true")
    a = ap.parse_args()
    if a.command == "summarize":
        # Markdown for a CI job summary: one line per report in the folder.
        print("| cell | verdict | seed | started | faults | served by transport | failures |\n|---|---|---|---|---|---|---|")
        for name in sorted(os.listdir(a.path or REPORTS)):
            # A cell's compose file is in the folder too (.compose-<cell>.json): it is not a report.
            if name.endswith(".json") and not name.startswith(".") and not name.endswith(".procs.json"):
                with open(os.path.join(a.path or REPORTS, name)) as f:
                    rep = json.load(f)
                fl = "; ".join(f"{k} ({v['count']})" for k, v in rep.get("failures", {}).items()) or "-"
                print(f"| {rep['label']} | {rep['verdict']} | {rep['seed']} | {rep['acknowledged']} | "
                      f"{rep['faultsInjected']} | {rep.get('servedByTransport')} | {fl} |")
        return 0
    if a.command == "list":
        for name, spec in CELLS.items():
            print(f"{name:24} mode={spec['mode']} db={spec['db']} nodes={spec['nodes']}")
        return 0
    if a.command == "compose":
        print(json.dumps(compose_file(a.cell, CELLS[a.cell]), indent=1))
        return 0
    cells = [a.cell] if a.command == "run" else (["kafka-postgres"] if a.command == "soak" else a.cells.split(","))
    worst = 0
    for cell in cells:
        spec = dict(CELLS[cell])
        if a.nodes:
            spec["nodes"] = a.nodes
        elif a.command == "soak":
            spec["nodes"] = 3
        label = f"{cell}-s{a.seed}" + ("-soak" if a.command == "soak" else "")
        run = Run(cell, spec, a.seed, a.minutes, a.rate, a.drain, faults=not a.no_faults, label=label)
        run.soak = a.command == "soak"
        run.burst = a.burst
        try:
            rep = run.execute(keep=a.keep)
        except Exception as e:
            print(f"{label}: ERROR {e!r}", flush=True)
            try:
                run.stack.logs(os.path.join(REPORTS, f"{label}.log"))
                if not a.keep:
                    run.stack.down()
            except Exception:
                pass
            worst = 2
            continue
        print(summary(rep), flush=True)
        worst = max(worst, 0 if rep["verdict"] == "PASS" else 1)
    return worst


if __name__ == "__main__":
    sys.exit(main())
