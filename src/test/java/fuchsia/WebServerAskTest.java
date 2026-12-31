package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** POST /api/ask, the chat widget's way in, with a fake workflow behind it. */
class WebServerAskTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AnswerReply REPLY = new AnswerReply(true, "Yes, we ship to Canada.");
    private static final String ALLOWED_ORIGIN = "http://localhost:8000";

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<AnswerRequest> asked = new CopyOnWriteArrayList<>();
    private HttpServer webServer;
    private String baseUrl;

    @AfterEach
    void tearDown() {
        if (webServer != null) {
            webServer.stop(0);
        }
    }

    // ---------- helpers ----------

    private void startWith(Function<AnswerRequest, AnswerReply> asker) throws IOException {
        webServer = WebServer.start("localhost", 0, null, null, asker);
        baseUrl = "http://localhost:" + webServer.getAddress().getPort();
    }

    private void startAnswering(AnswerReply reply) throws IOException {
        startWith(request -> {
            asked.add(request);
            return reply;
        });
    }

    private static String questionBody(String question) throws IOException {
        return JSON.writeValueAsString(Map.of("question", question));
    }

    private HttpResponse<String> post(String body, String origin) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + "/api/ask"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (origin != null) {
            request.header("Origin", origin);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String body) throws Exception {
        return post(body, null);
    }

    // ---------- answers ----------

    @Test
    void answeredQuestion_comesBackAsJson() throws Exception {
        startAnswering(REPLY);

        HttpResponse<String> response = post(questionBody("do you ship to Canada?"));

        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
        JsonNode json = JSON.readTree(response.body());
        assertTrue(json.path("answered").asBoolean());
        assertEquals("Yes, we ship to Canada.", json.path("text").asText());
    }

    @Test
    void theQuestionIsCleaned_beforeTheWorkflowSeesIt() throws Exception {
        startAnswering(REPLY);

        post(questionBody("  where is order #48213?  "));

        assertEquals(List.of(new AnswerRequest("where is order [order number]?")), asked);
    }

    @Test
    void fallbackReply_isPassedThrough() throws Exception {
        startAnswering(AnswerReply.fallback());

        JsonNode json = JSON.readTree(post(questionBody("what's the weather?")).body());

        assertFalse(json.path("answered").asBoolean());
        assertEquals(AnswerReply.fallback().text(), json.path("text").asText());
    }

    @Test
    void workflowFailure_givesTheSupportForm_notAnError() throws Exception {
        startWith(request -> {
            throw new RuntimeException("Temporal is down");
        });

        HttpResponse<String> response = post(questionBody("do you ship to Canada?"));

        assertEquals(200, response.statusCode());
        assertFalse(JSON.readTree(response.body()).path("answered").asBoolean());
    }

    // ---------- refused requests ----------

    @Test
    void tooLongQuestion_returns400_withTheLimit_andNeverReachesTheWorkflow() throws Exception {
        startAnswering(REPLY);

        HttpResponse<String> response = post(questionBody("a".repeat(Shared.MAX_QUESTION_CHARS + 1)));

        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains(String.valueOf(Shared.MAX_QUESTION_CHARS)), response.body());
        assertTrue(asked.isEmpty());
    }

    @Test
    void blankMissingOrBrokenRequests_return400() throws Exception {
        startAnswering(REPLY);

        for (String body : new String[] { questionBody("   "), "{}", "{\"question\": 5}", "not json", "", "null" }) {
            assertEquals(400, post(body).statusCode(), "body: " + body);
        }
        assertTrue(asked.isEmpty());
    }

    @Test
    void hugeRequest_returns413() throws Exception {
        startAnswering(REPLY);

        assertEquals(413, post(questionBody("a".repeat(WebServer.MAX_ASK_BYTES))).statusCode());
        assertTrue(asked.isEmpty());
    }

    @Test
    void get_returns405() throws Exception {
        startAnswering(REPLY);

        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/ask")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(405, response.statusCode());
    }

    @Test
    void noWorkflowConnected_returns503() throws Exception {
        startWith(null);

        assertEquals(503, post(questionBody("do you ship to Canada?")).statusCode());
    }

    // ---------- which pages may call it ----------

    @Test
    void allowedPage_getsTheCorsHeader_andOtherSitesDont() throws Exception {
        startAnswering(REPLY);

        assertEquals(ALLOWED_ORIGIN, post(questionBody("hi?"), ALLOWED_ORIGIN)
                .headers().firstValue("Access-Control-Allow-Origin").orElse(""));
        assertTrue(post(questionBody("hi?"), "https://evil.example.com")
                .headers().firstValue("Access-Control-Allow-Origin").isEmpty());
    }

    @Test
    void preflight_returns204_withWhatTheBrowserMaySend() throws Exception {
        startAnswering(REPLY);

        HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/ask"))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", ALLOWED_ORIGIN)
                .build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(204, response.statusCode());
        assertEquals(ALLOWED_ORIGIN, response.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
        assertTrue(response.headers().firstValue("Access-Control-Allow-Methods").orElse("").contains("POST"));
        assertTrue(response.headers().firstValue("Access-Control-Allow-Headers").orElse("").contains("Content-Type"));
        assertTrue(asked.isEmpty(), "a preflight never asks the workflow");
    }

    @Test
    void widgetFiles_areServed() throws Exception {
        startAnswering(REPLY);

        for (String file : new String[] { "/chat.js", "/chat.css" }) {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(baseUrl + file)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), file);
        }
    }
}