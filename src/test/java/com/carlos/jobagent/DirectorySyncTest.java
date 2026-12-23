package com.carlos.jobagent;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DirectorySyncTest {
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void syncCleansDeduplicatesLimitsFallsBackAndWritesCache(@TempDir Path root) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = switch (exchange.getRequestURI().getPath()) {
                case "/greenhouse-first" -> null;
                case "/greenhouse" -> """
                        # comment
                        Acme
                        https://boards.greenhouse.io/Beta/
                        acme
                          Gamma///
                        
                        """;
                case "/lever" -> " LeverCo\nOther\n";
                case "/ashby-first" -> "AshbyCo\n";
                case "/workable" -> throw new java.io.IOException("simulated disconnect");
                default -> null;
            };
            if (body == null) {
                exchange.sendResponseHeaders(404, -1);
            } else {
                byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
            exchange.close();
        });
        server.start();
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());

        Map<String, List<URI>> sources = new LinkedHashMap<>();
        sources.put("greenhouse", List.of(base.resolve("/greenhouse-first"), base.resolve("/greenhouse")));
        sources.put("lever", List.of(base.resolve("/lever")));
        sources.put("ashby", List.of(base.resolve("/ashby-first"), base.resolve("/ashby-unused")));
        sources.put("workable", List.of(base.resolve("/workable"), base.resolve("/workable-fallback")));

        Path cache = root.resolve("data/ats_boards_cache.json");
        Map<String, Integer> counts = DirectorySync.syncDirectory(
                2, HttpClient.newHttpClient(), sources, cache);

        assertEquals(Map.of("greenhouse", 2, "lever", 2, "ashby", 1, "workable", 0), counts);
        assertTrue(Files.exists(cache));
        var json = Json.MAPPER.readTree(Files.readString(cache));
        assertEquals("acme", json.get("greenhouse").get(0).asText());
        assertEquals("beta", json.get("greenhouse").get(1).asText());
        assertEquals("leverco", json.get("lever").get(0).asText());
        assertEquals("ashbyco", json.get("ashby").get(0).asText());
        assertEquals(0, json.get("workable").size());
    }

    @Test
    void syncWritesEmptyCacheWhenEverySourceFails(@TempDir Path root) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.start();
        URI url = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/directory");
        Map<String, List<URI>> sources = new LinkedHashMap<>();
        for (String ats : List.of("greenhouse", "lever", "ashby", "workable")) {
            sources.put(ats, List.of(url));
        }

        Path cache = root.resolve("nested/cache.json");
        assertEquals(Map.of("greenhouse", 0, "lever", 0, "ashby", 0, "workable", 0),
                DirectorySync.syncDirectory(300, HttpClient.newHttpClient(), sources, cache));
        var json = Json.MAPPER.readTree(Files.readString(cache));
        assertEquals(4, json.size());
        json.fields().forEachRemaining(field -> assertEquals(0, field.getValue().size()));
    }
}
