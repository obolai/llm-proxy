#!/usr/bin/env bash
# End-to-end smoke through the kind NodePort with a REAL virtual key:
# create ephemeral key via admin api -> per-provider non-stream + stream ->
# forced glm->deepseek failover (breaker opens, transition counter exposed) ->
# rpm/budget enforcement legs -> revoke.
set -euo pipefail

BASE="${LLM_PROXY_URL:-http://127.0.0.1:30080}"
ADMIN="${LLM_ADMIN_URL:-http://127.0.0.1:31081}"
GLM_MODEL="${GLM_MODEL:-glm-5.3}"
DEEPSEEK_MODEL="${DEEPSEEK_MODEL:-deepseek-v4-pro}"
GLM_BASE_URL_LIVE="https://open.bigmodel.cn/api/anthropic"
TEAM="smoke-$(date +%s)"

ADMIN_TOKEN="${LLM_ADMIN_TOKEN:-$(kubectl -n llm get secret llm-secrets -o jsonpath='{.data.llm-admin-token}' | base64 -d)}"

# A provider participates only when its key exists and is non-empty; absent
# providers are skipped cleanly (the gateway itself routes the same way).
provider_key_len() {
  kubectl -n llm get secret llm-secrets -o jsonpath="{.data.$1}" 2>/dev/null \
    | base64 -d 2>/dev/null | wc -c | tr -d ' '
}
GLM_PRESENT=$(provider_key_len glm-api-key)
DEEPSEEK_PRESENT=$(provider_key_len deepseek-api-key)

MODELS="[\"$GLM_MODEL\"]"
if [ "$DEEPSEEK_PRESENT" -gt 0 ]; then MODELS="[\"$GLM_MODEL\",\"$DEEPSEEK_MODEL\"]"; fi

# One non-streaming exchange; asserts observable usage, never a bare 200.
nonstream() { # model
  curl -fsS "$BASE/v1/messages" \
    -H "authorization: Bearer $KEY" \
    -H "content-type: application/json" \
    -H "anthropic-version: 2023-06-01" \
    -d "{\"model\":\"$1\",\"max_tokens\":16,\"messages\":[{\"role\":\"user\",\"content\":\"Reply with exactly: OK\"}]}" \
    | python3 -c 'import json,sys; u=json.load(sys.stdin)["usage"]; assert u.get("output_tokens",0)>0, u; print("non-stream OK:", u)'
}

# One streaming exchange; asserts the full SSE envelope arrived.
stream() { # model
  curl -fsSN "$BASE/v1/messages" \
    -H "authorization: Bearer $KEY" \
    -H "content-type: application/json" \
    -H "anthropic-version: 2023-06-01" \
    -d "{\"model\":\"$1\",\"max_tokens\":16,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"Reply with exactly: OK\"}]}" \
    > /tmp/llm-smoke-stream.txt
  grep -q "event: message_start" /tmp/llm-smoke-stream.txt
  grep -q "event: message_stop" /tmp/llm-smoke-stream.txt
  echo "stream OK"
}

# The gauge must return to 0 once streams complete — a leaked gauge under-
# reports concurrency forever. On a quiet cluster this asserts exactly that;
# live user traffic sharing the cluster can legitimately hold it above 0, in
# which case note-and-continue (leak-proofing is asserted deterministically
# per gateway instance in GatewayStreamingTest).
await_streams_drained() {
  for _ in $(seq 1 20); do
    if curl -fsS "$BASE/metrics" | grep -q '^gateway_streams_active 0'; then
      echo "streams_active 0"
      return 0
    fi
    sleep 0.5
  done
  echo "note: streams_active not 0 within 10s — live traffic may be streaming; leak-proofing is pinned in GatewayStreamingTest"
}

# rollout status returns before the old containers finish terminating, and the
# NodePort path drops connections into that window (empty replies, no status).
# Every request leg waits for the pod set to settle before it fires.
await_gateway_settled() {
  for _ in $(seq 1 30); do
    if kubectl -n llm get pods -l app=gateway -o json 2>/dev/null | python3 -c '
import json, sys
items = json.load(sys.stdin)["items"]
settled = bool(items) and all(
    p["metadata"].get("deletionTimestamp") is None
    and any(c.get("type") == "Ready" and c.get("status") == "True"
            for c in p["status"].get("conditions", []))
    for p in items)
sys.exit(0 if settled else 1)'; then
      sleep 2  # endpoint propagation after the last pod transition
      return 0
    fi
    sleep 2
  done
  echo "gateway pods never settled (terminating or unready for 60s)"
  exit 1
}

