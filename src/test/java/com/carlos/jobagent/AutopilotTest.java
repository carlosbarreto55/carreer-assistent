package com.carlos.jobagent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** The server side as a whole: schedule, phone commands and daily summary, against a fake Telegram. */
class AutopilotTest {
    private record Request(String path, String body) {}

    @TempDir Path dir;
    private final List<Request> sent = new CopyOnWriteArrayList<>();
    private volatile String updates = "[]";
    private volatile int status = 200;
    private HttpServer server;
    private Telegram telegram;
    private JobDB db;

    @BeforeEach void start() throws Exception {
        db = new JobDB(dir.resolve("jobs.db"));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/botTOKEN/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String path = exchange.getRequestURI().getPath().replace("/botTOKEN/", "");
            sent.add(new Request(path, body));
            byte[] reply = ("{\"ok\":true,\"result\":" + (path.equals("getUpdates") ? updates : "{}") + "}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
        telegram = new Telegram(HttpClient.newHttpClient(), URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "TOKEN", "42");
    }

    @AfterEach void stop() { server.stop(0); db.close(); }

    private String addReady(String title) throws Exception {
        String url = "https://example.com/" + title;
        db.upsertNewJob(Json.obj().put("source", "test").put("ats_type", "lever").put("company", "Acme").put("title", title)
                .put("apply_url", url).put("detected_level", "junior").put("currency_hint", "USD"));
        String uid = JobDB.makeJobUid("lever", "Acme", url, title);
        Path pdf = Files.writeString(dir.resolve("Ana_Teste_" + title + ".pdf"), "%PDF-1.4 " + title);
        db.updateJobResult(uid, Json.obj().put("status", "ready").put("llm_score", 9).put("resume_pdf_path", pdf.toString()));
        return uid;
    }

    private static ObjectNode message(long chat, String type, String text, String repliedText) {
        ObjectNode message = Json.obj().put("text", text);
        message.putObject("chat").put("id", chat).put("type", type);
        message.putObject("from").put("id", chat);
        if (repliedText != null) {
            ObjectNode original = message.putObject("reply_to_message").put("text", repliedText);
            original.putObject("from").put("is_bot", true);
        }
        return message;
    }

    private String ask(String text, String repliedText) {
        return String.join("\n---\n", TelegramCommands.handle(message(42, "private", text, repliedText), db));
    }

    @Test void tasksRunOnSchedule() {
        ZonedDateTime evening = ZonedDateTime.parse("2026-12-29T21:05:00-04:00[America/Manaus]");
        assertFalse(Autopilot.Task.SUMMARY.isDue("", evening.minusMinutes(10)));
        assertTrue(Autopilot.Task.SUMMARY.isDue("2026-12-28", evening));
        assertTrue(Autopilot.Task.SUMMARY.isDue("2026-12-28", evening.plusHours(2)), "late start still reports");
        assertFalse(Autopilot.Task.SUMMARY.isDue("2026-12-29", evening));
        assertTrue(Autopilot.Task.PREPARE.isDue("", evening));
        assertFalse(Autopilot.Task.PREPARE.isDue(evening.minusHours(2).toInstant().toString(), evening));
        assertTrue(Autopilot.Task.PREPARE.isDue(evening.minusHours(3).toInstant().toString(), evening));
    }

    @Test void queueNeverGrowsBeyondOneDay() {
        assertEquals(8, Autopilot.prepareBatch(0, 15));
        assertEquals(3, Autopilot.prepareBatch(12, 15));
        assertEquals(0, Autopilot.prepareBatch(20, 15));
    }

    @Test void onlyTheOwnerIsObeyed() {
        updates = "[" + String.join(",",
                Json.obj().put("update_id", 7).set("message", message(99, "private", "/pausar", null)).toString(),
                Json.obj().put("update_id", 8).set("message", message(42, "group", "/pausar", null)).toString()) + "]";
        assertTrue(Autopilot.answerPhone(telegram, db, 0));
        assertFalse(QueueBridge.isPaused(db));
        assertEquals("9", db.getSetting("telegram_offset"));
        assertEquals(1, sent.size(), "strangers get no reply");

        updates = "[" + Json.obj().put("update_id", 9).set("message", message(42, "private", "/pausar", null)) + "]";
        Autopilot.answerPhone(telegram, db, 0);
        assertTrue(QueueBridge.isPaused(db));
        assertTrue(ask("/status", null).startsWith("PAUSADO\nNa fila: 0"));
        ask("/continuar", null);
        assertFalse(QueueBridge.isPaused(db));

        status = 502;
        assertFalse(Autopilot.answerPhone(telegram, db, 0));
    }

    @Test void questionIsAnsweredByReplyingToIt() throws Exception {
        String uid = addReady("Backend");
        db.claimReady(uid, 15);
        db.addPendingQuestion(uid, "Do you need a visa?", List.of("Yes", "No"), false);
        db.finishSubmission(uid, "needs_answer", "Do you need a visa?");

        String question = ask("/perguntas", null);
        assertTrue(question.contains("1) Yes\n2) No"), question);
        assertTrue(ask("talvez", question).startsWith("Nao salvei"));
        assertTrue(ask("9", question).startsWith("Nao salvei"));
        assertEquals("needs_answer", db.getJob(uid).get("status").asText());

        assertEquals("Resposta salva. Vagas de volta na fila: 1", ask("2", question));
        assertEquals("No", db.savedAnswer("Do you need a visa?", List.of("Yes", "No")));
        assertEquals("ready", db.getJob(uid).get("status").asText());
        assertEquals("Nenhuma pergunta pendente.", ask("/perguntas", null));
        assertTrue(ask("oi", null).contains("/status"));
    }

    @Test void summaryFlagsUnsentJobsAndDeliversTheirPdfs() throws Exception {
        String waiting = addReady("Waiting");
        String byHand = addReady("ByHand");
        List<String> flagged = new ArrayList<>();
        DailySummary.Notion notion = new DailySummary.Notion() {
            @Override public NotionSync.Page read(ObjectNode job) {
                boolean applied = Json.text(job, "job_uid").equals(byHand);
                return new NotionSync.Page(applied ? NotionSync.PageState.APPLIED : NotionSync.PageState.OPEN, false);
            }
            @Override public void flagNotApplied(JobDB ignored, ObjectNode job, boolean hasResume) { flagged.add(Json.text(job, "job_uid")); }
        };

        String gone = addReady("Gone");

        assertTrue(DailySummary.run(db, telegram, notion, job -> Json.text(job, "job_uid").equals(gone), 24));
        assertEquals("dropped", db.getJob(gone).get("status").asText());
        assertTrue(sent.get(0).body().contains("Fechadas pela empresa: *1*"));

        assertEquals(List.of(waiting), flagged);
        assertEquals("ready", db.getJob(waiting).get("status").asText(), "stays in the queue");
        assertEquals("applied", db.getJob(byHand).get("status").asText());
        assertEquals(List.of("sendMessage", "sendDocument"), sent.stream().map(Request::path).toList());
        assertTrue(sent.get(0).body().contains("Nao aplicadas (computador dormindo ou limite do dia): *1*"));
        String document = sent.get(1).body();
        assertTrue(document.contains("filename=\"Ana_Teste_Waiting.pdf\"") && document.contains("%PDF-1.4 Waiting"));
        assertTrue(document.contains("Nao aplicada: Acme — Waiting (JR | USD | Score 9.0)\nhttps://example.com/Waiting"), document);

        status = 500;
        assertFalse(DailySummary.run(db, telegram, notion, job -> false, 24), "undelivered summary is retried");
    }
}
