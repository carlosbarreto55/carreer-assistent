package com.carlos.jobagent;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** End-of-day report: jobs still in the queue are flagged in Notion and sent with their PDFs. They stay queued. */
final class DailySummary {
    interface Notion {
        NotionSync.Page read(ObjectNode job);
        void flagNotApplied(JobDB db, ObjectNode job, boolean hasResume);
    }

    static final Notion NOTION = new Notion() {
        @Override public NotionSync.Page read(ObjectNode job) { return NotionSync.readPage(job); }
        @Override public void flagNotApplied(JobDB db, ObjectNode job, boolean hasResume) {
            if (Json.text(job, "notion_page_id").isEmpty()) {
                String pageId = NotionSync.logJobToNotion(job, "not_applied", Json.number(job, "llm_score", 0));
                if (pageId == null) return;
                job.put("notion_page_id", pageId);
                db.setNotionPage(Json.text(job, "job_uid"), pageId);
            } else {
                NotionSync.updateJobStatus(job, "not_applied");
            }
            if (!hasResume) NotionSync.attachResume(job, Path.of(Json.text(job, "resume_pdf_path")));
        }
    };

    private DailySummary() {}

    static String message(JobDB db, int hours) {
        Map<String, List<ObjectNode>> buckets = db.dailySummaryRows(Instant.now().minus(hours, ChronoUnit.HOURS).toString());
        buckets.put("ready", db.readyJobs());
        return TelegramSummary.formatDailyMessage(buckets, hours, db.pendingQuestions());
    }

    /** Returns false when the summary was not delivered and should be tried again. */
    static boolean run(JobDB db, Telegram telegram, Notion notion, Predicate<ObjectNode> isClosed, int hours) throws InterruptedException {
        for (ObjectNode job : db.readyJobs()) {
            NotionSync.Page page = QueueBridge.syncWithNotion(db, job, notion::read);
            boolean stillReady = Json.text(db.getJob(Json.text(job, "job_uid")), "status").equals("ready");
            if (page.state() != NotionSync.PageState.OPEN || !stillReady) continue;
            if (isClosed.test(job)) QueueBridge.dropClosed(db, job, notion::read);
            else notion.flagNotApplied(db, job, page.hasResume());
        }
        String message = message(db, hours);
        if (telegram == null) {
            System.out.println("[telegram] not configured. Preview:\n" + message);
            return true;
        }
        if (!telegram.sendSummary(message)) return false;

        for (ObjectNode job : db.readyJobs()) {
            Thread.sleep(1000); // Telegram allows about one message per second in a chat.
            Path pdf = Path.of(Json.text(job, "resume_pdf_path"));
            String caption = "Nao aplicada: " + TelegramSummary.jobLine(job) + "\n" + Json.text(job, "apply_url");
            if (!Files.isRegularFile(pdf) || !telegram.sendPdf(pdf, caption)) telegram.send(caption + "\n(sem o PDF)");
        }
        for (String question : TelegramCommands.questions(db)) {
            Thread.sleep(1000);
            telegram.send(question);
        }
        return true;
    }
}
