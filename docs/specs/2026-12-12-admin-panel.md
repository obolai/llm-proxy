# LLM Gateway — Admin Panel Spec

```yaml
id: 2026-12-12-admin-panel
status: implemented
version: 0.1
supersedes: none
implemented-by: "#26"
criticality: T2  # a new route on the token-gated admin surface, and the first
                 # code that renders externally-influenced bytes (model names,
                 # session ids, team names) into a browser — an XSS here sits on
                 # the one surface that already holds trust
parent: 2026-10-27-llm-proxy-design@D10,D13
```

## Context

The 2026-12-08 build-order amendment moved metering ahead of session affinity
for one stated reason: cost visibility — the ledger and `llm usage` — "feeds
the planned admin-panel UI and is the near-term want". The ledger has been
live since 2026-12-11. This spec is that panel: a read-only cost and usage
view over the ledger, hosted by the control-plane, used in a browser.

What exists to build on (read, not remembered):

- `GET /usage?team=&day=` returns `{rows, totals}` — the 200 newest ledger
  rows and window-filtered totals (priced sum, unpriced count beside it),
  both filtered by one shared `UsageRepository.Window`.
- `AdminServer` (JDK HttpServer, virtual threads): constant-time bearer
  check, fail-closed on a blank token, `{"error","detail","hint"}` envelope
  on every error, one request line per request, audit rows on mutations only.
- The admin edge is a kind loopback mapping (127.0.0.1:31081); D13 marks the
  production front door (TLS/LB/WAF) as a seam, not this spec's job.

The ledger's own columns define what there is to see: tokens in/out/cache per
row, provider, logical and provider model, `route_reason`, `ttft_ms`,
`latency_ms`, `status`, `cost_micros` (honest NULL when unpriceable),
`price_book_version`, `request_id`, `session_id`, UTC `ts`.

## Decisions

