package com.carlos.jobagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Picks the parts of the master resume that fit one job. The LLM only returns ids and exact skill names, and
 * the resume is assembled from the master file, so a claim that is not written there cannot appear.
 */
final class ResumeTailor {
    record Tailored(ObjectNode resume, String track, String headline) {}

    private static final int MAX_BULLETS = 6;
    private static final int MAX_PROJECTS = 2;
    private static final int MAX_HEADLINE_SKILLS = 4;

    private ResumeTailor() {}

    /** Anything missing or invalid in the LLM reply falls back to the given track and the master resume. */
    static Tailored tailor(LlmClient llm, ObjectNode job, ObjectNode master, String fallbackTrack) {
        String description = plainText(Json.text(job, "description"));
        ObjectNode resume = withSkillVariants(master, Json.text(job, "title") + " " + description);
        ObjectNode choice;
        try {
            choice = llm.chooseResumeParts(job, description, menu(resume));
        } catch (IllegalArgumentException e) {
            System.err.println("[tailor] unreadable reply, using the untailored resume: " + e.getMessage());
            choice = Json.obj();
        }
        return apply(resume, choice, fallbackTrack);
    }

    /** What the LLM may choose from. */
    static ObjectNode menu(ObjectNode resume) {
        ObjectNode menu = Json.obj();
        ArrayNode experience = menu.putArray("experience");
        for (int i = 0; i < resume.path("experience").size(); i++) {
            JsonNode entry = resume.path("experience").get(i);
            ObjectNode item = experience.addObject().put("company", Json.text(entry, "company"));
            ObjectNode bullets = item.putObject("bullets");
            byId("e" + i + "b", entry.path("bullets")).forEach((id, bullet) -> bullets.put(id, Json.text(bullet, "text")));
        }
        menu.putObject("projects").setAll(byId("p", resume.path("projects")));
        menu.set("skills", resume.path("skills"));
        return menu;
    }

    static Tailored apply(ObjectNode resume, ObjectNode choice, String fallbackTrack) {
        ObjectNode result = resume.deepCopy();
        String track = Json.text(choice, "focus_track");
        if (!resume.path("summaries").has(track)) track = fallbackTrack;

        for (int i = 0; i < resume.path("experience").size(); i++) {
            Map<String, JsonNode> bullets = byId("e" + i + "b", resume.path("experience").get(i).path("bullets"));
            ArrayNode chosen = Json.array();
            // Without tags the renderer keeps this order instead of sorting by track.
            for (JsonNode bullet : pick(bullets, choice.path("bullets"), MAX_BULLETS)) {
                chosen.addObject().put("text", Json.text(bullet, "text"));
            }
            if (!chosen.isEmpty()) ((ObjectNode) result.path("experience").get(i)).set("bullets", chosen);
        }

        // Projects marked `always_show` first, then the chosen ones; file order fills what is left.
        Map<String, JsonNode> projects = byId("p", resume.path("projects"));
        LinkedHashSet<JsonNode> shown = new LinkedHashSet<>();
        projects.values().stream().filter(project -> project.path("always_show").asBoolean()).forEach(shown::add);
        shown.addAll(pick(projects, choice.path("projects"), projects.size()));
        shown.addAll(projects.values());
        result.putArray("projects").addAll(shown.stream().limit(MAX_PROJECTS).toList());

        List<String> skills = knownSkills(resume, choice.path("skills"));
        if (!skills.isEmpty()) {
            for (Map.Entry<String, JsonNode> group : resume.path("skills").properties()) {
                List<String> items = new ArrayList<>(skills);
                items.retainAll(Json.strings(group.getValue()));
                result.withObject("/skills").set(group.getKey(), Json.stringArray(items));
            }
        }
        return new Tailored(result, track, headline(resume, knownSkills(resume, choice.path("headline_skills"))));
    }

    /** "Backend Software Engineer — Java & Kotlin" keeps its first part; the skills come from the job match. */
    private static String headline(ObjectNode resume, List<String> skills) {
        String defaultHeadline = resume.at("/header/default_headline").asText();
        if (skills.isEmpty()) return defaultHeadline;
        List<String> names = skills.stream().limit(MAX_HEADLINE_SKILLS)
                .map(skill -> skill.replaceAll("\\s*\\(.*", "").replaceAll(",.*", "")).toList();
        return defaultHeadline.split(" — ", 2)[0] + " — " + String.join(", ", names);
    }

    private static List<String> knownSkills(ObjectNode resume, JsonNode chosen) {
        List<String> known = new ArrayList<>();
        resume.path("skills").forEach(group -> known.addAll(Json.strings(group)));
        List<String> result = unique(chosen);
        result.retainAll(known);
        return result;
    }

    /** Applies the wording that the candidate wrote for jobs that mention certain terms. The first match wins. */
    static ObjectNode withSkillVariants(ObjectNode master, String jobText) {
        ObjectNode resume = master.deepCopy();
        for (JsonNode variant : master.path("skill_variants")) {
            boolean mentioned = Json.strings(variant.path("when_job_mentions")).stream().anyMatch(term ->
                    Pattern.compile("(?i)(?<!\\w)" + Pattern.quote(term) + "(?!\\w)").matcher(jobText).find());
            if (!mentioned) continue;
            for (JsonNode group : resume.path("skills")) {
                for (int i = 0; i < group.size(); i++) {
                    if (group.get(i).asText().equals(Json.text(variant, "skill"))) {
                        ((ArrayNode) group).set(i, Json.text(variant, "text"));
                    }
                }
            }
        }
        return resume;
    }

    /** Job boards send HTML, often escaped, which would use up most of the space in the prompt. */
    static String plainText(String html) {
        return unescape(unescape(html)).replaceAll("<[^>]{1,2000}>", " ").replaceAll("\\s+", " ").strip();
    }

    private static String unescape(String text) {
        return text.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
                .replace("&nbsp;", " ").replace("&amp;", "&");
    }

    /** Numbers the items in file order: p0, p1... */
    private static Map<String, JsonNode> byId(String prefix, JsonNode items) {
        Map<String, JsonNode> result = new LinkedHashMap<>();
        for (int i = 0; i < items.size(); i++) result.put(prefix + i, items.get(i));
        return result;
    }

    private static List<JsonNode> pick(Map<String, JsonNode> items, JsonNode ids, int max) {
        return unique(ids).stream().filter(items::containsKey).limit(max).map(items::get).toList();
    }

    private static List<String> unique(JsonNode values) {
        return new ArrayList<>(new LinkedHashSet<>(Json.strings(values)));
    }
}