# One /v1/messages exchange through the NodePort. Retries only transport
# failures — curl died before any status arrived, so no admission decision was
# consumed; a received status is final. Prints it, or TRANSPORT after 3 tries.
gateway_request() { # key, output-file prefix (writes $2.body, $2.headers)
  local code i
  for i in 1 2 3; do
    if code=$(curl -sS --max-time 15 -o "$2.body" -D "$2.headers" \
        -w '%{http_code}' "$BASE/v1/messages" \
        -H "authorization: Bearer $1" \
        -H "content-type: application/json" \
        -H "anthropic-version: 2023-06-01" \
        -d "{\"model\":\"$GLM_MODEL\",\"max_tokens\":16,\"messages\":[{\"role\":\"user\",\"content\":\"Reply with exactly: OK\"}]}"); then
      if [ -n "$code" ] && [ "$code" != "000" ]; then
        printf '%s\n' "$code"
        return 0
      fi
    fi
  done
  printf 'TRANSPORT\n'
}

echo "== admin healthz"
curl -fsS "$ADMIN/healthz" && echo

await_gateway_settled

echo "== gateway pods loaded the registry"
# Per-pod (the -l multi-pod stream proved unreliable); every serving pod
# parsed the registry at startup or would have exited before going ready.
# Terminating pods from a just-finished rollout are excluded: they can
# vanish between this listing and the logs read, and the swallowed error
# would read as a missing startup line (a false red on every deploy).
FIRST_POD=$(kubectl -n llm get pods -l app=gateway -o json | python3 -c '
import json, sys
ready = [p for p in json.load(sys.stdin)["items"]
         if p["metadata"].get("deletionTimestamp") is None
         and any(c.get("type") == "Ready" and c.get("status") == "True"
                 for c in p["status"].get("conditions", []))]
print(ready[0]["metadata"]["name"])')
LOADED=$(kubectl -n llm logs "$FIRST_POD" 2>/dev/null | grep '"event":"registry_loaded"' || true)
if [ -z "$LOADED" ]; then
  echo "no registry_loaded line in $FIRST_POD logs"
  exit 1
fi
echo "$LOADED"

echo "== create ephemeral team"
# POST /keys 404s on an unknown team, so the ephemeral team must exist first.
curl -fsS -X POST "$ADMIN/teams" \
  -H "authorization: Bearer $ADMIN_TOKEN" \
  -H "content-type: application/json" \
  -d "{\"name\":\"$TEAM\"}" > /dev/null

echo "== create ephemeral key"
CREATED=$(curl -fsS -X POST "$ADMIN/keys" \
  -H "authorization: Bearer $ADMIN_TOKEN" \
  -H "content-type: application/json" \
  -d "{\"team\":\"$TEAM\",\"models\":$MODELS,\"dailyBudgetCents\":100}")
KEY=$(printf '%s' "$CREATED" | python3 -c 'import json,sys; print(json.load(sys.stdin)["key"])')
KEY_ID=$(printf '%s' "$CREATED" | python3 -c 'import json,sys; print(json.load(sys.stdin)["keyId"])')
echo "key id: $KEY_ID (team $TEAM)"

# The admin request line is the control-plane logger's live evidence.
ADMIN_LINE=""
for _ in $(seq 1 5); do
  ADMIN_LINE=$(kubectl -n llm logs deployment/control-plane --since=2m 2>/dev/null | grep '"event":"request"' | grep '"path":"/keys"' | grep '"status":201' | tail -1 || true)
  if [ -n "$ADMIN_LINE" ]; then
    break
  fi
  sleep 1
done
if [ -z "$ADMIN_LINE" ]; then
  echo "expected a request line for POST /keys (201) in control-plane logs"
  exit 1
fi
echo "admin request logged: $(printf '%s' "$ADMIN_LINE" | cut -c1-120)"

echo "== gateway healthz + metrics"
curl -fsS "$BASE/healthz" && echo
curl -fsS "$BASE/metrics" | grep -q "^# TYPE gateway_requests_total counter$"

echo "== glm pass (non-stream + stream)"
nonstream "$GLM_MODEL"
stream "$GLM_MODEL"
await_streams_drained

# Every gateway pod's recent logs; a terminating pod from a rollout simply
# contributes nothing, because its read fails and the failure is swallowed.
gateway_logs() {
  kubectl -n llm get pods -l app=gateway -o name \
    | while read -r POD; do kubectl -n llm logs "${POD#pod/}" --since=5m 2>/dev/null; done
}

# Filtered by the ephemeral key's id: only this run's requests carry it, so
# live traffic sharing the cluster can neither satisfy nor break the check.
REQUEST_LINE=""
for _ in $(seq 1 10); do
  REQUEST_LINE=$(gateway_logs | grep '"event":"request"' | grep "\"keyId\":\"$KEY_ID\"" | grep '"status":200' | tail -1 || true)
  if [ -n "$REQUEST_LINE" ]; then
    break
  fi
  sleep 1
done
if [ -z "$REQUEST_LINE" ]; then
  echo "expected a request line with status 200 for key id $KEY_ID in gateway logs"
  exit 1
fi
RID=$(printf '%s' "$REQUEST_LINE" | python3 -c 'import json,sys; print(json.loads(sys.stdin.read())["requestId"])')
# The usage event lives in the usage:events stream now, not in gateway logs.
# XRANGE prints every surviving entry raw (one field per line). The stream is
# captured whole before any grep runs — under pipefail a redis-cli or kubectl
# that exits nonzero after printing would otherwise fail a join that matched —
# and the grep then matches this request's event JSON on the id the request
# line carries.
USAGE_EVENTS=$(kubectl -n llm exec deployment/redis -- redis-cli --raw XRANGE usage:events - +) || true
if ! printf '%s\n' "$USAGE_EVENTS" | grep -F "\"requestId\":\"$RID\"" > /dev/null; then
  echo "request $RID has a request line but no usage event carrying its id"
  exit 1
fi
echo "request $RID: log line and usage event joined"

if [ "$DEEPSEEK_PRESENT" -gt 0 ]; then
  echo "== deepseek pass (non-stream + stream)"
  nonstream "$DEEPSEEK_MODEL"
  stream "$DEEPSEEK_MODEL"
  await_streams_drained
else
  echo "skip: deepseek key absent"
  # Fail-closed must be visible, not just tolerated: the startup line is the
  # operator-facing evidence that the provider is excluded from routing.
  NOT_CONFIGURED=$(kubectl -n llm logs "$FIRST_POD" 2>/dev/null | grep '"event":"provider_not_configured","provider":"deepseek"' || true)
  if [ -z "$NOT_CONFIGURED" ]; then
    echo "expected a provider_not_configured line naming deepseek in $FIRST_POD logs"
    exit 1
  fi
  echo "$NOT_CONFIGURED"
fi

if [ "$DEEPSEEK_PRESENT" -gt 0 ]; then
  echo "== forced failover (glm -> deepseek)"
  restore_glm_url() {
    kubectl -n llm set env deployment/gateway GLM_BASE_URL="$GLM_BASE_URL_LIVE" > /dev/null
    kubectl -n llm rollout status deployment/gateway --timeout=120s > /dev/null
    await_gateway_settled
  }
  trap restore_glm_url EXIT
  kubectl -n llm set env deployment/gateway GLM_BASE_URL="http://127.0.0.1:1" > /dev/null
  kubectl -n llm rollout status deployment/gateway --timeout=120s > /dev/null
  await_gateway_settled

  # glm is now unreachable for every replica; a glm-5.3 request must still
  # succeed — served by the failover pair — and the usage event must say so.
  CODE=$(gateway_request "$KEY" /tmp/llm-smoke-failover)
  case "$CODE" in
    200) ;;
    TRANSPORT)
      echo "failover request never reached the gateway: transport failures, no HTTP status"
      exit 1
      ;;
    *)
      echo "expected the failover pair to serve a glm-5.3 request, got $CODE"
      exit 1
      ;;
  esac
  SERVED=$(python3 -c 'import json,sys; u=json.load(open(sys.argv[1]))["usage"]; assert u.get("output_tokens",0)>0, u; print("served")' /tmp/llm-smoke-failover.body)
  echo "failover response: $SERVED"
  # The failover usage event is asserted from the stream, not the pod logs:
  # this run's key id names it, and it must carry parsed tokens — the old
  # '"inputTokens"' meaning, kept. The stream is captured whole before any
  # grep runs, so a redis-cli or kubectl exiting nonzero after printing
  # cannot fail a match that landed; only a genuine miss fails the leg.
  FAILOVER_EVENTS=$(kubectl -n llm exec deployment/redis -- redis-cli --raw XRANGE usage:events - +) || true
  if ! FAILOVER_EVENT=$(printf '%s\n' "$FAILOVER_EVENTS" \
      | grep '"routeReason":"failover"' | grep '"inputTokens"' | grep "\"keyId\":\"$KEY_ID\"" | tail -1); then
    echo "no failover usage event carrying inputTokens for key id $KEY_ID in usage:events"
    exit 1
  fi
  printf '%s\n' "$FAILOVER_EVENT" \
    | python3 -c 'import json,sys; e=json.loads(sys.stdin.read()); print("failover metered:", e["provider"], e["providerModel"], e["routeReason"])'
  gateway_logs | grep '"event":"attempt_failed"' | grep '"provider":"glm"' | tail -1 \
    | python3 -c 'import json,sys; e=json.loads(sys.stdin.read()); print("glm attempt failed:", e.get("upstreamStatus") or e.get("error"))'

  # The breaker opens on the fifth consecutive failure, so the one failover
  # request above cannot move it; and breaker state is per replica while the
  # NodePort scatters requests across replicas. Pin one replica through its
  # own port-forward and drive five glm-model requests through the tunnel —
  # each still fails over to DeepSeek and answers 200 — so the fifth failure
  # opens that replica's glm breaker. The same tunnel's /metrics must then
  # carry the transition counter as a real sample line: which labels a
  # transition carries is the unit tests' pin; this leg pins exposure.
  # Sequential on purpose: the key's daily cap is one dollar and each request
  # reserves twenty cents until its post-response correction lands.
  echo "== breaker transitions counted (one replica, via port-forward)"
  BURST_POD=$(kubectl -n llm get pods -l app=gateway -o json | python3 -c '
import json, sys
ready = [p for p in json.load(sys.stdin)["items"]
         if p["metadata"].get("deletionTimestamp") is None
         and any(c.get("type") == "Ready" and c.get("status") == "True"
                 for c in p["status"].get("conditions", []))]
print(ready[0]["metadata"]["name"] if ready else "")')
  if [ -z "$BURST_POD" ]; then
    echo "no ready gateway pod to pin for the breaker leg"
    exit 1
  fi
  # kubectl picks the local port (":8080") — a hardcoded one can collide
  # with anything else on the host (a stale kind cluster's port mappings,
  # for instance), and a port-forward that cannot bind dies silently into
  # its redirect.
  PF_OUT=/tmp/llm-smoke-pf.out
  : > "$PF_OUT"
  kubectl -n llm port-forward "pod/$BURST_POD" :8080 > "$PF_OUT" 2>&1 &
  TUNNEL_PID=$!
  stop_tunnel() {
    kill "$TUNNEL_PID" 2> /dev/null || true
    wait "$TUNNEL_PID" 2> /dev/null || true
  }
  # An interrupted leg must not leave the port-forward holding the port.
  trap 'stop_tunnel; restore_glm_url' EXIT
  TUNNEL_UP=no
  TUNNEL=""
  for _ in $(seq 1 40); do
    PORT=$(grep -oE '127\.0\.0\.1:[0-9]+' "$PF_OUT" 2>/dev/null | head -1 | cut -d: -f2 || true)
    if [ -n "$PORT" ]; then
      TUNNEL="http://127.0.0.1:$PORT"
      if curl -fsS "$TUNNEL/healthz" > /dev/null 2>&1; then TUNNEL_UP=yes; break; fi
    fi
    if ! kill -0 "$TUNNEL_PID" 2>/dev/null; then
      stop_tunnel
      echo "port-forward to $BURST_POD died: $(grep -v '^$' "$PF_OUT" | tail -2)"
      exit 1
    fi
    sleep 0.25
  done
  if [ "$TUNNEL_UP" != yes ]; then
    stop_tunnel
    echo "port-forward to $BURST_POD never answered healthz within 10s"
    exit 1
  fi
  for i in $(seq 1 5); do
    if ! CODE=$(curl -sS --max-time 15 -o /dev/null -w '%{http_code}' "$TUNNEL/v1/messages" \
        -H "authorization: Bearer $KEY" \
        -H "content-type: application/json" \
        -H "anthropic-version: 2023-06-01" \
        -d "{\"model\":\"$GLM_MODEL\",\"max_tokens\":16,\"messages\":[{\"role\":\"user\",\"content\":\"Reply with exactly: OK\"}]}"); then
      CODE=curl-error
    fi
    if [ "$CODE" != 200 ]; then
      stop_tunnel
      echo "forced glm failure $i through $BURST_POD: expected 200 served by the failover pair, got $CODE"
      exit 1
    fi
  done
  if ! METRICS_TEXT=$(curl -fsS "$TUNNEL/metrics"); then
    stop_tunnel
    echo "could not read /metrics from $BURST_POD through the tunnel"
    exit 1
  fi
  # Capture-then-grep: the whole scrape is held before the counter is asked
  # for, so nothing downstream of a match can turn a landed line into a
  # pipeline failure. Sample lines only — the TYPE banner alone would not
  # prove a transition was ever counted.
  TRANSITIONS=$(printf '%s\n' "$METRICS_TEXT" | grep -c '^gateway_breaker_transitions_total[{]') || true
  stop_tunnel
  trap restore_glm_url EXIT
  if [ "$TRANSITIONS" -lt 1 ]; then
    echo "expected gateway_breaker_transitions_total sample lines in $BURST_POD metrics after five forced glm failures"
    exit 1
  fi
  echo "gateway_breaker_transitions_total exposed on $BURST_POD ($TRANSITIONS sample line(s))"

  restore_glm_url
  trap - EXIT
else
  echo "skip: forced failover (deepseek key absent)"
fi

echo "== rpm enforcement (limit 3, burst 6)"
CREATED=$(curl -fsS -X POST "$ADMIN/keys" \
  -H "authorization: Bearer $ADMIN_TOKEN" \
  -H "content-type: application/json" \
  -d "{\"team\":\"$TEAM\",\"models\":[\"$GLM_MODEL\"],\"dailyBudgetCents\":100,\"rpmLimit\":3}")
RPM_KEY=$(printf '%s' "$CREATED" | python3 -c 'import json,sys; print(json.load(sys.stdin)["key"])')
RPM_KEY_ID=$(printf '%s' "$CREATED" | python3 -c 'import json,sys; print(json.load(sys.stdin)["keyId"])')
echo "rpm key id: $RPM_KEY_ID (rpmLimit 3)"

# Admissions are counted in a 60s rolling window, so the burst fires all six
# calls at once: sequential calls with a slow response in front of them could
# straddle the window edge and admit more than the limit (a false red).
for i in $(seq 1 6); do
  gateway_request "$RPM_KEY" "/tmp/llm-smoke-rpm-$i" > "/tmp/llm-smoke-rpm-$i.code" &
done
wait

ADMITTED=0
DENIED=0
for i in $(seq 1 6); do
  CODE=$(cat "/tmp/llm-smoke-rpm-$i.code")
  case "$CODE" in
    200)
      ADMITTED=$((ADMITTED + 1))
      python3 -c 'import json,sys; u=json.load(open(sys.argv[1]))["usage"]; assert u.get("output_tokens",0)>0, u' "/tmp/llm-smoke-rpm-$i.body"
      ;;
    429)
      DENIED=$((DENIED + 1))
      grep -qE 'rpm limit reached for this key, retry after [0-9]+s' "/tmp/llm-smoke-rpm-$i.body"
      RETRY_AFTER=$(tr -d '\r' < "/tmp/llm-smoke-rpm-$i.headers" | awk 'tolower($1)=="retry-after:" {print $2}')
      case "$RETRY_AFTER" in
        ''|*[!0-9]*)
          echo "429 without a numeric Retry-After header"
          exit 1
          ;;
      esac
      if [ "$RETRY_AFTER" -lt 1 ]; then
        echo "429 with Retry-After $RETRY_AFTER, expected a positive wait"
        exit 1
      fi
      ;;
    TRANSPORT)
      echo "rpm burst call $i never reached the gateway: transport failures, no HTTP status"
      exit 1
      ;;
    *)
      echo "unexpected status '$CODE' during the rpm burst"
      exit 1
      ;;
  esac
