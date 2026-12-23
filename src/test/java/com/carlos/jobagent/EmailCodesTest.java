package com.carlos.jobagent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.OutputStream;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class EmailCodesTest {
    private static final String USERNAME = "applications@example.com";
    private static final EmailCodes.MailboxSettings SETTINGS = new EmailCodes.MailboxSettings(
            USERNAME, "fake-app-password", Duration.ZERO, Duration.ZERO);

    private static ObjectNode job() {
        return Json.obj().put("ats_type", "greenhouse").put("company", "Acme");
    }

    private static MimeMessage verificationEmail(String company, String code, Instant sentAt) throws Exception {
        return verificationEmail(company, code, sentAt, false, "no-reply@us.greenhouse-mail.io",
                USERNAME, null, null, true, null);
    }

    private static MimeMessage verificationEmail(String company, String code, Instant sentAt, boolean html,
            String sender, String recipient, String subject, String body, boolean authenticated,
            String authenticationResults) throws Exception {
        MimeMessage message = new MimeMessage(Session.getInstance(new Properties()));
        message.setFrom(new InternetAddress(sender, "Greenhouse"));
        message.setRecipients(Message.RecipientType.TO, InternetAddress.parse(recipient));
        message.setSentDate(Date.from(sentAt));
        message.setSubject(subject != null ? subject : "Security code for your application to " + company, "UTF-8");
        String domain = sender.substring(sender.lastIndexOf('@') + 1);
        if (authenticationResults != null) {
            message.setHeader("Authentication-Results", authenticationResults);
        } else if (authenticated) {
            message.setHeader("Authentication-Results", "mx.google.com; spf=pass smtp.mailfrom=" + domain
                    + "; dkim=pass header.d=" + domain);
        }
        if (html) {
            message.setContent("<html><body><p>Security code</p><h1>" + code + "</h1></body></html>", "text/html; charset=UTF-8");
        } else {
            message.setText(body != null ? body
                    : "Enter this 8-character security code to verify your application: " + code, "UTF-8");
        }
        message.saveChanges();
        return message;
    }

    private static final class FakeMailbox implements EmailCodes.Mailbox {
        private final List<Message> inbox = new ArrayList<>();
        private final List<Message> spam = new ArrayList<>();
        private final List<String> folders = new ArrayList<>();
        private String username;
        private String password;
        private boolean closed;

        @Override
        public void login(String username, String password) {
            this.username = username;
            this.password = password;
        }

        @Override
        public List<Message> recentMessages(String folder, Instant since) {
            folders.add(folder);
            return List.copyOf(folder.equals("INBOX") ? inbox : spam);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static String find(FakeMailbox mailbox, Instant since) {
        return EmailCodes.waitForEmailCode(job(), since, mailbox, SETTINGS);
    }

    @Test
    void gmailPropertiesRequireTlsIdentityValidationAndPeek() {
        Properties properties = EmailCodes.gmailProperties();

        assertEquals("imaps", properties.getProperty("mail.store.protocol"));
        assertEquals("true", properties.getProperty("mail.imaps.ssl.checkserveridentity"));
        assertNotEquals("*", properties.getProperty("mail.imaps.ssl.trust"));
        assertEquals("true", properties.getProperty("mail.imaps.peek"));
        assertTrue(properties.containsKey("mail.imaps.connectiontimeout"));
        assertTrue(properties.containsKey("mail.imaps.timeout"));
        assertTrue(properties.containsKey("mail.imaps.writetimeout"));
    }

    @Test
    void returnsMatchingCodeWithoutChangingMailboxAndLogsInWithConfiguredCredentials() throws Exception {
        Instant now = Instant.now();
        FakeMailbox mailbox = new FakeMailbox();
        mailbox.inbox.add(verificationEmail("Acme", "AB12CD34", now));

        assertEquals("AB12CD34", find(mailbox, now.minusSeconds(5)));
        assertEquals(List.of("INBOX", "[Gmail]/Spam"), mailbox.folders);
        assertEquals(USERNAME, mailbox.username);
        assertEquals("fake-app-password", mailbox.password);
        assertTrue(mailbox.closed);
    }

    @Test
    void extractsCodeFromHtmlOnlyEmail() throws Exception {
        Instant now = Instant.now();
        FakeMailbox mailbox = new FakeMailbox();
        mailbox.inbox.add(verificationEmail("Acme", "ZX98CV76", now, true,
                "no-reply@us.greenhouse-mail.io", USERNAME, null, null, true, null));

        assertEquals("ZX98CV76", find(mailbox, now.minusSeconds(5)));
    }

    @Test
    void newestMatchingCodeWinsAcrossInboxAndSpam() throws Exception {
        Instant now = Instant.now();
        FakeMailbox mailbox = new FakeMailbox();
        mailbox.inbox.add(verificationEmail("Acme", "OLD111", now));
        mailbox.spam.add(verificationEmail("Acme", "NEW222", now.plusSeconds(1)));

        assertEquals("NEW222", find(mailbox, now.minusSeconds(5)));
    }

    @Test
    void sameSecondCodeSurvivesSubsecondSubmissionPrecision() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS).plusMillis(900);
        FakeMailbox mailbox = new FakeMailbox();
        mailbox.inbox.add(verificationEmail("Acme", "SAME88", now.truncatedTo(ChronoUnit.SECONDS)));

        assertEquals("SAME88", find(mailbox, now));
    }

    @Test
    void extractsNumericCodeFromPortugueseApplicationMessage() throws Exception {
        Instant now = Instant.now();
        FakeMailbox mailbox = new FakeMailbox();
        mailbox.inbox.add(verificationEmail("Acme", "123456", now, false,
                "no-reply@us.greenhouse-mail.io", USERNAME,
                "Código de verificação para sua candidatura na Acme",
                "Seu código de verificação é 123456. Não compartilhe este código.", true, null));

        assertEquals("123456", find(mailbox, now.minusSeconds(5)));
    }

    @Test
    void detachedMessageIsReadableAfterLazySourceIsUnavailable() throws Exception {
        Session session = Session.getInstance(new Properties());
        class LazyMessage extends MimeMessage {
            boolean unavailable;
            LazyMessage(Session session) { super(session); }
            @Override public void writeTo(OutputStream output) throws java.io.IOException, jakarta.mail.MessagingException {
                super.writeTo(output);
                unavailable = true;
            }
            @Override public Object getContent() {
                if (unavailable) throw new IllegalStateException("folder closed");
                return "application code";
            }
        }
        LazyMessage source = new LazyMessage(session);
        source.setText("application code");

        MimeMessage detached = EmailCodes.detachMessage(source, session);

        assertThrows(IllegalStateException.class, source::getContent);
        assertEquals("application code", detached.getContent().toString().trim());
    }

    @Test
    void missingCredentialsFailClosedBeforeMailboxLogin() {
        FakeMailbox mailbox = new FakeMailbox();
        EmailCodes.MailboxSettings missing = new EmailCodes.MailboxSettings("", "", Duration.ZERO, Duration.ZERO);

        assertThrows(EmailCodes.EmailCodeError.class,
                () -> EmailCodes.waitForEmailCode(job(), Instant.now(), mailbox, missing));
        assertNull(mailbox.username);
        assertTrue(mailbox.closed);
    }

    static Stream<Arguments> rejectedMessages() throws Exception {
        Instant now = Instant.now();
        return Stream.of(
                Arguments.of(verificationEmail("Another Company", "WRONG99", now)),
                Arguments.of(verificationEmail("AcmeOther", "WRONG99", now)),
                Arguments.of(verificationEmail("Acme", "LOGIN99", now, false,
                        "no-reply@us.greenhouse-mail.io", USERNAME, "Security code to sign in to Acme",
                        "Use this security code to sign in: LOGIN99", true, null)),
                Arguments.of(verificationEmail("Acme", "NOAUTH99", now, false,
                        "no-reply@us.greenhouse-mail.io", USERNAME, null, null, false, null)),
                Arguments.of(verificationEmail("Acme", "MIXED99", now, false,
                        "no-reply@us.greenhouse-mail.io", USERNAME, null, null, true,
                        "mx.google.com; spf=fail smtp.mailfrom=us.greenhouse-mail.io; "
                                + "dkim=fail header.d=greenhouse-mail.io; dkim=pass header.d=attacker.example")),
                Arguments.of(verificationEmail("Acme", "OLD999", now.minus(Duration.ofMinutes(10)))),
                Arguments.of(verificationEmail("Acme", "FUTURE99", now.plus(Duration.ofMinutes(10)))),
                Arguments.of(verificationEmail("Acme", "FAKE99", now, false,
                        "no-reply@greenhouse-mail.io.evil.example", USERNAME, null, null, true, null)),
                Arguments.of(verificationEmail("Acme", "OTHER99", now, false,
                        "no-reply@us.greenhouse-mail.io", "other@example.com", null, null, true, null)));
    }

    @ParameterizedTest
    @MethodSource("rejectedMessages")
    void rejectsUnrelatedUnauthenticatedOldOrFutureMessages(MimeMessage message) {
        Instant now = Instant.now();
        FakeMailbox mailbox = new FakeMailbox();
        mailbox.inbox.add(message);

        assertNull(find(mailbox, now.minusSeconds(5)));
    }
}
