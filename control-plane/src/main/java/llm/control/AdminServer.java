package llm.control;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.control.db.AuditRepository;
import llm.control.db.KeyRepository;
import llm.control.db.KeyRow;
import llm.control.db.Team;
import llm.control.db.TeamRepository;
import llm.control.db.UncheckedSQLException;
import llm.control.db.UsageRepository;
import llm.control.http.AdminJson;
import llm.control.http.Dtos.BreakdownView;
import llm.control.http.Dtos.CreatedKey;
import llm.control.http.Dtos.CreateKeyRequest;
import llm.control.http.Dtos.KeyView;
import llm.control.http.Dtos.TeamRequest;
import llm.control.http.Dtos.TeamView;
import llm.control.http.Dtos.UsageView;
import llm.control.http.AdminErrors;
import llm.log.Log;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * Admin API (AGENTS.md rules 8, 13): every route except /healthz and the
 * static panel shell at GET / requires a constant-time bearer match; every
 * mutation writes an admin_audit row before the response is sent. A plaintext
 * key crosses the wire exactly once — in the 201 that returns it — and nowhere
 * else: it is stored only as a SHA-256 hash, never logged, never listed.
 */
public final class AdminServer implements AutoCloseable {

    private static final String AUDIT_ACTOR = "admin";

    private final HttpServer server;
    private final byte[] expectedBearer;
    private final TeamRepository teams;
    private final KeyRepository keys;
    private final AuditRepository audit;
    private final UsageRepository usage;
    private final Log log;
    private final byte[] panelShell;

    public AdminServer(int port, String adminToken, TeamRepository teams,
                       KeyRepository keys, AuditRepository audit, UsageRepository usage, Log log,
                       byte[] panelShell)
            throws IOException {
        // Null when unconfigured: a blank token must not authenticate anything
        // (fail-closed — same contract as the gateway authenticator).
        this.expectedBearer = adminToken == null || adminToken.isBlank()
                ? null
                : ("Bearer " + adminToken).getBytes(StandardCharsets.UTF_8);
        this.teams = teams;
        this.keys = keys;
        this.audit = audit;
        this.usage = usage;
        this.log = log;
        this.panelShell = panelShell.clone();
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        if ("GET".equals(method) && "/healthz".equals(path)) {
            healthz(exchange);   // probes are scrapes, not work: never logged
            return;
        }
        long start = System.nanoTime();
        String reason = null;
        Throwable failure = null;
        try {
            serve(exchange, method, path);
        } catch (UncheckedSQLException e) {
            reason = "db_error";
            failure = e;
            respondQuietly(exchange, 500, AdminErrors.error(500, "internal",
                    "database operation failed", "retry; if it persists, check control-plane logs"));
        } catch (IOException e) {
            // The client is gone; there is nothing left to write it.
            reason = "client_disconnected";
        } catch (Exception e) {
            reason = "internal_error";
            failure = e;
            respondQuietly(exchange, 500, AdminErrors.error(500, "internal",
                    "unexpected server error", "retry; if it persists, check control-plane logs"));
        } finally {
            exchange.close();
        }
        AdminRequestLine.write(log, method, path, exchange.getResponseCode(), reason, failure,
                (System.nanoTime() - start) / 1_000_000);
    }

