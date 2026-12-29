package com.carlos.jobagent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class TelegramSummaryTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-22T23:00:00Z"), ZoneOffset.UTC);
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void formatsAppliedSummaryWithCountsDetailsAndQuestions() {
        ObjectNode applied = job("Acme_*", "Java_Backend*", "junior", "USD", "international", 8.76,
                "https://boards.greenhouse.io/acme/1");
        ObjectNode dryRun = job("Dry", "Kotlin Backend", "mid", "", "brazil", 7.0,
                "https://jobs.lever.co/dry/1");
        ObjectNode blocked = job("Blocked_*", "Needs_[Captcha]`", "mid", "", "international", null,
                "https://jobs.ashbyhq.com/blocked/1");
        blocked.put("skip_reason", "captcha_*[`");
        ObjectNode unconfirmed = job("Maybe", "Backend", "mid", "", "international", null,
                "https://apply.workable.com/maybe/1");
        unconfirmed.put("skip_reason", "timeout");

        Map<String, List<ObjectNode>> buckets = new HashMap<>();
        buckets.put("applied", List.of(applied));
        buckets.put("dry_run", List.of(dryRun));
        buckets.put("blocked", List.of(blocked));
        buckets.put("skipped_gate", List.of());
        buckets.put("unconfirmed", List.of(unconfirmed));
        buckets.put("needs_answer", List.of(job("Wait", "Backend", "mid", "", "", null, "https://example.com/w")));
        buckets.put("rejected", List.of(job("No", "Backend", "mid", "", "", null, "https://example.com/r")));
        buckets.put("dropped", List.of(job("Drop", "Backend", "mid", "", "", null, "https://example.com/d")));
        buckets.put("failed", List.of(job("Fail", "Backend", "mid", "", "", null, "https://example.com/f")));
        ObjectNode question = Json.obj().put("question_key", "visa").put("label", "Need_*[` sponsorship? " + "x".repeat(220));

        String message = TelegramSummary.formatDailyMessage(buckets, 24, List.of(question), CLOCK);

        assertTrue(message.startsWith("📊 *Resumo Diario de Candidaturas (22/12/2026)* [PRODUCAO]\nJanela: ultimas 24h"));
        assertTrue(message.contains("✅ Aplicadas: *1* (Dry-Run: 1)"));
        assertTrue(message.contains("⏭️ Travadas (CAPTCHA/Login/Codigo): *1*"));
        assertTrue(message.contains("❔ Enviadas sem confirmacao: *1*"));
        assertTrue(message.contains("✍️ Esperando resposta sua: *1*"));
        assertTrue(message.contains("🧹 Rejeitadas no score: *1*"));
        assertTrue(message.contains("🌎 Descartadas (sem opcao para o Brasil): *1*"));
        assertTrue(message.contains("⚠️ Erros tecnicos: *1*"));
        assertTrue(message.contains("1. *Acme* — JavaBackend (JR | USD | Score 8.8)\n   https://boards.greenhouse.io/acme/1"));
        assertFalse(message.contains("Dry — Kotlin Backend"));
        assertTrue(message.contains("- Blocked — NeedsCaptcha] (captcha)\n   https://jobs.ashbyhq.com/blocked/1"), message);
        assertTrue(message.contains("- Maybe — Backend (timeout)"));
        assertTrue(message.contains("*Perguntas que nao sei responder:*\n- visa: Need sponsorship? " + "x".repeat(182)));
        assertFalse(message.lines().anyMatch(line -> line.startsWith("- visa:") && line.length() > 208));
    }

    @Test
    void usesDryRunListWhenThereAreNoConfirmedApplications() {
        ObjectNode dryRun = job("Acme", "Backend Engineer II", "mid", "", "brazil", null,
                "https://jobs.lever.co/acme/1");
        String message = TelegramSummary.formatDailyMessage(Map.of("dry_run", List.of(dryRun)), 12, List.of(), CLOCK);

        assertTrue(message.contains("[DRY RUN]"));
        assertTrue(message.contains("Janela: ultimas 12h"));
        assertTrue(message.contains("✅ Aplicadas: *0* (Dry-Run: 1)"));
        assertTrue(message.contains("1. *Acme* — Backend Engineer II (PL | brazil | Score -)"));
        assertFalse(message.contains("Nenhuma candidatura nova enviada hoje."));
    }

    @Test
    void emptySummaryOmitsOptionalSections() {
        String message = TelegramSummary.formatDailyMessage(Map.of(), 24, null, CLOCK);
        assertTrue(message.contains("✅ Aplicadas: *0*"));
        assertTrue(message.contains("Nenhuma candidatura nova enviada hoje."));
        assertFalse(message.contains("Para voce conferir"));
        assertFalse(message.contains("Perguntas que nao sei responder"));
    }

    @Test
    void sendsTruncatedTelegramJsonAndReportsHttpResult() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        AtomicReference<String> contentType = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/botTOKEN/sendMessage", exchange -> {
            contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/botTOKEN/sendMessage");
        String text = "x".repeat(4100);

        assertTrue(TelegramSummary.sendTelegramMessage(text, "TOKEN", "chat-1", HttpClient.newHttpClient(), endpoint));
        assertEquals("application/json", contentType.get());
        ObjectNode payload = Json.parse(requestBody.get());
        assertEquals("chat-1", payload.get("chat_id").asText());
        assertEquals(4000, payload.get("text").asText().length());
        assertEquals("Markdown", payload.get("parse_mode").asText());
        assertTrue(payload.get("disable_web_page_preview").asBoolean());
    }

    @Test
    void retriesAsPlainTextWhenTelegramRejectsMarkdown() throws Exception {
        List<String> bodies = new java.util.concurrent.CopyOnWriteArrayList<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(bodies.get(bodies.size() - 1).contains("parse_mode") ? 400 : 200, -1);
            exchange.close();
        });
        server.start();
        URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        assertTrue(TelegramSummary.sendTelegramMessage("https://x/?gh_jid=1", "TOKEN", "1", HttpClient.newHttpClient(), endpoint));
        assertEquals(2, bodies.size());
    }

    @Test
    void rejectsMissingOrPlaceholderCredentialsWithoutHttp() {
        HttpClient client = HttpClient.newHttpClient();
        URI unused = URI.create("http://127.0.0.1:1/unused");
        assertFalse(TelegramSummary.sendTelegramMessage("preview", "", "chat", client, unused));
        assertFalse(TelegramSummary.sendTelegramMessage("preview", "your_telegram_bot_token", "chat", client, unused));
        assertFalse(TelegramSummary.sendTelegramMessage("preview", "token", "", client, unused));
    }

    private static ObjectNode job(String company, String title, String level, String currency,
                                  String region, Double score, String url) {
        ObjectNode job = Json.obj();
        job.put("company", company);
        job.put("title", title);
        job.put("detected_level", level);
        job.put("currency_hint", currency);
        job.put("region_bucket", region);
        if (score == null) job.putNull("llm_score"); else job.put("llm_score", score);
        job.put("apply_url", url);
        job.put("skip_reason", "");
        return job;
    }
}
