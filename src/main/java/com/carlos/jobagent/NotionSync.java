package com.carlos.jobagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.Duration;
import java.util.Map;

public final class NotionSync {
    public static final String NOTION_VERSION = "2022-06-28";

    private static final Map<String, String> STATUS_LABELS = Map.of(
            "applied", "Apliquei",
            "dry_run", "Dry Run",
            "skipped_gate", "Pulada (Gate)",
            "failed", "Erro",
            "ready", "Pronta para enviar",
            "blocked", "Travada",
            "needs_answer", "Pergunta pendente",
            "dropped", "Descartada",
            "unconfirmed", "Sem confirmacao",
            "not_applied", "Nao aplicada");
    private static final Map<String, String> LEVEL_LABELS = Map.of("junior", "JR", "mid", "PL");

    private static final String RESUME_COLUMN = "Curriculo";
    private static final URI API_BASE = URI.create("https://api.notion.com/v1");

    /** What the user did with the row. UNKNOWN means Notion could not tell, so the job must wait. */
    public enum PageState { OPEN, APPLIED, REMOVED, UNKNOWN }
    public record Page(PageState state, boolean hasResume) {}

    private NotionSync() {}

    static boolean isConfigured(String apiKey) { return !apiKey.isEmpty() && !apiKey.startsWith("ntn_your_"); }

    public static Page readPage(ObjectNode job) {
        return readPage(HttpClient.newHttpClient(), API_BASE, Env.get("NOTION_API_KEY"), job);
    }

    static Page readPage(HttpClient http, URI apiBase, String apiKey, ObjectNode job) {
        String pageId = Json.text(job, "notion_page_id");
        if (!isConfigured(apiKey) || pageId.isEmpty()) return new Page(PageState.OPEN, false);
        JsonNode page = send(http, request(apiBase, "/pages/" + pageId, apiKey).timeout(Duration.ofSeconds(8)).GET());
        if (page == null) return new Page(PageState.UNKNOWN, false);
        boolean removed = Json.bool(page, "in_trash", false) || Json.bool(page, "archived", false)
                || Json.bool(page, "is_archived", false);
        String status = page.at("/properties/Status/select/name").asText();
        PageState state = PageState.OPEN;
        if (status.equals(STATUS_LABELS.get("applied"))) state = PageState.APPLIED;
        else if (removed || status.equals(STATUS_LABELS.get("dropped"))) state = PageState.REMOVED;
        return new Page(state, !page.at("/properties/" + RESUME_COLUMN + "/files").isEmpty());
    }

    public static boolean attachResume(ObjectNode job, Path pdf) {
        return attachResume(HttpClient.newHttpClient(), API_BASE, Env.get("NOTION_API_KEY"),
                Env.get("NOTION_DATABASE_ID"), job, pdf);
    }

    static boolean attachResume(HttpClient http, URI apiBase, String apiKey, String databaseId, ObjectNode job, Path pdf) {
        String pageId = Json.text(job, "notion_page_id");
        if (!isConfigured(apiKey) || pageId.isEmpty() || !Files.isRegularFile(pdf)) return false;
        String fileName = pdf.getFileName().toString();
        byte[] content;
        try { content = Files.readAllBytes(pdf); }
        catch (IOException e) {
            System.err.println("[notion] cannot read resume: " + e);
            return false;
        }

        // Creates the column when it is missing; Notion keeps an existing one as it is.
        ObjectNode column = Json.obj();
        column.putObject("properties").putObject(RESUME_COLUMN).putObject("files");
        if (send(http, json(request(apiBase, "/databases/" + databaseId, apiKey), "PATCH", column)) == null) return false;

        ObjectNode upload = Json.obj().put("filename", fileName).put("content_type", "application/pdf");
        JsonNode created = send(http, json(request(apiBase, "/file_uploads", apiKey), "POST", upload));
        if (created == null) return false;
        String uploadId = created.path("id").asText();
        Multipart form = Multipart.pdf(Map.of(), "file", fileName, content);
        if (send(http, request(apiBase, "/file_uploads/" + uploadId + "/send", apiKey)
                .header("Content-Type", form.contentType()).POST(form.body())) == null) return false;

        ObjectNode body = Json.obj();
        ObjectNode file = body.putObject("properties").putObject(RESUME_COLUMN).putArray("files").addObject();
        file.put("type", "file_upload").put("name", fileName).putObject("file_upload").put("id", uploadId);
        return send(http, json(request(apiBase, "/pages/" + pageId, apiKey), "PATCH", body)) != null;
    }

