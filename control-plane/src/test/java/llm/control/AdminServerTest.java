package llm.control;

import com.fasterxml.jackson.databind.JsonNode;
import llm.control.db.Database;
import llm.control.db.KeyRepository;
import llm.control.db.Migrations;
import llm.control.db.TeamRepository;
import llm.control.db.TestPg;
import llm.control.db.AuditRepository;
import llm.control.db.UsageRepository;
import llm.control.http.AdminJson;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdminServerTest {

    private static final String TOKEN = "admin-test-token";
    private static final Database DB = TestPg.database();
    private static AdminServer server;
    private static String base;
    private static byte[] shell;

    @BeforeAll
    static void boot() throws Exception {
        new Migrations(DB).run();
        shell = PanelAsset.load();
        server = new AdminServer(0, TOKEN,
                new TeamRepository(DB), new KeyRepository(DB), new AuditRepository(DB),
                new UsageRepository(DB), LogCapture.silent(), shell);
        base = server.baseUrl();
    }

    @AfterAll
    static void stop() {
        server.close();
    }

    private static HttpResponse<String> call(String method, String path, String body, boolean withToken) throws Exception {
        return call(method, path, body, withToken ? "Bearer " + TOKEN : null);
    }

    private static HttpResponse<String> call(String method, String path, String body, String authorization) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .header("content-type", "application/json");
        if (authorization != null) {
            b.header("authorization", authorization);
        }
        if (body == null) {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            b.method(method, HttpRequest.BodyPublishers.ofString(body));
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void healthzNeedsNoAuth() throws Exception {
        assertEquals(200, call("GET", "/healthz", null, false).statusCode());
    }

    @Test
    void keyLifecycleWithAuditAndAuthFailClosed() throws Exception {
        assertEquals(401, call("POST", "/teams",
                "{\"name\":\"t1\",\"monthlyBudgetCents\":0}", false).statusCode());

        assertEquals(201, call("POST", "/teams",
                "{\"name\":\"t1\",\"monthlyBudgetCents\":0}", true).statusCode());

        HttpResponse<String> created = call("POST", "/keys",
                "{\"team\":\"t1\",\"models\":[\"glm-4.6\",\"*\"],\"dailyBudgetCents\":500,\"rpmLimit\":60}", true);
        assertEquals(201, created.statusCode());
        assertTrue(created.body().contains("\"key\":\"sk-llm-"), created.body());

        HttpResponse<String> list = call("GET", "/keys", null, true);
        assertEquals(200, list.statusCode());
        assertTrue(list.body().contains("\"team\":\"t1\""));
        assertTrue(!list.body().contains("key_hash"), "hashes never leave the server");

        long keyId = Long.parseLong(created.body().replaceAll(".*\"keyId\":(\\d+).*", "$1"));
        assertEquals(200, call("DELETE", "/keys/" + keyId, null, true).statusCode());
        assertEquals(404, call("DELETE", "/keys/" + keyId, null, true).statusCode());

        assertEquals(200, call("GET", "/usage", null, true).statusCode());
    }

    @Test
    void unknownTeamIsRejectedWithTheAdminShape() throws Exception {
        HttpResponse<String> bad = call("POST", "/keys",
                "{\"team\":\"nope\",\"models\":[\"glm-4.6\"]}", true);
        assertEquals(404, bad.statusCode());
        assertTrue(bad.body().contains("\"error\"") && bad.body().contains("\"hint\""), bad.body());
    }

    @Test
    void wrongBearerTokenFailsClosedToo() throws Exception {
        // A present-but-wrong token must fail exactly like a missing one.
        assertEquals(401, call("GET", "/keys", null, "Bearer wrong-token").statusCode());
        assertEquals(401, call("GET", "/teams", null, "Basic anything").statusCode());
    }

    @Test
    void blankModelEntryIsRejectedWithTheAdminShape() throws Exception {
        // A blank entry joins into "," which parses to an empty allowlist —
        // a key that authenticates but 403s on every model. Reject it here.
        String team = "blank-model-" + System.nanoTime();
        assertEquals(201, call("POST", "/teams",
                "{\"name\":\"" + team + "\",\"monthlyBudgetCents\":0}", true).statusCode());

        HttpResponse<String> blankEntry = call("POST", "/keys",
                "{\"team\":\"" + team + "\",\"models\":[\"\"]}", true);
        assertEquals(400, blankEntry.statusCode());
        assertTrue(blankEntry.body().contains("\"error\"") && blankEntry.body().contains("\"hint\""),
                blankEntry.body());
    }

    @Test
    void duplicateTeamConflictsAndTeamsListShowsIt() throws Exception {
        String name = "dup-" + System.nanoTime();
        assertEquals(201, call("POST", "/teams",
                "{\"name\":\"" + name + "\",\"monthlyBudgetCents\":1000}", true).statusCode());

        HttpResponse<String> again = call("POST", "/teams",
                "{\"name\":\"" + name + "\",\"monthlyBudgetCents\":1000}", true);
        assertEquals(409, again.statusCode());
        assertTrue(again.body().contains("\"error\"") && again.body().contains("\"hint\""), again.body());

        HttpResponse<String> list = call("GET", "/teams", null, true);
        assertEquals(200, list.statusCode());
        assertTrue(list.body().contains("\"name\":\"" + name + "\""), list.body());
    }

    @Test
    void malformedBodyIsRejectedWithTheAdminShape() throws Exception {
        HttpResponse<String> bad = call("POST", "/teams", "{\"name\":", true);
        assertEquals(400, bad.statusCode());
        assertTrue(bad.body().contains("\"error\"") && bad.body().contains("\"hint\""), bad.body());

        assertEquals(400, call("POST", "/keys",
                "{\"team\":\"t1\",\"models\":[]}", true).statusCode());
        assertEquals(400, call("DELETE", "/keys/not-a-number", null, true).statusCode());
    }

    @Test
    void everyMutationLandsAnAuditRow() throws Exception {
        String team = "audit-" + System.nanoTime();
        HttpResponse<String> teamCreated = call("POST", "/teams",
                "{\"name\":\"" + team + "\",\"monthlyBudgetCents\":0}", true);
        long teamId = Long.parseLong(teamCreated.body().replaceAll(".*\"teamId\":(\\d+).*", "$1"));

        HttpResponse<String> keyCreated = call("POST", "/keys",
                "{\"team\":\"" + team + "\",\"models\":[\"glm-4.6\"],\"dailyBudgetCents\":0,\"rpmLimit\":0}", true);
        long keyId = Long.parseLong(keyCreated.body().replaceAll(".*\"keyId\":(\\d+).*", "$1"));
        assertEquals(200, call("DELETE", "/keys/" + keyId, null, true).statusCode());

        // T3's deferred check: prove the rows exist, not just that nothing threw.
        assertEquals(List.of("team.create"), auditActions("team:" + teamId));
        assertEquals(List.of("key.create", "key.revoke"), auditActions("key:" + keyId));
    }

    @Test
    void usageReportsRealLedgerRows() throws Exception {
        // Empty ledger → 200 + empty rows and zeroed totals via a real SELECT,
        // not a hardcoded list — a table with nothing in it still answers numbers.
        HttpResponse<String> empty = call("GET", "/usage", null, true);
        assertEquals(200, empty.statusCode());
        assertTrue(empty.body().contains("\"rows\":[]"), empty.body());
        assertTrue(empty.body().contains("\"priced_rows\":0"), empty.body());
        assertTrue(empty.body().contains("\"unpriced_rows\":0"), empty.body());
        assertTrue(empty.body().contains("\"cost_micros_sum\":0"), empty.body());

        String team = "ledger-" + System.nanoTime();
        long teamId = Long.parseLong(call("POST", "/teams",
                "{\"name\":\"" + team + "\",\"monthlyBudgetCents\":0}", true)
                .body().replaceAll(".*\"teamId\":(\\d+).*", "$1"));
        long keyId = Long.parseLong(call("POST", "/keys",
                "{\"team\":\"" + team + "\",\"models\":[\"glm-4.6\"],\"dailyBudgetCents\":0,\"rpmLimit\":0}", true)
                .body().replaceAll(".*\"keyId\":(\\d+).*", "$1"));
        insertUsageRow(keyId, teamId);

        HttpResponse<String> usage = call("GET", "/usage?team=" + team, null, true);
        assertEquals(200, usage.statusCode());
        // Column names must match the schema exactly, ttft_ms stays null.
        assertTrue(usage.body().contains("\"logical_model\":\"glm-4.6\""), usage.body());
        assertTrue(usage.body().contains("\"input_tokens\":7"), usage.body());
        assertTrue(usage.body().contains("\"cache_read_input_tokens\":3"), usage.body());
        assertTrue(usage.body().contains("\"cost_micros\":123"), usage.body());
        assertTrue(usage.body().contains("\"ttft_ms\":null"), usage.body());
        assertTrue(usage.body().contains("\"ts\":\"2026-10-27T12:00:00"), usage.body());

        // Filters compose: exact team, UTC day window; misses return empty.
        assertTrue(call("GET", "/usage?team=" + team + "&day=2026-10-27", null, true)
                .body().contains("\"input_tokens\":7"));
        assertTrue(call("GET", "/usage?team=" + team + "&day=2026-10-26", null, true)
                .body().contains("\"rows\":[]"));
        assertTrue(call("GET", "/usage?team=no-such-team", null, true)
                .body().contains("\"rows\":[]"));

        HttpResponse<String> badDay = call("GET", "/usage?day=not-a-date", null, true);
        assertEquals(400, badDay.statusCode());
        assertTrue(badDay.body().contains("\"hint\""), badDay.body());
    }

    @Test
    void panelShellServesUnauthenticatedWithNoStoreHeaders() throws Exception {
        HttpResponse<String> shellResponse = call("GET", "/", null, false);
        assertEquals(200, shellResponse.statusCode());
        assertEquals("text/html; charset=utf-8",
                shellResponse.headers().firstValue("content-type").orElse(null));
        assertEquals("no-store",
                shellResponse.headers().firstValue("cache-control").orElse(null));
        assertEquals(new String(shell, StandardCharsets.UTF_8), shellResponse.body());
    }

    @Test
    void panelShellCarriesNoLedgerData() throws Exception {
        String team = "shell-probe-" + System.nanoTime();
        long teamId = Long.parseLong(call("POST", "/teams",
                "{\"name\":\"" + team + "\",\"monthlyBudgetCents\":0}", true)
                .body().replaceAll(".*\"teamId\":(\\d+).*", "$1"));
        long keyId = Long.parseLong(call("POST", "/keys",
                "{\"team\":\"" + team + "\",\"models\":[\"glm-4.6\"],\"dailyBudgetCents\":0,\"rpmLimit\":0}", true)
                .body().replaceAll(".*\"keyId\":(\\d+).*", "$1"));
        try {
            insertUsageRow(keyId, teamId, "zzz-panel-probe", "glm", 7L,
                    "2026-10-27T12:00:00Z", "req_zzz_panel_probe");
            // The shell is static bytes: anything the ledger knows arrives
            // only through the token-gated routes, never baked into the page.
            String body = call("GET", "/", null, false).body();
            assertFalse(body.contains("zzz-panel-probe"), "ledger value baked into the shell");
            assertFalse(body.contains("req_zzz_panel_probe"), "ledger value baked into the shell");
        } finally {
            deleteUsageRows("req_zzz_panel_probe");
        }
    }

    @Test
    void breakdownRouteRequiresTheAdminBearerToken() throws Exception {
        assertEquals(401, call("GET", "/usage/breakdown", null, false).statusCode());
        assertEquals(401, call("GET", "/usage/breakdown", null,
                "Bearer wrong-token").statusCode());
    }

    @Test
    void breakdownReturnsGroupedSumsForSeededTraffic() throws Exception {
        String team = "breakdown-" + System.nanoTime();
        long teamId = Long.parseLong(call("POST", "/teams",
                "{\"name\":\"" + team + "\",\"monthlyBudgetCents\":0}", true)
                .body().replaceAll(".*\"teamId\":(\\d+).*", "$1"));
        long keyId = Long.parseLong(call("POST", "/keys",
                "{\"team\":\"" + team + "\",\"models\":[\"glm-4.6\"],\"dailyBudgetCents\":0,\"rpmLimit\":0}", true)
                .body().replaceAll(".*\"keyId\":(\\d+).*", "$1"));
        try {
            insertUsageRow(keyId, teamId, "glm-4.6", "glm", 100L, "2026-10-27T12:00:00Z", "req-admin-bkdn-a");
            insertUsageRow(keyId, teamId, "glm-4.6", "glm", null, "2026-10-27T13:00:00Z", "req-admin-bkdn-b");

            JsonNode whole = AdminJson.MAPPER.readTree(
                    call("GET", "/usage/breakdown?team=" + team, null, true).body());
            assertEquals(2, whole.size(), whole.toString());
            JsonNode byModel = whole.path("by_model");
            assertEquals(1, byModel.size());
            assertEquals("glm-4.6", byModel.get(0).path("logical_model").asText());
            assertEquals("glm", byModel.get(0).path("provider").asText());
            assertEquals(100, byModel.get(0).path("cost_micros_sum").asLong());
            assertEquals(1, byModel.get(0).path("priced_rows").asLong());
            assertEquals(1, byModel.get(0).path("unpriced_rows").asLong());
            JsonNode byDay = whole.path("by_day");
            assertEquals(1, byDay.size());
            assertEquals("2026-10-27", byDay.get(0).path("day").asText());

            // The window composes exactly like /usage: a missed day is empty,
            // a malformed day is a 400 envelope, not a 500.
            assertTrue(call("GET", "/usage/breakdown?team=" + team + "&day=2026-10-26",
                    null, true).body().contains("\"by_model\":[]"));
            HttpResponse<String> badDay = call("GET", "/usage/breakdown?day=not-a-date", null, true);
            assertEquals(400, badDay.statusCode());
            assertTrue(badDay.body().contains("\"hint\""), badDay.body());
        } finally {
            deleteUsageRows("req-admin-bkdn-");
        }
    }

    @Test
    void unknownRouteHintNamesBreakdownAndPanel() throws Exception {
        HttpResponse<String> notFound = call("GET", "/nope", null, true);
        assertEquals(404, notFound.statusCode());
        assertTrue(notFound.body().contains("GET /usage/breakdown"), notFound.body());
        assertTrue(notFound.body().contains("GET / (panel)"), notFound.body());
    }

    @Test
    void usageTotalsSumPricedRowsOnlyAndShareTheRowFilters() throws Exception {
        String team = "totals-" + System.nanoTime();
        long teamId = Long.parseLong(call("POST", "/teams",
                "{\"name\":\"" + team + "\",\"monthlyBudgetCents\":0}", true)
                .body().replaceAll(".*\"teamId\":(\\d+).*", "$1"));
        long keyId = Long.parseLong(call("POST", "/keys",
                "{\"team\":\"" + team + "\",\"models\":[\"glm-4.6\"],\"dailyBudgetCents\":0,\"rpmLimit\":0}", true)
                .body().replaceAll(".*\"keyId\":(\\d+).*", "$1"));
        try {
            insertUsageRow(keyId, teamId, "glm-4.6", "glm", 100L, "2026-10-27T12:00:00Z", "req-admin-totals-a");
            insertUsageRow(keyId, teamId, "glm-4.6", "glm", 250L, "2026-10-27T13:00:00Z", "req-admin-totals-b");
            insertUsageRow(keyId, teamId, "glm-4.6", "glm", null, "2026-10-28T09:00:00Z", "req-admin-totals-c");

            // The response is exactly rows + totals; the sums cover the priced
            // rows only — the NULL-cost row is counted, never summed in.
            JsonNode whole = AdminJson.MAPPER.readTree(
                    call("GET", "/usage?team=" + team, null, true).body());
            assertEquals(2, whole.size(), whole.toString());
            JsonNode totals = whole.path("totals");
            assertEquals(3, totals.size(), totals.toString());
            assertEquals(2, totals.path("priced_rows").asLong());
            assertEquals(1, totals.path("unpriced_rows").asLong());
            assertEquals(350, totals.path("cost_micros_sum").asLong());
            assertEquals(3, whole.path("rows").size());
            // The unpriced row lists its cost as null — getLong would have
            // shown 0, and an unpriceable request is not a free one. The found
            // flag also pins that rows carry request_id at all: it is the
            // ledger's join key, the one readers match rows by.
            boolean unpricedRowSeen = false;
            for (JsonNode row : whole.path("rows")) {
                if ("req-admin-totals-c".equals(row.path("request_id").asText())) {
                    assertTrue(row.path("cost_micros").isNull(),
                            () -> "unpriced row renders cost as " + row.path("cost_micros"));
                    unpricedRowSeen = true;
                }
            }
            assertTrue(unpricedRowSeen, "rows must carry request_id");

            // The day filter narrows totals and rows to the same window, so a
            // filtered query never shows whole-table numbers beside its rows.
            JsonNode day = AdminJson.MAPPER.readTree(
                    call("GET", "/usage?team=" + team + "&day=2026-10-27", null, true).body());
            assertEquals(2, day.path("rows").size());
            assertEquals(2, day.path("totals").path("priced_rows").asLong());
            assertEquals(0, day.path("totals").path("unpriced_rows").asLong());
            assertEquals(350, day.path("totals").path("cost_micros_sum").asLong());

            // An all-unpriced window: the count says why the sum is what it is,
            // and the sum itself is the number 0, not a null that renders as nothing.
            HttpResponse<String> unpricedOnly = call("GET", "/usage?team=" + team
                    + "&day=2026-10-28", null, true);
            JsonNode unpriced = AdminJson.MAPPER.readTree(unpricedOnly.body());
            assertEquals(1, unpriced.path("rows").size());
            assertEquals(0, unpriced.path("totals").path("priced_rows").asLong());
            assertEquals(1, unpriced.path("totals").path("unpriced_rows").asLong());
            assertEquals(0, unpriced.path("totals").path("cost_micros_sum").asLong());
            assertFalse(unpricedOnly.body().contains("\"cost_micros_sum\":null"), unpricedOnly.body());
        } finally {
            // The empty-ledger assert in usageReportsRealLedgerRows is
            // unfiltered, so seeded rows must not outlive this test.
            deleteUsageRows("req-admin-totals-");
        }
    }

    /** Seeds one ledger row with a fixed ts so the day filter is deterministic. */
    private static void insertUsageRow(long keyId, long teamId) {
        insertUsageRow(keyId, teamId, "glm-4.6", "glm", 123L, "2026-10-27T12:00:00Z", "req-admin-usage-test-1");
    }

    /** Seeds one ledger row; a null costMicros seeds an unpriced row. */
    private static void insertUsageRow(long keyId, long teamId, String logicalModel,
                                       String provider, Long costMicros,
                                       String ts, String requestId) {
        DB.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO usage_events(key_id, team_id, session_id, logical_model, provider_model, "
                            + "provider, input_tokens, output_tokens, cache_creation_input_tokens, "
                            + "cache_read_input_tokens, cost_micros, price_book_version, ttft_ms, "
                            + "latency_ms, status, route_reason, ts, request_id) "
                            + "VALUES (?, ?, 'sess-1', ?, ?, ?, 7, 11, 0, 3, ?, "
                            + "'v1', NULL, 456, 200, 'test', ?, ?)")) {
                ps.setLong(1, keyId);
                ps.setLong(2, teamId);
                ps.setString(3, logicalModel);
                ps.setString(4, logicalModel);
                ps.setString(5, provider);
                if (costMicros == null) {
                    ps.setNull(6, Types.BIGINT);
                } else {
                    ps.setLong(6, costMicros);
                }
                ps.setTimestamp(7, Timestamp.from(Instant.parse(ts)));
                ps.setString(8, requestId);
                ps.executeUpdate();
                return null;
            }
        });
    }

    private static void deleteUsageRows(String requestIdPrefix) {
        DB.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM usage_events WHERE request_id LIKE ?")) {
                ps.setString(1, requestIdPrefix + "%");
                ps.executeUpdate();
                return null;
            }
        });
    }

    private static List<String> auditActions(String entity) {
        return DB.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT action FROM admin_audit WHERE entity = ? ORDER BY id")) {
                ps.setString(1, entity);
                try (ResultSet rs = ps.executeQuery()) {
                    List<String> actions = new ArrayList<>();
                    while (rs.next()) {
                        actions.add(rs.getString(1));
                    }
                    return actions;
                }
            }
        });
    }
}
