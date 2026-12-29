package com.carlos.jobagent;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ResumeBuilderTest {
    @TempDir
    Path tempDir;

    @Test
    void loadsMasterResumeFromYaml() throws Exception {
        Path yaml = tempDir.resolve("resume.yaml");
        Files.writeString(yaml, """
                header:
                  name: "Carlos"
                  default_headline: "Backend Engineer"
                summaries:
                  backend_general: "Real summary"
                """);

        ObjectNode resume = ResumeBuilder.loadMasterResume(yaml);

        assertEquals("Carlos", resume.at("/header/name").asText());
        assertEquals("Real summary", resume.at("/summaries/backend_general").asText());
    }

    @Test
    void fileStemComesFromTheCandidateName() {
        assertEquals("Ana_Teste", ResumeBuilder.fileStem("Ana Teste"));
        assertEquals("Jose_da_Conceicao", ResumeBuilder.fileStem(" José da Conceição "));
        assertEquals("a_b", ResumeBuilder.fileStem("../a/b"));
        assertEquals("Candidate", ResumeBuilder.fileStem(""));

        ObjectNode resume = Json.obj();
        resume.putObject("header").put("name", "Ana Teste");
        assertEquals(Path.of("data/resumes/Ana_Teste_abc.pdf"), ResumeBuilder.defaultPdfPath(resume, "abc"));
    }

    @Test
    void selectsBulletsByWeightedTagsWithoutChangingTieOrder() {
        ArrayNode bullets = Json.array();
        addBullet(bullets, "backend", "backend");
        addBullet(bullets, "kotlin tests", "kotlin", "testing");
        addBullet(bullets, "kotlin spring", "kotlin", "spring");
        addBullet(bullets, "second backend", "backend");
        addBullet(bullets, "microservices", "microservices");

        List<String> selected = ResumeBuilder.selectBullets(bullets, "kotlin_focused", 4);

        assertEquals(List.of("kotlin spring", "kotlin tests", "backend", "second backend"), selected);
        assertEquals(5, bullets.size());
        assertEquals(List.of(), ResumeBuilder.selectBullets(bullets, "kotlin_focused", 0));
    }

    @Test
    void rendersEscapedTailoredHtmlAndLimitsExperienceToSixBullets() {
        ObjectNode resume = sampleResume();
        resume.withObject("/header").put("name", "Carlos <&\"'>");
        resume.withObject("/summaries").put("security_focused", "  Security summary <script>  \n");
        resume.withObject("/experience/0").put("role", "Engineer <Java>");
        ArrayNode bullets = (ArrayNode) resume.at("/experience/0/bullets");
        for (int i = 1; i <= 7; i++) {
            ObjectNode bullet = bullets.addObject();
            bullet.putArray("tags").add("security");
            bullet.put("text", "Bullet " + i + " <safe>");
        }

        String html = ResumeBuilder.renderResumeHtml(
                resume, "security_focused", "Security & Backend <Engineer>");

        assertTrue(html.startsWith("<!DOCTYPE html>"));
        assertTrue(html.contains("Carlos &lt;&amp;&quot;&#x27;&gt;"));
        assertTrue(html.contains("Security &amp; Backend &lt;Engineer&gt;"));
        assertTrue(html.contains("Security summary &lt;script&gt;"));
        assertFalse(html.contains("Security summary <script>"));
        assertTrue(html.contains("Engineer &lt;Java&gt;"));
        assertTrue(html.contains("Bullet 6 &lt;safe&gt;"));
        assertFalse(html.contains("Bullet 7 &lt;safe&gt;"));
        assertTrue(html.indexOf("<strong>Application Security:</strong>")
                < html.indexOf("<strong>Frameworks &amp; Architecture:</strong>"));
        assertTrue(html.contains("English — Fluent | Portuguese — Native"));
        assertTrue(html.contains("Education &amp; Languages"));
    }

    @Test
    void fallsBackToGeneralSummaryAndDefaultHeadlineAndLoadsExampleResume() {
        ObjectNode resume = sampleResume();
        String html = ResumeBuilder.renderResumeHtml(resume, "missing_track", "");
        assertTrue(html.contains("General summary"));
        assertTrue(html.contains("Default headline"));

        ObjectNode real = ResumeBuilder.loadMasterResume(Path.of("config/master_resume.example.yaml"));
        String realHtml = ResumeBuilder.renderResumeHtml(real, "kotlin_focused", null);
        assertTrue(realHtml.contains("Kotlin"));
        assertTrue(realHtml.contains("Acme Payments"));
        assertTrue(realHtml.contains("Sample Project"));
        assertTrue(realHtml.contains("ana@example.com"));
        assertFalse(realHtml.toLowerCase().contains("remote only"));
    }

    private static void addBullet(ArrayNode bullets, String text, String... tags) {
        ObjectNode bullet = bullets.addObject();
        bullet.put("text", text);
        bullet.putArray("tags").addAll(Json.stringArray(List.of(tags)));
    }

    private static ObjectNode sampleResume() {
        ObjectNode resume = Json.obj();
        ObjectNode header = resume.putObject("header");
        header.put("name", "Carlos");
        header.put("default_headline", "Default headline");
        header.put("location", "Brazil");
        header.put("email", "carlos@example.com");
        header.put("linkedin", "linkedin.example");
        header.put("github", "github.example");
        ObjectNode summaries = resume.putObject("summaries");
        summaries.put("backend_general", "General summary");
        summaries.put("kotlin_focused", "Kotlin summary");
        summaries.put("security_focused", "Security summary");
        ObjectNode skills = resume.putObject("skills");
        for (String key : List.of("languages_and_core", "frameworks_and_architecture",
                "build_and_dependencies", "testing_and_quality", "devops_and_observability",
                "application_security", "ai_engineering")) {
            skills.putArray(key).add(key.replace('_', ' '));
        }
        ArrayNode experience = resume.putArray("experience");
        ObjectNode exp = experience.addObject();
        exp.put("role", "Engineer");
        exp.put("company", "Acme");
        exp.put("location", "Brazil");
        exp.put("period", "2023 - Present");
        exp.putArray("bullets");
        ObjectNode project = resume.putArray("projects").addObject();
        project.put("name", "Project");
        project.put("tech", "Java");
        project.putArray("bullets").add("Project bullet");
        ObjectNode education = resume.putObject("education");
        education.put("degree", "Bachelor");
        education.put("institution", "Example University");
        education.put("period", "2023 - 2027");
        resume.putArray("languages").add("English — Fluent").add("Portuguese — Native");
        return resume;
    }
}
