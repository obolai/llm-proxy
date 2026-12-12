package llm.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import llm.control.db.AuditRepository;
import llm.control.db.Database;
import llm.control.db.KeyRepository;
import llm.control.db.Migrations;
import llm.control.db.TeamRepository;
import llm.control.db.TestPg;
import llm.control.db.UsageRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every admin request leaves exactly one request line when it ends, and the
 * line says what happened without ever carrying what crossed the wire.
 */
class AdminRequestLogTest {

    private static final String TOKEN = "admin-log-token";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Database DB = TestPg.database();
    private static final LogCapture logs = new LogCapture();
    private static AdminServer server;
    private static String base;

    @BeforeAll
    static void boot() throws Exception {
        new Migrations(DB).run();
        server = new AdminServer(0, TOKEN,
                new TeamRepository(DB), new KeyRepository(DB), new AuditRepository(DB),
                new UsageRepository(DB), logs.log(), PanelAsset.load());
        base = server.baseUrl();
    }

    @AfterAll
    static void stop() {
        server.close();
    }

    @BeforeEach
    void emptyLog() {
        logs.clear();
    }

    /** One request's answer, with the single line that request left. */
    private record Answer(HttpResponse<String> response, JsonNode line) {
    }

    /**
     * Sends one request over an emptied capture and waits for its one line:
     * every earlier line has been awaited already, so nothing of another
     * request can land in this one's count.
     */
    private Answer answer(String method, String path, String body, boolean withToken) throws Exception {
        logs.clear();
        HttpResponse<String> response = call(method, path, body, withToken);
        return new Answer(response, logs.await("request"));
    }

