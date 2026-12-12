package llm.control.db;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read side of the usage ledger: raw usage_events rows as column-name → value
 * maps (JSON-ready, ttft_ms null when no byte ever arrived) plus the totals
 * aggregate over the same team/date window. Rows arrive only through the
 * metering consumer; until it runs, every query reads an empty table and
 * answers zero, never a fabricated number.
 */
public final class UsageRepository {

    private static final int LIMIT = 200;

    // The seven measures every breakdown group carries. Token columns are
    // NOT NULL, so their sums need no coalesce; the cost sum does, because
    // SUM over a set of only-NULL (or zero) rows is NULL — a group of
    // unpriced rows still renders a number.
    private static final String MEASURES =
            "COALESCE(sum(e.cost_micros), 0) AS cost_micros_sum, "
                    + "count(*) FILTER (WHERE e.cost_micros IS NULL) AS unpriced_rows, "
                    + "count(*) FILTER (WHERE e.cost_micros IS NOT NULL) AS priced_rows, "
                    + "sum(e.input_tokens) AS input_tokens_sum, "
                    + "sum(e.output_tokens) AS output_tokens_sum, "
                    + "sum(e.cache_creation_input_tokens) AS cache_creation_input_tokens_sum, "
                    + "sum(e.cache_read_input_tokens) AS cache_read_input_tokens_sum";

    // Every column is e.-qualified: the team filter joins teams, whose id
    // would otherwise make the bare names ambiguous.
    private static final String COLUMNS = "e.id, e.key_id, e.team_id, e.session_id, e.logical_model, "
            + "e.provider_model, e.provider, e.input_tokens, e.output_tokens, e.cache_creation_input_tokens, "
            + "e.cache_read_input_tokens, e.cost_micros, e.price_book_version, e.ttft_ms, e.latency_ms, "
            + "e.status, e.route_reason, e.ts, e.request_id";

    private final Database db;

    public UsageRepository(Database db) {
        this.db = db;
    }