done
if [ "$ADMITTED" -ne 3 ] || [ "$DENIED" -ne 3 ]; then
  echo "expected exactly 3 admitted + 3 denied against rpmLimit 3, got $ADMITTED admitted, $DENIED denied"
  exit 1
fi
echo "rpm burst: 3 admitted, 3 denied with Retry-After (last: ${RETRY_AFTER}s)"

# The denied calls added no window entries, so the key unlocks once the burst's
# oldest admission ages past 60s. Poll for it like the revoke check below: only
# a passing request inside the deadline proves the window actually rolls.
RECOVERED="no-response"
for i in $(seq 1 35); do
  if CODE=$(curl -sS -o /tmp/llm-smoke-rpm-recovered.body -w '%{http_code}' "$BASE/v1/messages" \
      -H "authorization: Bearer $RPM_KEY" \
      -H "content-type: application/json" \
      -H "anthropic-version: 2023-06-01" \
      -d "{\"model\":\"$GLM_MODEL\",\"max_tokens\":16,\"messages\":[{\"role\":\"user\",\"content\":\"Reply with exactly: OK\"}]}"); then
    if [ "$CODE" = "200" ]; then
      RECOVERED="200"
      break
    fi
    if [ "$CODE" != "429" ]; then
      echo "unexpected status $CODE while waiting out the rate window"
      exit 1
    fi
    RECOVERED="429"
  else
    RECOVERED="curl-error"
  fi
  sleep 2