    private static HttpResponse<String> call(String method, String path, String body, boolean withToken)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .header("content-type", "application/json");
        if (withToken) {
            b.header("authorization", "Bearer " + TOKEN);
        }
        if (body == null) {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            b.method(method, HttpRequest.BodyPublishers.ofString(body));
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** The one line an answer leaves names the request and how long it took — nothing more. */
    private static void assertRequestLine(JsonNode line, String method, String path, int status) {
        assertEquals("request", line.path("event").asText(), line.toString());
        assertEquals(method, line.path("method").asText(), line.toString());
        assertEquals(path, line.path("path").asText(), line.toString());
        assertEquals(status, line.path("status").asInt(), line.toString());
        assertTrue(line.path("latencyMs").asLong(-1) >= 0, line.toString());
    }

    @Test
    void eachAnswerLeavesExactlyOneLine() throws Exception {
        // Whatever a route answers — created, refused, not found, unauthenticated —
        // the request is accounted for by exactly one line at the level its
        // outcome earns, with the reason its status carries.
        String team = "log-" + System.nanoTime();

        Answer created = answer("POST", "/teams",
                "{\"name\":\"" + team + "\",\"monthlyBudgetCents\":0}", true);
        assertEquals(201, created.response().statusCode());
        assertRequestLine(created.line(), "POST", "/teams", 201);
        assertEquals("INFO", created.line().path("level").asText(), created.line().toString());
        assertFalse(created.line().has("reason"), created.line().toString());

        Answer again = answer("POST", "/teams",
                "{\"name\":\"" + team + "\",\"monthlyBudgetCents\":0}", true);
        assertEquals(409, again.response().statusCode());
        assertRequestLine(again.line(), "POST", "/teams", 409);
        assertEquals("WARN", again.line().path("level").asText(), again.line().toString());
        assertEquals("conflict", again.line().path("reason").asText(), again.line().toString());

        Answer blank = answer("POST", "/teams",
                "{\"name\":\"\",\"monthlyBudgetCents\":0}", true);
        assertEquals(400, blank.response().statusCode());
        assertRequestLine(blank.line(), "POST", "/teams", 400);
        assertEquals("invalid_request", blank.line().path("reason").asText(), blank.line().toString());

        Answer nothing = answer("PATCH", "/nothing", null, true);
        assertEquals(404, nothing.response().statusCode());
        assertRequestLine(nothing.line(), "PATCH", "/nothing", 404);
        assertEquals("not_found", nothing.line().path("reason").asText(), nothing.line().toString());

        Answer unauthenticated = answer("GET", "/teams", null, false);
        assertEquals(401, unauthenticated.response().statusCode());
        assertRequestLine(unauthenticated.line(), "GET", "/teams", 401);
        assertEquals("unauthorized", unauthenticated.line().path("reason").asText(),
                unauthenticated.line().toString());
    }

    @Test
    void probesAreNeverLogged() throws Exception {
        // A liveness probe is a scrape, not work: answered without a line, or a
        // probe every few seconds would flood the log. A real request follows
        // as the barrier, and nothing is cleared in between: every line the
        // capture holds once the barrier's line has arrived must be that
        // request's, so a probe's line is counted, never erased.
        logs.clear();
        assertEquals(200, call("GET", "/healthz", null, false).statusCode());

        assertEquals(401, call("GET", "/teams", null, false).statusCode());
        JsonNode line = logs.await("request");
        assertRequestLine(line, "GET", "/teams", 401);
        assertEquals(1, logs.raw().size(), "the probe left a line: " + logs.raw());
    }

    @Test
    void thePlaintextKeyNeverReachesTheLog() throws Exception {
        // The key exists in the 201 that returns it and in the store only as a
        // hash; no line may carry the plaintext or the name of the hashed
        // column it is stored under.
        String team = "keylog-" + System.nanoTime();
        assertEquals(201, call("POST", "/teams",
                "{\"name\":\"" + team + "\",\"monthlyBudgetCents\":0}", true).statusCode());
        logs.await("request");
        HttpResponse<String> created = call("POST", "/keys",
                "{\"team\":\"" + team + "\",\"models\":[\"glm-4.6\"],\"dailyBudgetCents\":0,\"rpmLimit\":0}", true);
        assertEquals(201, created.statusCode());
        String key = JSON.readTree(created.body()).path("key").asText();
        assertFalse(key.isBlank(), "the 201 must hand back the plaintext key: " + created.body());

        logs.awaitCount("request", 2);
        for (String line : logs.raw()) {
            assertFalse(line.contains(key), "a log line carries the plaintext key: " + line);
            assertFalse(line.contains("key_hash"), "a log line names the hash column: " + line);
        }
    }

    @Test
    void aCrashingRouteIsOneErrorLineWithItsStack() throws Exception {
        // A route that throws — here, because no repository was wired behind
        // it — answers 500 and leaves exactly one ERROR line, carrying the
        // failure and its stack rather than only a status.
        LogCapture crashLogs = new LogCapture();
        try (AdminServer broken = new AdminServer(0, TOKEN, null, null, null, null, crashLogs.log(), PanelAsset.load())) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(broken.baseUrl() + "/teams"))
                    .header("authorization", "Bearer " + TOKEN)
                    .GET().build();
            HttpResponse<String> response = HttpClient.newHttpClient().send(request,
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(500, response.statusCode());
            JsonNode line = crashLogs.await("request");
            assertRequestLine(line, "GET", "/teams", 500);
            assertEquals("ERROR", line.path("level").asText(), line.toString());
            assertEquals("internal_error", line.path("reason").asText(), line.toString());
            assertTrue(line.path("error").asText().startsWith("java.lang.NullPointerException"),
                    line.toString());
            assertTrue(line.hasNonNull("stack"), line.toString());
            assertEquals(1, crashLogs.raw().size(), crashLogs.raw().toString());
        }
    }

    @Test
    void aDeadDatabaseIsOneErrorLine() throws Exception {
        // Repositories over a database that cannot be reached: the route still
        // answers 500, and the one line the request leaves says why, with the
        // failure and its stack attached.
        Database dead = new Database("jdbc:postgresql://127.0.0.1:1/none", "x", "x");
        LogCapture deadLogs = new LogCapture();
        try (AdminServer deadServer = new AdminServer(0, TOKEN,
                new TeamRepository(dead), new KeyRepository(dead), new AuditRepository(dead),
                new UsageRepository(dead), deadLogs.log(), PanelAsset.load())) {
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(deadServer.baseUrl() + "/teams"))
                    .header("authorization", "Bearer " + TOKEN)
                    .GET().build();
            HttpResponse<String> response = HttpClient.newHttpClient().send(request,
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(500, response.statusCode());
            JsonNode line = deadLogs.await("request");
            assertRequestLine(line, "GET", "/teams", 500);
            assertEquals("ERROR", line.path("level").asText(), line.toString());
            assertEquals("db_error", line.path("reason").asText(), line.toString());
            assertTrue(line.path("error").asText().contains("SQLException"), line.toString());
            assertTrue(line.has("stack"), line.toString());
            assertEquals(1, deadLogs.raw().size(), deadLogs.raw().toString());
        }
    }
}