    /**
     * Most recent ledger rows, newest first. Filters are optional and composed
     * with bind parameters only: {@code team} is an exact team name (joined),
     * {@code day} an ISO yyyy-MM-dd selecting that UTC day [00:00, next 00:00).
     *
     * @throws IllegalArgumentException when day is present but not an ISO date
     */
    public List<Map<String, Object>> recent(String team, String day) {
        Window window = new Window(team, parseDay(day));
        return db.withConnection(conn -> {
            String sql = "SELECT " + COLUMNS + " FROM usage_events e" + window.join() + window.where()
                    + " ORDER BY e.ts DESC LIMIT " + LIMIT;
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                window.bind(ps);
                try (ResultSet rs = ps.executeQuery()) {
                    List<Map<String, Object>> rows = new ArrayList<>();
                    while (rs.next()) {
                        rows.add(row(rs));
                    }
                    return List.copyOf(rows);
                }
            }
        });
    }

    /**
     * Aggregate over the same window {@link #recent} lists: one sum over the
     * priced rows, the unpriced count, the priced count. A NULL cost is
     * counted, never summed, and the sum coalesces to 0 — an empty or
     * all-unpriced window still renders a number, never a null that reads
     * as nothing.
     *
     * @throws IllegalArgumentException when day is present but not an ISO date
     */
    public Map<String, Object> totals(String team, String day) {
        Window window = new Window(team, parseDay(day));
        return db.withConnection(conn -> {
            String sql = "SELECT COALESCE(sum(e.cost_micros), 0) AS cost_micros_sum, "
                    + "count(*) FILTER (WHERE e.cost_micros IS NULL) AS unpriced_rows, "
                    + "count(*) FILTER (WHERE e.cost_micros IS NOT NULL) AS priced_rows "
                    + "FROM usage_events e" + window.join() + window.where();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                window.bind(ps);
                try (ResultSet rs = ps.executeQuery()) {
                    // An aggregate without GROUP BY yields exactly one row, even
                    // over an empty table.
                    rs.next();
                    Map<String, Object> totals = new LinkedHashMap<>();
                    totals.put("priced_rows", rs.getLong("priced_rows"));
                    totals.put("unpriced_rows", rs.getLong("unpriced_rows"));
                    totals.put("cost_micros_sum", rs.getLong("cost_micros_sum"));
                    return Collections.unmodifiableMap(totals);
                }
            }
        });
    }

    /**
     * Aggregate over the same window {@link #recent} lists, grouped by
     * logical model and provider. A NULL cost is counted in
     * {@code unpriced_rows}, never summed.
     *
     * @throws IllegalArgumentException when day is present but not an ISO date
     */
    public List<Map<String, Object>> breakdownByModel(String team, String day) {
        Window window = new Window(team, parseDay(day));
        return db.withConnection(conn -> {
            String sql = "SELECT e.logical_model, e.provider, " + MEASURES
                    + " FROM usage_events e" + window.join() + window.where()
                    + " GROUP BY e.logical_model, e.provider"
                    + " ORDER BY cost_micros_sum DESC, e.logical_model ASC";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                window.bind(ps);
                try (ResultSet rs = ps.executeQuery()) {
                    List<Map<String, Object>> rows = new ArrayList<>();
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("logical_model", rs.getString("logical_model"));
                        row.put("provider", rs.getString("provider"));
                        measures(rs, row);
                        rows.add(Collections.unmodifiableMap(row));
                    }
                    return List.copyOf(rows);
                }
            }
        });
    }

    /**
     * Aggregate over the same window {@link #recent} lists, grouped by UTC
     * day, ascending. A NULL cost is counted in {@code unpriced_rows},
     * never summed.
     *
     * @throws IllegalArgumentException when day is present but not an ISO date
     */
    public List<Map<String, Object>> breakdownByDay(String team, String day) {
        Window window = new Window(team, parseDay(day));
        return db.withConnection(conn -> {
            String sql = "SELECT to_char(date_trunc('day', e.ts AT TIME ZONE 'UTC'), 'YYYY-MM-DD') AS day, "
                    + MEASURES + " FROM usage_events e" + window.join() + window.where()
                    + " GROUP BY 1 ORDER BY 1";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                window.bind(ps);
                try (ResultSet rs = ps.executeQuery()) {
                    List<Map<String, Object>> rows = new ArrayList<>();
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("day", rs.getString("day"));
                        measures(rs, row);
                        rows.add(Collections.unmodifiableMap(row));
                    }
                    return List.copyOf(rows);
                }
            }
        });
    }

    /** Team/date window the listing, totals, and breakdowns all share:
     * composed once and bound as parameters only, so the queries can never
     * filter differently. Names stay e.-qualified — the team join makes bare
     * ones ambiguous.
     */
    private record Window(String team, LocalDate day) {

        boolean byTeam() {
            return team != null && !team.isBlank();
        }

        String join() {
            return byTeam() ? " JOIN teams t ON t.id = e.team_id" : "";
        }

        String where() {
            List<String> clauses = new ArrayList<>();
            if (byTeam()) {
                clauses.add("t.name = ?");
            }
            if (day != null) {
                clauses.add("e.ts >= ?");
                clauses.add("e.ts < ?");
            }
            return clauses.isEmpty() ? "" : " WHERE " + String.join(" AND ", clauses);
        }

        void bind(PreparedStatement ps) throws SQLException {
            int index = 1;
            if (byTeam()) {
                ps.setString(index++, team.trim());
            }
            if (day != null) {
                ps.setTimestamp(index++, Timestamp.from(day.atStartOfDay(ZoneOffset.UTC).toInstant()));
                ps.setTimestamp(index++, Timestamp.from(day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()));
            }
        }
    }

    private static LocalDate parseDay(String day) {
        if (day == null || day.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(day);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("day must be an ISO date (yyyy-MM-dd): " + day);
        }
    }

    /** Reads the seven shared measures into a group row, after its key columns. */
    private static void measures(ResultSet rs, Map<String, Object> row) throws SQLException {
        row.put("cost_micros_sum", rs.getLong("cost_micros_sum"));
        row.put("priced_rows", rs.getLong("priced_rows"));
        row.put("unpriced_rows", rs.getLong("unpriced_rows"));
        row.put("input_tokens_sum", rs.getLong("input_tokens_sum"));
        row.put("output_tokens_sum", rs.getLong("output_tokens_sum"));
        row.put("cache_creation_input_tokens_sum", rs.getLong("cache_creation_input_tokens_sum"));
        row.put("cache_read_input_tokens_sum", rs.getLong("cache_read_input_tokens_sum"));
    }

    /** Column order preserved; timestamps as Instant so the mapper writes ISO-8601. */
    private static Map<String, Object> row(ResultSet rs) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getLong("id"));
        row.put("key_id", rs.getLong("key_id"));
        row.put("team_id", rs.getLong("team_id"));
        row.put("session_id", rs.getString("session_id"));
        row.put("logical_model", rs.getString("logical_model"));
        row.put("provider_model", rs.getString("provider_model"));
        row.put("provider", rs.getString("provider"));
        row.put("input_tokens", rs.getLong("input_tokens"));
        row.put("output_tokens", rs.getLong("output_tokens"));
        row.put("cache_creation_input_tokens", rs.getLong("cache_creation_input_tokens"));
        row.put("cache_read_input_tokens", rs.getLong("cache_read_input_tokens"));
        // NULL is the request nothing could price; getLong would render it 0 — free.
        row.put("cost_micros", rs.getObject("cost_micros"));
        row.put("price_book_version", rs.getString("price_book_version"));
        // BIGINT NULL stays null — the gateway's -1 sentinel maps to NULL on insert.
        row.put("ttft_ms", rs.getObject("ttft_ms"));
        row.put("latency_ms", rs.getLong("latency_ms"));
        row.put("status", rs.getInt("status"));
        row.put("route_reason", rs.getString("route_reason"));
        row.put("ts", rs.getTimestamp("ts").toInstant());
        // The one id a reader can join back to the gateway's request log.
        row.put("request_id", rs.getString("request_id"));
        return row;
    }
}
