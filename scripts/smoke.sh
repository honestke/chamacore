#!/usr/bin/env bash
# Checks a running container (docker compose --profile full up).
set -euo pipefail
base=${BASE_URL:-http://localhost:8080}
fail=0
check() { if eval "$1"; then echo "ok: $2"; else echo "FAIL: $2"; fail=1; fi; }
code() { curl -s -o /dev/null -w '%{http_code}' "$@"; }

ready=$(docker compose --profile full exec -T app wget -qO- http://127.0.0.1:8081/actuator/health/readiness 2>&1 || true)
echo "readiness: $ready"
check 'echo "$ready" | grep -q "\"status\":\"UP\""' "readiness probe is UP"
check '[ "$(code $base/api/groups)" = 401 ]' "API refuses requests without a token"
check '[ "$(code -X POST -H "Content-Type: application/json" -d "{}" $base/mpesa/c2b/guess/confirmation)" = 403 ]' "M-Pesa callback refuses a wrong token"
check '[ "$(code $base/actuator/health)" = 401 ] || [ "$(code $base/actuator/health)" = 403 ]' "management endpoints are not on the public port"
headers=$(curl -s -D - -o /dev/null $base/api/groups)
check 'echo "$headers" | grep -qi "^x-content-type-options: nosniff"' "nosniff header"
check 'echo "$headers" | grep -qi "^x-frame-options: DENY"' "X-Frame-Options DENY"
check 'echo "$headers" | grep -qi "^content-security-policy: default-src .none."' "CSP header"
exit $fail
