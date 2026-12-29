package com.carlos.jobagent;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class JobDBTest {
    @TempDir
    Path tempDir;

    private Path dbPath;
    private JobDB db;

    @BeforeEach
    void openDatabase() {
        dbPath = tempDir.resolve("jobs.db");
        db = new JobDB(dbPath);
    }

    @AfterEach
    void closeDatabase() {
        db.close();
    }

    private static ObjectNode job(String url) {
        ObjectNode job = Json.obj();
        job.put("source", "test");
        job.put("ats_type", "greenhouse");
        job.put("company", "Acme");
        job.put("title", "Backend Engineer " + url);
        job.put("apply_url", url);
        return job;
    }

    private String addReady(String url, double priority, double score) {
        ObjectNode input = job(url);
        input.put("priority_bonus", priority);
        assertTrue(db.upsertNewJob(input));
        ObjectNode inserted = db.fetchCandidates(50).stream()
                .filter(row -> url.equals(row.get("apply_url").asText()))
                .findFirst().orElseThrow();
        String uid = inserted.get("job_uid").asText();
        ObjectNode fields = Json.obj();
        fields.put("status", "ready");
        fields.put("llm_score", score);
        fields.put("resume_pdf_path", "/tmp/resume.pdf");
        db.updateJobResult(uid, fields);
        return uid;
    }

    private void executeRaw(String sql, Object... values) {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
            statement.executeUpdate();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void hashesAreCompatibleWithPython() {
        assertEquals("50e6e02e987cc4754e8b245f",
                JobDB.makeJobUid(" Greenhouse ", " Acme ", " https://x/1 ", " Junior Java "));
        String key = JobDB.makeQuestionKey("  Location (City)! ", List.of(" São Paulo ", "austin"));
        assertEquals("c4ad2fb5cbaf1a48", key);
        assertEquals(key, JobDB.makeQuestionKey("Location City", List.of("AUSTIN", "São Paulo")));
        assertEquals(16, key.length());
    }

    @Test
    void createsThePythonSchemaAndParentDirectories() throws Exception {
        Path nested = tempDir.resolve("nested/data/other.db");
        try (JobDB ignored = new JobDB(nested)) {
            assertTrue(Files.exists(nested));
        }
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
            assertEquals(List.of("id", "job_uid", "source", "ats_type", "company", "title", "location",
                            "description", "apply_url", "detected_level", "region_bucket", "currency_hint",
                            "priority_bonus", "llm_score", "llm_reason", "status", "skip_reason",
                            "resume_pdf_path", "screenshot_path", "notion_page_id", "created_at", "updated_at",
                            "applied_at"), columnNames(connection, "jobs"));
            assertEquals(List.of("question_key", "label", "options", "answer", "created_at"),
                    columnNames(connection, "form_questions"));
            assertEquals(List.of("question_key", "job_uid"), columnNames(connection, "question_jobs"));
            Set<String> indexes = new LinkedHashSet<>();
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery(
                         "SELECT name FROM sqlite_master WHERE type = 'index' AND name LIKE 'idx_jobs_%'")) {
                while (rows.next()) indexes.add(rows.getString(1));
            }
            assertEquals(Set.of("idx_jobs_status", "idx_jobs_priority", "idx_jobs_applied_at"), indexes);
        }
    }

    private static List<String> columnNames(Connection connection, String table) throws Exception {
        List<String> columns = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rows.next()) columns.add(rows.getString("name"));
        }
        return columns;
    }

    @Test
    void upsertDeduplicatesAppliesDefaultsAndReturnsOrderedCandidates() {
        ObjectNode first = job("https://x/1");
        first.put("priority_bonus", 1.0);
        first.put("job_uid", "explicit-uid");
        assertTrue(db.upsertNewJob(first));
        assertFalse(db.upsertNewJob(first));
        ObjectNode second = job("https://x/2");
        second.put("priority_bonus", 4.0);
        second.put("location", "Remote");
        second.put("description", "Java");
        second.put("detected_level", "junior");
        second.put("region_bucket", "international");
        second.put("currency_hint", "USD");
        assertTrue(db.upsertNewJob(second));

        List<ObjectNode> candidates = db.fetchCandidates(5);
        assertEquals(2, candidates.size());
        assertEquals("https://x/2", candidates.get(0).get("apply_url").asText());
        ObjectNode row = db.getJob("explicit-uid");
        assertEquals("new", row.get("status").asText());
        assertEquals("", row.get("location").asText());
        assertEquals("", row.get("description").asText());
        assertEquals("unknown", row.get("detected_level").asText());
        assertEquals("unknown", row.get("region_bucket").asText());
        assertEquals("", row.get("currency_hint").asText());
        assertTrue(row.get("llm_score").isNull());
        assertTrue(row.get("applied_at").isNull());
        assertTrue(row.get("id").isIntegralNumber());
        assertEquals(row.get("created_at").asText(), row.get("updated_at").asText());
        assertTrue(row.get("created_at").asText().startsWith(LocalDate.now(ZoneOffset.UTC).toString()));
        assertEquals(1, db.fetchCandidates(1).size());
    }

    @Test
    void updatesEveryResultFieldCountsAppliedAndGroupsDailySummary() {
        String uid = addReady("https://x/applied", 3.7, 7.0);
        ObjectNode update = Json.obj();
        update.put("status", "applied");
        update.put("llm_score", 8.8);
        update.put("llm_reason", "Strong match");
        update.put("skip_reason", "none");
        update.put("resume_pdf_path", "/tmp/cv.pdf");
        update.put("screenshot_path", "/tmp/screen.png");
        update.put("notion_page_id", "notion-1");
        update.put("mark_applied", true);
        db.updateJobResult(uid, update);

        ObjectNode row = db.getJob(uid);
        assertEquals("applied", row.get("status").asText());
        assertEquals(8.8, row.get("llm_score").asDouble());
        assertEquals("Strong match", row.get("llm_reason").asText());
        assertEquals("none", row.get("skip_reason").asText());
        assertEquals("/tmp/cv.pdf", row.get("resume_pdf_path").asText());
        assertEquals("/tmp/screen.png", row.get("screenshot_path").asText());
        assertEquals("notion-1", row.get("notion_page_id").asText());
        assertFalse(row.get("applied_at").isNull());
        assertEquals(1, db.countAppliedToday());
        assertEquals(0, db.fetchCandidates(50).size());

        Map<String, List<ObjectNode>> summary = db.dailySummaryRows("2000");
        assertEquals(List.of("applied", "dry_run", "skipped_gate", "rejected", "failed", "new"),
                List.copyOf(summary.keySet()));
        assertEquals(uid, summary.get("applied").get(0).get("job_uid").asText());
        assertTrue(summary.get("failed").isEmpty());
        assertTrue(db.dailySummaryRows("2999").values().stream().allMatch(List::isEmpty));
    }

    @Test
    void readyQueueOrdersExcludesClaimsAndOnlyFinishesClaims() {
        String low = addReady("https://x/low", 1.0, 10.0);
        String high = addReady("https://x/high", 5.0, 1.0);
        ObjectNode excluded = db.nextReady(false, List.of(high));
        assertEquals(low, excluded.get("job_uid").asText());
        assertEquals("ready", db.getJob(low).get("status").asText());

        ObjectNode claimed = db.nextReady(true, null);
        assertEquals(high, claimed.get("job_uid").asText());
        assertEquals("ready", claimed.get("status").asText(), "the returned row is the pre-claim snapshot");
        assertEquals("submitting", db.getJob(high).get("status").asText());
        assertFalse(db.getJob(high).get("applied_at").isNull());
        assertEquals(low, db.nextReady(false, List.of()).get("job_uid").asText());
        assertEquals(1, db.countSentLast24h());

        assertFalse(db.finishSubmission(low, "blocked", "not claimed"));
        assertEquals("ready", db.getJob(low).get("status").asText());
        String longReason = "x".repeat(301);
        assertTrue(db.finishSubmission(high, "blocked", longReason));
        ObjectNode blocked = db.getJob(high);
        assertEquals("blocked", blocked.get("status").asText());
        assertEquals(300, blocked.get("skip_reason").asText().length());
        assertTrue(blocked.get("applied_at").isNull());
        assertFalse(db.finishSubmission(high, "applied", "too late"));
        assertEquals(0, db.countSentLast24h());

        assertEquals(low, db.nextReady(true, List.of()).get("job_uid").asText());
        assertTrue(db.finishSubmission(low, "unconfirmed", "no confirmation"));
        assertEquals("unconfirmed", db.getJob(low).get("status").asText());
        assertFalse(db.getJob(low).get("applied_at").isNull());
        assertEquals(1, db.countSentLast24h());
    }

    @Test
    void sentCapUsesRolling24HoursAndExcludesBlockedJobs() {
        String applied = addReady("https://x/applied-24", 2.0, 1.0);
        String unconfirmed = addReady("https://x/unconfirmed-24", 1.0, 1.0);
        assertEquals(applied, db.nextReady(true, List.of()).get("job_uid").asText());
        assertTrue(db.finishSubmission(applied, "applied", "ok"));
        assertEquals(unconfirmed, db.nextReady(true, List.of()).get("job_uid").asText());
        assertTrue(db.finishSubmission(unconfirmed, "unconfirmed", "unknown"));
        assertEquals(2, db.countSentLast24h());
        executeRaw("UPDATE jobs SET applied_at = ? WHERE job_uid = ?",
                Instant.now().minus(25, ChronoUnit.HOURS).toString(), applied);
        assertEquals(1, db.countSentLast24h());
        executeRaw("UPDATE jobs SET status = 'blocked' WHERE job_uid = ?", unconfirmed);
        assertEquals(0, db.countSentLast24h());
    }

    @Test
    void expiresOnlyStaleClaimsToUnconfirmedWithoutRetrying() {
        String fresh = addReady("https://x/fresh", 2.0, 1.0);
        String stale = addReady("https://x/stale", 1.0, 1.0);
        assertEquals(fresh, db.nextReady(true, List.of()).get("job_uid").asText());
        assertEquals(stale, db.nextReady(true, List.of()).get("job_uid").asText());
        executeRaw("UPDATE jobs SET updated_at = ? WHERE job_uid = ?",
                Instant.now().minus(2, ChronoUnit.HOURS).toString(), stale);

        List<ObjectNode> expired = db.expireStaleClaims();
        assertEquals(1, expired.size());
        assertEquals(stale, expired.get(0).get("job_uid").asText());
        assertEquals("submitting", expired.get(0).get("status").asText());
        assertEquals("unconfirmed", db.getJob(stale).get("status").asText());
        assertEquals("interrupted", db.getJob(stale).get("skip_reason").asText());
        assertFalse(db.getJob(stale).get("applied_at").isNull());
        assertEquals("submitting", db.getJob(fresh).get("status").asText());
        assertTrue(db.expireStaleClaims().isEmpty());
    }

    @Test
    void pendingQuestionsShareAnswersValidateChoicesAndRequeueJobs() {
        String first = addReady("https://x/q1", 2.0, 1.0);
        String second = addReady("https://x/q2", 1.0, 1.0);
        db.nextReady(true, List.of());
        db.nextReady(true, List.of());
        String key = db.addPendingQuestion(first, " Gender ", List.of("A", "B"), false);
        assertEquals(key, db.addPendingQuestion(second, "gender", List.of("b", "a"), false));
        assertTrue(db.finishSubmission(first, "needs_answer", "Gender"));
        assertTrue(db.finishSubmission(second, "needs_answer", "Gender"));
        assertNull(db.savedAnswer("Gender", List.of("A", "B")));

        List<ObjectNode> pending = db.pendingQuestions();
        assertEquals(1, pending.size());
        assertEquals(key, pending.get(0).get("question_key").asText());
        assertEquals(" Gender ", pending.get(0).get("label").asText());
        assertEquals(2, pending.get(0).get("jobs").asInt());
        assertInstanceOf(ArrayNode.class, pending.get(0).get("options"));
        assertEquals(List.of("A", "B"), Json.strings(pending.get(0).get("options")));
        assertThrows(IllegalArgumentException.class, () -> db.saveAnswer(key, "C"));
        assertThrows(IllegalArgumentException.class, () -> db.saveAnswer("unknown", "A"));

        assertEquals(2, db.saveAnswer(key, " b "));
        assertEquals("B", db.savedAnswer("GENDER", List.of("b", "a")));
        assertEquals("ready", db.getJob(first).get("status").asText());
        assertEquals("ready", db.getJob(second).get("status").asText());
        assertTrue(db.pendingQuestions().isEmpty());

        db.addPendingQuestion(first, "Gender", List.of("A", "B"), true);
        assertNull(db.savedAnswer("Gender", List.of("A", "B")));
        assertEquals(1, db.pendingQuestions().size());
    }

    @Test
    void freeTextAnswersCannotBeBlankAndNeedsAnswerRequeuesWhenAlreadyAnswered() {
        String uid = addReady("https://x/text", 1.0, 1.0);
        String key = db.addPendingQuestion(uid, "School", List.of(), false);
        assertThrows(IllegalArgumentException.class, () -> db.saveAnswer(key, "  "));
        assertEquals(0, db.saveAnswer(key, "  Atlantis  "));
        assertEquals("Atlantis", db.savedAnswer("School", List.of()));

        db.nextReady(true, List.of());
        assertTrue(db.finishSubmission(uid, "needs_answer", "School"));
        assertEquals("ready", db.getJob(uid).get("status").asText());
        assertNull(db.getJob("missing"));
    }

    @Test
    void concurrentClaimsCannotExceedDailyCap() throws Exception {
        addReady("https://x/cap1", 2.0, 1.0);
        addReady("https://x/cap2", 1.0, 1.0);
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            Future<JobDB.ClaimResult> first = pool.submit(() -> {
                try (JobDB other = new JobDB(dbPath)) {
                    start.await();
                    return other.claimNextReady(List.of(), 1);
                }
            });
            Future<JobDB.ClaimResult> second = pool.submit(() -> {
                try (JobDB other = new JobDB(dbPath)) {
                    start.await();
                    return other.claimNextReady(List.of(), 1);
                }
            });
            start.countDown();
            List<JobDB.ClaimResult> results = List.of(first.get(), second.get());

            assertEquals(1, results.stream().filter(r -> "ok".equals(r.reason())).count());
            assertEquals(1, results.stream().filter(r -> "daily_cap".equals(r.reason())).count());
            assertEquals(1, db.countSentLast24h());
        } finally { pool.shutdownNow(); }
    }

    @Test
    void dailySummaryAddsUnknownStatusBucketsAndPersistsAcrossReopen() {
        String uid = addReady("https://x/persist", 1.0, 1.0);
        ObjectNode update = Json.obj();
        update.put("status", "custom_status");
        db.updateJobResult(uid, update);
        assertEquals(1, db.dailySummaryRows("2000").get("custom_status").size());
        db.close();
        db = new JobDB(dbPath);
        assertEquals("custom_status", db.getJob(uid).get("status").asText());
    }

    @Test
    void settingsPersistAndOverwrite() {
        assertEquals("", db.getSetting("paused"));
        db.putSetting("paused", "1");
        db.putSetting("paused", "0");
        try (JobDB other = new JobDB(dbPath)) { assertEquals("0", other.getSetting("paused")); }
    }

    @Test
    void onlyReadyJobsCanBeClaimedByIdOrClosed() {
        String first = addReady("https://a/1", 1, 9);
        String second = addReady("https://a/2", 9, 9);
        assertEquals(first, db.claimReady(first, 5).job().get("job_uid").asText());
        assertNull(db.claimReady(first, 5).job());
        assertFalse(db.closeReady(first, "dropped", "late"));
        assertEquals("submitting", db.getJob(first).get("status").asText());
        assertEquals("daily_cap", db.claimReady(second, 1).reason());
        assertEquals(List.of(second), db.readyJobs().stream().map(row -> row.get("job_uid").asText()).toList());
    }
}
