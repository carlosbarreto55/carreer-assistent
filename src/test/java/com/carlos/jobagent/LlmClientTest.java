package com.carlos.jobagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class LlmClientTest {
    private HttpServer server;
    private String baseUrl;
    private final List<RecordedRequest> requests = new ArrayList<>();
    private final AtomicReference<String> response = new AtomicReference<>("{}");
    private final java.util.concurrent.atomic.AtomicInteger responseStatus = new java.util.concurrent.atomic.AtomicInteger(200);

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void extractsJsonFromCodeFencesAndSurroundingText() {
        ObjectNode fenced = LlmClient.extractJson("```json\n {\"score\": 8.5, \"ok\": true} \n```");
        assertEquals(8.5, fenced.get("score").asDouble());
        assertTrue(fenced.get("ok").asBoolean());

        ObjectNode embedded = LlmClient.extractJson("Result:\n{\"reason\":\"match\"}\nDone");
        assertEquals("match", embedded.get("reason").asText());
        assertThrows(IllegalArgumentException.class, () -> LlmClient.extractJson("not json"));
    }

    @Test
    void scoresJobWithExactRequestAndNormalizedVerdict() throws Exception {
        respondWithContent("""
                {"score":"8.75","should_apply":true,"focus_track":"kotlin_focused",
                 "detected_language":"pt","headline":"Kotlin Engineer","reason":"Boa aderência."}
                """);
        LlmClient client = new LlmClient(baseUrl, "test-key", "session-123");
        ObjectNode job = sampleJob();
        job.put("description", "x".repeat(5000));
        ObjectNode profile = Json.obj();
        profile.putObject("targeting").put("level", "mid");
        ObjectNode resume = sampleResume();

        ObjectNode verdict = client.scoreJobWithLlm(job, profile, resume, "score-model");

        assertEquals(8.75, verdict.get("score").asDouble());
        assertTrue(verdict.get("should_apply").asBoolean());
        assertEquals("kotlin_focused", verdict.get("focus_track").asText());
        assertEquals("pt", verdict.get("detected_language").asText());
        assertEquals("Kotlin Engineer", verdict.get("headline").asText());
        assertEquals("Boa aderência.", verdict.get("reason").asText());

        RecordedRequest request = requests.get(0);
        assertEquals("Bearer test-key", request.headers().get("Authorization"));
        assertEquals("session-123", request.headers().get("x-opencode-session"));
        assertEquals("application/json", request.headers().get("Content-Type"));
        ObjectNode body = Json.parse(request.body());
        assertEquals("score-model", body.get("model").asText());
        assertEquals(0.1, body.get("temperature").asDouble());
        assertEquals("system", body.at("/messages/0/role").asText());
        String systemPrompt = body.at("/messages/0/content").asText();
        assertTrue(systemPrompt.contains("Junior or Mid-level ONLY"));
        assertTrue(systemPrompt.contains("a remote role in ANY country is eligible"));
        assertTrue(systemPrompt.contains("+1.5 score boost"));
        ObjectNode prompt = Json.parse(body.at("/messages/1/content").asText());
        assertEquals("Acme", prompt.at("/job/company").asText());
        assertEquals(4500, prompt.at("/job/description").asText().length());
        assertEquals("General summary", prompt.get("candidate_summary").asText());
        assertEquals("mid", prompt.at("/targeting/level").asText());
        assertEquals("Java", prompt.at("/candidate_skills/languages_and_core/0").asText());
    }

    @Test
    void scoringDefaultsMatchPythonWhenFieldsAreMissing() throws Exception {
        respondWithContent("{}");
        LlmClient client = new LlmClient(baseUrl, "key", "session");

        ObjectNode verdict = client.scoreJobWithLlm(sampleJob(), Json.obj(), sampleResume(), "model");

        assertEquals(0.0, verdict.get("score").asDouble());
        assertFalse(verdict.get("should_apply").asBoolean());
        assertEquals("backend_general", verdict.get("focus_track").asText());
        assertEquals("en", verdict.get("detected_language").asText());
        assertEquals("Default headline", verdict.get("headline").asText());
        assertEquals("", verdict.get("reason").asText());
    }

    @Test
    void answersQuestionsWithExactPromptAndPreservesCheckboxArrays() throws Exception {
        respondWithContent("""
                Before```json
                {"q1":"Yes","q2":["Java","Kotlin"],"q3":7,"q4":true,"q5":null}
                ```After
                """);
        LlmClient client = new LlmClient(baseUrl, "key", "session");
        ObjectNode job = sampleJob();
        job.put("description", "z".repeat(2500));
        ObjectNode profile = Json.obj();
        profile.putObject("application_defaults").put("country", "Brazil");
        ObjectNode resume = sampleResume();
        ArrayNode questions = Json.array();
        questions.addObject().put("id", "q1").put("label", "Authorized?");
        questions.addObject().put("id", "q2").put("type", "checkboxes");

        ObjectNode answers = client.answerCustomFormQuestions(
                job, questions, profile, resume, "apply-model");

        assertEquals("Yes", answers.get("q1").asText());
        assertTrue(answers.get("q2").isArray());
        assertEquals(List.of("Java", "Kotlin"), Json.strings(answers.get("q2")));
        assertEquals("7", answers.get("q3").asText());
        assertEquals("True", answers.get("q4").asText());
        assertEquals("__UNKNOWN__", answers.get("q5").asText());

        ObjectNode body = Json.parse(requests.get(0).body());
        assertEquals("apply-model", body.get("model").asText());
        assertEquals(0.2, body.get("temperature").asDouble());
        String systemPrompt = body.at("/messages/0/content").asText();
        assertTrue(systemPrompt.contains("NEVER mention wanting remote-only work"));
        assertTrue(systemPrompt.contains("'__UNKNOWN__'"));
        assertTrue(systemPrompt.contains("PAST EMPLOYER RULE"));
        assertTrue(systemPrompt.contains("type` 'checkboxes'"));
        ObjectNode prompt = Json.parse(body.at("/messages/1/content").asText());
        assertEquals(2000, prompt.at("/job_context/description_excerpt").asText().length());
        assertEquals("Brazil", prompt.at("/profile/application_defaults/country").asText());
        assertEquals("Default headline", prompt.at("/master_resume/header/default_headline").asText());
        assertEquals("q1", prompt.at("/questions/0/id").asText());
    }

    @Test
    void choosingResumePartsSendsTheMenuAndReturnsTheChoice() throws Exception {
        respondWithContent("{\"bullets\":[\"e0b1\"]}");
        ObjectNode menu = Json.obj();
        menu.putObject("projects").putObject("p0").put("name", "Project");

        ObjectNode choice = new LlmClient(baseUrl, "key", "session")
                .chooseResumeParts(sampleJob(), "d".repeat(13000), menu);

        assertEquals("e0b1", choice.at("/bullets/0").asText());
        ObjectNode body = Json.parse(requests.get(0).body());
        assertTrue(body.at("/messages/0/content").asText().contains("You only select"));
        ObjectNode prompt = Json.parse(body.at("/messages/1/content").asText());
        assertEquals(12000, prompt.at("/job/description").asText().length());
        assertEquals("Project", prompt.at("/resume/projects/p0/name").asText());
    }

    @Test
    void emptyQuestionsDoNotCallTheApi() {
        LlmClient client = new LlmClient(baseUrl, "key", "session");
        ObjectNode answers = client.answerCustomFormQuestions(
                sampleJob(), Json.array(), Json.obj(), sampleResume(), "model");
        assertTrue(answers.isEmpty());
        assertTrue(requests.isEmpty());
    }

    @Test
    void httpErrorsAndMalformedModelResponsesFailWithoutCallingExternalServices() {
        server.removeContext("/v1/chat/completions");
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] bytes = "bad request".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        LlmClient client = new LlmClient(baseUrl, "key", "session");
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> client.scoreJobWithLlm(sampleJob(), Json.obj(), sampleResume(), "model"));
        assertTrue(error.getMessage().contains("400"));
        assertTrue(error.getMessage().contains("bad request"));
    }

    @Test
    void providerProblemsAreToldApartFromBadRequests() {
        LlmClient client = new LlmClient(baseUrl, "key", "session");
        for (int code : new int[]{401, 402, 429, 503}) {
            responseStatus.set(code);
            assertThrows(LlmClient.Unavailable.class, () -> client.scoreJobWithLlm(sampleJob(), Json.obj(), sampleResume(), "model"));
        }
        responseStatus.set(400);
        var error = assertThrows(IllegalStateException.class, () -> client.scoreJobWithLlm(sampleJob(), Json.obj(), sampleResume(), "model"));
        assertFalse(error instanceof LlmClient.Unavailable);
    }

    private void respondWithContent(String content) throws Exception {
        ObjectNode completion = Json.obj();
        completion.putObject("choices").put("ignored", true);
        completion.putArray("choices").addObject()
                .putObject("message").put("content", content);
        response.set(Json.MAPPER.writeValueAsString(completion));
    }

    private void handle(HttpExchange exchange) throws IOException {
        String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Map<String, String> headers = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        exchange.getRequestHeaders().forEach((key, values) -> headers.put(key, values.get(0)));
        requests.add(new RecordedRequest(requestBody, headers));
        byte[] bytes = response.get().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(responseStatus.get(), bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static ObjectNode sampleJob() {
        ObjectNode job = Json.obj();
        job.put("company", "Acme");
        job.put("title", "Backend Engineer");
        job.put("location", "Remote");
        job.put("ats_type", "greenhouse");
        job.put("detected_level", "mid");
        job.put("region_bucket", "international");
        job.put("currency_hint", "USD");
        job.put("description", "Description");
        return job;
    }

    private static ObjectNode sampleResume() {
        ObjectNode resume = Json.obj();
        resume.putObject("header").put("default_headline", "Default headline");
        resume.putObject("summaries").put("backend_general", "General summary");
        resume.putObject("skills").putArray("languages_and_core").add("Java");
        return resume;
    }

    private record RecordedRequest(String body, Map<String, String> headers) {
        @Override
        public String toString() {
            return body;
        }
    }
}