done
if [ "$RECOVERED" != "200" ]; then
  echo "rate window did not clear within 70s (last outcome: $RECOVERED)"
  exit 1
fi
python3 -c 'import json,sys; u=json.load(open(sys.argv[1]))["usage"]; assert u.get("output_tokens",0)>0, u' /tmp/llm-smoke-rpm-recovered.body
echo "rate window rolled: the key is admitted again"

echo "== budget enforcement (daily cap below one request's estimate)"
# The gateway reserves a fixed $0.20 estimate per request, so a one-cent daily
# cap must deny the key's very first request, before any upstream call is made.
CREATED=$(curl -fsS -X POST "$ADMIN/keys" \
  -H "authorization: Bearer $ADMIN_TOKEN" \
  -H "content-type: application/json" \
  -d "{\"team\":\"$TEAM\",\"models\":[\"$GLM_MODEL\"],\"dailyBudgetCents\":1}")
BUDGET_KEY=$(printf '%s' "$CREATED" | python3 -c 'import json,sys; print(json.load(sys.stdin)["key"])')
BUDGET_KEY_ID=$(printf '%s' "$CREATED" | python3 -c 'import json,sys; print(json.load(sys.stdin)["keyId"])')
echo "budget key id: $BUDGET_KEY_ID (daily cap \$0.01)"

