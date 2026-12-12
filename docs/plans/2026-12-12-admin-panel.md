# Plan: Admin Panel

```yaml
spec: 2026-12-12-admin-panel@0.1
criticality: T2            # inherited — new route on the token-gated admin
                           # surface; first rendering of external bytes in a
                           # browser
implementer-tier: capable  # full repository access; decision-completeness assumed
seats:
  implementer: glm-5.3     # via the owner's dispatch env (sonnet tier)
  per-task reviewer: glm-5.3
  whole-branch reviewer: glm-5.4
# Frozen at dispatch. From that moment the execution log outranks this plan.
```

Context: the spec's seven decisions become five tasks. One repository read
(two GROUP BY queries), one route + shell wiring change, the asset itself,
one smoke leg, one docs pass. **No migration** — breakdown is query-only;
the schema (V1 + V2) already holds every column it sums. Token columns are
NOT NULL, so per-row sums need no coalesce; every aggregate still wraps
`COALESCE(..., 0)` because SUM over an empty set is NULL. All magnitudes
stay `*_micros` end to end; USD exists only in the browser's render step.

## Constants — the single home for exact values

| Name | Value | Where |
|---|---|---|
| Shell classpath path | `panel/index.html` | `PanelAsset.load()`, file at `control-plane/src/main/resources/panel/index.html` |
| Shell headers | `content-type: text/html; charset=utf-8`, `cache-control: no-store` | shell route |
| Data route | `GET /usage/breakdown?team=&day=` | AdminServer |
| Response envelope | `{"by_model":[…],"by_day":[…]}` | `BreakdownView` |
| by_model row keys | `logical_model`, `provider`, `cost_micros_sum`, `priced_rows`, `unpriced_rows`, `input_tokens_sum`, `output_tokens_sum`, `cache_creation_input_tokens_sum`, `cache_read_input_tokens_sum` | mapper |
| by_day row keys | `day` (yyyy-MM-dd string), then the same seven measures | mapper |
| Orderings | by_model: `cost_micros_sum DESC, logical_model ASC`; by_day: `day ASC` | SQL |
| Banned DOM tokens | `innerHTML`, `outerHTML`, `insertAdjacentHTML`, `document.write` | `PanelAssetTest` scan |
| sessionStorage key | `llm_admin_token` | asset |
| 404 hint (new text) | `routes: POST|GET /keys, DELETE /keys/{id}, POST|GET /teams, GET /usage, GET /usage/breakdown, GET / (panel), GET /healthz` | AdminServer |
| USD render | `(micros / 1e6).toFixed(4)` | asset, display only |

## Task 1 — `UsageRepository.breakdownByModel` / `breakdownByDay`

