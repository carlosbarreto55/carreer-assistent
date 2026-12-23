package com.carlos.jobagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class TelegramSummary {
    private static final Path ROOT = Path.of("").toAbsolutePath();
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.ROOT);
    private static final DateTimeFormatter SQLITE_TIMESTAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSxxx", Locale.ROOT);

    private TelegramSummary() {}

    public static String formatDailyMessage(Map<String, List<ObjectNode>> buckets, int hours,
                                            List<ObjectNode> questions) {
        return formatDailyMessage(buckets, hours, questions, Clock.systemUTC());
    }

    static String formatDailyMessage(Map<String, List<ObjectNode>> buckets, int hours,
                                     List<ObjectNode> questions, Clock clock) {
        List<ObjectNode> applied = bucket(buckets, "applied");
        List<ObjectNode> dryRun = bucket(buckets, "dry_run");
        List<ObjectNode> skipped = new ArrayList<>(bucket(buckets, "skipped_gate"));
        skipped.addAll(bucket(buckets, "blocked"));
        List<ObjectNode> unconfirmed = bucket(buckets, "unconfirmed");
        List<ObjectNode> waiting = bucket(buckets, "needs_answer");
        List<ObjectNode> rejected = bucket(buckets, "rejected");
        List<ObjectNode> failed = bucket(buckets, "failed");

        List<ObjectNode> activeList = applied.isEmpty() ? dryRun : applied;
        String modeTag = applied.isEmpty() && !dryRun.isEmpty() ? "DRY RUN" : "PRODUCAO";
        String dateLabel = DATE.format(Instant.now(clock).atZone(ZoneOffset.UTC));

        List<String> lines = new ArrayList<>();
        lines.add("📊 *Resumo Diario de Candidaturas (" + dateLabel + ")* [" + modeTag + "]");
        lines.add("Janela: ultimas " + hours + "h");
        lines.add("");
        lines.add("✅ Aplicadas: *" + applied.size() + "*"
                + (dryRun.isEmpty() ? "" : " (Dry-Run: " + dryRun.size() + ")"));
        lines.add("⏭️ Travadas (CAPTCHA/Login/Codigo): *" + skipped.size() + "*");
        lines.add("❔ Enviadas sem confirmacao: *" + unconfirmed.size() + "*");
        lines.add("✍️ Esperando resposta sua: *" + waiting.size() + "*");
        lines.add("🧹 Rejeitadas no score: *" + rejected.size() + "*");
        lines.add("🌎 Descartadas (sem opcao para o Brasil): *" + bucket(buckets, "dropped").size() + "*");
        lines.add("⚠️ Erros tecnicos: *" + failed.size() + "*");

        if (!activeList.isEmpty()) {
            lines.add("");
            lines.add("*Vagas aplicadas hoje:*");
            int count = Math.min(25, activeList.size());
            for (int i = 0; i < count; i++) {
                ObjectNode job = activeList.get(i);
                String level = "junior".equals(Json.text(job, "detected_level")) ? "JR" : "PL";
                String currency = Json.text(job, "currency_hint");
                if (currency.isEmpty()) currency = Json.text(job, "region_bucket");
                JsonNode score = job.get("llm_score");
                String scoreText = score != null && !score.isNull()
                        ? String.format(Locale.ROOT, "%.1f", score.asDouble()) : "-";
                String company = Json.text(job, "company").replace("*", "").replace("_", "");
                String title = Json.text(job, "title").replace("*", "").replace("_", "");
                lines.add((i + 1) + ". *" + company + "* — " + title + " (" + level + " | "
                        + currency + " | Score " + scoreText + ")");
                lines.add("   " + Json.text(job, "apply_url"));
            }
        } else {
            lines.add("");
            lines.add("Nenhuma candidatura nova enviada hoje.");
        }

        if (!skipped.isEmpty() || !unconfirmed.isEmpty()) {
            lines.add("");
            lines.add("*Para voce conferir:*");
            List<ObjectNode> review = new ArrayList<>(skipped);
            review.addAll(unconfirmed);
            for (ObjectNode job : review.subList(0, Math.min(10, review.size()))) {
                lines.add("- " + plain(job.get("company")) + " — " + plain(job.get("title"))
                        + " (" + plain(job.get("skip_reason")) + ")");
                lines.add("   " + Json.text(job, "apply_url"));
            }
        }
        if (questions != null && !questions.isEmpty()) {
            lines.add("");
            lines.add("*Perguntas que nao sei responder:*");
            for (ObjectNode question : questions.subList(0, Math.min(10, questions.size()))) {
                String label = truncateCodePoints(plain(question.get("label")), 200);
                lines.add("- " + Json.text(question, "question_key") + ": " + label);
            }
        }
        return String.join("\n", lines);
    }

    public static boolean sendTelegramMessage(String text) {
        String token = Env.get("TELEGRAM_BOT_TOKEN").trim();
        String chatId = Env.get("TELEGRAM_CHAT_ID").trim();
        HttpClient client = HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(20)).build();
        URI endpoint = URI.create("https://api.telegram.org/bot" + token + "/sendMessage");
        return sendTelegramMessage(text, token, chatId, client, endpoint);
    }

    static boolean sendTelegramMessage(String text, String token, String chatId,
                                       HttpClient client, URI endpoint) {
        if (token.isBlank() || chatId.isBlank() || token.contains("your_telegram")) {
            System.out.println("[telegram] TELEGRAM_BOT_TOKEN / TELEGRAM_CHAT_ID not configured. Preview:\n");
            System.out.println(text);
            return false;
        }

        ObjectNode payload = Json.obj();
        payload.put("chat_id", chatId);
        payload.put("text", truncateCodePoints(text, 4000));
        payload.put("parse_mode", "Markdown");
        payload.put("disable_web_page_preview", true);
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(java.time.Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                System.out.println("[telegram] Daily summary sent successfully.");
                return true;
            }
            String responseText = response.body();
            System.out.println("[telegram] HTTP " + response.statusCode() + ": "
                    + truncateCodePoints(responseText, 300));
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Telegram request interrupted", e);
        } catch (IOException e) {
            throw new IllegalStateException("Telegram request failed", e);
        }
    }

    public static void main(String[] args) {
        int hours = 24;
        boolean stdoutOnly = false;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--hours") && i + 1 < args.length) hours = Integer.parseInt(args[++i]);
            if (args[i].equals("--stdout-only")) stdoutOnly = true;
        }
        Env.load(ROOT);
        String since = SQLITE_TIMESTAMP.format(Instant.now().minus(hours, ChronoUnit.HOURS).atOffset(ZoneOffset.UTC));
        Map<String, List<ObjectNode>> buckets;
        List<ObjectNode> questions;
        try (JobDB db = new JobDB()) {
            buckets = db.dailySummaryRows(since);
            questions = db.pendingQuestions();
        }
        String message = formatDailyMessage(buckets, hours, questions);
        if (stdoutOnly) System.out.println(message);
        else sendTelegramMessage(message);
    }

    private static List<ObjectNode> bucket(Map<String, List<ObjectNode>> buckets, String key) {
        return buckets.getOrDefault(key, List.of());
    }

    private static String plain(JsonNode value) {
        String text = value == null || value.isNull() ? "None" : value.asText();
        StringBuilder result = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != '*' && c != '_' && c != '`' && c != '[') result.append(c);
        }
        return result.toString();
    }

    private static String truncateCodePoints(String text, int limit) {
        int count = text.codePointCount(0, text.length());
        if (count <= limit) return text;
        return text.substring(0, text.offsetByCodePoints(0, limit));
    }
}
