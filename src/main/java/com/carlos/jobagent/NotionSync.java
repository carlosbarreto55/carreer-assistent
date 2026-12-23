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
            "unconfirmed", "Sem confirmacao");
    private static final Map<String, String> LEVEL_LABELS = Map.of("junior", "JR", "mid", "PL");

    private NotionSync() {}

    public static String logJobToNotion(ObjectNode job, String status) {
        return logJobToNotion(job, status, null);
    }

    public static String logJobToNotion(ObjectNode job, String status, Double score) {
        return logJobToNotion(HttpClient.newHttpClient(), URI.create("https://api.notion.com/v1"),
                Env.get("NOTION_API_KEY"), Env.get("NOTION_DATABASE_ID"), job, status, score, Clock.systemUTC());
    }

    static String logJobToNotion(HttpClient http, URI apiBase, String apiKey, String databaseId,
                                 ObjectNode job, String status, Double score, Clock clock) {
        if (apiKey.isEmpty() || databaseId.isEmpty() || apiKey.startsWith("ntn_your_")) return null;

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
        HttpRequest request = HttpRequest.newBuilder(endpoint(apiBase, "/pages"))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + apiKey)
                .header("Notion-Version", NOTION_VERSION)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(write(body)))
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200 || response.statusCode() == 201) {
                JsonNode id = Json.MAPPER.readTree(response.body()).get("id");
                return id == null || id.isNull() ? null : id.asText();
            }
            System.err.println("[notion] HTTP " + response.statusCode() + ": " + truncate(response.body(), 300));
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            System.err.println("[notion] failed to log page: " + e);
        }
        return null;
    }

    public static boolean updateJobStatus(ObjectNode job, String status) {
        return updateJobStatus(HttpClient.newHttpClient(), URI.create("https://api.notion.com/v1"),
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
        HttpRequest request = HttpRequest.newBuilder(endpoint(apiBase, "/pages/" + pageId))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + apiKey)
                .header("Notion-Version", NOTION_VERSION)
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(write(body)))
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) return true;
            System.err.println("[notion] HTTP " + response.statusCode() + ": " + truncate(response.body(), 300));
        } catch (IOException e) {
            System.err.println("[notion] failed to update page: " + e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("[notion] failed to update page: " + e);
        }
        return false;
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