CODE=$(gateway_request "$BUDGET_KEY" /tmp/llm-smoke-budget)
case "$CODE" in
  429) ;;
  TRANSPORT)
    echo "budget request never reached the gateway: transport failures, no HTTP status"
    exit 1
    ;;
  *)
    echo "expected 429 on the first request under a \$0.01 daily cap, got $CODE"
    exit 1
    ;;
esac
grep -qF 'daily cap $0.01 reached, resets 00:00 UTC' /tmp/llm-smoke-budget.body

# The deny must leave the day counter untouched: a refused request must not
# book spend against a cap it never reached. --no-raw is required: captured
# output is not a TTY, so redis-cli would print a bare newline for a nil reply.
DAY=$(date -u +%Y%m%d)
CONSUMED=$(kubectl -n llm exec deployment/redis -- redis-cli --no-raw GET "budget:$BUDGET_KEY_ID:$DAY")
if [ "$CONSUMED" != "(nil)" ]; then
  echo "denied request consumed budget: counter holds '$CONSUMED'"
  exit 1
fi
echo "budget deny: 429 with the daily-cap hint, day counter left empty"
curl -fsS -X DELETE "$ADMIN/keys/$BUDGET_KEY_ID" -H "authorization: Bearer $ADMIN_TOKEN" > /dev/null

