package com.carlos.jobagent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ResumeTailorTest {
    private final ObjectNode resume = Json.parseYaml("""
            header: {name: Ana, default_headline: "Backend Engineer — Java", location: Brazil, email: a, linkedin: l, github: g}
            summaries: {backend_general: General, security_focused: Security}
            skills:
              languages_and_core: ["Java (17)", Kotlin]
              frameworks_and_architecture: [Kafka]
              devops_and_observability: ["AWS (EC2, S3)", Kibana, Grafana]
            skill_variants:
              - {skill: "AWS (EC2, S3)", when_job_mentions: [GCP], text: "AWS (EC2, S3), transferable to GCP"}
            experience:
              - role: Engineer
                role_by_track: {security_focused: Engineer & Security Champion}
                company: Acme
                location: Brazil
                period: "2023"
                bullets:
                  - {tags: [backend], text: First}
                  - {tags: [security], text: Second}
                  - {tags: [backend], text: Third}
              - {role: Intern, company: Old, location: Brazil, period: "2022", bullets: [{tags: [backend], text: Only}]}
            projects:
              - {name: One, tech: Java, bullets: [a]}
              - {name: Two, tech: Python, bullets: [b]}
              - {name: Three, tech: SQL, bullets: [c]}
            education: {degree: BSc, institution: Uni, period: "2023"}
            languages: [English]
            """);

    @Test
    void showsOnlyTheChosenPartsInTheChosenOrder() {
        ResumeTailor.Tailored tailored = ResumeTailor.apply(resume, Json.parse("""
                {"focus_track":"backend_general","bullets":["e0b2","e0b0","e0b2"],"projects":["p1"],
                 "skills":["Kibana","Java (17)"],"headline_skills":["Java (17)","Kibana"]}"""), "security_focused");

        String html = ResumeBuilder.renderResumeHtml(tailored.resume(), tailored.track(), tailored.headline());

        assertEquals("Backend Engineer — Java, Kibana", tailored.headline());
        assertTrue(html.indexOf("Third") < html.indexOf("First"));
        assertFalse(html.contains("Second"));
        assertFalse(html.contains("Grafana"));
        assertFalse(html.contains("Frameworks &amp; Architecture"), "an empty skill group is not shown");
        assertFalse(html.contains("Champion"));
        assertTrue(html.contains("<li>Only</li>"), "a company without chosen bullets keeps its own");
        assertTrue(html.contains(">Two<") && html.contains(">One<") && !html.contains(">Three<"),
                "the chosen project, then file order up to the limit");
    }

    @Test
    void alwaysShowProjectStaysWithTheChosenOne() {
        ObjectNode pinned = resume.deepCopy();
        ((ObjectNode) pinned.at("/projects/1")).put("always_show", true);

        ObjectNode result = ResumeTailor.apply(pinned, Json.parse("{\"projects\":[\"p2\",\"p0\"]}"), "backend_general").resume();

        assertEquals(2, result.path("projects").size());
        assertEquals("Two", result.at("/projects/0/name").asText());
        assertEquals("Three", result.at("/projects/1/name").asText());
    }

    @Test
    void ignoresAnythingThatIsNotInTheMasterResume() {
        ResumeTailor.Tailored tailored = ResumeTailor.apply(resume, Json.parse("""
                {"focus_track":"rust","bullets":["e9b9","Invented"],"projects":["p7"],
                 "skills":["Rust","Kotlin"],"headline_skills":["Rust"]}"""), "backend_general");

        assertEquals("backend_general", tailored.track());
        assertEquals("Backend Engineer — Java", tailored.headline());
        assertEquals(3, tailored.resume().at("/experience/0/bullets").size());
        assertEquals(2, tailored.resume().at("/projects").size());
        assertFalse(tailored.resume().toString().contains("Rust"));
    }

    @Test
    void securityTrackUsesItsOwnJobTitle() {
        ResumeTailor.Tailored tailored = ResumeTailor.apply(resume, Json.obj(), "security_focused");

        String html = ResumeBuilder.renderResumeHtml(tailored.resume(), tailored.track(), tailored.headline());

        assertTrue(html.contains("Engineer &amp; Security Champion"));
    }

    @Test
    void skillVariantNeedsTheWholeWordInTheJob() {
        ObjectNode gcp = ResumeTailor.withSkillVariants(resume, "We run on gcp.");
        assertTrue(Json.strings(gcp.at("/skills/devops_and_observability")).contains("AWS (EC2, S3), transferable to GCP"));
        assertEquals(resume, ResumeTailor.withSkillVariants(resume, "We run on AWS and XGCPX"));
    }

    @Test
    void menuNumbersBulletsAndProjects() {
        ObjectNode menu = ResumeTailor.menu(resume);
        assertEquals("Third", menu.at("/experience/0/bullets/e0b2").asText());
        assertEquals("Only", menu.at("/experience/1/bullets/e1b0").asText());
        assertEquals("Two", menu.at("/projects/p1/name").asText());
    }

    @Test
    void plainTextRemovesEscapedHtml() {
        assertEquals("Java & Kafka", ResumeTailor.plainText("&lt;p&gt;Java &amp;amp;&lt;/p&gt; <b>Kafka</b>"));
        assertEquals("", ResumeTailor.plainText(""));
    }
}
