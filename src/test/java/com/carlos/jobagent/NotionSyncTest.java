package com.carlos.jobagent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class NotionSyncTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-22T23:30:00Z"), ZoneOffset.UTC);
    private HttpServer server;
    private URI apiBase;
    private HttpClient http;
    private final List<RecordedRequest> requests = new ArrayList<>();
    private final AtomicInteger responseStatus = new AtomicInteger(200);
    private volatile String responseBody = "{\"id\":\"page-123\"}";

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/", this::handle);
        server.start();
        apiBase = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
        http = HttpClient.newHttpClient();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void createsNotionPageWithMappedPropertiesAndTruncation() {
        ObjectNode job = sampleJob();
        job.put("company", "C".repeat(110));
        job.put("title", "T".repeat(190));
        job.put("detected_level", "junior");
        job.put("region_bucket", "international");
        job.put("currency_hint", "USD");
        responseStatus.set(201);

        String pageId = NotionSync.logJobToNotion(http, apiBase, "secret", "database-id",
                job, "ready", 8.86, CLOCK);

        assertEquals("page-123", pageId);
        assertEquals(1, requests.size());
        RecordedRequest request = requests.get(0);
        assertEquals("POST", request.method());
        assertEquals("Bearer secret", request.headers().get("Authorization"));
        assertEquals("2022-06-28", request.headers().get("Notion-Version"));
        assertEquals("application/json", request.headers().get("Content-Type"));
        ObjectNode body = Json.parse(request.body());
        assertEquals("database-id", body.at("/parent/database_id").asText());
        assertEquals("Pronta para enviar", body.at("/properties/Status/select/name").asText());
        assertEquals("JR", body.at("/properties/Nivel/select/name").asText());
        assertEquals("international / USD", body.at("/properties/Regiao~1Moeda/rich_text/0/text/content").asText());
        assertEquals("greenhouse", body.at("/properties/ATS/select/name").asText());
        assertEquals("2026-12-22", body.at("/properties/Data/date/start").asText());
        assertEquals(8.9, body.at("/properties/Score/number").asDouble());
        assertEquals(180, body.at("/properties/Titulo da Vaga/title/0/text/content").asText().length());
        assertEquals(100, body.at("/properties/Empresa/rich_text/0/text/content").asText().length());
    }

    @Test
    void omitsNullScoreAndUsesFallbackLabelsAndRegion() {
        ObjectNode job = sampleJob();
        job.putNull("currency_hint");

        String pageId = NotionSync.logJobToNotion(http, apiBase, "secret", "db",
                job, "custom_status", null, CLOCK);

        assertEquals("page-123", pageId);
        ObjectNode properties = (ObjectNode) Json.parse(requests.get(0).body()).get("properties");
        assertFalse(properties.has("Score"));
        assertEquals("custom_status", properties.at("/Status/select/name").asText());
        assertEquals("PL", properties.at("/Nivel/select/name").asText());
        assertEquals("global / N/A", properties.at("/Regiao~1Moeda/rich_text/0/text/content").asText());
    }

    @Test
    void unconfiguredLoggingAndUpdatingNeverMakeRequests() {
        ObjectNode job = sampleJob();
        assertNull(NotionSync.logJobToNotion(http, apiBase, "", "db", job, "ready", 1.0, CLOCK));
        assertNull(NotionSync.logJobToNotion(http, apiBase, "ntn_your_token", "db", job, "ready", 1.0, CLOCK));
        assertNull(NotionSync.logJobToNotion(http, apiBase, "secret", "", job, "ready", 1.0, CLOCK));
        assertFalse(NotionSync.updateJobStatus(http, apiBase, "", job, "applied", CLOCK));
        assertFalse(NotionSync.updateJobStatus(http, apiBase, "secret", job, "applied", CLOCK));
        assertTrue(requests.isEmpty());
    }

    @Test
    void updatesStatusAndAppliedDateOnExistingPage() {
        ObjectNode job = sampleJob();
        job.put("notion_page_id", "page-abc");

        boolean updated = NotionSync.updateJobStatus(http, apiBase, "secret", job, "applied", CLOCK);

        assertTrue(updated);
        RecordedRequest request = requests.get(0);
        assertEquals("PATCH", request.method());
        assertEquals("/v1/pages/page-abc", request.path());
        assertEquals("Bearer secret", request.headers().get("Authorization"));
        assertEquals("2022-06-28", request.headers().get("Notion-Version"));
        ObjectNode body = Json.parse(request.body());
        assertEquals("Apliquei", body.at("/properties/Status/select/name").asText());
        assertEquals("2026-12-22", body.at("/properties/Data/date/start").asText());

        NotionSync.updateJobStatus(http, apiBase, "secret", job, "blocked", CLOCK);
        ObjectNode second = Json.parse(requests.get(1).body());
        assertEquals("Travada", second.at("/properties/Status/select/name").asText());
        assertFalse(second.at("/properties").has("Data"));
    }

    @Test
    void nonSuccessStatusesReturnNullOrFalse() {
        responseStatus.set(400);
        responseBody = "bad notion request";
        ObjectNode job = sampleJob();
        job.put("notion_page_id", "page-abc");

        assertNull(NotionSync.logJobToNotion(http, apiBase, "secret", "db", job, "ready", 1.0, CLOCK));
        assertFalse(NotionSync.updateJobStatus(http, apiBase, "secret", job, "applied", CLOCK));
        assertEquals(2, requests.size());
    }

    private NotionSync.PageState stateFor(String json) {
        responseBody = json;
        ObjectNode job = sampleJob().put("notion_page_id", "page-abc");
        return NotionSync.readPage(http, apiBase, "secret", job).state();
    }

    @Test
    void readsWhatTheUserDidWithThePage() {
        assertEquals(NotionSync.PageState.OPEN, stateFor("{\"properties\":{\"Status\":{\"select\":{\"name\":\"Nao aplicada\"}}}}"));
        assertEquals(NotionSync.PageState.OPEN, stateFor("{\"properties\":{\"Status\":{\"select\":null}}}"));
        assertEquals(NotionSync.PageState.APPLIED, stateFor("{\"properties\":{\"Status\":{\"select\":{\"name\":\"Apliquei\"}}}}"));
        assertEquals(NotionSync.PageState.REMOVED, stateFor("{\"properties\":{\"Status\":{\"select\":{\"name\":\"Descartada\"}}}}"));
        assertEquals(NotionSync.PageState.REMOVED, stateFor("{\"in_trash\":true}"));
        assertEquals("GET", requests.get(0).method());
        responseStatus.set(503);
        assertEquals(NotionSync.PageState.UNKNOWN, stateFor("{}"));
    }

    @Test
    void jobsWithoutNotionAreOpenAndMakeNoRequests() {
        assertEquals(NotionSync.PageState.OPEN, NotionSync.readPage(http, apiBase, "secret", sampleJob()).state());
        assertEquals(NotionSync.PageState.OPEN, NotionSync.readPage(http, apiBase, "", sampleJob().put("notion_page_id", "p")).state());
        assertTrue(requests.isEmpty());
    }

    @Test
    void attachesResumeInFourSteps(@TempDir Path dir) throws IOException {
        Path pdf = Files.writeString(dir.resolve("Ana_Teste_1.pdf"), "%PDF-1.4 test");
        responseBody = "{\"id\":\"upload-1\"}";
        ObjectNode job = sampleJob().put("notion_page_id", "page-abc");

        assertTrue(NotionSync.attachResume(http, apiBase, "secret", "db-1", job, pdf));

        assertEquals(List.of("PATCH /v1/databases/db-1", "POST /v1/file_uploads", "POST /v1/file_uploads/upload-1/send",
                "PATCH /v1/pages/page-abc"), requests.stream().map(r -> r.method() + " " + r.path()).toList());
        assertTrue(Json.parse(requests.get(0).body()).at("/properties/Curriculo/files").isObject());
        assertTrue(requests.get(2).headers().get("Content-Type").startsWith("multipart/form-data; boundary="));
        assertTrue(requests.get(2).body().contains("name=\"file\"; filename=\"Ana_Teste_1.pdf\""));
        assertTrue(requests.get(2).body().contains("%PDF-1.4 test"));
        assertEquals("upload-1", Json.parse(requests.get(3).body()).at("/properties/Curriculo/files/0/file_upload/id").asText());

        responseStatus.set(400);
        assertFalse(NotionSync.attachResume(http, apiBase, "secret", "db-1", job, pdf));
        assertEquals(5, requests.size());
    }

    private void handle(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Map<String, String> headers = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        exchange.getRequestHeaders().forEach((key, values) -> headers.put(key, values.get(0)));
        requests.add(new RecordedRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), body, headers));
        byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(responseStatus.get(), bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static ObjectNode sampleJob() {
        ObjectNode job = Json.obj();
        job.put("company", "Acme");
        job.put("title", "Backend Engineer");
        job.put("ats_type", "greenhouse");
        job.put("apply_url", "https://example.com/jobs/1");
        job.put("detected_level", "mid");
        return job;
    }

    private record RecordedRequest(String method, String path, String body, Map<String, String> headers) {}
}
