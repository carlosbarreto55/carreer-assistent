package com.carlos.jobagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class QueueBridgeTest {
    @TempDir
    Path tempDir;

    private JobDB db;
    private Path pdf;
    private final AtomicInteger ids = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        db = new JobDB(tempDir.resolve("jobs.db"));
        pdf = tempDir.resolve("resume.pdf");
        Files.write(pdf, "%PDF-1.4 test".getBytes());
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private String addReady() {
        String uid = "job-" + ids.incrementAndGet();
        ObjectNode job = Json.obj().put("job_uid", uid).put("source", "test")
                .put("ats_type", "greenhouse").put("company", "Acme")
                .put("title", "Backend Engineer").put("apply_url", "https://example.test/" + uid);
        db.upsertNewJob(job);
        db.updateJobResult(uid, Json.obj().put("status", "ready").put("llm_score", 9.0)
                .put("resume_pdf_path", pdf.toString()));
        return uid;
    }

    private static ObjectNode question(String id, String label, String type, boolean required, String... options) {
        ObjectNode question = Json.obj().put("id", id).put("label", label).put("type", type)
                .put("required", required);
        question.set("options", Json.stringArray(List.of(options)));
        return question;
    }

    private static ObjectNode answerRequest(String uid, ObjectNode... questions) {
        ObjectNode request = Json.obj().put("op", "answer").put("job_uid", uid);
        ArrayNode array = request.putArray("questions");
        for (ObjectNode question : questions) array.add(question);
        return request;
    }

    private static QueueBridge.EmailCodeProvider noEmailLookup() {
        return (job, since) -> null;
    }

    @Test
    void nextClaimsJobAndReturnsResumeWithoutHandingItOutTwice() {
        String uid = addReady();
        ObjectNode request = Json.obj().put("op", "next").put("claim", true);

        ObjectNode first = QueueBridge.handle(request, db, (job, questions) -> Json.obj(), noEmailLookup());
        assertEquals(uid, first.path("job").path("job_uid").asText());
        assertEquals(Base64.getEncoder().encodeToString("%PDF-1.4 test".getBytes()),
                first.path("job").path("resume_b64").asText());
        assertEquals("submitting", db.getJob(uid).path("status").asText());

        ObjectNode second = QueueBridge.handle(request, db, (job, questions) -> Json.obj(), noEmailLookup());
        assertTrue(second.path("job").isNull());
        assertEquals("empty", second.path("reason").asText());
    }

    @Test
    void reportRequiresAClaimAndAKnownFinalStatus() {
        String uid = addReady();

        ObjectNode unclaimed = Json.obj().put("op", "report").put("job_uid", uid).put("status", "applied");
        assertFalse(QueueBridge.handle(unclaimed, db, (job, questions) -> Json.obj(), noEmailLookup())
                .path("ok").asBoolean());
        assertEquals("ready", db.getJob(uid).path("status").asText());

        ObjectNode invalid = Json.obj().put("op", "report").put("job_uid", uid).put("status", "ready");
        assertThrows(IllegalArgumentException.class,
                () -> QueueBridge.handle(invalid, db, (job, questions) -> Json.obj(), noEmailLookup()));
    }

    @Test
    void invalidAndUnknownRequiredAnswersWaitForTheUserThenUseSavedAnswer() {
        String uid = addReady();
        ObjectNode request = answerRequest(uid,
                question("f1", "Gender", "select", true, "A", "B"),
                question("f2", "Nickname", "text", false));
        QueueBridge.AnswerFn invented = (job, questions) -> Json.obj().put("f1", "C").put("f2", "__UNKNOWN__");

        ObjectNode answers = QueueBridge.handle(request, db, invented, noEmailLookup()).withObject("/answers");
        assertTrue(answers.path("f1").isNull());
        assertTrue(answers.path("f2").isNull());
        assertEquals(1, db.pendingQuestions().size());

        String key = db.pendingQuestions().get(0).path("question_key").asText();
        assertThrows(IllegalArgumentException.class, () -> db.saveAnswer(key, "C"));
        db.saveAnswer(key, "b");
        ObjectNode retried = QueueBridge.handle(request, db, (job, questions) -> Json.obj(), noEmailLookup())
                .withObject("/answers");
        assertEquals("B", retried.path("f1").asText());
    }

    @Test
    void rejectedAnswerResetsSavedValueAndNeverReachesModel() {
        String uid = addReady();
        ObjectNode question = question("f1", "School", "combobox", true);
        String key = db.addPendingQuestion(uid, "School", List.of(), false);
        db.saveAnswer(key, "Atlantis");
        question.put("rejected", true);

        ObjectNode reply = QueueBridge.handle(answerRequest(uid, question), db,
                (job, questions) -> { throw new AssertionError("rejected answer reached model"); }, noEmailLookup());

        assertTrue(reply.path("answers").path("f1").isNull());
        assertEquals(1, db.pendingQuestions().size());
    }

    @Test
    void requiredConsentUsesProfileDecisionAndNeverReachesModel() {
        String uid = addReady();
        ObjectNode request = answerRequest(uid, question("f1", "I agree", "consent", true, "Yes", "No"));
        QueueBridge.AnswerFn fail = (job, questions) -> { throw new AssertionError("consent reached model"); };

        assertEquals("Yes", QueueBridge.handle(request, db, fail, noEmailLookup())
                .path("answers").path("f1").asText());
    }

    static Stream<Arguments> residenceRules() {
        return Stream.of(
                Arguments.of("Location (City)", "combobox", new String[0], "São Paulo, Brazil"),
                Arguments.of("City", "text", new String[0], "São Paulo"),
                Arguments.of("State/Province", "select", new String[]{"Texas", "São Paulo"}, "São Paulo"),
                Arguments.of("What state do you live in?", "select", new String[]{"Texas", "Outside the US"}, "Outside the US"),
                Arguments.of("What's your postal code?", "text", new String[0], "01000-000"));
    }

    @ParameterizedTest
    @MethodSource("residenceRules")
    void residenceRulesUseProfileWithoutCallingModel(String label, String type, String[] options, String expected) {
        String uid = addReady();
        ObjectNode request = answerRequest(uid, question("f1", label, type, true, options));
        QueueBridge.AnswerFn fail = (job, questions) -> { throw new AssertionError("residence reached model"); };

        assertEquals(expected, QueueBridge.handle(request, db, fail, noEmailLookup())
                .path("answers").path("f1").asText());
    }

    @Test
    void residenceListWithoutBrazilianPlaceDropsJob() {
        String uid = addReady();
        ObjectNode request = answerRequest(uid, question("f1",
                "Which U.S. State or Canadian Province do you reside in?", "combobox", true, "Texas", "Ontario"));

        ObjectNode reply = QueueBridge.handle(request, db, (job, questions) -> Json.obj(), noEmailLookup());
        assertTrue(reply.path("drop").asText().startsWith("no_brazil_option"));
    }

    @Test
    void emailCodeUsesInjectedProviderAndPreservesInstant() {
        String uid = addReady();
        Instant since = Instant.parse("2026-12-22T10:15:30Z");
        ObjectNode request = Json.obj().put("op", "email_code").put("job_uid", uid).put("since", since.toString());
        QueueBridge.EmailCodeProvider provider = (job, requestedSince) -> {
            assertEquals(uid, job.path("job_uid").asText());
            assertEquals(since, requestedSince);
            return "AB12CD34";
        };

        assertEquals("AB12CD34", QueueBridge.handle(request, db, (job, questions) -> Json.obj(), provider)
                .path("code").asText());
    }

    @Test
    void unavailableOrMissingEmailCodeFailsClosed() {
        String uid = addReady();
        ObjectNode request = Json.obj().put("op", "email_code").put("job_uid", uid)
                .put("since", Instant.now().toString());

        ObjectNode missing = QueueBridge.handle(request, db, (job, questions) -> Json.obj(), noEmailLookup());
        assertTrue(missing.path("code").isNull());
        assertEquals("not_found", missing.path("reason").asText());

        ObjectNode unavailable = QueueBridge.handle(request, db, (job, questions) -> Json.obj(),
                (job, since) -> { throw new EmailCodes.EmailCodeError("mailbox unavailable"); });
        assertTrue(unavailable.path("code").isNull());
        assertEquals("email_unavailable", unavailable.path("reason").asText());
    }

    @Test
    void unknownJobAndOperationAreRejected() {
        ObjectNode answer = answerRequest("missing", question("f1", "Name", "text", true));
        assertThrows(IllegalArgumentException.class,
                () -> QueueBridge.handle(answer, db, (job, questions) -> Json.obj(), noEmailLookup()));
        assertThrows(IllegalArgumentException.class, () -> QueueBridge.handle(Json.obj().put("op", "unknown"), db,
                (job, questions) -> Json.obj(), noEmailLookup()));
    }

    private ObjectNode claimNext(java.util.Map<String, NotionSync.PageState> states) {
        return claimNext(states, "");
    }

    private ObjectNode claimNext(java.util.Map<String, NotionSync.PageState> states, String closed) {
        return QueueBridge.opNext(db, Json.obj().put("op", "next").put("claim", true),
                job -> new NotionSync.Page(states.getOrDefault(Json.text(job, "job_uid"), NotionSync.PageState.OPEN), false),
                job -> Json.text(job, "job_uid").equals(closed));
    }

    @Test
    void jobsHandledInNotionAreNeverHandedOut() {
        String open = addReady();
        String removed = addReady();
        String byHand = addReady(); // the newest job is offered first

        ObjectNode reply = claimNext(java.util.Map.of(byHand, NotionSync.PageState.APPLIED, removed, NotionSync.PageState.REMOVED));

        assertEquals(open, reply.at("/job/job_uid").asText());
        assertEquals("applied", db.getJob(byHand).get("status").asText());
        assertEquals("manual", db.getJob(byHand).get("skip_reason").asText());
        assertEquals("dropped", db.getJob(removed).get("status").asText());
        assertEquals("submitting", db.getJob(open).get("status").asText());
    }

    @Test
    void jobClosedByTheCompanyIsNeverHandedOut() {
        String open = addReady();
        String closed = addReady();
        assertEquals(open, claimNext(java.util.Map.of(), closed).at("/job/job_uid").asText());
        assertEquals("dropped", db.getJob(closed).get("status").asText());
        assertEquals("closed", db.getJob(closed).get("skip_reason").asText());
    }

    @Test
    void jobWaitsWhenNotionCannotBeChecked() {
        String uid = addReady();
        assertEquals("notion_unavailable", claimNext(java.util.Map.of(uid, NotionSync.PageState.UNKNOWN)).get("reason").asText());
        assertEquals("ready", db.getJob(uid).get("status").asText());

        String other = addReady();
        assertEquals(other, claimNext(java.util.Map.of(uid, NotionSync.PageState.UNKNOWN)).at("/job/job_uid").asText());
    }

    @Test
    void pausedQueueHandsOutNothing() {
        String uid = addReady();
        db.putSetting("paused", "1");
        assertEquals("paused", claimNext(java.util.Map.of()).get("reason").asText());
        db.putSetting("paused", "0");
        assertEquals(uid, claimNext(java.util.Map.of()).at("/job/job_uid").asText());
    }
}
