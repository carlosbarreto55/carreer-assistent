package com.carlos.jobagent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

public final class Env {
    private static Map<String, String> values = new HashMap<>();

    private Env() {}

    public static synchronized void load(Path root) {
        values = new HashMap<>();
        Path file = root.resolve(".env");
        if (!Files.exists(file)) return;
        try {
            for (String raw : Files.readAllLines(file)) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#") || !line.contains("=")) continue;
                String[] pair = line.split("=", 2);
                String value = pair[1].trim();
                if ((value.startsWith("\"") && value.endsWith("\"")) || (value.startsWith("'") && value.endsWith("'"))) {
                    value = value.substring(1, value.length() - 1);
                }
                values.put(pair[0].trim(), value);
            }
        } catch (IOException e) { throw new IllegalStateException("Cannot read " + file, e); }
    }

    public static String get(String key) { return get(key, ""); }
    public static String get(String key, String fallback) {
        String system = System.getenv(key);
        if (system != null && !system.isBlank()) return system.trim();
        return values.getOrDefault(key, fallback).trim();
    }

    public static String required(String key) {
        String value = get(key);
        if (value.isEmpty()) throw new IllegalStateException(key + " is not set in .env");
        return value;
    }

    public static int integer(String key, int fallback) { return Integer.parseInt(get(key, Integer.toString(fallback))); }
    public static double decimal(String key, double fallback) { return Double.parseDouble(get(key, Double.toString(fallback))); }
}
