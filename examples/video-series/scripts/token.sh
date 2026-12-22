#!/usr/bin/env bash
# Prints an unsigned test token for a user and its roles — what a login server would issue, minus the signature.
#   scripts/token.sh <user> '<role>[,<role>…]'      e.g. scripts/token.sh hana namespace:housekeeping
# The app takes it as it comes only because of workflow.security.trust-forwarded-token=true: a laptop-only
# shortcut for a login server. NEVER in anything reachable from a network.
set -euo pipefail
b64() { openssl base64 -A | tr '+/' '-_' | tr -d '='; }
roles=$(printf '%s' "${2:-}" | jq -R -c 'split(",") | map(select(length > 0))')
printf '%s.%s.\n' "$(printf '{"alg":"none","typ":"JWT"}' | b64)" \
  "$(printf '{"sub":"%s","preferred_username":"%s","realm_access":{"roles":%s}}' "$1" "$1" "$roles" | b64)"
