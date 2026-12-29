package com.carlos.jobagent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class FiltersTest {
    private static ObjectNode verdict(String title, String location) {
        return Filters.evaluateJobDeterministically(
                title, location, "Kotlin and Java backend services. $90,000 USD.",
                "https://boards.greenhouse.io/acme/jobs/7", "", true);
    }

    @Test
    void prioritizesJuniorInternationalUsdOverMidAndBrazil() {
        ObjectNode juniorUsd = Filters.evaluateJobDeterministically(
                "Junior Backend Engineer (Java / Kotlin)", "Remote - Worldwide",
                "Build Spring Boot and Kotlin microservices. Compensation: $65,000 USD/year. 100% remote.",
                "https://boards.greenhouse.io/acme/jobs/101", "", true);
        ObjectNode midInternational = Filters.evaluateJobDeterministically(
                "Backend Software Engineer II - Java", "Remote (LATAM)",
                "Spring Boot microservices, Kafka, Redis. Salary: $85,000 USD.",
                "https://jobs.lever.co/acme/202", "", true);
        ObjectNode midBrazil = Filters.evaluateJobDeterministically(
                "Desenvolvedor Backend Pleno Java / Spring Boot", "Remoto - Brasil",
                "Vaga remota CLT ou PJ, Java 17, Spring Boot e Kotlin.",
                "https://boards.greenhouse.io/nubank/jobs/303", "", true);

        assertTrue(juniorUsd.get("accepted").asBoolean());
        assertEquals("junior", juniorUsd.get("detected_level").asText());
        assertEquals("USD", juniorUsd.get("currency_hint").asText());
        assertEquals(3.7, juniorUsd.get("priority_bonus").asDouble());
        assertEquals("greenhouse", juniorUsd.get("ats_type").asText());
        assertTrue(midInternational.get("accepted").asBoolean());
        assertEquals("mid", midInternational.get("detected_level").asText());
        assertEquals(2.1, midInternational.get("priority_bonus").asDouble());
        assertTrue(midBrazil.get("accepted").asBoolean());
        assertEquals("brazil", midBrazil.get("region_bucket").asText());
        assertEquals("BRL", midBrazil.get("currency_hint").asText());
        assertEquals(1.5, midBrazil.get("priority_bonus").asDouble());
        assertTrue(juniorUsd.get("priority_bonus").asDouble()
                > midInternational.get("priority_bonus").asDouble());
        assertTrue(midInternational.get("priority_bonus").asDouble()
                > midBrazil.get("priority_bonus").asDouble());
    }

    @Test
    void rejectsUnsupportedSeniorOnsiteGeoRestrictedAndroidAndHiddenSenior() {
        ObjectNode senior = Filters.evaluateJobDeterministically(
                "Senior Backend Engineer - Java", "Remote - Worldwide",
                "Java Spring Boot microservices.", "https://boards.greenhouse.io/acme/jobs/1", "", true);
        ObjectNode onsite = Filters.evaluateJobDeterministically(
                "Junior Java Backend Developer", "Sao Paulo (Onsite)",
                "Java Spring Boot in office 5 days a week.", "https://boards.greenhouse.io/acme/jobs/2", "", true);
        ObjectNode usOnly = Filters.evaluateJobDeterministically(
                "Junior Backend Engineer (Kotlin) - US only", "Remote - US",
                "Kotlin + Spring Boot.", "https://jobs.ashbyhq.com/acme/3", "", true);
        ObjectNode android = Filters.evaluateJobDeterministically(
                "Junior Android Engineer (Kotlin)", "Remote - Global",
                "Kotlin Android mobile app development.", "https://jobs.lever.co/acme/4", "", true);
        ObjectNode workday = Filters.evaluateJobDeterministically(
                "Junior Java Backend Engineer", "Remote - Global", "Java Spring Boot.",
                "https://company.myworkdayjobs.com/en-US/jobs/5", "", true);
        ObjectNode hiddenSenior = Filters.evaluateJobDeterministically(
                "Backend Engineer", "Remote", "Java. 6+ years of experience required.",
                "https://jobs.lever.co/acme/6", "", true);

        assertEquals("excluded_title_seniority_or_role", senior.get("reason").asText());
        assertEquals("not_confirmed_remote", onsite.get("reason").asText());
        assertEquals("title_geo_restricted", usOnly.get("reason").asText());
        assertEquals("android_mobile_role", android.get("reason").asText());
        assertEquals("unsupported_ats:workday", workday.get("reason").asText());
        assertEquals("mid", workday.get("detected_level").asText());
        assertEquals("global", workday.get("region_bucket").asText());
        assertEquals("", workday.get("currency_hint").asText());
        assertEquals(0.0, workday.get("priority_bonus").asDouble());
        assertEquals("hidden_senior_years_requirement", hiddenSenior.get("reason").asText());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "https://evil.example/jobs.lever.co/acme",
        "https://jobs.lever.co.evil.example/acme",
        "https://jobs.lever.co@evil.example/acme",
        "https://evil.example/?next=jobs.lever.co/acme",
        "http://jobs.lever.co/acme"
    })
    void rejectsAtsHostSpoofingEvenWithTrustedHint(String hostileUrl) {
        ObjectNode result = Filters.evaluateJobDeterministically(
                "Junior Backend Engineer - Java", "Remote", "Java Spring Boot services.",
                hostileUrl, "lever", true);

        assertFalse(result.get("accepted").asBoolean());
        assertTrue(result.get("reason").asText().startsWith("unsupported_ats:")
                || result.get("reason").asText().startsWith("ats_hint_url_mismatch:"));
    }

    @Test void acceptsExactHttpsAtsHostWithHint() {
        ObjectNode result = Filters.evaluateJobDeterministically(
                "Junior Backend Engineer - Java", "Remote", "Java Spring Boot services.",
                "https://jobs.lever.co/acme/123", "lever", true);
        assertTrue(result.get("accepted").asBoolean());
    }

    @Test
    void rejectsMissingBackendStackAndRemoteSignalsInFilterOrder() {
        assertEquals("not_backend_title", Filters.evaluateJobDeterministically(
                "Product Support Specialist", "Remote", "Java Spring Boot",
                "https://jobs.lever.co/acme/a", "", true).get("reason").asText());
        assertEquals("missing_java_spring_kotlin_stack", Filters.evaluateJobDeterministically(
                "Backend Engineer", "Remote", "Build APIs with Go",
                "https://jobs.lever.co/acme/b", "", true).get("reason").asText());
        assertEquals("not_confirmed_remote", verdict("Backend Software Engineer II", "New York")
                .get("reason").asText());
        assertEquals("not_confirmed_remote", Filters.evaluateJobDeterministically(
                "Backend Engineer", "New York", "Java. Remote work is sometimes possible.",
                "https://jobs.lever.co/acme/c", "", true).get("reason").asText());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Remote US", "Remote - US", "Remote Canada", "US-Remote, Chicago",
            "San Francisco (Remote)", "Remote - India", "Remote", "Remote (LATAM)", "Remoto - Brasil"
    })
    void anyRemoteLocationPasses(String location) {
        ObjectNode result = verdict("Backend Software Engineer II", location);
        assertTrue(result.get("accepted").asBoolean(), result.get("reason").asText());
    }

    @ParameterizedTest
    @MethodSource("restrictedTitles")
    void titleRegionRestrictionBlocks(String title, boolean accepted) {
        ObjectNode result = verdict(title, "Remote");
        assertEquals(accepted, result.get("accepted").asBoolean(), result.get("reason").asText());
    }

    static Stream<Arguments> restrictedTitles() {
        return Stream.of(
                Arguments.of("Backend Engineer (US only)", false),
                Arguments.of("Backend Engineer - U.S. Only", false),
                Arguments.of("Backend Engineer, USA-only", false),
                Arguments.of("Backend Engineer (Remote, European Union only)", false),
                Arguments.of("Backend Engineer - Europe Union only", false),
                Arguments.of("Backend Engineer (EU Only)", false),
                Arguments.of("Backend Engineer - UK residents", false),
                Arguments.of("Backend Engineer (only in Canada)", false),
                Arguments.of("Desenvolvedor Backend (apenas EUA)", false),
                Arguments.of("Backend Engineer (Remote only)", true),
                Arguments.of("Backend Engineer - LATAM only", true),
                Arguments.of("Backend Engineer (Brazil only)", true),
                Arguments.of("Backend Engineer - US", true),
                Arguments.of("Backend Engineer, Europe", true));
    }

    @ParameterizedTest
    @CsvSource({
            "https://boards.greenhouse.io/a, greenhouse",
            "https://job-boards.greenhouse.io/a, greenhouse",
            "https://jobs.lever.co/a, lever",
            "https://jobs.eu.lever.co/a, lever",
            "https://jobs.ashbyhq.com/a, ashby",
            "https://apply.workable.com/a, workable",
            "https://a.myworkdayjobs.com/x, workday",
            "https://workday.example/a, external",
            "https://a.gupy.io/x, gupy",
            "https://linkedin.com/jobs/1, linkedin",
            "https://example.com, external"
    })
    void detectsAtsFromUrl(String url, String expected) {
        assertEquals(expected, Filters.detectAtsFromUrl(url));
    }

    @Test
    void detectsCaseInsensitiveAndNullUrls() {
        assertEquals("GREENHOUSE".toLowerCase(), Filters.detectAtsFromUrl("HTTPS://BOARDS.GREENHOUSE.IO/A"));
        assertEquals("external", Filters.detectAtsFromUrl(null));
        assertEquals("external", Filters.detectAtsFromUrl(""));
    }

    @Test
    void unsupportedAtsCanBeAllowedButHintCannotOverrideUntrustedUrl() {
        ObjectNode externalAllowed = Filters.evaluateJobDeterministically(
                "Junior Backend Engineer", "Remote", "Kotlin", "https://example.com/job", "", false);
        assertTrue(externalAllowed.get("accepted").asBoolean());
        assertEquals("external", externalAllowed.get("ats_type").asText());
        assertEquals(2.6, externalAllowed.get("priority_bonus").asDouble());

        ObjectNode hinted = Filters.evaluateJobDeterministically(
                "Backend Engineer", "Remote", "Java", "https://example.com/job", "greenhouse", true);
        assertFalse(hinted.get("accepted").asBoolean());
        assertEquals("ats_hint_url_mismatch:external", hinted.get("reason").asText());
    }

    @Test
    void detectsJuniorFromDescriptionUnlessFivePlusYearsAndUsesExplicitRemotePhrase() {
        ObjectNode junior = Filters.evaluateJobDeterministically(
                "Backend Engineer", "São Paulo",
                "Entry-level Java engineer. 5 years welcome. Fully remote.",
                "https://jobs.lever.co/acme/junior", "", true);
        assertTrue(junior.get("accepted").asBoolean());
        assertEquals("junior", junior.get("detected_level").asText());
    }

    @ParameterizedTest
    @CsvSource({
            "Pessoa Desenvolvedora Back-end Pleno, Modelo de trabalho 100% remoto, true",
            "Pessoa Desenvolvedora Java, Atuação 100% remota, true",
            "Engenheiro(a) de Software Júnior, Modelo remoto, true",
            "Engenheira de Software Pleno, Vaga remota, true",
            "Pessoa Desenvolvedora Especialista Java, Modelo remoto, false",
            "Pessoa Desenvolvedora Java, Modelo 100% presencial em São Paulo, false"
    })
    void readsPortuguesePostings(String title, String workModel, boolean accepted) {
        ObjectNode verdict = Filters.evaluateJobDeterministically(title, "Brasil", "Java e Spring Boot. " + workModel,
                "https://job-boards.greenhouse.io/acme/jobs/1", "greenhouse", true);
        assertEquals(accepted, verdict.get("accepted").asBoolean(), verdict.toString());
    }

    @ParameterizedTest
    @CsvSource({
            "Grupo QuintoAndar | Software Engineer - All Levels (Affirmative for PwD), pwd, true",
            "Engenheiro(a) de Software Júnior | Vaga exclusiva para Pessoa com Deficiência, pwd, true",
            "Desenvolvedor Java (exclusiva PCD), pwd, true",
            "Desenvolvedor Java (vaga também para PCD), pwd, false",
            "Backend Software Engineer - Vaga afirmativa para mulheres, women, true",
            "Backend Engineer (Women's Health), women, false",
            "Backend Software Engineer - Vaga afirmativa para mulheres, pwd, false",
            "Backend Software Engineer, women, false"
    })
    void recognizesJobsReservedForAGroup(String title, String group, boolean reserved) {
        assertEquals(reserved, Filters.isReservedForAny(java.util.List.of(group), title));
        assertFalse(Filters.isReservedForAny(java.util.List.of(), title));
    }

    @Test
    void unknownAffirmativeGroupIsAnError() {
        assertThrows(IllegalArgumentException.class, () -> Filters.isReservedForAny(java.util.List.of("woman"), ""));
    }
}
