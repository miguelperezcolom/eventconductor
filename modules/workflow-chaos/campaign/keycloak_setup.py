"""Configures the campaign's Keycloak 26 realm for the security cells, over the admin REST API (stdlib only):

  realm chaos, user alice; clients chaos-cli (public, password grant: how the driver gets alice's token),
  ec-engine (confidential: the engine's token-exchange client), orders-api (the audience of the on-behalf-of call);
  an OIDC identity provider 'eventconductor' trusting the engine's signing keys (its JWKS), with token-exchange
  permission for ec-engine on the provider and on orders-api — the setup guides/security-defaults.md describes.
"""
import json
import os
import secrets
import time
import urllib.error
import urllib.parse
import urllib.request

# alice's password: throwaway, new for every run.
ALICE_PASSWORD = secrets.token_urlsafe(18)

KC = "http://localhost:18080"
REALM = "chaos"
ENGINE_SECRET = "ec-engine-secret"


def _req(method, path, token=None, body=None, form=None):
    headers = {}
    data = None
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if form is not None:
        data = urllib.parse.urlencode(form).encode()
        headers["Content-Type"] = "application/x-www-form-urlencoded"
    elif body is not None:
        data = json.dumps(body).encode()
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(KC + path, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw and raw[:1] in b"[{" else raw.decode()), r.headers
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()[:500], e.headers


def admin_token():
    for _ in range(120):
        try:
            c, b, _ = _req("POST", "/realms/master/protocol/openid-connect/token",
                           form={"grant_type": "password", "client_id": "admin-cli", "username": "admin",
                                 "password": os.environ.get("CHAOS_KEYCLOAK_ADMIN_PASSWORD", "admin")})
            if c == 200:
                return b["access_token"]
        except Exception:
            pass
        time.sleep(2)
    raise RuntimeError("Keycloak did not come up")


def _id(token, path, field, value):
    c, items, _ = _req("GET", path, token)
    for it in items if isinstance(items, list) else []:
        if it.get(field) == value:
            return it["id"]
    raise RuntimeError(f"{value} not found at {path}: {c} {items}")


def setup(engine_jwks="http://engine1:8080/workflow/.well-known/jwks.json", engine_issuer="eventconductor-chaos"):
    t = admin_token()
    steps = []

    def ok(what, c, b):
        steps.append(f"{what}: {c}")
        if c not in (200, 201, 204, 409):
            raise RuntimeError(f"Keycloak setup, {what}: {c} {b}")

    ok("realm", *_req("POST", "/admin/realms", t, {"realm": REALM, "enabled": True, "accessTokenLifespan": 1800, "sslRequired": "none"})[:2])
    ok("chaos-cli", *_req("POST", f"/admin/realms/{REALM}/clients", t, {
        "clientId": "chaos-cli", "publicClient": True, "directAccessGrantsEnabled": True,
        "standardFlowEnabled": False})[:2])
    ok("ec-engine", *_req("POST", f"/admin/realms/{REALM}/clients", t, {
        "clientId": "ec-engine", "publicClient": False, "secret": ENGINE_SECRET, "serviceAccountsEnabled": True,
        "standardFlowEnabled": False, "directAccessGrantsEnabled": False})[:2])
    ok("orders-api", *_req("POST", f"/admin/realms/{REALM}/clients", t, {
        "clientId": "orders-api", "publicClient": False, "secret": "orders-secret", "standardFlowEnabled": False})[:2])
    ok("alice", *_req("POST", f"/admin/realms/{REALM}/users", t, {
        "username": "alice", "enabled": True, "email": "alice@chaos.test", "emailVerified": True,
        "firstName": "Alice", "lastName": "Chaos",
        "credentials": [{"type": "password", "value": ALICE_PASSWORD, "temporary": False}]})[:2])
    ok("identity provider", *_req("POST", f"/admin/realms/{REALM}/identity-provider/instances", t, {
        "alias": "eventconductor", "providerId": "oidc", "enabled": True, "trustEmail": True,
        "config": {"issuer": engine_issuer, "validateSignature": "true", "useJwksUrl": "true",
                   "jwksUrl": engine_jwks, "syncMode": "IMPORT", "clientId": "unused", "clientSecret": "unused",
                   "tokenUrl": "https://unused.invalid/token", "authorizationUrl": "https://unused.invalid/auth",
                   "clientAuthMethod": "client_secret_post"}})[:2])

    # alice is a realm user (she logs in here and starts processes with her token). On an exchange Keycloak imports
    # the provider's user "alice" and, with no first-login flow to link them, refuses: "User already exists". Link her.
    alice = _id(t, f"/admin/realms/{REALM}/users?username=alice&exact=true", "username", "alice")
    ok("alice linked to the provider", *_req("POST", f"/admin/realms/{REALM}/users/{alice}/federated-identity/eventconductor", t,
                                              {"identityProvider": "eventconductor", "userId": "alice", "userName": "alice"})[:2])

    # fine-grained permissions: who may exchange tokens of the provider, and for orders-api
    rm = _id(t, f"/admin/realms/{REALM}/clients?clientId=realm-management", "clientId", "realm-management")
    engine = _id(t, f"/admin/realms/{REALM}/clients?clientId=ec-engine", "clientId", "ec-engine")
    orders = _id(t, f"/admin/realms/{REALM}/clients?clientId=orders-api", "clientId", "orders-api")
    authz = f"/admin/realms/{REALM}/clients/{rm}/authz/resource-server"
    # enabling a resource's permissions is what creates realm-management's authorization server: first that
    perm_ids = {}
    for what, path in (("provider", f"/admin/realms/{REALM}/identity-provider/instances/eventconductor/management/permissions"),
                       ("orders-api", f"/admin/realms/{REALM}/clients/{orders}/management/permissions")):
        c, perms, _ = _req("PUT", path, t, {"enabled": True})
        ok(f"{what} permissions", c, perms)
        perm_ids[what] = perms["scopePermissions"]["token-exchange"]
    c, pol, _ = _req("POST", f"{authz}/policy/client", t,
                     {"name": "ec-engine may exchange", "logic": "POSITIVE", "clients": [engine]})
    if c == 409:
        pol = {"id": _id(t, f"{authz}/policy?name=ec-engine%20may%20exchange", "name", "ec-engine may exchange")}
    ok("exchange policy", c, pol)
    for what, perm_id in perm_ids.items():
        c, perm, _ = _req("GET", f"{authz}/permission/scope/{perm_id}", t)
        perm["policies"] = [pol["id"]]
        perm["decisionStrategy"] = "UNANIMOUS"
        ok(f"{what} token-exchange permission", *_req("PUT", f"{authz}/permission/scope/{perm_id}", t, perm)[:2])
    return steps


def user_token(username="alice", password=None):
    password = password or ALICE_PASSWORD
    c, b, _ = _req("POST", f"/realms/{REALM}/protocol/openid-connect/token",
                   form={"grant_type": "password", "client_id": "chaos-cli", "username": username, "password": password,
                         "scope": "openid"})
    if c != 200:
        raise RuntimeError(f"no token for {username}: {c} {b}")
    return b["access_token"]


if __name__ == "__main__":
    print("\n".join(setup()))
    print(user_token()[:40] + "...")
