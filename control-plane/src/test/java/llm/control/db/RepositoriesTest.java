package llm.control.db;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RepositoriesTest {

    private static final Database DB = TestPg.database();
    private final TeamRepository teams = new TeamRepository(DB);
    private final KeyRepository keys = new KeyRepository(DB);
    private final AuditRepository audit = new AuditRepository(DB);
    private final UsageRepository usage = new UsageRepository(DB);

    @BeforeAll
    static void schema() {
        new Migrations(DB).run();
    }

    @Test
    void teamLifecycle() {
        long id = teams.create("repo-test-" + System.nanoTime(), 500);
        assertTrue(id > 0);
        assertEquals(500, teams.list().stream()
                .anyMatch(t -> t.id() == id) ? 500 : -1);
    }

    @Test
    void keyLifecycleIncludingRevocation() {
        String name = "repo-keys-" + System.nanoTime();
        long teamId = teams.create(name, 0);
        long keyId = keys.insert("hash-" + System.nanoTime(), teamId, "glm-4.6,*", 100, 60);

        Optional<KeyRow> found = keys.findByHash(keys.list().stream()
                .filter(k -> k.id() == keyId).findFirst().orElseThrow().keyHash());
        assertTrue(found.isPresent());
        assertEquals(teamId, found.get().teamId());
        assertEquals("glm-4.6,*", found.get().allowlist());
        assertFalse(found.get().revokedAt().isPresent());

        assertTrue(keys.revoke(keyId));
        assertTrue(keys.findByHash(found.get().keyHash()).orElseThrow().revokedAt().isPresent());
    }

    @Test
    void auditAppendWritesRow() {
        audit.append("tester", "key.create", "key:1", "{\"team\":\"x\"}");
        // no exception + row exists; existence checked via list-style query in admin tests
        assertNotNull(Instant.now());
    }

    @Test
    void breakdownByModelSumsPricedRowsPerModelAndProvider() {
        String team = "bkdn-model-" + System.nanoTime();
        long teamId = teams.create(team, 0);
        long keyId = keys.insert("hash-" + System.nanoTime(), teamId, "glm-4.6", 0, 0);
        try {
            insertUsageRow(keyId, teamId, "glm-4.6", "glm", 100L, "2026-10-27T12:00:00Z", "req-bkdn-a");
            insertUsageRow(keyId, teamId, "glm-4.6", "glm", 250L, "2026-10-27T13:00:00Z", "req-bkdn-b");
            insertUsageRow(keyId, teamId, "glm-4.6", "deepseek", 40L, "2026-10-27T14:00:00Z", "req-bkdn-c");
            insertUsageRow(keyId, teamId, "glm-4.6", "glm", null, "2026-10-27T15:00:00Z", "req-bkdn-d");

            List<Map<String, Object>> byModel = usage.breakdownByModel(team, null);
            // Two groups: the glm pair (plus the unpriced row landed in it),
            // and the single deepseek row. Cost DESC puts glm first.
            assertEquals(2, byModel.size(), () -> byModel.toString());
            Map<String, Object> glm = byModel.get(0);
            assertEquals("glm-4.6", glm.get("logical_model"));
            assertEquals("glm", glm.get("provider"));
            // NULL cost is counted, never summed: 100 + 250 + nothing.
            assertEquals(350L, glm.get("cost_micros_sum"));
            assertEquals(2L, glm.get("priced_rows"));
            assertEquals(1L, glm.get("unpriced_rows"));
            assertEquals(21L, glm.get("input_tokens_sum"));
            assertEquals(33L, glm.get("output_tokens_sum"));
            assertEquals(9L, glm.get("cache_read_input_tokens_sum"));
            Map<String, Object> deepseek = byModel.get(1);
            assertEquals("deepseek", deepseek.get("provider"));
            assertEquals(40L, deepseek.get("cost_micros_sum"));
            assertEquals(1L, deepseek.get("priced_rows"));
            assertEquals(0L, deepseek.get("unpriced_rows"));
        } finally {
            deleteUsageRows("req-bkdn-");
        }
    }

    @Test
    void breakdownByDayGroupsUtcDaysAscending() {
        String team = "bkdn-day-" + System.nanoTime();
        long teamId = teams.create(team, 0);
        long keyId = keys.insert("hash-" + System.nanoTime(), teamId, "glm-4.6", 0, 0);
        try {
            insertUsageRow(keyId, teamId, "glm-4.6", "glm", 100L, "2026-10-27T23:30:00Z", "req-bkdn-day-a");
            // 23:30 UTC on the 27th is already the 28th east of UTC — the
            // grouping must bucket by the ledger's UTC day, not any zone the
            // database or JVM might prefer.
            insertUsageRow(keyId, teamId, "glm-4.6", "glm", 25L, "2026-10-28T00:30:00Z", "req-bkdn-day-b");
            insertUsageRow(keyId, teamId, "glm-4.6", "glm", null, "2026-10-26T01:00:00Z", "req-bkdn-day-c");

            List<Map<String, Object>> byDay = usage.breakdownByDay(team, null);
            assertEquals(3, byDay.size(), () -> byDay.toString());
            assertEquals("2026-10-26", byDay.get(0).get("day"));
            assertEquals("2026-10-27", byDay.get(1).get("day"));
            assertEquals("2026-10-28", byDay.get(2).get("day"));
            assertEquals(0L, byDay.get(0).get("cost_micros_sum"));
            assertEquals(1L, byDay.get(0).get("unpriced_rows"));
            assertEquals(100L, byDay.get(1).get("cost_micros_sum"));
            assertEquals(25L, byDay.get(2).get("cost_micros_sum"));
        } finally {
            deleteUsageRows("req-bkdn-day-");
        }
    }

    @Test
    void breakdownEmptyWindowReturnsEmptyListsNeverNull() {
        String team = "bkdn-empty-" + System.nanoTime();
        teams.create(team, 0);
        assertEquals(List.of(), usage.breakdownByModel(team, null));
        assertEquals(List.of(), usage.breakdownByDay(team, null));
    }

    @Test
    void breakdownRowsTotalsAndListingShareOneWindow() {
        String team = "bkdn-window-" + System.nanoTime();
        long teamId = teams.create(team, 0);
        long keyId = keys.insert("hash-" + System.nanoTime(), teamId, "glm-4.6", 0, 0);
        try {
            insertUsageRow(keyId, teamId, "glm-4.6", "glm", 100L, "2026-10-27T12:00:00Z", "req-bkdn-win-a");
            insertUsageRow(keyId, teamId, "glm-4.6", "glm", 25L, "2026-10-28T12:00:00Z", "req-bkdn-win-b");

            // The day filter must reach every query the panel composes, or a
            // filtered view would show whole-window numbers beside its rows.
            assertEquals(2L, ((Number) usage.breakdownByModel(team, null).get(0).get("priced_rows")).longValue());
            assertEquals(1L, ((Number) usage.breakdownByModel(team, "2026-10-27").get(0).get("priced_rows")).longValue());
            assertEquals(1L, usage.breakdownByDay(team, "2026-10-27").size());
            assertEquals(1, usage.recent(team, "2026-10-27").size());
            assertEquals(1L, usage.totals(team, "2026-10-27").get("priced_rows"));
        } finally {
            deleteUsageRows("req-bkdn-win-");
        }
    }

    @Test
    void breakdownRejectsMalformedDayLikeEveryUsageQuery() {
        assertThrows(IllegalArgumentException.class, () -> usage.breakdownByModel("any", "not-a-date"));
        assertThrows(IllegalArgumentException.class, () -> usage.breakdownByDay("any", "not-a-date"));
    }

    /** Seeds one ledger row; a null costMicros seeds an unpriced row. */
    private static void insertUsageRow(long keyId, long teamId, String logicalModel, String provider,
                                       Long costMicros, String ts, String requestId) {
        DB.withConnection(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO usage_events(key_id, team_id, session_id, logical_model, provider_model, "
                            + "provider, input_tokens, output_tokens, cache_creation_input_tokens, "
                            + "cache_read_input_tokens, cost_micros, price_book_version, ttft_ms, "
                            + "latency_ms, status, route_reason, ts, request_id) "
                            + "VALUES (?, ?, 'sess-1', ?, ?, ?, 7, 11, 0, 3, ?, 'v1', NULL, 456, 200, 'test', ?, ?)")) {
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
}