echo "== enforcement keys carry TTLs"
# Rate windows and day counters outlive their requests by design; both must
# carry expirations so an abandoned key's enforcement state disappears instead
# of accumulating forever. The rpm key's ids name the keys its traffic wrote.
RL_TTL=$(kubectl -n llm exec deployment/redis -- redis-cli TTL "rl:$RPM_KEY_ID")
BUDGET_TTL=$(kubectl -n llm exec deployment/redis -- redis-cli TTL "budget:$RPM_KEY_ID:$DAY")
if [ "$RL_TTL" -le 0 ] || [ "$BUDGET_TTL" -le 0 ]; then
  echo "expected positive TTLs, got rl:$RPM_KEY_ID=$RL_TTL budget:$RPM_KEY_ID:$DAY=$BUDGET_TTL"
  exit 1
fi
echo "enforcement TTLs: rl=${RL_TTL}s budget-day=${BUDGET_TTL}s"
curl -fsS -X DELETE "$ADMIN/keys/$RPM_KEY_ID" -H "authorization: Bearer $ADMIN_TOKEN" > /dev/null

echo "== usage ledger keeps up with live traffic"
# One more real request through the ephemeral key, then its request id is
# awaited in the ledger. The ids this key completed before the request fires
# are excluded, so an earlier 200 through the same key can never stand in for
# this one — with two replicas, a plain `tail -1` over the concatenated pod
# logs can pick the other pod's older line.
SEEN_IDS=$(gateway_logs | grep '"event":"request"' | grep "\"keyId\":\"$KEY_ID\"" | grep '"status":200' \
  | python3 -c 'import json,sys
ids = set()
for line in sys.stdin:
    try:
        ids.add(json.loads(line)["requestId"])
    except (ValueError, KeyError):
        pass
print(" ".join(sorted(ids)))' || true)
CODE=$(gateway_request "$KEY" /tmp/llm-smoke-metered)
case "$CODE" in
  200) ;;
  TRANSPORT)
    echo "metered request never reached the gateway: transport failures, no HTTP status"
    exit 1
    ;;
  *)
    echo "expected 200 for the metered request, got $CODE"
    exit 1
    ;;
