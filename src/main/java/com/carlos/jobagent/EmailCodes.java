package com.carlos.jobagent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.mail.Address;
import jakarta.mail.BodyPart;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.Store;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.search.ComparisonTerm;
import jakarta.mail.search.ReceivedDateTerm;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class EmailCodes {
    private static final List<String> FOLDERS = List.of("INBOX", "[Gmail]/Spam");
    private static final Map<String, List<String>> ATS_SENDER_DOMAINS = Map.of(
            "greenhouse", List.of("greenhouse.io", "greenhouse-mail.io"),
            "lever", List.of("lever.co"),
            "ashby", List.of("ashbyhq.com"),
            "workable", List.of("workable.com"));
    private static final Pattern APPLICATION_SUBJECT_RE = Pattern.compile(
            "\\b(application|candidatura)\\b", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern CODE_RE = Pattern.compile(
            "(?:\\b(?:security|verification|validation|confirmation|one.?time)[\\s-]+(?:pass)?code\\b|"
                    + "\\bc[oó]digo de (?:seguran[cç]a|verifica[cç][aã]o|valida[cç][aã]o|confirma[cç][aã]o)\\b)"
                    + ".{0,160}?\\b((?-i:[A-Z0-9]{6,10}))\\b",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.DOTALL);
    private static final Pattern SPF_PASS_RE = Pattern.compile("\\bspf=pass\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern DKIM_PASS_RE = Pattern.compile("\\bdkim=pass\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern MAILFROM_RE = Pattern.compile("\\bsmtp\\.mailfrom=([^\\s;]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HEADER_D_RE = Pattern.compile("\\bheader\\.d=([^\\s;]+)", Pattern.CASE_INSENSITIVE);

    private EmailCodes() {}

    public static final class EmailCodeError extends RuntimeException {
        public EmailCodeError(String message) {
            super(message);
        }

        public EmailCodeError(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public record MailboxSettings(String username, String password, Duration timeout, Duration poll) {}

    /** Mailbox seam for deterministic tests; production uses an IMAPS implementation. */
    public interface Mailbox extends AutoCloseable {
        void login(String username, String password) throws MessagingException;

        List<Message> recentMessages(String folder, Instant since) throws MessagingException;

        @Override
        void close() throws MessagingException;
    }

    public static Properties gmailProperties() {
        Properties properties = new Properties();
        properties.setProperty("mail.store.protocol", "imaps");
        properties.setProperty("mail.imaps.ssl.enable", "true");
        properties.setProperty("mail.imaps.ssl.checkserveridentity", "true");
        properties.setProperty("mail.imaps.peek", "true");
        properties.setProperty("mail.imaps.connectiontimeout", "10000");
        properties.setProperty("mail.imaps.timeout", "10000");
        properties.setProperty("mail.imaps.writetimeout", "10000");
        return properties;
    }

    public static String waitForEmailCode(ObjectNode job, Instant since) {
        String username = Env.get("EMAIL_USERNAME");
        String password = Env.get("EMAIL_APP_PASSWORD");
        if (username.isEmpty() || password.isEmpty()) {
            throw new EmailCodeError("EMAIL_USERNAME and EMAIL_APP_PASSWORD are required");
        }
        MailboxSettings settings = new MailboxSettings(username, password,
                durationSeconds(Env.decimal("EMAIL_CODE_TIMEOUT_SECONDS", 180)),
                durationSeconds(Env.decimal("EMAIL_CODE_POLL_SECONDS", 10)));
        String host = Env.get("EMAIL_IMAP_HOST", "imap.gmail.com");
        int port = Env.integer("EMAIL_IMAP_PORT", 993);
        return waitForEmailCode(job, since, new GmailMailbox(host, port), settings);
    }

    /** Uses environment configuration with the supplied mailbox. */
    public static String waitForEmailCode(ObjectNode job, Instant since, Mailbox mailbox) {
        MailboxSettings settings = new MailboxSettings(Env.get("EMAIL_USERNAME"), Env.get("EMAIL_APP_PASSWORD"),
                durationSeconds(Env.decimal("EMAIL_CODE_TIMEOUT_SECONDS", 180)),
                durationSeconds(Env.decimal("EMAIL_CODE_POLL_SECONDS", 10)));
        return waitForEmailCode(job, since, mailbox, settings);
    }

    /** Fully injectable overload used by tests without changing production matching or polling. */
    public static String waitForEmailCode(ObjectNode job, Instant since, Mailbox mailbox, MailboxSettings settings) {
        Instant threshold = since.truncatedTo(ChronoUnit.SECONDS).minusSeconds(1);
        try (mailbox) {
            if (settings.username().isEmpty() || settings.password().isEmpty()) {
                throw new EmailCodeError("EMAIL_USERNAME and EMAIL_APP_PASSWORD are required");
            }
            mailbox.login(settings.username(), settings.password());
            long timeoutNanos = settings.timeout().toNanos();
            long started = System.nanoTime();
            while (true) {
                Match best = null;
                for (String folder : FOLDERS) {
                    for (Message message : mailbox.recentMessages(folder, threshold)) {
                        try {
                            Match match = matchingCode(message, job, threshold, settings.username());
                            if (match != null && (best == null || match.sentAt().isAfter(best.sentAt()))) best = match;
                        } catch (MessagingException | IOException e) {
                            // Ignore malformed or undecodable messages and keep searching.
                        }
                    }
                }
                if (best != null) return best.code();
                long elapsed = System.nanoTime() - started;
                long remaining = timeoutNanos - elapsed;
                if (remaining <= 0) return null;
                long sleepMillis = Math.min(settings.poll().toMillis(), Math.max(1, remaining / 1_000_000));
                if (sleepMillis > 0) Thread.sleep(sleepMillis);
            }
        } catch (EmailCodeError e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EmailCodeError("Interrupted while waiting for email code", e);
        } catch (MessagingException | IllegalArgumentException | ArithmeticException e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            throw new EmailCodeError(truncate(message, 200), e);
        }
    }

    private static Match matchingCode(Message message, ObjectNode job, Instant since, String username)
            throws MessagingException, IOException {
        Date sentDate = message.getSentDate();
        if (sentDate == null) return null;
        Instant sentAt = sentDate.toInstant();
        if (sentAt.isBefore(since) || sentAt.isAfter(Instant.now().plusSeconds(120))) return null;
        if (!isExpectedRecipient(message, username)) return null;

        List<String> allowed = ATS_SENDER_DOMAINS.getOrDefault(Json.text(job, "ats_type"), List.of());
        String sender = senderDomain(message);
        if (!allowedDomain(sender, allowed) || !authenticatedSender(message, allowed)) return null;
        String subject = message.getSubject();
        if (subject == null || !APPLICATION_SUBJECT_RE.matcher(subject).find()) return null;
        String text = subject + "\n" + messageText(message);
        String company = Json.text(job, "company");
        Pattern companyPattern = Pattern.compile("(?<!\\w)" + Pattern.quote(company) + "(?!\\w)",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS);
        if (!companyPattern.matcher(text).find()) return null;
        Matcher code = CODE_RE.matcher(text);
        return code.find() ? new Match(sentAt, code.group(1)) : null;
    }

    private static boolean isExpectedRecipient(Message message, String username) throws MessagingException {
        for (String header : List.of("To", "Delivered-To")) {
            String[] values = message.getHeader(header);
            if (values == null) continue;
            for (String value : values) {
                try {
                    for (InternetAddress address : InternetAddress.parseHeader(value, false)) {
                        if (username.equalsIgnoreCase(address.getAddress())) return true;
                    }
                } catch (AddressException ignored) {
                    // Invalid recipient headers cannot establish the expected recipient.
                }
            }
        }
        return false;
    }

    private static String senderDomain(Message message) throws MessagingException {
        Address[] from = message.getFrom();
        if (from == null) return "";
        for (Address address : from) {
            if (address instanceof InternetAddress internet && internet.getAddress() != null) {
                String email = internet.getAddress();
                int at = email.lastIndexOf('@');
                return at < 0 ? "" : email.substring(at + 1).toLowerCase(Locale.ROOT);
            }
        }
        return "";
    }

    private static boolean authenticatedSender(Message message, List<String> allowed) throws MessagingException {
        String[] reports = message.getHeader("Authentication-Results");
        if (reports == null || reports.length == 0 || reports[0] == null) return false;
        String report = reports[0];
        for (String stanza : report.split(";")) {
            Matcher mailfrom = MAILFROM_RE.matcher(stanza);
            if (SPF_PASS_RE.matcher(stanza).find() && mailfrom.find()
                    && allowedDomain(mailfrom.group(1), allowed)) return true;
            Matcher headerD = HEADER_D_RE.matcher(stanza);
            if (DKIM_PASS_RE.matcher(stanza).find() && headerD.find()
                    && allowedDomain(headerD.group(1), allowed)) return true;
        }
        return false;
    }

    private static boolean allowedDomain(String value, List<String> allowed) {
        String domain = value.strip().replaceAll("^<+|>+$", "").toLowerCase(Locale.ROOT);
        for (String candidate : allowed) {
            if (domain.equals(candidate) || domain.endsWith("." + candidate)) return true;
        }
        return false;
    }

    private static String messageText(Part part) throws MessagingException, IOException {
        if (part.isMimeType("multipart/*")) {
            Object content = part.getContent();
            if (!(content instanceof Multipart multipart)) return "";
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < multipart.getCount(); i++) {
                BodyPart child = multipart.getBodyPart(i);
                if (Part.ATTACHMENT.equalsIgnoreCase(child.getDisposition())) continue;
                try {
                    String value = messageText(child);
                    if (!value.isEmpty()) {
                        if (!text.isEmpty()) text.append('\n');
                        text.append(value);
                    }
                } catch (MessagingException | IOException | RuntimeException ignored) {
                    // Match Python's behavior of skipping an undecodable MIME part.
                }
            }
            return text.toString();
        }
        if (Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition())) return "";
        boolean html = part.isMimeType("text/html");
        if (!html && !part.isMimeType("text/plain")) return "";
        Object content = part.getContent();
        String value = content == null ? "" : content.toString();
        if (!html) return value;
        Document document = Jsoup.parse(value);
        document.select("script, style").remove();
        return document.text();
    }

    private static Duration durationSeconds(double seconds) {
        return Duration.ofMillis((long) (seconds * 1000));
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private record Match(Instant sentAt, String code) {}

    static MimeMessage detachMessage(Message source, Session session) throws MessagingException {
        try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            source.writeTo(output);
            return new MimeMessage(session, new ByteArrayInputStream(output.toByteArray()));
        } catch (IOException e) {
            throw new MessagingException("Cannot detach IMAP message", e);
        }
    }

    private static final class GmailMailbox implements Mailbox {
        private final String host;
        private final int port;
        private Store store;
        private Session session;

        private GmailMailbox(String host, int port) {
            this.host = host;
            this.port = port;
        }

        @Override
        public void login(String username, String password) throws MessagingException {
            session = Session.getInstance(gmailProperties());
            store = session.getStore("imaps");
            store.connect(host, port, username, password);
        }

        @Override
        public List<Message> recentMessages(String name, Instant since) throws MessagingException {
            Folder folder = store.getFolder(name);
            if (!folder.exists()) throw new MessagingException("IMAP select failed for " + name);
            folder.open(Folder.READ_ONLY);
            try {
                Instant day = since.atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant();
                Message[] found = folder.search(new ReceivedDateTerm(ComparisonTerm.GE, Date.from(day)));
                List<Message> result = new ArrayList<>(Math.min(50, found.length));
                for (int i = found.length - 1; i >= 0 && result.size() < 50; i--) {
                    result.add(detachMessage(found[i], session));
                }
                return result;
            } finally {
                folder.close(false);
            }
        }

        @Override
        public void close() {
            if (store != null) {
                try {
                    store.close();
                } catch (MessagingException ignored) {
                    // Logout failures do not change the lookup result.
                }
            }
        }
    }
}
