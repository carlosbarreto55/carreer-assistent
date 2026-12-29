package com.carlos.jobagent;

import com.fasterxml.jackson.databind.node.ObjectNode;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class DirectorySync {
    private static final Path ROOT = Path.of("").toAbsolutePath();
    private static final Path CACHE_PATH = ROOT.resolve("data/ats_boards_cache.json");
    private static final List<String> ATS_TYPES = List.of("greenhouse", "lever", "ashby", "workable");
    private static final Map<String, List<URI>> CANDIDATE_SOURCES = candidateSources();

    private DirectorySync() {}

    public static Map<String, Integer> syncDirectory(int maxPerAts) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        return syncDirectory(maxPerAts, client, CANDIDATE_SOURCES, CACHE_PATH);
    }

    static Map<String, Integer> syncDirectory(int maxPerAts, HttpClient client,
                                               Map<String, List<URI>> sources, Path cachePath) {
        Map<String, List<String>> merged = new LinkedHashMap<>();
        for (String ats : ATS_TYPES) merged.put(ats, new ArrayList<>());

        for (String ats : ATS_TYPES) {
            for (URI url : sources.getOrDefault(ats, List.of())) {
                try {
                    HttpRequest request = HttpRequest.newBuilder(url)
                            .timeout(Duration.ofSeconds(20))
                            .GET()
                            .build();
                    HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                    if (response.statusCode() != 200) continue;

                    List<String> cleaned = new ArrayList<>();
                    for (String rawLine : response.body().split("\\R", -1)) {
                        if (rawLine.isBlank() || rawLine.startsWith("#")) continue;
                        String line = rawLine.trim().toLowerCase(java.util.Locale.ROOT);
                        line = line.replaceAll("/+$", "");
                        String slug = line.substring(line.lastIndexOf('/') + 1);
                        if (!slug.isEmpty() && !cleaned.contains(slug)) cleaned.add(slug);
                        if (cleaned.size() >= maxPerAts) break;
                    }
                    merged.put(ats, cleaned);
                    break;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception ignored) {
                    // Try the next known location; directory layout changes must not abort the sync.
                }
            }
        }

        if (merged.values().stream().allMatch(List::isEmpty)) {
            throw new IllegalStateException("No company list could be downloaded; keeping the current one");
        }

        ObjectNode output = Json.obj();
        ATS_TYPES.forEach(ats -> output.set(ats, Json.stringArray(merged.get(ats))));
        try {
            Files.createDirectories(cachePath.getParent());
            Files.writeString(cachePath, Json.pretty(output), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot write " + cachePath, e);
        }

        Map<String, Integer> counts = new LinkedHashMap<>();
        ATS_TYPES.forEach(ats -> counts.put(ats, merged.get(ats).size()));
        return counts;
    }

    public static void main(String[] args) {
        int maxPerAts = 300;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--max-per-ats") && i + 1 < args.length) {
                maxPerAts = Integer.parseInt(args[++i]);
            }
        }
        Map<String, Integer> counts = syncDirectory(maxPerAts);
        ObjectNode result = Json.obj();
        result.set("cached_slugs", Json.MAPPER.valueToTree(counts));
        result.put("file", CACHE_PATH.toString());
        System.out.println(Json.pretty(result));
    }

    private static Map<String, List<URI>> candidateSources() {
        String base = "https://raw.githubusercontent.com/storesignalhq/ats-job-boards/main/";
        Map<String, List<URI>> sources = new LinkedHashMap<>();
        for (String ats : ATS_TYPES) {
            sources.put(ats, List.of(URI.create(base + ats + ".txt"), URI.create(base + "data/" + ats + ".txt")));
        }
        return Map.copyOf(sources);
    }
}