esac
python3 -c 'import json,sys; u=json.load(open(sys.argv[1]))["usage"]; assert u.get("output_tokens",0)>0, u' /tmp/llm-smoke-metered.body

RID=""
for _ in $(seq 1 10); do
  # The unseen id taken is the NEWEST by the line's time, not the first
  # found: a pod whose log read failed during the snapshot contributes
  # nothing to the seen set, and an older request's already-landed ledger
  # row must not satisfy this leg — only the request it just fired may.
  RID=$(gateway_logs | grep '"event":"request"' | grep "\"keyId\":\"$KEY_ID\"" | grep '"status":200' \
    | python3 -c 'import json,sys
seen = set(sys.argv[1].split())
newest = None
for line in sys.stdin:
    try:
        doc = json.loads(line)
        rid = doc["requestId"]
    except (ValueError, KeyError):
        continue
    if rid in seen:
        continue
    when = doc.get("time", "")
    if newest is None or when >= newest[0]:
        newest = (when, rid)
print(newest[1] if newest else "")' "$SEEN_IDS" || true)
  if [ -n "$RID" ]; then
    break
  fi
  sleep 1
done
if [ -z "$RID" ]; then
  echo "no new request line for key id $KEY_ID in gateway logs"
  exit 1
fi

# The meter stamps the event with the registry version the gateway logged at
# startup; the row must carry the same one. A restarted pod logs the line more
# than once, so the last startup's is the one to take.
REGISTRY_VERSION=$(printf '%s' "$LOADED" | tail -1 \
  | python3 -c 'import json,sys; print(json.loads(sys.stdin.read())["version"])')

# Prints WAIT while the row has not landed, a summary once it has, and exits
# nonzero the moment a row is present but wrong — a wrong price book or an
# inconsistent totals block does not fix itself by waiting.
usage_row_check() { # json-file, request-id, registry-version
  python3 -c 'import json,sys
doc = json.load(open(sys.argv[1]))
rid, want = sys.argv[2], sys.argv[3]
row = next((r for r in doc.get("rows", []) if r.get("request_id") == rid), None)
if row is None:
    print("WAIT")
    raise SystemExit(0)
cost = row.get("cost_micros")
if not isinstance(cost, (int, float)):
    raise SystemExit(f"ledger row for {rid} is unpriced: cost_micros={cost!r}")
pbv = row.get("price_book_version")
if pbv != want:
    raise SystemExit(f"ledger row for {rid} has price_book_version {pbv!r}, expected {want!r}")
totals = doc.get("totals", {})
total, priced, unpriced = totals.get("cost_micros_sum"), totals.get("priced_rows"), totals.get("unpriced_rows")
if not isinstance(total, (int, float)) or total < cost:
    raise SystemExit(f"totals disagree with the row: cost_micros_sum={total!r}, row cost {cost}")
if not isinstance(priced, int) or priced < 1:
    raise SystemExit(f"totals disagree with the row: priced_rows={priced!r}")
print(f"ledger row for {rid}: cost_micros={cost} price_book_version={pbv}"
      f"; totals: cost_micros_sum={total} priced_rows={priced} unpriced_rows={unpriced}")' "$1" "$2" "$3"
}

# The consumer polls at 500ms and inserts within one loop step, so a row that
# never appears within 30s is a stalled pipeline, not a slow one.
LEDGER="waiting"
LAST_FETCH="none"
for _ in $(seq 1 15); do
  if FETCH=$(curl -fsS "$ADMIN/usage?team=$TEAM" \
      -H "authorization: Bearer $ADMIN_TOKEN" 2>&1); then
    printf '%s' "$FETCH" > /tmp/llm-smoke-usage.json
    if ! CHECK=$(usage_row_check /tmp/llm-smoke-usage.json "$RID" "$REGISTRY_VERSION" 2>&1); then
      printf '%s\n' "$CHECK"
      exit 1
    fi
    if [ "$CHECK" != "WAIT" ]; then
      LEDGER="$CHECK"
      break
    fi
  else
    LAST_FETCH="$FETCH"
  fi
  sleep 2
done
if [ "$LEDGER" = "waiting" ]; then
  echo "request $RID never landed in the usage ledger within 30s (last /usage fetch: $LAST_FETCH)"
  exit 1
fi
printf '%s\n' "$LEDGER"

# Real Redis state, not just the api's word for it: the gateway really
# published. Entries outlive the consumer's read — only the stream's MAXLEN
# trim removes them — so the length only grows. The ledger rows this run
# wrote likewise stay behind after the smoke: they are the record, not
# fixture data, so smoke runs accumulating rows is deliberate and no leg
# deletes them.
EVENTS=$(kubectl -n llm exec deployment/redis -- redis-cli XLEN usage:events)
if [ "$EVENTS" -le 0 ]; then
  echo "redis usage:events is empty — the gateway never published anything"
  exit 1
fi
echo "redis usage:events length: $EVENTS"

echo "== admin panel serves its shell and the breakdown of live traffic"
# The shell is static bytes: served without a token, never cached, carrying
# none of the ledger's values. The breakdown route is token-gated and must
# answer grouped sums for the traffic this run just generated — presence and
# shape only; the exact sums are pinned deterministically in the suite.
PANEL_HEADERS=$(curl -fsS -o /dev/null -D - "$ADMIN/")
printf '%s\n' "$PANEL_HEADERS" | grep -qi '^content-type: *text/html' || {
  echo "panel shell did not answer text/html:"
  printf '%s\n' "$PANEL_HEADERS"
  exit 1
}
printf '%s\n' "$PANEL_HEADERS" | grep -qi '^cache-control: *no-store' || {
  echo "panel shell is missing cache-control: no-store:"
  printf '%s\n' "$PANEL_HEADERS"
  exit 1
}
curl -fsS "$ADMIN/usage/breakdown" -H "authorization: Bearer $ADMIN_TOKEN" \
  | python3 -c 'import json,sys,datetime
doc = json.load(sys.stdin)
models = doc.get("by_model") or []
days = doc.get("by_day") or []
if not any(isinstance(m.get("input_tokens_sum"), int) and m["input_tokens_sum"] > 0 for m in models):
    raise SystemExit(f"breakdown by_model has no group with tokens: {doc}")
today = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%d")
if not any(d.get("day") == today for d in days):
    raise SystemExit(f"breakdown by_day has no entry for today ({today}): {days}")
print("panel: shell OK (text/html, no-store); breakdown grouped, today present")'

echo "== revoked key no longer authenticates"
curl -fsS -X DELETE "$ADMIN/keys/$KEY_ID" -H "authorization: Bearer $ADMIN_TOKEN" > /dev/null
# A gateway replica may still authenticate the key from its 60s policy cache,
# so the 401 can lag the revoke by up to the TTL: poll for up to 70s (35 x 2s)
# and only then fail. The curl status is captured inside `if` because `set -e`
# would otherwise abort on a failed connection mid-loop.
STATUS="no-response"
for i in $(seq 1 35); do
  if STATUS=$(curl -s -o /dev/null -w '%{http_code}' "$BASE/v1/messages" \
      -H "authorization: Bearer $KEY" -H "content-type: application/json" \
      -d "{\"model\":\"$GLM_MODEL\",\"max_tokens\":1,\"messages\":[]}"); then
    if [ "$STATUS" = "401" ]; then break; fi
  else
    STATUS="curl-error"
  fi
  sleep 2
done
if [ "$STATUS" != "401" ]; then
  echo "expected 401 after revoke (within the 70s cache-TTL window), got $STATUS"
  exit 1
fi

echo "smoke-lite green"
