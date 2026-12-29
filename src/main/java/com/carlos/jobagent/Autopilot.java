package com.carlos.jobagent;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Long-running server side: finds and prepares jobs, reports once a day, answers the phone. Never submits. */
public final class Autopilot {
    static final int SUMMARY_HOUR = 21;
    private static final Duration PREPARE_EVERY = Duration.ofHours(3);
    private static final Duration STUCK_AFTER = Duration.ofHours(2);
    private static final int PREPARE_BATCH = 8;
    private static final int POLL_SECONDS = 30;

    enum Task {
        SUMMARY("last_summary", Duration.ofMinutes(10)),
        PREPARE("last_prepare", Duration.ofMinutes(30));

        final String setting;
        final Duration retryAfter;
        Task(String setting, Duration retryAfter) { this.setting = setting; this.retryAfter = retryAfter; }

        boolean isDue(String last, ZonedDateTime now) {
            return switch (this) {
                case SUMMARY -> now.getHour() >= SUMMARY_HOUR && !last.equals(now.toLocalDate().toString());
                case PREPARE -> last.isEmpty() || !Instant.parse(last).plus(PREPARE_EVERY).isAfter(now.toInstant());
            };
        }
    }

    private final Path dbPath;
    private final ZoneId zone;
    private final Telegram telegram;
    private final Map<Task, Instant> lastTry = new HashMap<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Future<?> running;
    private Instant runningSince;

    private Autopilot(Path dbPath, ZoneId zone, Telegram telegram) {
        this.dbPath = dbPath;
        this.zone = zone;
        this.telegram = telegram;
    }

    public static void main() throws InterruptedException {
        ZoneId zone = ZoneId.of(Env.get("TIMEZONE", "UTC"));
        Autopilot autopilot = new Autopilot(Path.of(Env.get("JOB_DB_PATH", "data/jobs.db")), zone, Telegram.fromEnv());
        System.out.println("[serve] summary at " + SUMMARY_HOUR + "h " + zone + (autopilot.telegram == null ? "; Telegram not configured" : ""));
        while (true) {
            boolean polled = false;
            try (JobDB db = new JobDB(autopilot.dbPath)) {
                autopilot.startDueTask(db);
                polled = autopilot.telegram != null && answerPhone(autopilot.telegram, db, POLL_SECONDS);
            } catch (RuntimeException e) {
                System.err.println("[serve] " + e);
            }
            if (!polled) Thread.sleep(POLL_SECONDS * 1000L);
        }
    }

    /** One task at a time, off the main thread, so the phone keeps getting answers. */
    private void startDueTask(JobDB db) {
        ZonedDateTime now = ZonedDateTime.now(zone);
        if (running != null && !running.isDone()) {
            if (runningSince.plus(STUCK_AFTER).isAfter(now.toInstant())) return;
            System.err.println("[serve] task stuck; exiting so the service manager restarts it");
            Runtime.getRuntime().halt(1);
        }
        for (Task task : Task.values()) {
            Instant tried = lastTry.get(task);
            boolean waiting = tried != null && tried.plus(task.retryAfter).isAfter(now.toInstant());
            if (waiting || !task.isDue(db.getSetting(task.setting), now)) continue;
            lastTry.put(task, now.toInstant());
            runningSince = now.toInstant();
            running = worker.submit(() -> run(task, now));
            return;
        }
    }

    private void run(Task task, ZonedDateTime started) {
        System.out.println("[serve] " + task + " started at " + started.toLocalDateTime());
        try (JobDB db = new JobDB(dbPath)) {
            String done = switch (task) {
                case SUMMARY -> DailySummary.run(db, telegram, DailySummary.NOTION, JobFetcher::isClosed, 24) ? started.toLocalDate().toString() : null;
                case PREPARE -> {
                    System.out.println("[serve] fetch: " + JobFetcher.runFetch(null, true));
                    int batch = prepareBatch(db.readyJobs().size(), Env.integer("MAX_DAILY_APPLICATIONS", 15));
                    if (batch > 0) System.out.println("[serve] prepare: " + PrepareJobs.prepare(batch));
                    yield started.toInstant().toString();
                }
            };
            if (done != null) db.putSetting(task.setting, done);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            System.err.println("[serve] " + task + " failed: " + e);
        }
    }

    /** No point in spending LLM quota on more than one day of submissions. */
    static int prepareBatch(int queued, int dailyCap) { return Math.max(0, Math.min(PREPARE_BATCH, dailyCap - queued)); }

    /** Returns false when Telegram could not be reached. */
    static boolean answerPhone(Telegram telegram, JobDB db, int seconds) {
        String saved = db.getSetting("telegram_offset");
        JsonNode updates = telegram.updates(saved.isEmpty() ? 0 : Long.parseLong(saved), seconds);
        if (updates == null) return false;
        for (JsonNode message : telegram.ownerMessages(updates)) {
            for (String reply : TelegramCommands.handle(message, db)) telegram.send(reply);
        }
        if (!updates.isEmpty()) {
            long last = updates.get(updates.size() - 1).path("update_id").asLong();
            db.putSetting("telegram_offset", Long.toString(last + 1));
        }
        return true;
    }
}