    /** The liveness answer: a fixed body, no auth, no line. */
    private void healthz(HttpExchange exchange) throws IOException {
        byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private void serve(HttpExchange exchange, String method, String path) throws IOException {
        // The panel shell is static bytes with no data and no secrets — it
        // serves without a token so a browser can load it at all; every value
        // it shows is fetched through the token-gated routes below.
        if ("GET".equals(method) && "/".equals(path)) {
            shell(exchange);
            return;
        }
        if (!authorized(exchange)) {
            respond(exchange, 401, AdminErrors.error(401, "unauthorized",
                    "missing or invalid admin bearer token",
                    "send Authorization: Bearer <LLM_ADMIN_TOKEN>"));
            return;
        }
        switch (method + " " + route(path)) {
            case "POST /teams" -> createTeam(exchange);
            case "GET /teams" -> listTeams(exchange);
            case "POST /keys" -> createKey(exchange);
            case "GET /keys" -> listKeys(exchange);
            case "DELETE /keys/{id}" -> revokeKey(exchange, path);
            case "GET /usage" -> usage(exchange);
            case "GET /usage/breakdown" -> breakdown(exchange);
            default -> respond(exchange, 404, AdminErrors.error(404, "not_found",
                    "no such route: " + method + " " + path,
                    "routes: POST|GET /keys, DELETE /keys/{id}, POST|GET /teams, GET /usage, "
                            + "GET /usage/breakdown, GET / (panel), GET /healthz"));
        }
    }

    /** Serves the panel shell; no-store so a deploy swaps the page, not a cache. */
    private void shell(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("content-type", "text/html; charset=utf-8");
        exchange.getResponseHeaders().set("cache-control", "no-store");
        exchange.sendResponseHeaders(200, panelShell.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(panelShell);
        }
    }

    private void breakdown(HttpExchange exchange) throws IOException {
        Map<String, String> params = query(exchange.getRequestURI().getRawQuery());
        try {
            respond(exchange, 200, AdminJson.MAPPER.writeValueAsBytes(new BreakdownView(
                    usage.breakdownByModel(params.get("team"), params.get("day")),
                    usage.breakdownByDay(params.get("team"), params.get("day")))));
        } catch (IllegalArgumentException e) {
            respond(exchange, 400, AdminErrors.error(400, "invalid_request", e.getMessage(),
                    "day must be an ISO date like 2026-10-27; team is an exact team name"));
        }
    }

    /** One constant-time comparison over the whole header — no early exit on mismatch. */
    private boolean authorized(HttpExchange exchange) {
        if (expectedBearer == null) {
            return false;
        }
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        return header != null
                && MessageDigest.isEqual(header.getBytes(StandardCharsets.UTF_8), expectedBearer);
    }

    /** "/keys/12" collapses to "/keys/{id}"; anything else stays literal and must match a route exactly. */
    private static String route(String path) {
        if (path.startsWith("/keys/") && !path.endsWith("/keys/")) {
            String id = path.substring("/keys/".length());
            return id.contains("/") ? path : "/keys/{id}";
        }
        return path;
    }

    private void createTeam(HttpExchange exchange) throws IOException {
        TeamRequest request = read(exchange, TeamRequest.class);
        if (request == null) {
            return;
        }
        if (blank(request.name())) {
            respond(exchange, 400, AdminErrors.error(400, "invalid_request",
                    "name must be a non-blank string",
                    "example: {\"name\":\"platform\",\"monthlyBudgetCents\":1000}"));
            return;
        }
        if (request.monthlyBudgetCents() < 0) {
            respond(exchange, 400, AdminErrors.error(400, "invalid_request",
                    "monthlyBudgetCents must be >= 0",
                    "budgets are non-negative US cents"));
            return;
        }
        if (teams.findByName(request.name()).isPresent()) {
            respond(exchange, 409, AdminErrors.error(409, "conflict",
                    "team already exists: " + request.name(),
                    "team names are unique; GET /teams lists existing ones"));
            return;
        }
        long teamId = teams.create(request.name(), request.monthlyBudgetCents());
        audit.append(AUDIT_ACTOR, "team.create", "team:" + teamId,
                detail(Map.of("teamId", teamId, "name", request.name())));
        respond(exchange, 201, idJson("teamId", teamId));
    }

    private void listTeams(HttpExchange exchange) throws IOException {
        List<TeamView> views = new ArrayList<>();
        for (Team team : teams.list()) {
            views.add(new TeamView(team.id(), team.name(), team.monthlyBudgetCents()));
        }
        respond(exchange, 200, AdminJson.MAPPER.writeValueAsBytes(views));
    }

    private void createKey(HttpExchange exchange) throws IOException {
        CreateKeyRequest request = read(exchange, CreateKeyRequest.class);
        if (request == null) {
            return;
        }
        if (blank(request.team()) || request.models() == null || request.models().isEmpty()) {
            respond(exchange, 400, AdminErrors.error(400, "invalid_request",
                    "team (non-blank) and models (non-empty list) are required",
                    "example: {\"team\":\"platform\",\"models\":[\"glm-4.6\"],\"dailyBudgetCents\":500,\"rpmLimit\":60}"));
            return;
        }
        // A blank entry would join into an allowlist that parses to empty —
        // a key that authenticates but 403s on every model. The CLI drops
        // blanks (LlmCli.models); the HTTP boundary rejects them outright.
        if (hasBlankEntry(request.models())) {
            respond(exchange, 400, AdminErrors.error(400, "invalid_request",
                    "model entries must be non-blank strings",
                    "drop empty entries; example: {\"team\":\"platform\",\"models\":[\"glm-4.6\"]}"));
            return;
        }
        if (request.dailyBudgetCents() < 0 || request.rpmLimit() < 0) {
            respond(exchange, 400, AdminErrors.error(400, "invalid_request",
                    "dailyBudgetCents and rpmLimit must be >= 0",
                    "budgets and rate limits are non-negative"));
            return;
        }
        Team team = teams.findByName(request.team()).orElse(null);
        if (team == null) {
            respond(exchange, 404, AdminErrors.error(404, "team_not_found",
                    "no team named " + request.team(),
                    "create it first: POST /teams {\"name\":\"" + request.team() + "\",...}"));
            return;
        }
        String key = Keys.generate();
        long keyId = keys.insert(Keys.hash(key), team.id(),
                String.join(",", request.models()), request.dailyBudgetCents(), request.rpmLimit());
        audit.append(AUDIT_ACTOR, "key.create", "key:" + keyId,
                detail(Map.of("keyId", keyId, "team", team.name(), "models", request.models())));
        // The only place plaintext key material is emitted; it exists in
        // no store and no log beyond this response.
        respond(exchange, 201, AdminJson.MAPPER.writeValueAsBytes(new CreatedKey(keyId, key)));
    }

    private void listKeys(HttpExchange exchange) throws IOException {
        Map<Long, String> teamNames = new HashMap<>();
        for (Team team : teams.list()) {
            teamNames.put(team.id(), team.name());
        }
        List<KeyView> views = new ArrayList<>();
        for (KeyRow row : keys.list()) {
            views.add(new KeyView(row.id(), teamNames.get(row.teamId()), models(row.allowlist()),
                    row.dailyBudgetCents(), row.rpmLimit(), row.revokedAt().isPresent(),
                    row.createdAt().toString()));
        }
        respond(exchange, 200, AdminJson.MAPPER.writeValueAsBytes(views));
    }

    private void revokeKey(HttpExchange exchange, String path) throws IOException {
        Long keyId = parseId(path.substring("/keys/".length()));
        if (keyId == null) {
            respond(exchange, 400, AdminErrors.error(400, "invalid_request",
                    "key id must be an integer", "example: DELETE /keys/3"));
            return;
        }
        if (!keys.revoke(keyId)) {
            respond(exchange, 404, AdminErrors.error(404, "key_not_found",
                    "no active key " + keyId,
                    "unknown or already revoked; GET /keys lists current ids"));
            return;
        }
        audit.append(AUDIT_ACTOR, "key.revoke", "key:" + keyId,
                detail(Map.of("keyId", keyId, "revoked", true)));
        byte[] body = AdminJson.MAPPER.createObjectNode()
                .put("keyId", keyId).put("revoked", true)
                .toString().getBytes(StandardCharsets.UTF_8);
        respond(exchange, 200, body);
    }

    private void usage(HttpExchange exchange) throws IOException {
        Map<String, String> params = query(exchange.getRequestURI().getRawQuery());
        try {
            List<Map<String, Object>> rows = usage.recent(params.get("team"), params.get("day"));
            Map<String, Object> totals = usage.totals(params.get("team"), params.get("day"));
            respond(exchange, 200, AdminJson.MAPPER.writeValueAsBytes(new UsageView(rows, totals)));
        } catch (IllegalArgumentException e) {
            respond(exchange, 400, AdminErrors.error(400, "invalid_request", e.getMessage(),
                    "day must be an ISO date like 2026-10-27; team is an exact team name"));
        }
    }

    /** Decodes "a=1&b=two" into an immutable map; pairs without '=' are ignored. */
    private static Map<String, String> query(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return Map.of();
        }
        Map<String, String> params = new HashMap<>();
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                params.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return Map.copyOf(params);
    }

