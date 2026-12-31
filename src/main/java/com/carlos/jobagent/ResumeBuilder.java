package com.carlos.jobagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class ResumeBuilder {
    private ResumeBuilder() {}

    public static ObjectNode loadMasterResume(Path path) {
        try {
            return Json.parseYaml(Files.readString(path));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read " + path, e);
        }
    }

    public static List<String> selectBullets(ArrayNode bullets, String focusTrack, int maxCount) {
        List<String> priorityTags = switch (focusTrack) {
            case "kotlin_focused" -> List.of("kotlin", "backend", "spring", "scale", "testing", "microservices");
            case "security_focused" -> List.of("security", "devops", "backend", "testing", "java");
            case "backend_general" -> List.of("backend", "java", "kotlin", "spring", "scale", "testing", "ai");
            default -> List.of("backend", "java", "kotlin", "spring");
        };

        List<JsonNode> ordered = new ArrayList<>();
        bullets.forEach(ordered::add);
        ordered.sort(Comparator.comparingInt((JsonNode bullet) -> scoreBullet(bullet, priorityTags)).reversed());

        int end = maxCount >= 0 ? Math.min(maxCount, ordered.size()) : Math.max(ordered.size() + maxCount, 0);
        List<String> result = new ArrayList<>(end);
        for (int i = 0; i < end; i++) result.add(ordered.get(i).get("text").asText());
        return result;
    }

    private static int scoreBullet(JsonNode bullet, List<String> priorityTags) {
        Set<String> tags = new HashSet<>(Json.strings(bullet.get("tags")));
        int score = 0;
        for (int i = 0; i < priorityTags.size(); i++) {
            if (tags.contains(priorityTags.get(i))) score += priorityTags.size() - i;
        }
        return score;
    }

    public static String renderResumeHtml(ObjectNode resume, String focusTrack, String headline) {
        String track = focusTrack == null ? "backend_general" : focusTrack;
        ObjectNode header = (ObjectNode) resume.get("header");
        JsonNode selectedSummary = resume.get("summaries").get(track);
        String summary = selectedSummary == null || selectedSummary.isNull() || selectedSummary.asText().isEmpty()
                ? resume.get("summaries").get("backend_general").asText()
                : selectedSummary.asText();
        String headlineText = headline == null || headline.isEmpty()
                ? header.get("default_headline").asText()
                : headline;

        JsonNode skills = resume.get("skills");
        List<SkillGroup> skillGroups = new ArrayList<>(List.of(
                new SkillGroup("Languages & Core", skills.get("languages_and_core")),
                new SkillGroup("Frameworks & Architecture", skills.get("frameworks_and_architecture")),
                new SkillGroup("Build & Dependencies", skills.get("build_and_dependencies")),
                new SkillGroup("Testing & Quality", skills.get("testing_and_quality")),
                new SkillGroup("DevOps & Observability", skills.get("devops_and_observability")),
                new SkillGroup("Application Security", skills.get("application_security")),
                new SkillGroup("AI Engineering", skills.get("ai_engineering"))));
        if (track.equals("security_focused")) skillGroups.add(1, skillGroups.remove(5));
        skillGroups.removeIf(group -> group.items() == null || group.items().isEmpty());

        StringBuilder skillsHtml = new StringBuilder();
        for (int i = 0; i < skillGroups.size(); i++) {
            SkillGroup group = skillGroups.get(i);
            if (i > 0) skillsHtml.append('\n');
            skillsHtml.append("<p class='skill-line'><strong>")
                    .append(escape(group.label())).append(":</strong> ")
                    .append(escape(String.join(", ", Json.strings(group.items())))).append("</p>");
        }

        StringBuilder experienceBlocks = new StringBuilder();
        for (JsonNode experience : resume.get("experience")) {
            List<String> bullets = selectBullets((ArrayNode) experience.get("bullets"), track, 6);
            StringBuilder items = new StringBuilder();
            for (int i = 0; i < bullets.size(); i++) {
                if (i > 0) items.append('\n');
                items.append("<li>").append(escape(bullets.get(i))).append("</li>");
            }
            experienceBlocks.append(("\n            <div class=\"entry\">\n"
                    + "              <div class=\"entry-head\">\n"
                    + "                <span class=\"role\">%s</span>\n"
                    + "                <span class=\"period\">%s</span>\n"
                    + "              </div>\n"
                    + "              <div class=\"entry-sub\">\n"
                    + "                <span>%s</span>\n"
                    + "                <span>%s</span>\n"
                    + "              </div>\n"
                    + "              <ul>%s</ul>\n"
                    + "            </div>\n"
                    + "            ").formatted(
                    escape(roleFor(experience, track)), escape(experience.get("period").asText()),
                    escape(experience.get("company").asText()), escape(experience.get("location").asText()), items));
        }

        StringBuilder projectBlocks = new StringBuilder();
        for (JsonNode project : resume.get("projects")) {
            List<String> bullets = Json.strings(project.get("bullets"));
            StringBuilder items = new StringBuilder();
            for (int i = 0; i < bullets.size(); i++) {
                if (i > 0) items.append('\n');
                items.append("<li>").append(escape(bullets.get(i))).append("</li>");
            }
            projectBlocks.append(("\n            <div class=\"entry\">\n"
                    + "              <div class=\"entry-head\">\n"
                    + "                <span class=\"role\">%s</span>\n"
                    + "                <span class=\"period\">%s</span>\n"
                    + "              </div>\n"
                    + "              <ul>%s</ul>\n"
                    + "            </div>\n"
                    + "            ").formatted(
                    escape(project.get("name").asText()), escape(project.get("tech").asText()), items));
        }

        JsonNode education = resume.get("education");
        String languages = String.join(" | ", Json.strings(resume.get("languages")));
        return HTML_TEMPLATE.formatted(
                escape(header.get("name").asText()), escape(headlineText),
                escape(header.get("location").asText()), escape(header.get("email").asText()),
                escape(header.get("linkedin").asText()), escape(header.get("github").asText()),
                escape(summary.strip()), skillsHtml, experienceBlocks, projectBlocks,
                escape(education.get("degree").asText()), escape(education.get("institution").asText()),
                escape(education.get("period").asText()), escape(languages));
    }

    /** A job title can have another wording for some tracks, under `role_by_track`. */
    private static String roleFor(JsonNode experience, String track) {
        return Json.text(experience.path("role_by_track"), track, experience.get("role").asText());
    }

    public static Path buildPdfSync(Path output, String focusTrack, String headline, ObjectNode resume) {
        ObjectNode resumeData = resume != null ? resume : loadMasterResume(Path.of("config/master_resume.yaml"));
        String html = renderResumeHtml(resumeData, focusTrack, headline);
        try {
            Path parent = output.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create PDF directory for " + output, e);
        }

        try (Playwright playwright = Playwright.create();
             Browser browser = playwright.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true))) {
            Page page = browser.newPage();
            page.setContent(html);
            page.pdf(new Page.PdfOptions().setPath(output).setFormat("Letter").setPrintBackground(true));
        }
        return output;
    }

    static Path defaultPdfPath(ObjectNode resume, String suffix) {
        return Path.of("data", "resumes", fileStem(resume.at("/header/name").asText()) + "_" + suffix + ".pdf");
    }

    /** Turns a person's name into a safe file name prefix: "José da Silva" -> "Jose_da_Silva". */
    static String fileStem(String name) {
        String ascii = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        String stem = ascii.replaceAll("[^A-Za-z0-9]+", "_").replaceAll("^_|_$", "");
        return stem.isEmpty() ? "Candidate" : stem;
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#x27;");
    }

    private record SkillGroup(String label, JsonNode items) {}

    private static final String HTML_TEMPLATE = """
            <!DOCTYPE html>
            <html lang="en">
            <head>
            <meta charset="utf-8" />
            <style>
              @page { size: Letter; margin: 0.42in 0.5in; }
              body {
                font-family: "Georgia", "Times New Roman", serif;
                color: #111;
                font-size: 9.4pt;
                line-height: 1.28;
                margin: 0;
              }
              header { text-align: center; margin-bottom: 8px; }
              h1 { font-size: 16pt; margin: 0 0 2px 0; letter-spacing: 0.3px; }
              .headline { font-size: 9.8pt; color: #222; margin: 0 0 3px 0; }
              .contact { font-size: 8.8pt; color: #333; }
              h2 {
                font-size: 10.2pt;
                text-transform: uppercase;
                border-bottom: 1px solid #222;
                margin: 8px 0 4px 0;
                padding-bottom: 1px;
                letter-spacing: 0.4px;
              }
              p { margin: 0 0 4px 0; text-align: justify; }
              .skill-line { margin: 1.5px 0; text-align: left; font-size: 8.9pt; }
              .entry { margin-bottom: 6px; }
              .entry-head, .entry-sub {
                display: flex;
                justify-content: space-between;
                font-size: 9.3pt;
              }
              .role { font-weight: bold; }
              .entry-sub { font-style: italic; color: #333; font-size: 8.9pt; margin-bottom: 2px; }
              ul { margin: 2px 0 0 16px; padding: 0; }
              li { margin-bottom: 2px; text-align: justify; }
            </style>
            </head>
            <body>
              <header>
                <h1>%s</h1>
                <div class="headline">%s</div>
                <div class="contact">
                  %s | %s | %s | %s
                </div>
              </header>

              <h2>Summary</h2>
              <p>%s</p>

              <h2>Skills</h2>
              %s

              <h2>Experience</h2>
              %s

              <h2>Projects</h2>
              %s

              <h2>Education &amp; Languages</h2>
              <div class="entry-head">
                <span class="role">%s — %s</span>
                <span class="period">%s</span>
              </div>
              <p style="margin-top: 2px; text-align: left;"><strong>Languages:</strong> %s</p>
            </body>
            </html>
            """;
}