    private static HttpRequest.Builder request(URI apiBase, String path, String apiKey) {
        return HttpRequest.newBuilder(endpoint(apiBase, path)).timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + apiKey)
                .header("Notion-Version", NOTION_VERSION);
    }

    private static HttpRequest.Builder json(HttpRequest.Builder request, String method, ObjectNode body) {
        return request.header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(write(body)));
    }

    /** Returns the response body, or null after logging any failure. */
    private static JsonNode send(HttpClient http, HttpRequest.Builder request) {
        try {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200 || response.statusCode() == 201) return Json.MAPPER.readTree(response.body());
            System.err.println("[notion] HTTP " + response.statusCode() + ": " + truncate(response.body(), 300));
        } catch (IOException e) {
            System.err.println("[notion] request failed: " + e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return null;
    }

    public static String logJobToNotion(ObjectNode job, String status) {
        return logJobToNotion(job, status, null);
    }

    public static String logJobToNotion(ObjectNode job, String status, Double score) {
        return logJobToNotion(HttpClient.newHttpClient(), API_BASE,
                Env.get("NOTION_API_KEY"), Env.get("NOTION_DATABASE_ID"), job, status, score, Clock.systemUTC());
    }

    static String logJobToNotion(HttpClient http, URI apiBase, String apiKey, String databaseId,
                                 ObjectNode job, String status, Double score, Clock clock) {
        if (!isConfigured(apiKey) || databaseId.isEmpty()) return null;

        String statusName = STATUS_LABELS.getOrDefault(status, status);
        String detectedLevel = job.has("detected_level") ? pythonString(job.get("detected_level")) : "mid";
        String levelName = LEVEL_LABELS.getOrDefault(detectedLevel, "PL");
        String region = job.has("region_bucket") ? pythonString(job.get("region_bucket")) : "global";
        JsonNode currencyNode = job.get("currency_hint");
        String currency = currencyNode == null || currencyNode.isNull() || currencyNode.asText().isEmpty()
                ? "N/A" : pythonString(currencyNode);
        String regionString = region + " / " + currency;
        String today = LocalDate.now(clock.withZone(ZoneOffset.UTC)).toString();

        ObjectNode properties = Json.obj();
        properties.putObject("Titulo da Vaga").putArray("title").addObject()
                .putObject("text").put("content", truncate(requiredText(job, "company") + " — "
                        + requiredText(job, "title"), 180));
        properties.putObject("Status").putObject("select").put("name", statusName);
        properties.putObject("Empresa").putArray("rich_text").addObject()
                .putObject("text").put("content", truncate(requiredText(job, "company"), 100));
        properties.putObject("Nivel").putObject("select").put("name", levelName);
        properties.putObject("Regiao/Moeda").putArray("rich_text").addObject()
                .putObject("text").put("content", truncate(regionString, 80));
        properties.putObject("ATS").putObject("select").put("name", truncate(
                job.has("ats_type") ? pythonString(job.get("ats_type")) : "external", 50));
        if (!job.has("apply_url")) throw new IllegalArgumentException("Missing job field: apply_url");
        properties.putObject("Link da Vaga").set("url", job.get("apply_url"));
        properties.putObject("Data").putObject("date").put("start", today);
        if (score != null) {
            double rounded = BigDecimal.valueOf(score).setScale(1, RoundingMode.HALF_EVEN).doubleValue();
            properties.putObject("Score").put("number", rounded);
        }

        ObjectNode body = Json.obj();
        body.putObject("parent").put("database_id", databaseId);
        body.set("properties", properties);
        JsonNode page = send(http, json(request(apiBase, "/pages", apiKey), "POST", body));
        return page == null || !page.hasNonNull("id") ? null : page.get("id").asText();
    }

    public static boolean updateJobStatus(ObjectNode job, String status) {
        return updateJobStatus(HttpClient.newHttpClient(), API_BASE,
                Env.get("NOTION_API_KEY"), job, status, Clock.systemUTC());
    }

    static boolean updateJobStatus(HttpClient http, URI apiBase, String apiKey,
                                   ObjectNode job, String status, Clock clock) {
        JsonNode pageIdNode = job.get("notion_page_id");
        String pageId = pageIdNode == null || pageIdNode.isNull() ? "" : pageIdNode.asText();
        if (apiKey.isEmpty() || pageId.isEmpty()) return false;

        ObjectNode properties = Json.obj();
        properties.putObject("Status").putObject("select")
                .put("name", STATUS_LABELS.getOrDefault(status, status));
        if (status.equals("applied")) {
            properties.putObject("Data").putObject("date")
                    .put("start", LocalDate.now(clock.withZone(ZoneOffset.UTC)).toString());
        }
        ObjectNode body = Json.obj();
        body.set("properties", properties);
        return send(http, json(request(apiBase, "/pages/" + pageId, apiKey), "PATCH", body)) != null;
    }

    private static URI endpoint(URI apiBase, String path) {
        return URI.create(apiBase.toString().replaceAll("/+$", "") + path);
    }

    private static String requiredText(ObjectNode job, String key) {
        if (!job.has(key)) throw new IllegalArgumentException("Missing job field: " + key);
        return pythonString(job.get(key));
    }

    private static String pythonString(JsonNode value) {
        if (value == null || value.isNull()) return "None";
        if (value.isBoolean()) return value.asBoolean() ? "True" : "False";
        if (value.isValueNode()) return value.asText();
        return value.toString();
    }

    private static String truncate(String value, int maxCodePoints) {
        int count = value.codePointCount(0, value.length());
        if (count <= maxCodePoints) return value;
        return value.substring(0, value.offsetByCodePoints(0, maxCodePoints));
    }

    private static String write(JsonNode value) {
        try {
            return Json.MAPPER.writeValueAsString(value);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
