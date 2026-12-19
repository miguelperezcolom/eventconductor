"""The campaign's HTTP worker: plays back the TEST_CONFIG scenario a process carries (the same document the
Kafka test worker reads), through the Python worker SDK, so a step behaves the same whichever transport serves it.

  ENGINE_URL, WORKER_KEY, TOPICS (comma list), CONCURRENCY, LEASE_MS
"""
import json
import logging
import os
import socket
import time

from eventconductor_worker import TaskError, Worker

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
log = logging.getLogger("chaos-worker")

worker = Worker(os.environ.get("ENGINE_URL", "http://engine-1:8080"), api_key=os.environ.get("WORKER_KEY", "chaos-worker"),
                worker_id=f"py-{socket.gethostname()}",
                concurrency=int(os.environ.get("CONCURRENCY", "16")), lease_ms=int(os.environ.get("LEASE_MS", "15000")),
                wait_ms=10_000, backoff_max=5.0, shutdown_grace=1.0)


def _config(task):
    raw = task.variables.get("TEST_CONFIG")
    if not raw:
        return {}
    try:
        return json.loads(raw) if isinstance(raw, str) else raw
    except ValueError as e:
        raise TaskError("BAD_TEST_CONFIG", str(e), retryable=False)


ASSERTIONS = os.environ.get("ASSERTIONS", "off")
_jwks = None


def _verify_assertion(task):
    """ASSERTIONS=enforce: a task the engine did not sign for this topic is refused (guides/workers.md, Is this task real?)."""
    global _jwks
    import jwt
    if not task.assertion:
        raise TaskError("ASSERTION_MISSING", "the task carries no engine assertion", retryable=False)
    if _jwks is None:
        _jwks = jwt.PyJWKClient(os.environ["JWKS_URL"], cache_keys=True)
    try:
        key = _jwks.get_signing_key_from_jwt(task.assertion)
        claims = jwt.decode(task.assertion, key.key, algorithms=["ES256", "RS256"], audience=task.topic,
                            issuer=os.environ.get("ASSERTION_ISSUER"))
    except Exception as e:
        raise TaskError("ASSERTION_REFUSED", f"{type(e).__name__}: {e}", retryable=False)
    if claims.get("ec_proc") != task.process_id or claims.get("ec_step") != task.step_id:
        raise TaskError("ASSERTION_REFUSED", f"assertion is about another task: {claims}", retryable=False)


def handle(task):
    if ASSERTIONS == "enforce":
        _verify_assertion(task)
    config = _config(task)
    spec = dict(config.get("default", {}))
    spec.update(config.get("tasks", {}).get(task.step_id, {}))
    if spec.get("durationMs"):
        time.sleep(spec["durationMs"] / 1000.0)
    if task.step_id == "tick":
        return {"count": int(task.variables.get("count") or 0) + 1}
    failures = int(spec.get("failuresBeforeSuccess", 0))
    if failures and (task.attempt or 1) <= failures:
        raise TaskError("CHAOS_FLAKY", f"failing attempt {task.attempt} of {failures}", retryable=True)
    if spec.get("outcome") == "ERROR":
        raise TaskError("CHAOS_ERROR", spec.get("reason", "told to fail"), retryable=True)
    return {v["name"]: v["value"] for v in spec.get("variables", [])} or None


for topic in os.environ.get("TOPICS", "downstream,hwork").split(","):
    worker.task(topic.strip())(handle)

if __name__ == "__main__":
    log.info("serving %s on %s", os.environ.get("TOPICS"), os.environ.get("ENGINE_URL"))
    worker.run()