Tests first in `RepositoriesTest` (TestPg, pattern-pointer: the existing
`recent`/`totals` tests' seeding style). Pins:

- Seeded: 2 priced rows same `(logical_model, provider)` + 1 priced row
  different provider + 1 unpriced row (cost NULL). Assert by_model has 2
  entries; the merged entry's `cost_micros_sum`, token sums, `priced_rows`,
  `unpriced_rows` are the exact seeded numbers; the unpriced row counts in
  `unpriced_rows` and adds 0 to `cost_micros_sum`.
- by_day: rows seeded on two UTC days assert one entry per day, `day`
  rendered `yyyy-MM-dd`, ASC order.
- Empty ledger → both methods return empty lists, never null.
- `team` + `day` args compose through the existing `Window` — one test
  asserts `recent`, `totals`, and both breakdowns see the same window
  (counts agree on the same seed).
- Bad day → `IllegalArgumentException` (`parseDay` reused; message already
  pinned by existing tests).

Implementation — both methods `public List<Map<String,Object>>`, signature
`(String team, String day)`, built exactly like `recent`: Window, e.-
qualified columns, bind parameters, `Collections.unmodifiableMap` rows.
SQL (the code is the decision):

```sql
-- breakdownByModel
SELECT e.logical_model, e.provider,
       COALESCE(sum(e.cost_micros), 0) AS cost_micros_sum,
       count(*) FILTER (WHERE e.cost_micros IS NULL)  AS unpriced_rows,
       count(*) FILTER (WHERE e.cost_micros IS NOT NULL) AS priced_rows,
       sum(e.input_tokens) AS input_tokens_sum,
       sum(e.output_tokens) AS output_tokens_sum,
       sum(e.cache_creation_input_tokens) AS cache_creation_input_tokens_sum,
       sum(e.cache_read_input_tokens) AS cache_read_input_tokens_sum
FROM usage_events e{join}{where}
GROUP BY e.logical_model, e.provider
ORDER BY cost_micros_sum DESC, e.logical_model ASC

-- breakdownByDay
SELECT to_char(date_trunc('day', e.ts AT TIME ZONE 'UTC'), 'YYYY-MM-DD') AS day,
       …same seven measures…
FROM usage_events e{join}{where}
GROUP BY 1 ORDER BY 1
```

(`ts AT TIME ZONE 'UTC'` because `ts` is TIMESTAMPTZ and the ledger's day
windows are UTC; `to_char` renders the string the mapper publishes — no
Instant math in Java.)

## Task 2 — DTO, routes, constructor wiring

`Dtos.BreakdownView(List<Map<String,Object>> byModel, List<Map<String,Object>> byDay)`
beside `UsageView`; Jackson names map to `by_model`/`by_day` via the same
naming strategy `UsageView` already uses (check `AdminJson`; if rows rely on
map keys only, name the record components to match the wire exactly).

`AdminServer` changes, in this order of the diff:

1. Constructor gains one parameter, appended last: `byte[] panelShell`.
2. `serve()`: first statement, before the `authorized` check —
   `if ("GET".equals(method) && "/".equals(path)) { shell(exchange); return; }`
   The shell flows through `handle()`'s finally, so it gets an ordinary
   request line (AP6); healthz stays the only line-less route.
3. `shell(exchange)`: `respond`-style writer setting the two pinned headers,
   body = `panelShell` bytes.
4. Route case `"GET /usage/breakdown" -> breakdown(exchange)` mirroring
   `usage()` exactly: same query parsing, same `IllegalArgumentException` →
   400 envelope, 200 with `BreakdownView`.
5. 404 hint replaced with the pinned new text.

New class `llm.control.PanelAsset`: `static byte[] load()` reads classpath
`panel/index.html` (`getResourceAsStream` → `readAllBytes`); throws
IOException upward. `AdminMain` calls it before constructing AdminServer;
failure → `failures.fail("panel asset missing from classpath: panel/index.html", e)`
— one ERROR line, exit 2, the StartupFailures house pattern.

Tests first in `AdminServerTest` (pattern-pointer: existing `call` helper;
boot passes the **real** asset bytes via `PanelAsset.load()` so the served
shell is the shipped one). Pins:

- `GET /` no token → 200; headers exactly `text/html; charset=utf-8` and
  `no-store`.
- `GET /usage/breakdown` → 401 without token, 401 with wrong token, 200
  with token (seeded shape: `by_model` list non-empty, keys as pinned).
- Malformed `day` → 400 `{"error","detail","hint"}` envelope.
- Shell-contains-no-data: seed `logical_model = 'zzz-panel-probe'`,
  `request_id = 'req_zzz_panel_probe'`; `GET /` body contains neither
  substring.
- 404 hint: unknown route still 404s; the hint names `/usage/breakdown`.

## Task 3 — the asset and its gates

`control-plane/src/main/resources/panel/index.html` — one file, inline
`<style>` and `<script>`, under 800 lines, UTF-8,
`<meta charset="utf-8">`. Structure (the code is the decision):

- **Login view**: password input, submit; on submit, store value in
  `sessionStorage['llm_admin_token']`, attempt a fetch, on 401 clear +
  message "invalid token".
- **Main view**: team text input + day date input (both optional, empty =
  unfiltered) + one Refresh button (manual only — spec ruling); headline
  (cost USD from `by_day`+`by_model`'s shared totals? no — headline renders
  `GET /usage` `totals`: USD 4dp, priced/unpriced counts); two tables
  (by_model, by_day) from `/usage/breakdown`; recent-rows table from
  `GET /usage` rows (≤200 arrives capped server-side), columns: ts,
  logical_model, provider, input, output, cache_read, ttft_ms, latency_ms,
  status, route_reason, cost (USD or the literal `unpriced`), request_id.
- Every dynamic value enters the DOM via `document.createElement` +
  `textContent`. No template strings building HTML. No `innerHTML` — the
  gate scans for it.
- Zero non-self network requests: no external fonts, CDNs, or URLs —
  `fetch` uses relative paths (`/usage`, `/usage/breakdown`) only.
- Errors: 400/5xx render the envelope's `detail` as a message line; network
  failure renders "control-plane unreachable".
- Aesthetic bar (spec ruling): CSS craft judged at review time — system
  font stack, `font-variant-numeric: tabular-nums`, right-aligned numeric
  columns, sticky `thead`, zebra rows, muted style for `unpriced`. A
  screenshot rides the PR.

Gates first (red — no asset exists yet): new `PanelAssetTest`, pure JUnit,
no Docker:

- Asset loads via `PanelAsset.load()`, decodes as UTF-8, ≤ 800 lines.
- Banned-token scan: bytes contain none of the four pinned DOM tokens
  (case-sensitive substrings).
- No absolute URLs: bytes contain no `http://` and no `https://`.
- Self-check documented in the test's javadoc: planting `innerHTML` in the
  asset must turn this red (the reviewer verifies once by hand; the suite
  keeps it green).

## Task 4 — smoke leg

`scripts/smoke-lite.sh`, after the "usage ledger keeps up with live traffic"
block. Pattern-pointer: the existing admin legs' `curl` + `python3 -c`
assert style, with the F4 scar applied — capture curl's real status, never
a bare pipeline tail. Legs:

1. `curl -fsS "$ADMIN/" -o /dev/null -D -` → assert `content-type:
   text/html` and `cache-control: no-store` headers present.
2. `curl -fsS "$ADMIN/usage/breakdown" -H "authorization: Bearer
   $ADMIN_TOKEN"` → python3 assert: `by_model` is a list with ≥1 entry whose
   `input_tokens_sum > 0` (deterministic: the earlier legs' real traffic),
   and `by_day` contains today's date key. Deterministic sums live in the
   suite (Task 1); this leg asserts presence and shape only — the
   warn-vs-deterministic split the standard requires.

## Task 5 — docs

- README: Roadmap's Admin panel row removed (shipped); one short `##
   Admin panel` section after "Point a client at it" — URL
   `http://127.0.0.1:31081/`, paste `LLM_ADMIN_TOKEN`, read-only, manual
   refresh. Contents anchor updated. No Configuration rows change (zero
   new env).
- Spec `implemented-by` stamp lands with the merge PR title (house
  practice, cf. #18).

## Sequencing constraints

- Task 1 → Task 2 (`AdminServer.breakdown` calls the repository methods).
- Task 3's `PanelAsset.load()` must exist before Task 2's test boot uses it
  (Task 2 and Task 3 may interleave, but `AdminServerTest` compiles only
  once `PanelAsset` does; the constructor change and its test-boot fix are
  one commit — the single home for that signature).
- Tasks 4 and 5 last; smoke needs the deployed cluster (`make deploy` then
  `make smoke-lite`).

## Ripple-scan (pre-flight, before Task 2)

- `grep -rn "new AdminServer(" control-plane/src` —
  every constructor caller fixed in the same commit as the signature.
- `grep -rn "no such route" control-plane/src/test` — any test pinning the
  404 hint text updates with it.
- `grep -rn '"/"' control-plane/src/test/java/llm/control/AdminServerTest.java`
  — any existing test asserting `GET /` 401s today is now wrong by spec;
  replaced, not deleted silently.

## Acceptance criteria

- `./gradlew check` green, coverage ≥ 80% (wiring excluded, rule 10);
  `make check-sdd` green.
- Golden-bytes untouched — no gateway module file changes at all.
- `make deploy` + `make smoke-lite` green including both panel legs; a
  browser screenshot of the seeded panel rides the PR.
- Final review walks the spec's Testing expectations against the shipped
  tests (not this plan's paraphrase) — every expectation names its test.

## Execution log

Seats: implementer = main session (glm-5.3 via dispatch env); per-task
reviewer = reviewer subagent (same tier); whole-branch review pending at
the most capable tier.

- **Task 1** — commit `ffe534e`. Red observed (5 stub failures), then
  green. Review verdict: approve, 0 blockers. Dispositions: stray
  duplicated Window javadoc (should-fix) → **fixed** in `7845644`;
  provider tiebreak at equal cost (nit) → **declined**: nothing consumes
  byte-stable group order and the approved plan pins the two-key ordering;
  revivable by amendment if a snapshot test ever demands it. Reviewer
  verified the commit in a detached worktree because the main tree held
  Task 2 WIP mid-flight.
- **Task 2** — commit `fa2ab54`. Logged deviation: tests landed together
  with the implementation; the first run was green, so the behavioral red
  was never observed (compile-level red only — the shell test pins a 200
  that `GET /` could not have produced on Task 1 code, where every
  tokenless call 401'd). Second deviation: a placeholder asset ships here
  so `AdminMain` stays runnable at every task boundary; the real-asset boot
  moved to Task 3 with the real page.
- **Incident (controller)** — one transient `BUILD FAILED` during the
  fix-round verify whose output was swallowed by an unguarded
  `gradlew | tail` pipeline — the F4 scar biting the operator, not the
  smoke. Immediate uncached `--rerun-tasks` full-module rerun: BUILD
  SUCCESSFUL. No test name was captured; treated as the known-flake class
  unless it recurs.
- **Task 3** — commit `de2eaa4`. Gates written first and **red-proven** by
  planting both a banned DOM sink and an absolute URL in the placeholder
  (both gate tests failed as planted), then the real page landed green:
  one file, 360 lines, no banned tokens, no absolute URLs. Test boot now
  serves the real asset; the no-ledger-data pin seeds
  `zzz-panel-probe`/`req_zzz_panel_probe` and asserts neither appears in
  the shell. Seeding helper generalized to seven args with every call site
  updated in the same commit.
- **Task 4** — commit `4bfe878`. Smoke leg added after the ledger leg:
  header assertions on `/`, shape assertions on `/usage/breakdown`
  (deterministic sums stay in the suite). `bash -n` clean; live execution
  is the deploy gate's to prove.
- **Task 5** — README section added, roadmap row removed, anchor updated.
- **Tasks 2–3 review** — verdict: approve, 0 blockers, 0 should-fix, 3 nits.
  Dispositions: 401 leaves a dead token in sessionStorage (nit) → **fixed**
  in `5a38f34` (auth failure now clears the stored token before
  re-prompting); dead `assertNotNull` in the asset gate (nit) → **fixed**,
  same commit; gate does not ban protocol-relative URLs (nit) →
  **declined**: a naive `//` scan false-reds on JS line comments, and the
  asset carries no URL-bearing attributes at all — fetch paths are
  hardcoded literals — so the ban strengthens when a URL-bearing attribute
  ever enters the asset. Reviewer verified the null-only semantics of
  `cost_micros`/`ttft_ms` against the wire contract end to end
  (`getLong`/`getInt` columns are always numeric) and forced an uncached
  test rerun: 0 failures.
- **Whole-branch review** (top-tier seat, read-only): verdict
  **approve-with-fixes**. All three findings **fixed** in `3b5dd8e`:
  (1) critical — the AP5 startup falsifier (asset stripped ⇒ exit 2, one
  ERROR line naming the resource) had been dropped from the plan's tasks;
  restored as `PanelAsset.loadOrFail` + `missingAssetFailsStartupWithOneErrorLineAndExitTwo`,
  the drift the reviewer traced to Task 2's skipped red; (2) smoke's
  by_day leg compared UTC buckets against the host-local date — false red
  00:00–08:00 on a +0800 host; now `datetime.now(timezone.utc)`;
  (3) Lock left the live token in the login input — submit now clears the
  field and leaving the main view drops every rendered table. Folded-in
  minors: AdminServer javadoc names the panel shell's unauthenticated
  route; asset scans use `Locale.ROOT`. Declined (noted, no finding): a
  mutation-method token scan — the wall held by inspection and such a scan
  false-reds on prose. Duties the read-only seat could not run were done by
  the implementer post-fix: `./gradlew check` green (all modules),
  `make check-sdd` clean, `git diff main...admin-panel -- gateway/` empty.
- Full `./gradlew check` green; `make check-sdd` clean at this point.
  Deploy + live smoke + screenshot: pending.
