package com.carlos.jobagent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.PlaywrightException;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public final class ApplyAts {
    private ApplyAts() {}

    public static final class Bridge {
        private final List<String> command;
        private final Map<String, String> environment;

        public Bridge(String command) { this(command, Map.of()); }
        public Bridge(String command, Map<String, String> environment) {
            this.command = split(command);
            this.environment = environment;
        }

        private static List<String> split(String command) {
            List<String> parts = new ArrayList<>();
            var matcher = java.util.regex.Pattern.compile("'([^']*)'|\"([^\"]*)\"|([^\\s]+)").matcher(command);
            while (matcher.find()) {
                if (matcher.group(1) != null) parts.add(matcher.group(1));
                else if (matcher.group(2) != null) parts.add(matcher.group(2));
                else parts.add(matcher.group(3));
            }
            return parts;
        }

        public ObjectNode call(ObjectNode request) { return call(request, 1); }
        public ObjectNode call(ObjectNode request, int tries) { return call(request, tries, 240); }
        public ObjectNode call(ObjectNode request, int tries, long timeoutSeconds) {
            ObjectNode reply = Json.obj();
            for (int attempt = 1; attempt <= tries; attempt++) {
                try {
                    ProcessBuilder builder = new ProcessBuilder(command);
                    builder.environment().putAll(environment);
                    Process process = builder.start();
                    process.getOutputStream().write(request.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    process.getOutputStream().close();
                    CompletableFuture<String> stdoutFuture = CompletableFuture.supplyAsync(() -> read(process.getInputStream()));
                    CompletableFuture<String> stderrFuture = CompletableFuture.supplyAsync(() -> read(process.getErrorStream()));
                    if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                        process.destroyForcibly();
                        reply.put("error", "TimeoutExpired");
                    } else {
                        String stdout = stdoutFuture.get(5, TimeUnit.SECONDS);
                        String stderr = stderrFuture.get(5, TimeUnit.SECONDS);
                        String[] lines = stdout.trim().split("\\R");
                        reply = lines.length == 1 && lines[0].isEmpty() ? Json.obj().put("error", stderr.isEmpty() ? "no reply" : stderr) : (ObjectNode) Json.MAPPER.readTree(lines[lines.length - 1]);
                    }
                } catch (IOException | InterruptedException | RuntimeException |
                         java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
                    if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                    reply = Json.obj().put("error", e.getClass().getSimpleName());
                }
                if (!reply.has("error")) return reply;
                if (attempt < tries) {
                    try { Thread.sleep(5000L * attempt); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                }
            }
            throw new IllegalStateException("bridge " + request.get("op").asText() + ": " + reply.get("error").asText());
        }

        private static String read(InputStream stream) {
            try { return new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        }
    }

    public static Browser launch(Playwright playwright, boolean headless) {
        try { return playwright.chromium().launch(launchOptions(headless).setChannel("chrome")); }
        catch (PlaywrightException e) { return playwright.chromium().launch(launchOptions(headless)); }
    }

    /** Playwright disables Chromium's sandbox by default; third-party pages must run inside it. */
    static BrowserType.LaunchOptions launchOptions(boolean headless) {
        boolean sandbox = !Env.get("CHROMIUM_SANDBOX", "true").equalsIgnoreCase("false");
        return new BrowserType.LaunchOptions().setHeadless(headless).setChromiumSandbox(sandbox);
    }

    public static String formUrl(ObjectNode job) {
        String url = Json.text(job, "apply_url");
        String suffix = switch (Json.text(job, "ats_type")) {
            case "ashby" -> "/application";
            case "lever" -> "/apply";
            default -> "";
        };
        String base = url.split("\\?")[0].replaceAll("/+$", "");
        return !suffix.isEmpty() && !base.endsWith(suffix) ? base + suffix : url;
    }

    public static FormFiller.Outcome process(Browser browser, Bridge bridge, ObjectNode job, ObjectNode personal, boolean live, double wait, Path screenshotsDir) {
        String uid = Json.text(job, "job_uid").replaceAll("\\W", "");
        BrowserContext context = browser.newContext(new Browser.NewContextOptions().setViewportSize(1280, 900));
        Path temp = null;
        try {
            temp = Files.createTempDirectory("job-agent-resume");
            Path resume = temp.resolve(ResumeBuilder.fileStem(Json.text(personal, "full_name")) + "_Resume.pdf");
            Files.write(resume, Base64.getDecoder().decode(Json.text(job, "resume_b64")));
            FormFiller.AskFn ask = questions -> {
                ObjectNode request = Json.obj().put("op", "answer").put("job_uid", Json.text(job, "job_uid"));
                request.set("questions", questions);
                ObjectNode reply = bridge.call(request);
                if (reply.has("drop")) throw new FormFiller.NotEligible(reply.get("drop").asText());
                return (ObjectNode) reply.get("answers");
            };
            FormFiller.CodeFn codeProvider = since -> {
                ObjectNode request = Json.obj().put("op", "email_code").put("job_uid", Json.text(job, "job_uid")).put("since", since.toString());
                ObjectNode reply = bridge.call(request);
                return reply.path("code").isTextual() ? reply.get("code").asText() : null;
            };
            Page page = context.newPage();
            FormFiller.Outcome outcome = FormFiller.applyToJob(page, formUrl(job), personal, resume, ask, live, 20, 30, wait, codeProvider);
            try {
                Files.createDirectories(screenshotsDir);
                List<Page> pages = context.pages();
                pages.get(pages.size() - 1).screenshot(new Page.ScreenshotOptions().setPath(screenshotsDir.resolve(uid + ".png")).setFullPage(true));
            } catch (PlaywrightException | IndexOutOfBoundsException ignored) {}
            return outcome;
        } catch (IOException e) { throw new IllegalStateException(e); }
        finally {
            context.close();
            if (temp != null) {
                try (var paths = Files.walk(temp)) { paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> { try { Files.deleteIfExists(path); } catch (IOException ignored) {} }); }
                catch (IOException ignored) {}
            }
        }
    }

    public static ObjectNode run(Bridge bridge, ObjectNode personal, boolean live, int limit, boolean headless, double wait, Path screenshotsDir) {
        ObjectNode stats = Json.obj();
        List<String> seen = new ArrayList<>();
        try (Playwright playwright = Playwright.create()) {
            Browser browser = launch(playwright, headless);
            try {
                while (seen.size() < limit) {
                    ObjectNode nextRequest = Json.obj().put("op", "next").put("claim", live);
                    nextRequest.set("exclude", Json.stringArray(seen));
                    ObjectNode reply = bridge.call(nextRequest);
                    if (!reply.has("job") || reply.get("job").isNull()) {
                        System.out.println("[fila] parou: " + Json.text(reply, "reason"));
                        break;
                    }
                    ObjectNode job = (ObjectNode) reply.get("job");
                    seen.add(Json.text(job, "job_uid"));
                    FormFiller.Outcome outcome = process(browser, bridge, job, personal, live, wait, screenshotsDir);
                    System.out.printf("[%s] %s - %s: %s%n", outcome.status(), Json.text(job, "company"), Json.text(job, "title"), outcome.reason());
                    stats.put(outcome.status(), stats.path(outcome.status()).asInt() + 1);
                    if (live) {
                        bridge.call(Json.obj().put("op", "report").put("job_uid", Json.text(job, "job_uid"))
                            .put("status", outcome.status()).put("reason", outcome.reason()), 3);
                    }
                }
            } finally { browser.close(); }
        }
        return stats;
    }

    public static void main(String[] args) throws Exception {
        boolean live = List.of(args).contains("--live");
        boolean headless = List.of(args).contains("--headless");
        int limit = optionInt(args, "--limit", 5);
        double wait = optionDouble(args, "--wait-person", 0);
        String command = Env.required("JOB_BRIDGE_CMD");
        ObjectNode profile = (ObjectNode) Json.MAPPER.readTree(Files.readString(Path.of(Env.get("PROFILE_PATH", "config/profile.json"))));
        ObjectNode personal = (ObjectNode) profile.get("personal");
        double everyMinutes = optionDouble(args, "--every", 0);
        while (true) {
            try {
                ObjectNode stats = run(new Bridge(command), personal, live, limit, headless, wait, Path.of("data/screenshots"));
                System.out.println(Json.pretty(stats));
            } catch (RuntimeException e) {
                if (everyMinutes <= 0) throw e;
                System.err.println("[apply] tenta de novo no proximo ciclo: " + e.getMessage());
            }
            if (everyMinutes <= 0) return;
            Thread.sleep((long) (everyMinutes * 60_000));
        }
    }

    private static int optionInt(String[] args, String name, int fallback) { return (int) optionDouble(args, name, fallback); }
    private static double optionDouble(String[] args, String name, double fallback) {
        int index = List.of(args).indexOf(name);
        return index >= 0 && index + 1 < args.length ? Double.parseDouble(args[index + 1]) : fallback;
    }
}