    /** Parses and validates the body; on malformed JSON responds 400 and returns null. */
    private <T> T read(HttpExchange exchange, Class<T> type) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        try {
            return AdminJson.MAPPER.readValue(body, type);
        } catch (Exception e) {
            respond(exchange, 400, AdminErrors.error(400, "invalid_request",
                    "request body is not valid for this endpoint: " + e.getMessage(),
                    "check field names and types against the endpoint schema"));
            return null;
        }
    }

    private static byte[] idJson(String field, long value) throws IOException {
        return AdminJson.MAPPER.createObjectNode().put(field, value)
                .toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String detail(Map<String, Object> fields) {
        try {
            return AdminJson.MAPPER.writeValueAsString(fields);
        } catch (Exception e) {
            // Serializing plain strings and numbers cannot fail in practice;
            // an audit row with empty detail still records actor/action/entity.
            return "{}";
        }
    }

    private static List<String> models(String allowlist) {
        List<String> out = new ArrayList<>();
        for (String model : allowlist.split(",")) {
            if (!model.isBlank()) {
                out.add(model.trim());
            }
        }
        return List.copyOf(out);
    }

    private static Long parseId(String text) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    /** True when any entry is null or blank after trim; isBlank covers whitespace-only. */
    private static boolean hasBlankEntry(List<String> models) {
        for (String model : models) {
            if (model == null || model.isBlank()) {
                return true;
            }
        }
        return false;
    }

    private static void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("content-type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static void respondQuietly(HttpExchange exchange, int status, byte[] body) {
        try {
            respond(exchange, status, body);
        } catch (IOException e) {
            // The client is already gone; the error was logged server-side.
        }
    }
}
