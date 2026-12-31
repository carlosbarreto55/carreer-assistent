package com.carlos.jobagent;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.List;

public final class Main {
    private Main() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println("Usage: serve | fetch | prepare | rebuild-resumes | apply | bridge | resume | sync-directory | telegram [options]");
            System.exit(2);
        }
        Env.load(Path.of("."));
        String[] rest = java.util.Arrays.copyOfRange(args, 1, args.length);
        switch (args[0]) {
            case "serve" -> Autopilot.main();
            case "fetch" -> {
                Integer limit = hasOption(rest, "--limit-per-ats") ? Integer.parseInt(option(rest, "--limit-per-ats", "0")) : null;
                System.out.println(Json.pretty(JobFetcher.runFetch(limit, !List.of(rest).contains("--no-public-boards"))));
            }
            case "prepare" -> System.out.println(Json.pretty(PrepareJobs.prepare(Integer.parseInt(option(rest, "--max-batch", "10")))));
            case "rebuild-resumes" -> System.out.println(Json.pretty(PrepareJobs.rebuildReady()));
            case "apply" -> ApplyAts.main(rest);
            case "bridge" -> QueueBridge.main(rest);
            case "resume" -> {
                ObjectNode resume = ResumeBuilder.loadMasterResume(Path.of("config/master_resume.yaml"));
                Path out = ResumeBuilder.buildPdfSync(Path.of(option(rest, "--out", ResumeBuilder.defaultPdfPath(resume, "Backend").toString())),
                    option(rest, "--track", "backend_general"), option(rest, "--headline", null), resume);
                System.out.println("Generated resume PDF: " + out);
            }
            case "sync-directory" -> {
                ObjectNode reply = Json.obj();
                reply.putPOJO("cached_slugs", DirectorySync.syncDirectory(Integer.parseInt(option(rest, "--max-per-ats", "300"))));
                System.out.println(Json.pretty(reply));
            }
            case "telegram" -> telegram(rest);
            default -> throw new IllegalArgumentException("Unknown command: " + args[0]);
        }
    }

    private static void telegram(String[] args) throws InterruptedException {
        int hours = Integer.parseInt(option(args, "--hours", "24"));
        boolean stdout = List.of(args).contains("--stdout-only");
        JobDB db = new JobDB(Path.of(Env.get("JOB_DB_PATH", "data/jobs.db")));
        try {
            if (stdout) System.out.println(DailySummary.message(db, hours));
            else DailySummary.run(db, Telegram.fromEnv(), DailySummary.NOTION, JobFetcher::isClosed, hours);
        } finally { db.close(); }
    }

    private static boolean hasOption(String[] args, String name) { return List.of(args).contains(name); }
    private static String option(String[] args, String name, String fallback) {
        int index = List.of(args).indexOf(name);
        return index >= 0 && index + 1 < args.length ? args[index + 1] : fallback;
    }
}
