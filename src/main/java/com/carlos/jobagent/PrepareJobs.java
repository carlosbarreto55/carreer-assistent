package com.carlos.jobagent;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public final class PrepareJobs {
    private PrepareJobs() {}

    public static ObjectNode prepare(int maxBatch) {
        double minScore = Env.decimal("MIN_FIT_SCORE", 7.5);
        ObjectNode profile;
        ObjectNode resume;
        try {
            profile = (ObjectNode) Json.MAPPER.readTree(Files.readString(Path.of(Env.get("PROFILE_PATH", "config/profile.json"))));
            resume = ResumeBuilder.loadMasterResume(Path.of("config/master_resume.yaml"));
        } catch (Exception e) { throw new IllegalStateException(e); }
        List<String> skippedGroups = Json.strings(profile.at("/targeting/skip_affirmative_for"));
        Filters.isReservedForAny(skippedGroups, ""); // A typo in the profile must stop here, not fail every job.
        ObjectNode stats = Json.obj().put("ready", 0).put("rejected", 0).put("failed", 0);
        JobDB db = new JobDB(Path.of(Env.get("JOB_DB_PATH", "data/jobs.db")));
        try {
            for (ObjectNode job : db.fetchCandidates(maxBatch)) {
                String uid = Json.text(job, "job_uid");
                try {
                    if (Filters.isReservedForAny(skippedGroups, Json.text(job, "title"))) {
                        db.updateJobResult(uid, Json.obj().put("status", "rejected").put("skip_reason", "affirmative_job"));
                        stats.put("rejected", stats.get("rejected").asInt() + 1);
                        continue;
                    }
                    ObjectNode verdict = LlmClient.scoreJobWithLlm(job, profile, resume);
                    boolean fits = Json.bool(verdict, "should_apply", false) && Json.number(verdict, "score", 0) >= minScore;
                    if (!fits) {
                        db.updateJobResult(uid, Json.obj().put("status", "rejected")
                            .put("llm_score", Json.number(verdict, "score", 0)).put("llm_reason", Json.text(verdict, "reason")));
                        stats.put("rejected", stats.get("rejected").asInt() + 1);
                        continue;
                    }
                    Path pdf = ResumeBuilder.defaultPdfPath(resume, uid);
                    buildTailoredPdf(pdf, job, resume, Json.text(verdict, "focus_track"));
                    String pageId = NotionSync.logJobToNotion(job, "ready", Json.number(verdict, "score", 0));
                    db.updateJobResult(uid, Json.obj().put("status", "ready")
                        .put("llm_score", Json.number(verdict, "score", 0)).put("llm_reason", Json.text(verdict, "reason"))
                        .put("resume_pdf_path", pdf.toString()).put("notion_page_id", pageId == null ? "" : pageId));
                    stats.put("ready", stats.get("ready").asInt() + 1);
                } catch (LlmClient.Unavailable e) {
                    System.err.println("[prepare] stopped, remaining jobs stay in line: " + e.getMessage());
                    break;
                } catch (Exception e) {
                    db.updateJobResult(uid, Json.obj().put("status", "failed").put("skip_reason", "prepare:" + e.getMessage().substring(0, Math.min(150, e.getMessage().length()))));
                    stats.put("failed", stats.get("failed").asInt() + 1);
                }
            }
        } finally { db.close(); }
        return stats;
    }

    /** Makes the resumes of the waiting jobs again, after the master resume changed. Scores and status stay. */
    public static ObjectNode rebuildReady() {
        ObjectNode resume = ResumeBuilder.loadMasterResume(Path.of("config/master_resume.yaml"));
        ObjectNode stats = Json.obj().put("rebuilt", 0).put("failed", 0);
        try (JobDB db = new JobDB(Path.of(Env.get("JOB_DB_PATH", "data/jobs.db")))) {
            for (ObjectNode job : db.readyJobs()) {
                try {
                    Path pdf = Path.of(Json.text(job, "resume_pdf_path"));
                    buildTailoredPdf(pdf, job, resume, "backend_general");
                    NotionSync.attachResume(job, pdf);
                    stats.put("rebuilt", stats.get("rebuilt").asInt() + 1);
                } catch (RuntimeException e) {
                    System.err.println("[rebuild] " + Json.text(job, "company") + " keeps its old resume: " + e.getMessage());
                    stats.put("failed", stats.get("failed").asInt() + 1);
                }
            }
        }
        return stats;
    }

    private static void buildTailoredPdf(Path pdf, ObjectNode job, ObjectNode resume, String fallbackTrack) {
        ResumeTailor.Tailored tailored = ResumeTailor.tailor(new LlmClient(), job, resume, fallbackTrack);
        ResumeBuilder.buildPdfSync(pdf, tailored.track(), tailored.headline(), tailored.resume());
    }
}
