package com.carlos.jobagent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApplicationFlowTest {
    @TempDir Path tmp;

    @Test void realBridgeProcessAndBrowserFlow() throws Exception {
        FakeAtsServer site = new FakeAtsServer();
        Path dbPath = tmp.resolve("flow.db");
        Path resume = tmp.resolve("resume.pdf");
        Files.writeString(resume, "%PDF-1.4 test");
        JobDB db = new JobDB(dbPath);
        String invisible = addReady(db, site.base + "captcha_invisible", resume);
        String visible = addReady(db, site.base + "captcha_visible", resume);
        try {
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            String command = java + " -cp " + System.getProperty("java.class.path") + " com.carlos.jobagent.QueueBridge";
            ApplyAts.Bridge bridge = new ApplyAts.Bridge(command, Map.of("JOB_DB_PATH", dbPath.toString()));
            ObjectNode personal = Json.obj().put("first_name", "Ana").put("last_name", "Teste").put("full_name", "Ana Teste")
                .put("email", "ana@example.com").put("phone", "+55 11 90000-0000").put("location", "Brazil")
                .put("location_city", "São Paulo, SP, Brazil").put("linkedin_url", "")
                .put("github_url", "").put("portfolio_url", "");

            ObjectNode stats = ApplyAts.run(bridge, personal, true, 5, true, 0, tmp.resolve("shots"));

            assertEquals(1, stats.get("applied").asInt());
            assertEquals(1, stats.get("blocked").asInt());
            assertEquals("applied", db.getJob(invisible).get("status").asText());
            assertEquals("blocked", db.getJob(visible).get("status").asText());
            assertEquals(1, site.received.size());
            assertTrue(site.received.get(0).body().contains("Ana_Teste_Resume.pdf"));
            assertEquals(0, ApplyAts.run(bridge, personal, true, 5, true, 0, tmp.resolve("shots")).size());
        } finally {
            db.close();
            site.close();
        }
    }

    @Test void largeResumeDoesNotDeadlockBridge() throws Exception {
        Path dbPath = tmp.resolve("large.db");
        Path resume = tmp.resolve("large.pdf");
        byte[] content = new byte[256 * 1024];
        java.util.Arrays.fill(content, (byte) 'x');
        Files.write(resume, content);
        JobDB db = new JobDB(dbPath);
        try {
            addReady(db, "https://boards.greenhouse.io/acme/jobs/large", resume);
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            String command = java + " -cp " + System.getProperty("java.class.path") + " com.carlos.jobagent.QueueBridge";
            ApplyAts.Bridge bridge = new ApplyAts.Bridge(command, Map.of("JOB_DB_PATH", dbPath.toString()));

            ObjectNode reply = bridge.call(Json.obj().put("op", "next").put("claim", true), 1, 5);

            assertTrue(reply.get("job").get("resume_b64").asText().length() > 300_000);
        } finally { db.close(); }
    }

    private static String addReady(JobDB db, String url, Path resume) {
        ObjectNode job = Json.obj().put("source", "test").put("ats_type", "greenhouse").put("company", "Acme")
            .put("title", "Backend Engineer").put("apply_url", url).put("location", "Remote");
        db.upsertNewJob(job);
        String uid = JobDB.makeJobUid("greenhouse", "Acme", url, "Backend Engineer");
        db.updateJobResult(uid, Json.obj().put("status", "ready").put("llm_score", 9.0).put("resume_pdf_path", resume.toString()));
        return uid;
    }
}
