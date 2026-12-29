package com.carlos.jobagent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

class JobFetcherTest {
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void htmlToTextMatchesBeautifulSoupBehavior() {
        assertEquals("", JobFetcher.htmlToText(null));
        assertEquals("", JobFetcher.htmlToText(""));
        assertEquals("plain  text", JobFetcher.htmlToText("plain  text"));
        assertEquals("Java Spring Boot", JobFetcher.htmlToText("<p>Java</p><p>Spring <b>Boot</b></p>"));
        assertEquals("AT&T Java", JobFetcher.htmlToText("<p>AT&amp;T Java</p>"));
    }

    @Test
    void boardLoadingMergesNormalizesDeduplicatesAndLimits(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("config"));
        Files.createDirectories(root.resolve("data"));
        Files.writeString(root.resolve("config/ats_boards.json"), """
                {"greenhouse":[" Acme ","", "beta"], "lever":["Seed"]}
                """);
        Files.writeString(root.resolve("data/ats_boards_cache.json"), """
                {"greenhouse":["BETA","Cached", 42], "ashby":[" AshbyCo "]}
                """);

        Map<String, List<String>> all = JobFetcher.loadBoardSlugs(root, null);
        assertEquals(List.of("acme", "beta", "cached", "42"), all.get("greenhouse"));
        assertEquals(List.of("seed"), all.get("lever"));
        assertEquals(List.of("ashbyco"), all.get("ashby"));
        assertEquals(List.of(), all.get("workable"));
        assertEquals(List.of("acme"), JobFetcher.loadBoardSlugs(root, 1).get("greenhouse"));
        assertEquals(all.get("greenhouse"), JobFetcher.loadBoardSlugs(root, 0).get("greenhouse"));
    }

    @Test
    void parsesAllPublicAtsPayloadsAndSkipsJobsWithoutApplyUrl() throws Exception {
        Map<String, String> responses = new ConcurrentHashMap<>();
        responses.put("/greenhouse", """
                {"jobs":[
                  {"title":"Backend Engineer","absolute_url":"https://boards.greenhouse.io/acme/1","location":{"name":"Remote"},"content":"<p>Java &amp; Kotlin</p>"},
                  {"title":"Missing URL","content":"ignored"}
                ]}
                """);
        responses.put("/lever", """
                [
                  {"text":"Backend Engineer","applyUrl":"https://jobs.lever.co/acme/1","categories":{"location":"Brazil"},"workplaceType":"remote","descriptionPlain":"Spring Boot"},
                  {"text":"Fallback URL","hostedUrl":"https://jobs.lever.co/acme/2","description":"<b>Java</b>"}
                ]
                """);
        responses.put("/ashby", """
                {"jobs":[{
                  "title":"Backend Engineer","jobUrl":"https://jobs.ashbyhq.com/acme/1","location":"Worldwide","isRemote":true,
                  "compensation":{"compensationTierSummary":"USD 80k"},"descriptionHtml":"<p>Kotlin</p>"
                }]}
                """);
        responses.put("/workable", """
                {"jobs":[{
                  "title":"Backend Engineer","application_url":"https://apply.workable.com/acme/j/1","city":"Sao Paulo","country":"Brazil","telecommuting":true,
                  "description":"<p>Java</p>"
                }]}
                """);
        startServer(responses);
        HttpClient client = HttpClient.newHttpClient();
        URI base = baseUri();

        List<ObjectNode> greenhouse = JobFetcher.fetchGreenhouse(client, "Acme", base.resolve("/greenhouse"));
        assertEquals(1, greenhouse.size());
        assertJob(greenhouse.get(0), "greenhouse:Acme", "greenhouse", "Acme", "Remote", "Java & Kotlin");

        List<ObjectNode> lever = JobFetcher.fetchLever(client, "acme", base.resolve("/lever"));
        assertEquals(2, lever.size());
        assertEquals("Brazil (remote)", lever.get(0).get("location").asText());
        assertEquals("https://jobs.lever.co/acme/2", lever.get(1).get("apply_url").asText());

        List<ObjectNode> ashby = JobFetcher.fetchAshby(client, "acme", base.resolve("/ashby"));
        assertEquals("Worldwide (Remote)", ashby.get(0).get("location").asText());
        assertEquals("USD 80k\nKotlin", ashby.get(0).get("description").asText());

        List<ObjectNode> workable = JobFetcher.fetchWorkable(client, "acme", base.resolve("/workable"));
        assertEquals("Sao Paulo, Brazil (Remote)", workable.get(0).get("location").asText());
        assertEquals("Java", workable.get(0).get("description").asText());
    }

    @Test
    void failedOrMalformedResponsesProduceEmptyBatches() throws Exception {
        startServer(Map.of("/bad", "not-json", "/missing", "{}"));
        HttpClient client = HttpClient.newHttpClient();
        assertEquals(List.of(), JobFetcher.fetchGreenhouse(client, "x", baseUri().resolve("/bad")));
        assertEquals(List.of(), JobFetcher.fetchLever(client, "x", baseUri().resolve("/lever-array-required")));
        assertEquals(List.of(), JobFetcher.fetchAshby(client, "x", baseUri().resolve("/not-found")));
    }

    @Test
    void publicBoardParsersRetainRemoteAndCompensationDetails() throws Exception {
        Map<String, String> responses = new ConcurrentHashMap<>();
        responses.put("/remotive?category=software-dev&search=java", """
                {"jobs":[{"company_name":"Acme","title":"Java Backend","candidate_required_location":"LATAM","salary":"USD 50k","description":"<b>Spring</b>","url":"https://jobs.lever.co/acme/1"}]}
                """);
        responses.put("/remotive?category=software-dev&search=kotlin", "{\"jobs\":[]}");
        responses.put("/remotive?category=software-dev&search=spring", "{\"jobs\":[]}");
        responses.put("/remoteok", """
                [{"legal":"metadata"},{"company":"Beta","position":"Kotlin Backend","location":"Worldwide","tags":["java","kotlin"],"salary_min":60000,"salary_max":80000,"description":"<p>Remote</p>","url":"https://jobs.ashbyhq.com/beta/1"}]
                """);
        responses.put("/arbeitnow?page=1", """
                {"data":[{"company_name":"Gamma","title":"Backend","location":"Berlin","remote":true,"description":"Java","url":"https://boards.greenhouse.io/gamma/1"}]}
                """);
        responses.put("/arbeitnow?page=2", "{\"data\":[]}");
        startServer(responses);
        HttpClient client = HttpClient.newHttpClient();
        URI base = baseUri();

        List<ObjectNode> remotive = JobFetcher.fetchRemotive(client, term -> base.resolve("/remotive?category=software-dev&search=" + term));
        assertEquals(1, remotive.size());
        assertEquals("LATAM (Remote)", remotive.get(0).get("location").asText());
        assertEquals("USD 50k\nSpring", remotive.get(0).get("description").asText());

        List<ObjectNode> remoteOk = JobFetcher.fetchRemoteOk(client, base.resolve("/remoteok"));
        assertEquals("USD 60000-80000\nTags: java kotlin\nRemote", remoteOk.get(0).get("description").asText());

        List<ObjectNode> arbeitnow = JobFetcher.fetchArbeitnow(client, page -> base.resolve("/arbeitnow?page=" + page));
        assertEquals("Berlin (Remote)", arbeitnow.get(0).get("location").asText());
    }

    @Test
    void openJobsLoadsArraysAndJobObjectsAndIgnoresBadFiles(@TempDir Path root) throws Exception {
        Path exports = root.resolve("exports");
        Files.createDirectories(exports);
        Files.writeString(exports.resolve("one.json"), """
                [{"company":"Acme","title":"Backend","location":"Remote","description":"<b>Java</b>","url":"https://jobs.lever.co/acme/1"}]
                """);
        Files.writeString(exports.resolve("two.json"), """
                {"jobs":[{"company":"Beta","title":"Backend","apply_url":"https://jobs.ashbyhq.com/beta/1"},{"title":"No URL"}]}
                """);
        Files.writeString(exports.resolve("bad.json"), "broken");

        List<ObjectNode> jobs = JobFetcher.loadOpenJobsLocalExports(root);
        assertEquals(2, jobs.size());
        assertEquals("open-jobs:one", jobs.get(0).get("source").asText());
        assertEquals("Java", jobs.get(0).get("description").asText());
        assertEquals("open-jobs:two", jobs.get(1).get("source").asText());
        assertEquals(List.of(), JobFetcher.loadOpenJobsLocalExports(root.resolve("absent")));
    }

    @Test
    void manyBoardsDoNotDeadlock(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("config"));
        String slugs = String.join(",", java.util.stream.IntStream.range(0, 200).mapToObj(i -> "\"c" + i + "\"").toList());
        Files.writeString(root.resolve("config/ats_boards.json"), "{\"greenhouse\":[" + slugs + "]}");
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            try { Thread.sleep(20); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            byte[] body = "{\"jobs\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        JobFetcher.Endpoints endpoints = new JobFetcher.Endpoints(slug -> baseUri().resolve("/" + slug),
                slug -> baseUri(), slug -> baseUri(), slug -> baseUri(), term -> baseUri(), baseUri(), page -> baseUri());

        assertTimeoutPreemptively(java.time.Duration.ofSeconds(15), () -> JobFetcher.runFetch(root, null, false,
                HttpClient.newHttpClient(), endpoints, root.resolve("open-jobs")));
        assertEquals(200, calls.get());
    }

    @Test
    void closedJobsLeaveTheQueueOnlyWhenTheBoardAnswers(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("config"));
        Files.writeString(root.resolve("config/ats_boards.json"), "{\"greenhouse\":[\"acme\",\"down\",\"odd\"]}");
        startServer(Map.of("/acme", "{\"jobs\":[{\"title\":\"Open\",\"absolute_url\":\"https://boards.greenhouse.io/acme/1\"}]}",
                "/odd", "{\"error\":\"try later\"}"));
        JobFetcher.Endpoints endpoints = new JobFetcher.Endpoints(slug -> baseUri().resolve("/" + slug),
                slug -> baseUri(), slug -> baseUri(), slug -> baseUri(), term -> baseUri(), baseUri(), page -> baseUri());
        HttpClient client = HttpClient.newHttpClient();
        try (JobDB db = new JobDB(root.resolve("data/jobs.db"))) {
            String open = addJob(db, "greenhouse:acme", 1, "ready");
            List<String> closed = List.of(addJob(db, "greenhouse:acme", 2, "ready"), addJob(db, "greenhouse:acme", 3, "new"),
                    addJob(db, "greenhouse:acme", 4, "needs_answer"));
            List<String> kept = List.of(open, addJob(db, "greenhouse:down", 5, "ready"), addJob(db, "greenhouse:odd", 6, "ready"),
                    addJob(db, "remotive", 7, "ready"));
            String sent = addJob(db, "greenhouse:acme", 8, "applied");

            for (String uid : kept) assertFalse(JobFetcher.isClosed(client, endpoints, db.getJob(uid)));
            for (String uid : closed) assertTrue(JobFetcher.isClosed(client, endpoints, db.getJob(uid)));

            assertEquals(3, JobFetcher.runFetch(root, null, false, client, endpoints, root.resolve("open-jobs")).get("closed"));
            for (String uid : closed) assertEquals("dropped", db.getJob(uid).get("status").asText());
            for (String uid : kept) assertEquals("ready", db.getJob(uid).get("status").asText());
            assertEquals("applied", db.getJob(sent).get("status").asText());
        }
    }

    private static String addJob(JobDB db, String source, int id, String status) {
        String url = "https://boards.greenhouse.io/acme/" + id;
        db.upsertNewJob(Json.obj().put("source", source).put("ats_type", "greenhouse").put("company", "acme")
                .put("title", "Backend").put("apply_url", url));
        String uid = JobDB.makeJobUid("greenhouse", "acme", url, "Backend");
        db.updateJobResult(uid, Json.obj().put("status", status));
        return uid;
    }

    @Test
    void runFetchFiltersAndDeduplicatesInSqlite(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("config"));
        Files.writeString(root.resolve("config/ats_boards.json"), "{\"greenhouse\":[\"acme\"]}");
        startServer(Map.of("/greenhouse", """
                {"jobs":[
                  {"title":"Junior Backend Engineer - Java","absolute_url":"https://boards.greenhouse.io/acme/1","location":{"name":"Remote - Worldwide"},"content":"Java Spring Boot. Salary USD 70000."},
                  {"title":"Senior Backend Engineer - Java","absolute_url":"https://boards.greenhouse.io/acme/2","location":{"name":"Remote"},"content":"Java Spring Boot."}
                ]}
                """));
        JobFetcher.Endpoints endpoints = new JobFetcher.Endpoints(
                slug -> baseUri().resolve("/greenhouse"), slug -> baseUri().resolve("/lever"),
                slug -> baseUri().resolve("/ashby"), slug -> baseUri().resolve("/workable"),
                term -> baseUri().resolve("/remotive"), baseUri().resolve("/remoteok"),
                page -> baseUri().resolve("/arbeitnow"));

        Map<String, Integer> first = JobFetcher.runFetch(root, null, false,
                HttpClient.newHttpClient(), endpoints, root.resolve("open-jobs"));
        assertEquals(Map.of("raw_fetched", 2, "matched_filter", 1, "newly_inserted", 1, "closed", 0), first);
        Map<String, Integer> second = JobFetcher.runFetch(root, null, false,
                HttpClient.newHttpClient(), endpoints, root.resolve("open-jobs"));
        assertEquals(0, second.get("newly_inserted"));

        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + root.resolve("data/jobs.db"));
             var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT * FROM jobs")) {
            assertTrue(rows.next());
            assertEquals("greenhouse", rows.getString("ats_type"));
            assertEquals("junior", rows.getString("detected_level"));
            assertEquals("international", rows.getString("region_bucket"));
            assertEquals("USD", rows.getString("currency_hint"));
            assertFalse(rows.next());
        }
    }

    private void assertJob(ObjectNode job, String source, String ats, String company, String location, String description) {
        assertEquals(source, job.get("source").asText());
        assertEquals(ats, job.get("ats_type").asText());
        assertEquals(company, job.get("company").asText());
        assertEquals(location, job.get("location").asText());
        assertEquals(description, job.get("description").asText());
    }

    private URI baseUri() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    private void startServer(Map<String, String> responses) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> respond(exchange, responses));
        server.start();
    }

    static void respond(HttpExchange exchange, Map<String, String> responses) throws IOException {
        String key = exchange.getRequestURI().toString();
        String body = responses.get(key);
        int status = body == null ? 404 : 200;
        if (body == null) body = "not found";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