| ID | Decision | Rationale | Falsifier |
|----|----------|-----------|-----------|
| AP1 | The panel is **one static HTML file with vanilla JS, no framework, no build step, no npm**, served by the control-plane alongside the admin API — and it is **read-only**: it renders ledger data and nothing else | Module purity cuts both ways: the control-plane is plain JDK, so its frontend equivalent is zero toolchain; read-only honors D10 (the ledger is record) and adds no mutation surface, so nothing new needs an audit row | the repo gains no frontend toolchain (no package.json, no bundler — `make check`/CI would have to grow steps to break this); every network call the page makes is a GET to an admin JSON route, pinned by the asset gate in AP4 |
| AP2 | The shell is served **unauthenticated at `/`**; it contains no data and no secrets. All data arrives via `fetch` with the same `Authorization: Bearer` the CLI sends — token typed into a login field once, held in `sessionStorage`, re-prompted on 401. No cookies, no server-side sessions, no token in a query string | Reuses the existing constant-time bearer check verbatim — the panel adds zero auth machinery; a query-string token leaks into logs and history, and the shell holds nothing worth gating on a loopback-pinned port | route tests: `GET /` answers 200 with the shell and no token; every data route 401s without a token; with a seeded ledger, no row value appears in the served shell bytes |
| AP3 | Data contract: **`GET /usage` is reused unchanged** for rows + totals; one new route `GET /usage/breakdown?team=&day=` returns two groupings over the same shared `Window` — `by_model` (logical_model + provider) and `by_day` (UTC day), each carrying cost sum, priced/unpriced counts, and token sums | The CLI answers "what did it cost"; the panel's added value is the groupings; one shared Window means rows, totals, and breakdown can never filter differently; NULL costs stay counted-never-summed exactly as `totals` does today | repository tests pin each grouping's sums against seeded rows (including NULL-cost and multi-provider models); one composition test binds team+day and asserts all three queries see the same window; route test pins 401/400/200 shapes with the admin error envelope |
| AP4 | **XSS posture: dynamic values enter the DOM only through `textContent`/`createElement`** — string-built HTML containing data is banned from the asset. A build-time gate fails `check` if the asset contains `innerHTML`, `outerHTML`, `insertAdjacentHTML`, or `document.write` | Ledger values are externally influenced bytes (client-chosen model aliases, provider strings, session ids) reaching a browser for the first time; the repo already proves this gate style works (NoRawPrintTest fails the build on raw prints) | the asset gate itself: `PanelAssetTest` (or equivalent) scans the served asset and fails on any banned sink — red on a planted `innerHTML`, green on the real asset |
| AP5 | The asset loads from the classpath at startup; **missing or unreadable ⇒ one ERROR line, exit 2** (config fail-closed, like the registry). Served `text/html; charset=utf-8` with `Cache-Control: no-store` | The asset is configuration; a pod that cannot serve its own panel should not start; `no-store` makes a deploy swap the page deterministically instead of serving a stale cache | startup test with the asset stripped from the classpath exits 2 with exactly one ERROR line; route test pins the content-type and `no-store` headers |
| AP6 | **No new logging.** Shell and data requests are ordinary admin request lines (method, path, status, duration); the token and ledger values never appear in a line (rule 16 unchanged) | The panel adds routes, not log shapes; the request line already answers "who asked for what" at the metadata level | existing `AdminRequestLine`/log tests stay green with panel routes added; no new log fields exist to test |
| AP7 | **What the page shows:** headline totals (USD cost from micros, priced/unpriced counts), team + day filters, the two breakdown tables, and a recent-rows table of the human-relevant ledger columns (ts, model, provider, tokens in/out/cache, ttft, latency, status, route_reason, cost, request_id), capped at the repository's existing 200 rows; **manual refresh only** | Parity with `llm usage` plus the two groupings the CLI doesn't do; the column set is exactly what a cost question needs, no more | the data contract is pinned by AP3's tests; the rendering itself is verified by the smoke leg (shell answers 200 through 31081; an authed breakdown fetch returns the seeded totals) — no DOM test harness exists and none is added (walled below) |

## Testing expectations

- **Unit** — breakdown groupings against seeded rows; NULL-cost counted not
  summed; day-parse rejection with the 400 envelope; the shared-Window
  composition across recent/totals/breakdown.
- **Route/auth** — shell without token; data routes 401 without/with wrong
  token; breakdown 400 on a malformed day; response headers.
- **Asset gates** — banned-DOM-sink scan (AP4); shell-contains-no-data scan
  against a seeded ledger (AP2).
- **smoke-lite** — one leg loads the panel URL and curls the breakdown route
  with the admin token, asserting the seeded traffic appears (curl-level; no
  browser enters the smoke path).

## Out of scope (the wall)

- Any mutation UI — keys, teams, budgets, revocation stay in the CLI and the
  audit-gated API.
- Auto-refresh or streaming — manual refresh only.
- Charts, chart libraries, npm, bundlers, any frontend toolchain.
- Cookies, server-side sessions, login rate-limiting (loopback-pinned port;
  production seam per D13).
- Per-key breakdown (key ids are opaque; team/model/day answer the cost
  questions).
- TLS / front door (D13 seam).
- A DOM/JS unit-test harness.
- Grafana (D13 seam — this panel views the ledger, not the metrics).

## Amendments

- 2026-12-12 — born at 0.1: decisions drafted on today's code.
- 2026-12-12 — Jay ruled all four open points before any version bump: the
  shell serves at `/`; breakdown ships both `by_model` and `by_day`; refresh
  is manual; the recent-rows cap reuses the repository's 200. AP1 was
  questioned on styling ("can static HTML be beautiful enough?") and
  re-affirmed: beauty is CSS craft judged at review time; a vendored
  pure-CSS file (static classpath bytes, no CDN, no JS) stays within the
  wall if ever needed. Version stays 0.1; the decision content is
  stabilized.
