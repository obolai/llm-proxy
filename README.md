<p align="center">
  <img src="docs/assets/logo.svg" width="104" alt="">
</p>

<h1 align="center">llm-gateway</h1>

<p align="center">
  An Anthropic-compatible gateway that puts virtual keys, model routing, failover,
  rate limits and budgets in front of several LLM providers — in plain Java.
</p>

<p align="center">
  <a href="https://github.com/obolai/llm-gateway/actions/workflows/ci.yml"><img
    src="https://github.com/obolai/llm-gateway/actions/workflows/ci.yml/badge.svg"
    alt="CI"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-Apache--2.0-blue.svg" alt="Apache-2.0"></a>
  <img src="https://img.shields.io/badge/java-25-orange.svg" alt="Java 25">
</p>

---

Point any client that speaks the Anthropic Messages API at this gateway — Claude
Code included — and it authenticates the request against a virtual key, decides
which provider serves it, enforces that key's rate limit and budget, forwards the
body byte-for-byte, and records what the request cost.

No Spring, no framework: JDK 25, virtual threads, Jackson, Gradle. State lives in
Postgres, hot-path counters in Redis, and the two services never call each other
on the request path.

## Contents

- [What it does](#what-it-does)
- [Architecture](#architecture)
- [Quickstart](#quickstart)
- [Point a client at it](#point-a-client-at-it)
- [Admin panel](#admin-panel)
- [Model routing](#model-routing)
- [Rate limits and budgets](#rate-limits-and-budgets)
- [Configuration](#configuration)
- [Observability](#observability)
- [Development](#development)
- [Roadmap](#roadmap)
- [License](#license)

## What it does

**Anthropic-shaped, byte-faithful.** Streaming and non-streaming Messages API,
Anthropic-shaped errors, and a request body that is forwarded untouched. The one
sanctioned rewrite is the `model` field, mapped to the provider's own model id;
everything else is passed through as opaque bytes, because re-serializing a body
silently destroys provider prompt-cache hits. A golden-bytes test pins this.

**Virtual keys.** A Postgres control plane issues `sk-llm-…` keys, stored as
SHA-256 hashes only and shown once. Each key carries a model allowlist, a daily
budget, and a requests-per-minute limit. Every admin mutation writes an audit row.

**Model routing with failover.** A registry file maps the model id a client asks
for to a provider, that provider's wire model id, a failover pair, and prices.
Claude-family aliases keep Claude-protocol clients working unmodified. When the
home provider fails, the request retries on its failover pair with the model
re-spliced; a circuit breaker opens after five consecutive failures. Recovery is
deliberate: one probe request is admitted per thirty-second window, and three
consecutive successful probes within ten minutes close the circuit again. A 429
parks the provider in an escalating backoff instead — 30 s → 2 m → 10 m → a
steady 30 m — because limits heal on their own schedule, not in thirty seconds.
`GET /admin/breakers` reports every provider's live breaker state on one replica
(breaker state is per replica); `POST /admin/breakers/{provider}/reset` clears
one provider's breaker so the next request probes immediately.

**Rate limits and budgets.** A sliding sixty-second window per key, a daily cap per
key, and a monthly cap per team, all enforced atomically in Redis before anything
is forwarded. Over-limit requests are refused with Anthropic-shaped 429s; spend
that cannot be checked is refused rather than let through.

**Metering.** Every served request publishes one usage event — tokens, latencies,
and its cost priced from the registry, or an honest null when unpriceable — onto a
capped Redis stream; a control-plane consumer drains it into a Postgres ledger
keyed by request id, and
`GET /usage` (or `llm usage`) answers with rows and window-filtered totals, summing
priced rows and counting unpriced ones beside them. Budgets stay
estimate-then-correct in the gateway: the ledger is record, not enforcement. Token
counts never appear in log lines.

## Architecture

```
                    ┌──────────────────────────────┐
  Anthropic client  │  gateway                     │      ┌──────────┐
  (Claude Code,     │                              │─────▶│  GLM     │
   SDKs, curl)      │  key ─▶ allowlist ─▶ route ─▶│      ├──────────┤
        │           │              │        │      │─────▶│ DeepSeek │
        │  :30080   │              │        │      │      ├──────────┤
        └──────────▶│              ▼        ▼      │─────▶│ MiniMax  │
                    │           Redis    Postgres  │      └──────────┘
                    └──────────────────────────────┘
                                   ▲
                    ┌──────────────┴───────────────┐
                    │  control-plane  (admin API)  │
                    │  keys · teams · audit · usage│
                    └──────────────────────────────┘
```

The gateway reads Postgres through a sixty-second cache and writes nothing to it.
Redis holds the hot-path counters and the usage stream — the gateway publishes each
event, the control-plane consumes it — so an unreachable Redis degrades rate
limiting, refuses budget-checked requests rather than letting unmeasured spend
through, and can drop usage events (counted, never thrown). A key with no limits
makes zero enforcement calls and is unaffected.

## Quickstart

Prerequisites: JDK 26 toolchain (targeting release 25), Docker, kind, kubectl.
Tests also need Docker, for a Testcontainers Postgres.

```bash
GLM_API_KEY=your-key make up      # kind cluster + Postgres + Redis + secrets
make deploy                       # build, load, roll out, end with a live smoke
```

`make deploy` ends with `smoke-lite green`: it mints an ephemeral team and key,
makes real streaming and non-streaming calls, forces a GLM→DeepSeek failover when
a DeepSeek key exists, exercises rate limiting and budgets, watches the usage
ledger record the traffic (request-id join, priced row, live totals), and revokes
the key. The gateway answers on NodePort 30080, the admin API on 31081.

**Why 30080.** Three ports are in play, and only the last is the one you type:

| Layer | Gateway | Admin | Set by |
|---|---|---|---|
| container | 8080 | 8081 | `GATEWAY_PORT` / `LLM_ADMIN_PORT` |
| Service | 80 | 80 | `deploy/overlays/kind/` |
| NodePort (host) | 30080 | 31081 | same overlay, mapped by `deploy/kind.yaml` |

Kubernetes confines NodePorts to 30000–32767, the band immediately below Linux's
ephemeral port range, so a service port cannot collide with the source port of an
outgoing connection. The host↔node mapping is fixed when the cluster is created:
change it and the cluster has to be recreated, which discards Postgres.

A provider is routable only when its key is present. `GLM_API_KEY`,
`DEEPSEEK_API_KEY` and `MINIMAX_API_KEY` are each optional; a missing key logs one
WARN at startup and that provider is excluded from routing.

## Point a client at it

```bash
LLM=control-plane/build/install/llm-admin/bin/llm
ADMIN_TOKEN=$(kubectl -n llm get secret llm-secrets \
  -o jsonpath='{.data.llm-admin-token}' | base64 -d)

LLM_ADMIN_TOKEN=$ADMIN_TOKEN $LLM --url http://127.0.0.1:31081 team create --name personal
LLM_ADMIN_TOKEN=$ADMIN_TOKEN $LLM --url http://127.0.0.1:31081 key create --team personal --models '*'
```

The key is printed once. Then, for Claude Code:

```json
"env": {
  "ANTHROPIC_BASE_URL": "http://127.0.0.1:30080",
  "ANTHROPIC_AUTH_TOKEN": "sk-llm-…"
}
```

Any other Anthropic client works the same way. The full runbook, including the
static-key bootstrap mode and revocation behaviour, is in
`docs/notes/phase-2-bootstrap.md`.

## Admin panel

`http://127.0.0.1:31081/` serves a read-only usage view in the browser:
paste `LLM_ADMIN_TOKEN`, and the page shows the window-filtered totals,
spend grouped by model+provider and by UTC day, and the recent ledger rows —
the same data `GET /usage` and `llm usage` answer, plus the groupings. The
shell itself carries no data; every value is fetched through the
token-gated admin routes, and the page mutates nothing. Refresh is manual.

## Model routing

| You request | Provider | Sent as | If that provider fails |
|---|---|---|---|
| `glm-5.4`, `glm-5.3`, `glm-5.2` | GLM | same id | retried on DeepSeek `deepseek-v4-pro` |
| `glm-5.3-flash` | GLM | same id | retried on DeepSeek `deepseek-flash` |
| `glm-4.7`, `glm-4.6` | GLM | same id | retried on DeepSeek `deepseek-v4-pro` |
| `deepseek-v4-pro` | DeepSeek | same id | retried on GLM `glm-5.3` |
| `deepseek-flash` | DeepSeek | same id | retried on GLM `glm-5.3-flash` |
| `minimax-m4` | MiniMax | `MiniMax-M4` | retried on DeepSeek `deepseek-v4-pro` |
| `minimax-m3.1-flash` | MiniMax | `MiniMax-M3.1-Flash` | retried on DeepSeek `deepseek-flash` |
| `claude-opus-4-7` | GLM | `glm-5.4` | retried on DeepSeek `deepseek-v4-pro` |
| `claude-sonnet-4-6` | GLM | `glm-5.3` | retried on DeepSeek `deepseek-v4-pro` |

Failover into MiniMax stays manual: its models require adaptive thinking and
reject a request that disables it, so an automatic GLM→MiniMax move could turn
a working request into a client-visible error.

A request line records both names plus why it routed:

```json
{"time":"…","level":"INFO","service":"gateway","event":"request",
 "requestId":"req_3fb10bbb…","method":"POST","path":"/v1/messages","status":200,
 "model":"glm-5.3","provider":"glm","providerModel":"glm-5.3","routeReason":"home"}
```

`routeReason` is `home` or `failover`. `GET /v1/models` lists exactly what the
requesting key may route to — the same allowlist routing consults, aliases
included; it is unmetered and unenforced. Edit the registry, then `make policy` to
re-roll its ConfigMap; the gateway fail-closes at startup if the file does not
parse.

## Rate limits and budgets

Three dimensions are checked in order, and one whose limit is `0` is unlimited and
never consulted — a key with no limits makes zero enforcement calls (every served
request still publishes its one usage event).

| Dimension | Redis key | Limit source | Window |
|---|---|---|---|
| requests per minute | `rl:{keyId}` (sorted set) | `keys.rpm_limit` | rolling 60 s |
| daily spend | `budget:{keyId}:{yyyyMMdd}` | `keys.daily_budget_cents` | UTC day |
| team monthly spend | `budget:team:{teamId}:{yyyyMM}` | `teams.monthly_budget_cents` | UTC month |

Each request reserves a flat estimate (`BUDGET_ESTIMATE_MICROS`, default
`200000` = $0.20) and, once the response's token counts are known, corrects the
counters to the actual cost, priced from the registry in micro-USD. A refusal
consumes nothing.

| Case | Status | Body |
|---|---|---|
| rpm limit reached | 429 | `rpm limit reached for this key, retry after {n}s` + `Retry-After: {n}` |
| daily cap reached | 429 | `daily cap ${x} reached, resets 00:00 UTC` |
| team cap reached | 429 | `team monthly cap ${x} reached` |
| Redis unavailable on a budget check | 503 | `rate limit and budget enforcement are unavailable, retry shortly` |

Rate limiting fails **open** on a Redis error — a lost limiter degrades to
unlimited for a minute — while budgets fail **closed**, because spend that cannot
be checked must not be admitted. A soft alert is logged and counted at 80% of any
cap.

## Configuration

Gateway (env):

| Variable | Default | Notes |
|---|---|---|
| `GATEWAY_PORT` | `8080` | |
| `LLM_AUTH_MODE` | `postgres` | `static` = bootstrap with `GATEWAY_STATIC_KEY` |
| `LLM_PG_URL` / `LLM_PG_USER` / `LLM_PG_PASSWORD` | `jdbc:postgresql://postgres:5432/llm` / `postgres` / — | password required in postgres mode |
| `REGISTRY_PATH` | `/etc/llm/registry/registry.yaml` | |
| `GLM_API_KEY` / `GLM_BASE_URL` | — / `https://open.bigmodel.cn/api/anthropic` | |
| `DEEPSEEK_API_KEY` / `DEEPSEEK_BASE_URL` | — / `https://api.deepseek.com/anthropic` | optional |
| `MINIMAX_API_KEY` / `MINIMAX_BASE_URL` | — / `https://api.minimax.cn/anthropic` | optional |
| `REDIS_HOST` / `REDIS_PORT` | `redis` / `6379` | |
| `REDIS_POOL_SIZE` / `REDIS_READ_TIMEOUT_MS` | `8` / `2000` | |
| `USAGE_PUBLISH_ACQUIRE_TIMEOUT_MS` | `100` | how long a usage-event publish waits for a pooled Redis connection before dropping the event; `0` = one immediate attempt |
| `BUDGET_ESTIMATE_MICROS` | `200000` | per-request reservation; must be at least 1 |
| `LLM_ADMIN_TOKEN` | — | bearer token for `/admin/breakers` (same token as the admin API); unset ⇒ those routes always answer 401 |
| `LOG_LEVEL` | `INFO` | `DEBUG`, `WARN`, `ERROR`; read once at startup |
| `GATEWAY_DEBUG_BODIES` | `false` | strict `true`/`false`; when on, one startup WARN and per-request `debug_request_body` / `debug_response_body` lines (visible only when `LOG_LEVEL` admits DEBUG), each capped at 64 KiB; headers never logged |
| `GATEWAY_DEBUG_BODY_CAP_BYTES` | `65536` | per-body capture cap when `GATEWAY_DEBUG_BODIES` is on; raise it to inspect real (multi-MB) traffic |

Admin (env): `LLM_ADMIN_PORT` (8081), `LLM_ADMIN_TOKEN` (required),
`LLM_PG_URL` / `LLM_PG_USER` / `LLM_PG_PASSWORD` (required).

Every startup failure is one ERROR line on stderr, then exit code 2 — a badly
configured pod crashes instead of serving rejects.

## Observability

`GET /metrics` on the gateway exposes:

| Metric | Type | Meaning |
|---|---|---|
| `gateway_requests_total` | counter | forwarded requests, by status |
| `gateway_streams_active` | gauge | streams in flight |
| `gateway_usage_events_total` | counter | usage events emitted (published or dropped) |
| `gateway_usage_events_dropped_total` | counter | publishes that failed; the metered request still succeeded |
| `gateway_enforcement_degraded_total` | counter | rate checks that failed open |
| `gateway_budget_soft_alerts_total` | counter | requests at or above 80% of a cap |
| `gateway_budget_adjust_failures_total` | counter | corrections that could not be applied |
| `gateway_breaker_transitions_total` | counter | circuit-breaker state changes, by `provider` and `state` (`open`, `half-open`, `closed`, `backoff`) |

- **stderr** — one JSON object per line: lifecycle (`starting`, `registry_loaded`,
  `listening`), one `request` line per request whatever happened, and explanatory
  lines (`attempt_failed`, `backoff`, `circuit_close`, `circuit_open`,
  `probe_result`, `usage_unparseable`) carrying the same `requestId`.
- Opt-in body debugging: `GATEWAY_DEBUG_BODIES=true` (with `LOG_LEVEL=DEBUG`) logs
  each served request's request and response body — the accumulated SSE frames for
  a stream — capped at 64 KiB per body with a marker naming the full size; headers
  are never logged.
- Usage lives in the ledger, not the logs: a request id joins its `request` line to
  its ledger row via `GET /usage`.
- Secrets never reach a log line: keys and headers are excluded by design, payload
  bytes only behind `GATEWAY_DEBUG_BODIES` (capped at 64 KiB), and a build-time
  gate fails the build on any raw print.

## Development

```bash
./gradlew check     # all module tests + coverage gates (>= 80%)
make test           # same, via Gradle
make smoke-lite     # end-to-end through the kind NodePort
make check-sdd      # the process projections are a clean render
```

CI runs `./gradlew build` and `make check-sdd` on every push and pull request,
against a Temurin 26 toolchain with the runner's Docker for Testcontainers. Test
and coverage reports are attached to each run.

Engineering rules live in `AGENTS.md`. The repo is built spec-first:
`docs/sdd-standard.md` defines the process, and `docs/specs/` holds the decision
log every behavioural change amends.

## Roadmap

- **Session affinity** — holding a session on the provider that served its
  previous turn, so a session that warmed on a failover provider keeps its
  prompt cache instead of flipping home on recovery.
- **Broader provider set** — Kimi and others, each behind the same registry,
  price book and budget path.

## License

Apache-2.0 — see [LICENSE](LICENSE).
