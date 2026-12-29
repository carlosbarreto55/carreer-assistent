package com.carlos.jobagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** One private chat with the bot owner. Everything from any other chat is ignored. */
public final class Telegram {
    private final HttpClient http;
    private final URI base;
    private final String token;
    private final String chatId;

    Telegram(HttpClient http, URI apiBase, String token, String chatId) {
        this.http = http;
        this.base = URI.create(apiBase + "/bot" + token);
        this.token = token;
        this.chatId = chatId;
    }

    /** Returns null when the bot is not configured. */
    public static Telegram fromEnv() {
        String token = Env.get("TELEGRAM_BOT_TOKEN");
        String chatId = Env.get("TELEGRAM_CHAT_ID");
        if (token.isEmpty() || token.contains("your_telegram") || chatId.isEmpty() || chatId.contains("your_telegram")) return null;
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
        return new Telegram(http, URI.create("https://api.telegram.org"), token, chatId);
    }

    public boolean sendSummary(String markdown) {
        try {
            return TelegramSummary.sendTelegramMessage(markdown, token, chatId, http, URI.create(base + "/sendMessage"));
        } catch (IllegalStateException e) {
            System.err.println("[telegram] " + e.getMessage());
            return false;
        }
    }

    public boolean send(String text) {
        ObjectNode body = Json.obj().put("chat_id", chatId).put("text", text.length() <= 4000 ? text : text.substring(0, 4000))
                .put("disable_web_page_preview", true);
        return call(request("/sendMessage", 20).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))) != null;
    }

    public boolean sendPdf(Path pdf, String caption) {
        try {
            Multipart form = Multipart.pdf(Map.of("chat_id", chatId, "caption", caption), "document",
                    pdf.getFileName().toString(), Files.readAllBytes(pdf));
            return call(request("/sendDocument", 60).header("Content-Type", form.contentType()).POST(form.body())) != null;
        } catch (IOException e) {
            System.err.println("[telegram] cannot read resume: " + e);
            return false;
        }
    }

    /** Waits up to {@code seconds} for updates after the offset. Returns null on failure. */
    public JsonNode updates(long offset, int seconds) {
        return call(request("/getUpdates?allowed_updates=%5B%22message%22%5D&timeout=" + seconds + "&offset=" + offset, seconds + 15).GET());
    }

    /** Text messages the owner sent in the private chat with the bot. */
    List<JsonNode> ownerMessages(JsonNode updates) {
        List<JsonNode> messages = new ArrayList<>();
        for (JsonNode update : updates) {
            JsonNode message = update.path("message");
            boolean fromOwner = message.at("/chat/type").asText().equals("private")
                    && message.at("/chat/id").asText().equals(chatId) && message.at("/from/id").asText().equals(chatId);
            if (fromOwner && message.hasNonNull("text")) messages.add(message);
        }
        return messages;
    }

    private HttpRequest.Builder request(String path, int seconds) {
        return HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(seconds));
    }

    /** Returns "result", or null after logging any failure. The URL is never logged: it contains the token. */
    private JsonNode call(HttpRequest.Builder request) {
        try {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode reply = Json.MAPPER.readTree(response.body());
            if (response.statusCode() == 200 && reply.path("ok").asBoolean()) return reply.path("result");
            System.err.println("[telegram] HTTP " + response.statusCode() + ": " + reply.path("description").asText());
        } catch (IOException e) {
            System.err.println("[telegram] request failed: " + e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return null;
    }
}
