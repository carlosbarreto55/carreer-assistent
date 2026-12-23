package com.carlos.jobagent;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Playwright;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class FormFillerTest {
    private static Playwright playwright;
    private static Browser browser;
    private FakeAtsServer site;

    @TempDir Path tmp;
    private Path pdf;

    @BeforeAll static void startBrowser() {
        playwright = Playwright.create();
        browser = playwright.chromium().launch(new com.microsoft.playwright.BrowserType.LaunchOptions().setHeadless(true));
        FormFiller.settleSeconds = 0.5;
    }

    @AfterAll static void stopBrowser() {
        if (browser != null) browser.close();
        if (playwright != null) playwright.close();
    }

    @BeforeEach void startSite() throws Exception {
        site = new FakeAtsServer();
        pdf = tmp.resolve("resume.pdf");
        Files.writeString(pdf, "%PDF-1.4 test");
    }

    @AfterEach void stopSite() { site.close(); }

    private static ObjectNode personal() {
        ObjectNode p = Json.obj();
        p.put("first_name", "Ana"); p.put("last_name", "Teste"); p.put("full_name", "Ana Teste");
        p.put("email", "ana@example.com"); p.put("phone", "+55 11 90000-0000");
        p.put("location", "Brazil"); p.put("location_city", "São Paulo, SP, Brazil");
        p.put("linkedin_url", "https://linkedin.example/ana"); p.put("github_url", "https://github.example/ana");
        p.put("portfolio_url", "https://ana.example");
        return p;
    }

    private static FormFiller.AskFn answers() {
        return questions -> {
            ObjectNode result = Json.obj();
            for (var q : questions) {
                String id = q.get("id").asText();
                switch (q.get("label").asText()) {
                    case "Why do you want to work here?" -> result.put(id, "I like backend work.");
                    case "Do you require sponsorship?" -> result.put(id, "Yes");
                    case "Are you authorized to work in the US?" -> result.put(id, "No");
                    case "Which languages do you use?" -> result.set(id, Json.stringArray(List.of("Java", "Kotlin")));
                    case "How did you hear about us?" -> result.put(id, "Company Careers Page");
                    case "Can you start within 30 days?" -> result.put(id, "Yes");
                    default -> result.putNull(id);
                }
            }
            return result;
        };
    }

    private FormFiller.Outcome attempt(String slug) {
        return attempt(slug, true, answers(), null);
    }

    private FormFiller.Outcome attempt(String slug, boolean submit, FormFiller.AskFn ask, FormFiller.CodeFn codeFn) {
        try (BrowserContext context = browser.newContext()) {
            return FormFiller.applyToJob(context.newPage(), site.base + slug, personal(), pdf, ask, submit, 4, 4, 0, codeFn);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"simple", "embedded", "landing"})
    void fillsAndSendsEveryField(String slug) {
        FormFiller.Outcome outcome = attempt(slug);
        assertEquals("applied", outcome.status());
        assertEquals("confirmed_by_site", outcome.reason());
        assertEquals(1, site.received.size());
        String body = site.received.get(0).body();
        assertTrue(body.contains("Ana")); assertTrue(body.contains("ana@example.com"));
        assertTrue(body.contains("I like backend work.")); assertTrue(body.contains("resume.pdf"));
        assertFalse(body.contains("bot@example.com"));
    }

    @Test void customDropdownAndButtons() {
        assertEquals("applied", attempt("combobox").status());
        assertTrue(site.received.get(0).body().contains("Company Careers Page"));
        assertTrue(site.received.get(0).body().contains("Yes"));
    }

    @Test void pickOptionMatchesExactMeaning() {
        assertEquals(1, FormFiller.pickOption("Brazil", List.of("Canada +1", "Brazil +55")));
        assertNull(FormFiller.pickOption("Brazil", List.of("Brazil, Indiana, United States")));
        assertEquals(1, FormFiller.pickOption("No", List.of("None of these", "no")));
    }

    @Test void realSiteDetails() {
        AtomicInteger calls = new AtomicInteger();
        FormFiller.AskFn ask = questions -> {
            ObjectNode result = Json.obj();
            for (var q : questions) {
                String id = q.get("id").asText(), label = q.get("label").asText();
                switch (label) {
                    case "Legal First Name" -> result.put(id, "Ana");
                    case "Country" -> result.put(id, "Brazil");
                    case "Privacy statement Accept", "I consent to the processing of my data" -> result.put(id, "Yes");
                    case "Location (City)" -> result.put(id, calls.get() == 0 ? "Brazil" : "Manaus, Brazil");
                    default -> result.putNull(id);
                }
            }
            return result;
        };
        FormFiller.Outcome first = attempt("real_like", true, ask, null);
        assertEquals("needs_answer", first.status());
        assertEquals("Location (City)", first.reason());
        calls.incrementAndGet();
        assertEquals("applied", attempt("real_like", true, ask, null).status());
    }

    @Test void personCanFinishCodeStep() {
        assertEquals("emailed_code", attempt("code").reason());
        try (BrowserContext context = browser.newContext()) {
            context.newPage().addInitScript("setTimeout(() => { if (location.href.includes('submit')) { document.querySelector('#c').value='OK'; document.querySelector('button').click(); } }, 2000)");
            assertEquals("applied", FormFiller.applyToJob(context.pages().get(0), site.base + "code", personal(), pdf, answers(), true, 4, 3, 4, null).status());
        }
    }

    @Test void dryRunSendsNothing() {
        assertEquals("dry_run", attempt("simple", false, answers(), null).status());
        assertTrue(site.received.isEmpty());
    }

    @ParameterizedTest @CsvSource({
        "captcha_invisible,applied,confirmed_by_site,1",
        "captcha_visible,blocked,captcha,0",
        "captcha_on_submit,blocked,captcha,0",
        "login,blocked,login,0",
        "bot_wall,blocked,bot_wall,0",
        "unknown,needs_answer,CPF,0",
        "consent,needs_answer,I agree to the privacy policy,0",
        "closed,failed,form_not_found,0",
        "code,blocked,emailed_code,1",
        "spam,blocked,flagged_as_spam,1",
        "rejects,failed,form_rejected_fields,1",
        "silent,unconfirmed,no_confirmation_seen,1"
    })
    void stopsAndReportsReason(String slug, String status, String reason, int posts) {
        FormFiller.Outcome outcome = attempt(slug);
        assertEquals(status, outcome.status()); assertEquals(reason, outcome.reason()); assertEquals(posts, site.received.size());
    }

    @Test void preexistingThankYouTextIsNotNewConfirmation() {
        FormFiller.Outcome outcome = attempt("preexisting_thanks");
        assertEquals("unconfirmed", outcome.status());
        assertEquals("no_confirmation_seen", outcome.reason());
    }

    @Test void emailCodeIsFilledAndVerified() {
        AtomicInteger calls = new AtomicInteger();
        FormFiller.Outcome outcome = attempt("code_checked", true, answers(), since -> { calls.incrementAndGet(); assertNotNull(since); return "AB12CD34"; });
        assertEquals("applied", outcome.status()); assertEquals(1, calls.get());
    }

    @Test void splitCodeBoxesAreFilled() {
        assertEquals("applied", attempt("code_split", true, answers(), since -> "AB12CD34").status());
    }

    @Test void passwordlessLoginNeverCallsProvider() {
        AtomicInteger calls = new AtomicInteger();
        FormFiller.Outcome outcome = attempt("passwordless_after_submit", true, answers(), since -> { calls.incrementAndGet(); return "AB12CD34"; });
        assertEquals("blocked", outcome.status()); assertEquals("login", outcome.reason()); assertEquals(0, calls.get());
    }

    @Test void thankYouDoesNotSkipCode() {
        AtomicInteger calls = new AtomicInteger();
        FormFiller.Outcome outcome = attempt("code_thanks", true, answers(), since -> { calls.incrementAndGet(); return "AB12CD34"; });
        assertEquals("applied", outcome.status()); assertEquals(1, calls.get());
    }

    @Test void rejectedCodeDoesNotResubmit() {
        FormFiller.Outcome outcome = attempt("code_checked", true, answers(), since -> "WRONG99");
        assertEquals("blocked", outcome.status()); assertEquals("emailed_code", outcome.reason()); assertEquals(1, site.received.size());
    }

    @Test void mailboxFailureDoesNotCrash() {
        FormFiller.Outcome outcome = attempt("code_checked", true, answers(), since -> { throw new IllegalStateException("mailbox unavailable"); });
        assertEquals("blocked", outcome.status()); assertEquals("emailed_code", outcome.reason());
    }

    @Test void noBrazilianPlaceIsDropped() {
        FormFiller.AskFn ask = questions -> { throw new FormFiller.NotEligible("no_brazil_option: State"); };
        FormFiller.Outcome outcome = attempt("simple", true, ask, null);
        assertEquals("dropped", outcome.status()); assertTrue(site.received.isEmpty());
    }
}
