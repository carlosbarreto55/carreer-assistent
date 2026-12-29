package com.carlos.jobagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jsoup.Jsoup;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.function.Function;

public final class JobFetcher {
    private static final Path ROOT = Path.of("").toAbsolutePath();
    private static final String USER_AGENT = "Mozilla/5.0 (compatible; CareerAgentBot/1.0; +https://github.com/carlosbarreto55/carreer-assistent)";
    private static final int CONCURRENCY = 20;
    private static final List<String> ATS_TYPES = List.of("greenhouse", "lever", "ashby", "workable");
    private static final Endpoints DEFAULT_ENDPOINTS = defaultEndpoints();

    private JobFetcher() {}

    record Endpoints(Function<String, URI> greenhouse, Function<String, URI> lever,
                     Function<String, URI> ashby, Function<String, URI> workable,
                     Function<String, URI> remotive, URI remoteOk,
                     Function<Integer, URI> arbeitnow) {}

    public static String htmlToText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        if (raw.contains("<") && raw.contains(">")) return Jsoup.parse(raw).text();
        return raw;
    }

    public static Map<String, List<String>> loadBoardSlugs() {
        return loadBoardSlugs(null);
    }

    public static Map<String, List<String>> loadBoardSlugs(Integer limitPerAts) {
        return loadBoardSlugs(ROOT, limitPerAts);
    }

    static Map<String, List<String>> loadBoardSlugs(Path root, Integer limitPerAts) {
        Map<String, List<String>> boards = new LinkedHashMap<>();
        for (String ats : ATS_TYPES) boards.put(ats, new ArrayList<>());
        List<Path> paths = List.of(root.resolve("config/ats_boards.json"), root.resolve("data/ats_boards_cache.json"));
        for (Path path : paths) {
            if (!Files.exists(path)) continue;
            try {
                JsonNode data = Json.MAPPER.readTree(Files.readString(path, StandardCharsets.UTF_8));
                for (String ats : ATS_TYPES) {
                    JsonNode slugs = data.get(ats);
                    if (slugs == null || !slugs.isArray()) continue;
                    for (JsonNode slug : slugs) {
                        String value = (slug == null || slug.isNull() ? "none" : slug.asText())
                                .trim().toLowerCase(Locale.ROOT);
                        if (!value.isEmpty() && !boards.get(ats).contains(value)) boards.get(ats).add(value);
                    }
                }
            } catch (IOException e) {
                throw new IllegalArgumentException("Invalid board configuration " + path, e);
            }
        }
        if (limitPerAts != null && limitPerAts != 0) {
            for (String ats : ATS_TYPES) {
                List<String> slugs = boards.get(ats);
                int end = limitPerAts > 0
                        ? Math.min(limitPerAts, slugs.size())
                        : Math.max(0, slugs.size() + limitPerAts);
                boards.put(ats, new ArrayList<>(slugs.subList(0, end)));
            }
        }
        return boards;
    }

    public static ObjectNode runFetch(Integer limitPerAts, boolean includePublicBoards) {
        Env.load(ROOT);
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        Path openJobsDir = Path.of(Env.get("OPEN_JOBS_DIR", "/opt/open-jobs"));
        Map<String, Integer> stats = runFetch(ROOT, limitPerAts, includePublicBoards, client, DEFAULT_ENDPOINTS, openJobsDir);
        return Json.MAPPER.valueToTree(stats);
    }

    static Map<String, Integer> runFetch(Path root, Integer limitPerAts, boolean includePublicBoards,
                                         HttpClient client, Endpoints endpoints, Path openJobsDir) {
        Map<String, List<String>> boards = loadBoardSlugs(root, limitPerAts);
        Semaphore semaphore = new Semaphore(CONCURRENCY);
        List<CompletableFuture<List<ObjectNode>>> tasks = new ArrayList<>();

        Map<String, CompletableFuture<List<ObjectNode>>> listings = new LinkedHashMap<>();
        for (String ats : ATS_TYPES) {
            for (String slug : boards.get(ats)) listings.put(ats + ":" + slug, fetchListing(client, endpoints, ats, slug, semaphore));
        }
        if (includePublicBoards) {
            tasks.add(fetchRemotiveAsync(client, endpoints.remotive(), null));
            tasks.add(fetchBatch(client, endpoints.remoteOk(), Duration.ofSeconds(20), null, JobFetcher::parseRemoteOk));
            tasks.add(fetchArbeitnowAsync(client, endpoints.arbeitnow(), null));
        }

        List<ObjectNode> rawJobs = new ArrayList<>();
        for (CompletableFuture<List<ObjectNode>> listing : listings.values()) {
            if (listing.join() != null) rawJobs.addAll(listing.join());
        }
        for (CompletableFuture<List<ObjectNode>> task : tasks) rawJobs.addAll(task.join());
        rawJobs.addAll(loadOpenJobsLocalExports(openJobsDir));

        int inserted = 0;
        int matched = 0;
        int closed = 0;
        Map<String, Integer> skippedReasons = new HashMap<>();
        try (JobDB db = new JobDB(root.resolve("data/jobs.db"))) {
            for (ObjectNode job : db.unsentJobs()) {
                CompletableFuture<List<ObjectNode>> listing = listings.get(Json.text(job, "source"));
                if (listing != null && isMissing(job, listing.join()) && QueueBridge.dropClosed(db, job, NotionSync::readPage)) closed++;
            }
            for (ObjectNode job : rawJobs) {
                ObjectNode verdict = Filters.evaluateJobDeterministically(
                        Json.text(job, "title"), Json.text(job, "location"), Json.text(job, "description"),
                        Json.text(job, "apply_url"), Json.text(job, "ats_type"), true);
                if (!Json.bool(verdict, "accepted", false)) {
                    skippedReasons.merge(Json.text(verdict, "reason"), 1, Integer::sum);
                    continue;
                }
                matched++;
                job.put("ats_type", Json.text(verdict, "ats_type"));
                job.put("detected_level", Json.text(verdict, "detected_level"));
                job.put("region_bucket", Json.text(verdict, "region_bucket"));
                job.put("currency_hint", Json.text(verdict, "currency_hint"));
                job.put("priority_bonus", Json.number(verdict, "priority_bonus", 0.0));
                if (db.upsertNewJob(job)) inserted++;
            }
        }

        Map<String, Integer> stats = new LinkedHashMap<>();
        stats.put("raw_fetched", rawJobs.size());
        stats.put("matched_filter", matched);
        stats.put("newly_inserted", inserted);
        stats.put("closed", closed);
        return stats;
    }

    /** True only when the company's own board answers and no longer lists the job. */
    static boolean isClosed(ObjectNode job) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL).build();
        return isClosed(client, DEFAULT_ENDPOINTS, job);
    }

    static boolean isClosed(HttpClient client, Endpoints endpoints, ObjectNode job) {
        String[] source = Json.text(job, "source").split(":", 2);
        if (source.length < 2 || !ATS_TYPES.contains(source[0])) return false;
        return isMissing(job, fetchListing(client, endpoints, source[0], source[1], null).join());
    }

    private static boolean isMissing(ObjectNode job, List<ObjectNode> listing) {
        String url = Json.text(job, "apply_url");
        return listing != null && listing.stream().noneMatch(listed -> Json.text(listed, "apply_url").equals(url));
    }

    /** All jobs on a company's board, or null when the site failed or sent something that is not a job list. */
    private static CompletableFuture<List<ObjectNode>> fetchListing(
            HttpClient client, Endpoints endpoints, String ats, String slug, Semaphore semaphore) {
        Function<JsonNode, List<ObjectNode>> parser = switch (ats) {
            case "greenhouse" -> payload -> parseGreenhouse(payload, slug);
            case "lever" -> payload -> parseLever(payload, slug);
            case "ashby" -> payload -> parseAshby(payload, slug);
            default -> payload -> parseWorkable(payload, slug);
        };
        URI uri = (switch (ats) {
            case "greenhouse" -> endpoints.greenhouse();
            case "lever" -> endpoints.lever();
            case "ashby" -> endpoints.ashby();
            default -> endpoints.workable();
        }).apply(slug);
        return fetch(client, uri, Duration.ofSeconds(15), semaphore,
                payload -> payload.isArray() || payload.path("jobs").isArray() ? parser.apply(payload) : null);
    }

    static List<ObjectNode> fetchGreenhouse(HttpClient client, String slug, URI uri) {
        return fetchBatch(client, uri, Duration.ofSeconds(15), null, payload -> parseGreenhouse(payload, slug)).join();
    }

    static List<ObjectNode> fetchLever(HttpClient client, String slug, URI uri) {
        return fetchBatch(client, uri, Duration.ofSeconds(15), null, payload -> parseLever(payload, slug)).join();
    }

    static List<ObjectNode> fetchAshby(HttpClient client, String slug, URI uri) {
        return fetchBatch(client, uri, Duration.ofSeconds(15), null, payload -> parseAshby(payload, slug)).join();
    }

    static List<ObjectNode> fetchWorkable(HttpClient client, String slug, URI uri) {
        return fetchBatch(client, uri, Duration.ofSeconds(15), null, payload -> parseWorkable(payload, slug)).join();
    }

    static List<ObjectNode> fetchRemotive(HttpClient client, Function<String, URI> uriForTerm) {
        return fetchRemotiveAsync(client, uriForTerm, null).join();
    }

    static List<ObjectNode> fetchRemoteOk(HttpClient client, URI uri) {
        return fetchBatch(client, uri, Duration.ofSeconds(20), null, JobFetcher::parseRemoteOk).join();
    }

    static List<ObjectNode> fetchArbeitnow(HttpClient client, Function<Integer, URI> uriForPage) {
        return fetchArbeitnowAsync(client, uriForPage, null).join();
    }

    private static CompletableFuture<List<ObjectNode>> fetchRemotiveAsync(
            HttpClient client, Function<String, URI> uriForTerm, Semaphore semaphore) {
        CompletableFuture<List<ObjectNode>> result = CompletableFuture.completedFuture(new ArrayList<>());
        for (String term : List.of("java", "kotlin", "spring")) {
            result = result.thenCompose(jobs -> fetchBatch(client, uriForTerm.apply(term), Duration.ofSeconds(20), semaphore,
                    payload -> parseRemotive(payload)).thenApply(batch -> {
                jobs.addAll(batch);
                return jobs;
            }));
        }
        return result;
    }

    private static CompletableFuture<List<ObjectNode>> fetchArbeitnowAsync(
            HttpClient client, Function<Integer, URI> uriForPage, Semaphore semaphore) {
        CompletableFuture<List<ObjectNode>> result = CompletableFuture.completedFuture(new ArrayList<>());
        for (int page = 1; page <= 2; page++) {
            int currentPage = page;
            result = result.thenCompose(jobs -> fetchBatch(client, uriForPage.apply(currentPage), Duration.ofSeconds(20), semaphore,
                    JobFetcher::parseArbeitnow).thenApply(batch -> {
                jobs.addAll(batch);
                return jobs;
            }));
        }
        return result;
    }

    private static List<ObjectNode> parseGreenhouse(JsonNode payload, String slug) {
        List<ObjectNode> out = new ArrayList<>();
        for (JsonNode item : array(payload, "jobs")) {
            String applyUrl = pythonText(item.get("absolute_url"));
            if (applyUrl.isEmpty()) continue;
            JsonNode location = item.get("location");
            out.add(baseJob("greenhouse", slug, Json.text(item, "title"), Json.text(location, "name"),
                    htmlToText(pythonText(item.get("content"))), applyUrl));
        }
        return out;
    }

    private static List<ObjectNode> parseLever(JsonNode payload, String slug) {
        List<ObjectNode> out = new ArrayList<>();
        if (payload == null || !payload.isArray()) return out;
        for (JsonNode item : payload) {
            String applyUrl = firstText(item, "applyUrl", "hostedUrl");
            if (applyUrl.isEmpty()) continue;
            JsonNode categories = item.get("categories");
            String location = Json.text(categories, "location");
            String workplace = pythonText(item.get("workplaceType"));
            if (!workplace.isEmpty()) location = (location + " (" + workplace + ")").trim();
            String description = firstText(item, "descriptionPlain", "description");
            out.add(baseJob("lever", slug, Json.text(item, "text"), location, htmlToText(description), applyUrl));
        }
        return out;
    }

    private static List<ObjectNode> parseAshby(JsonNode payload, String slug) {
        List<ObjectNode> out = new ArrayList<>();
        for (JsonNode item : array(payload, "jobs")) {
            String applyUrl = firstText(item, "applyUrl", "jobUrl");
            if (applyUrl.isEmpty()) continue;
            String location = pythonText(item.get("location"));
            if (Json.bool(item, "isRemote", false)) location = (location + " (Remote)").trim();
            String compensation = Json.text(item.get("compensation"), "compensationTierSummary");
            String description = compensation + "\n" + htmlToText(firstText(item, "descriptionPlain", "descriptionHtml"));
            out.add(baseJob("ashby", slug, Json.text(item, "title"), location, description, applyUrl));
        }
        return out;
    }

    private static List<ObjectNode> parseWorkable(JsonNode payload, String slug) {
        List<ObjectNode> out = new ArrayList<>();
        for (JsonNode item : array(payload, "jobs")) {
            String applyUrl = firstText(item, "url", "application_url");
            if (applyUrl.isEmpty()) continue;
            List<String> parts = new ArrayList<>();
            if (!pythonText(item.get("city")).isEmpty()) parts.add(pythonText(item.get("city")));
            if (!pythonText(item.get("country")).isEmpty()) parts.add(pythonText(item.get("country")));
            String location = String.join(", ", parts);
            if (Json.bool(item, "telecommuting", false)) location = (location + " (Remote)").trim();
            out.add(baseJob("workable", slug, Json.text(item, "title"), location,
                    htmlToText(pythonText(item.get("description"))), applyUrl));
        }
        return out;
    }

    private static List<ObjectNode> parseRemotive(JsonNode payload) {
        List<ObjectNode> out = new ArrayList<>();
        for (JsonNode item : array(payload, "jobs")) {
            String description = pythonDefault(item, "salary") + "\n"
                    + htmlToText(pythonText(item.get("description")));
            ObjectNode job = baseJob("", Json.text(item, "company_name"), Json.text(item, "title"),
                    pythonDefault(item, "candidate_required_location") + " (Remote)", description,
                    pythonText(item.get("url")));
            job.put("source", "remotive");
            out.add(job);
        }
        return out;
    }

    private static List<ObjectNode> parseRemoteOk(JsonNode payload) {
        List<ObjectNode> out = new ArrayList<>();
        if (payload == null || !payload.isArray()) return out;
        for (int i = 1; i < payload.size(); i++) {
            JsonNode item = payload.get(i);
            if (!item.isObject()) continue;
            String tags = String.join(" ", Json.strings(item.get("tags")));
            String salaryMin = pythonText(item.get("salary_min"));
            String salaryMax = pythonText(item.get("salary_max"));
            String salary = salaryMin.isEmpty() && salaryMax.isEmpty() ? "" : "USD " + salaryMin + "-" + salaryMax;
            String description = salary + "\nTags: " + tags + "\n" + htmlToText(pythonText(item.get("description")));
            ObjectNode job = baseJob("", Json.text(item, "company"), Json.text(item, "position"),
                    pythonDefault(item, "location", "Worldwide") + " (Remote)", description,
                    firstText(item, "apply_url", "url"));
            job.put("source", "remoteok");
            out.add(job);
        }
        return out;
    }

    private static List<ObjectNode> parseArbeitnow(JsonNode payload) {
        List<ObjectNode> out = new ArrayList<>();
        for (JsonNode item : array(payload, "data")) {
            String location = pythonText(item.get("location"));
            if (Json.bool(item, "remote", false)) location = (location + " (Remote)").trim();
            ObjectNode job = baseJob("", Json.text(item, "company_name"), Json.text(item, "title"), location,
                    htmlToText(pythonText(item.get("description"))), pythonText(item.get("url")));
            job.put("source", "arbeitnow");
            out.add(job);
        }
        return out;
    }

    public static List<ObjectNode> loadOpenJobsLocalExports() {
        return loadOpenJobsLocalExports(Path.of(Env.get("OPEN_JOBS_DIR", "/opt/open-jobs")));
    }

    static List<ObjectNode> loadOpenJobsLocalExports(Path openJobsDir) {
        Path exportDir = openJobsDir.resolve("exports");
        if (!Files.exists(exportDir)) return List.of();
        List<ObjectNode> out = new ArrayList<>();
        try (var stream = Files.list(exportDir)) {
            List<Path> files = stream.filter(path -> path.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString())).toList();
            for (Path jsonFile : files) {
                try {
                    JsonNode items = Json.MAPPER.readTree(Files.readString(jsonFile, StandardCharsets.UTF_8));
                    if (items.isObject()) items = items.get("jobs");
                    if (items == null || !items.isArray()) continue;
                    for (JsonNode item : items) {
                        String applyUrl = firstText(item, "url", "apply_url");
                        if (applyUrl.isEmpty()) continue;
                        String filename = jsonFile.getFileName().toString();
                        String stem = filename.substring(0, filename.length() - ".json".length());
                        ObjectNode job = baseJob("", Json.text(item, "company"), Json.text(item, "title"),
                                Json.text(item, "location"), htmlToText(pythonText(item.get("description"))), applyUrl);
                        job.put("source", "open-jobs:" + stem);
                        out.add(job);
                    }
                } catch (Exception ignored) {
                    // A bad export does not prevent other local snapshots from being ingested.
                }
            }
        } catch (IOException ignored) {
            return List.of();
        }
        return out;
    }

    public static void main(String[] args) {
        Integer limitPerAts = null;
        boolean includePublicBoards = true;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--limit-per-ats") && i + 1 < args.length) limitPerAts = Integer.valueOf(args[++i]);
            if (args[i].equals("--no-public-boards")) includePublicBoards = false;
        }
        System.out.println(Json.pretty(runFetch(limitPerAts, includePublicBoards)));
    }

    private static CompletableFuture<List<ObjectNode>> fetchBatch(
            HttpClient client, URI uri, Duration timeout, Semaphore semaphore,
            Function<JsonNode, List<ObjectNode>> parser) {
        return fetch(client, uri, timeout, semaphore, parser).thenApply(jobs -> jobs == null ? List.of() : jobs);
    }

    /** Completes with null when the request fails. */
    private static CompletableFuture<List<ObjectNode>> fetch(
            HttpClient client, URI uri, Duration timeout, Semaphore semaphore,
            Function<JsonNode, List<ObjectNode>> parser) {
        // Wait here, not in the common pool: HttpClient needs that pool to finish requests and free permits.
        if (semaphore != null) semaphore.acquireUninterruptibly();
        CompletableFuture<JsonNode> request = getJson(client, uri, timeout);
        if (semaphore != null) request = request.whenComplete((ignored, error) -> semaphore.release());
        return request.thenApply(payload -> payload == null ? null : parser.apply(payload))
                .exceptionally(error -> null);
    }

    private static CompletableFuture<JsonNode> getJson(HttpClient client, URI uri, Duration timeout) {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .header("User-Agent", USER_AGENT)
                .GET()
                .build();
        return client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                // The request timeout stops at the headers; this one also covers a stalled body.
                .orTimeout(timeout.toSeconds() * 2, java.util.concurrent.TimeUnit.SECONDS)
                .thenApply(response -> {
                    if (response.statusCode() != 200) return null;
                    try {
                        return Json.MAPPER.readTree(response.body());
                    } catch (Exception e) {
                        return null;
                    }
                })
                .exceptionally(error -> null);
    }

    private static ObjectNode baseJob(String atsType, String company, String title, String location,
                                      String description, String applyUrl) {
        ObjectNode job = Json.obj();
        job.put("source", atsType.isEmpty() ? "" : atsType + ":" + company);
        job.put("ats_type", atsType);
        job.put("company", company);
        job.put("title", title);
        job.put("location", location);
        job.put("description", description);
        job.put("apply_url", applyUrl);
        return job;
    }

    private static JsonNode array(JsonNode payload, String key) {
        JsonNode value = payload == null ? null : payload.get(key);
        return value != null && value.isArray() ? value : Json.array();
    }

    private static String firstText(JsonNode item, String first, String second) {
        String value = pythonText(item.get(first));
        return value.isEmpty() ? pythonText(item.get(second)) : value;
    }

    private static String pythonDefault(JsonNode item, String key) {
        return pythonDefault(item, key, "");
    }

    private static String pythonDefault(JsonNode item, String key, String fallback) {
        JsonNode value = item.get(key);
        return value == null ? fallback : value.isNull() ? "None" : value.asText();
    }

    private static String pythonText(JsonNode value) {
        if (value == null || value.isNull()) return "";
        if (value.isBoolean() && !value.asBoolean()) return "";
        if (value.isNumber() && value.asDouble() == 0.0) return "";
        if ((value.isArray() || value.isObject()) && value.isEmpty()) return "";
        return value.asText();
    }

    private static Endpoints defaultEndpoints() {
        return new Endpoints(
                slug -> URI.create("https://boards-api.greenhouse.io/v1/boards/" + slug + "/jobs?content=true"),
                slug -> URI.create("https://api.lever.co/v0/postings/" + slug + "?mode=json"),
                slug -> URI.create("https://api.ashbyhq.com/posting-api/job-board/" + slug + "?includeCompensation=true"),
                slug -> URI.create("https://apply.workable.com/api/v1/widget/accounts/" + slug + "?details=true"),
                term -> URI.create("https://remotive.com/api/remote-jobs?category=software-dev&search=" + term),
                URI.create("https://remoteok.com/api"),
                page -> URI.create("https://www.arbeitnow.com/api/job-board-api?page=" + page));
    }
}
