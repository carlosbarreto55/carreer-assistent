package com.carlos.jobagent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.util.ArrayList;
import java.util.List;

public final class Json {
    public static final ObjectMapper MAPPER = new ObjectMapper();
    public static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private Json() {}

    public static ObjectNode obj() { return MAPPER.createObjectNode(); }
    public static ArrayNode array() { return MAPPER.createArrayNode(); }

    public static ObjectNode parse(String text) {
        try { return (ObjectNode) MAPPER.readTree(text); }
        catch (JsonProcessingException e) { throw new IllegalArgumentException("Invalid JSON", e); }
    }

    public static ObjectNode parseYaml(String text) {
        try { return (ObjectNode) YAML.readTree(text); }
        catch (JsonProcessingException e) { throw new IllegalArgumentException("Invalid YAML", e); }
    }

    public static String text(JsonNode node, String key) { return text(node, key, ""); }
    public static String text(JsonNode node, String key, String fallback) {
        return node != null && node.has(key) && !node.get(key).isNull() ? node.get(key).asText() : fallback;
    }

    public static double number(JsonNode node, String key, double fallback) {
        return node != null && node.has(key) && node.get(key).isNumber() ? node.get(key).asDouble() : fallback;
    }

    public static boolean bool(JsonNode node, String key, boolean fallback) {
        return node != null && node.has(key) ? node.get(key).asBoolean(fallback) : fallback;
    }

    public static List<String> strings(JsonNode node) {
        List<String> result = new ArrayList<>();
        if (node != null) node.forEach(item -> result.add(item.asText()));
        return result;
    }

    public static ArrayNode stringArray(Iterable<String> values) {
        ArrayNode result = array();
        values.forEach(result::add);
        return result;
    }

    public static String pretty(JsonNode node) {
        try { return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
}
