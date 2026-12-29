package com.carlos.jobagent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.sqlite.SQLiteConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

public final class JobDB implements AutoCloseable {
    public record ClaimResult(ObjectNode job, String reason) {}
    private static final Pattern QUESTION_NORMALIZE_RE = Pattern.compile("[^\\w]+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final DateTimeFormatter ISO_UTC = new DateTimeFormatterBuilder()
            .appendPattern("yyyy-MM-dd'T'HH:mm:ss")
            .optionalStart()
            .appendFraction(ChronoField.MICRO_OF_SECOND, 0, 6, true)
            .optionalEnd()
            .appendLiteral("+00:00")
            .toFormatter(Locale.ROOT)
            .withZone(ZoneOffset.UTC);

    private static final String[] SCHEMA = {
            "CREATE TABLE IF NOT EXISTS jobs ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "job_uid TEXT UNIQUE NOT NULL,"
                    + "source TEXT NOT NULL,"
                    + "ats_type TEXT NOT NULL,"
                    + "company TEXT NOT NULL,"
                    + "title TEXT NOT NULL,"
                    + "location TEXT DEFAULT '',"
                    + "description TEXT DEFAULT '',"
                    + "apply_url TEXT NOT NULL,"
                    + "detected_level TEXT DEFAULT 'unknown',"
                    + "region_bucket TEXT DEFAULT 'unknown',"
                    + "currency_hint TEXT DEFAULT '',"
                    + "priority_bonus REAL DEFAULT 0.0,"
                    + "llm_score REAL DEFAULT NULL,"
                    + "llm_reason TEXT DEFAULT '',"
                    + "status TEXT NOT NULL DEFAULT 'new',"
                    + "skip_reason TEXT DEFAULT '',"
                    + "resume_pdf_path TEXT DEFAULT '',"
                    + "screenshot_path TEXT DEFAULT '',"
                    + "notion_page_id TEXT DEFAULT '',"
                    + "created_at TEXT NOT NULL,"
                    + "updated_at TEXT NOT NULL,"
                    + "applied_at TEXT DEFAULT NULL)",
            "CREATE INDEX IF NOT EXISTS idx_jobs_status ON jobs(status)",
            "CREATE INDEX IF NOT EXISTS idx_jobs_priority ON jobs(priority_bonus DESC, created_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_jobs_applied_at ON jobs(applied_at)",
            "CREATE TABLE IF NOT EXISTS form_questions ("
                    + "question_key TEXT PRIMARY KEY,"
                    + "label TEXT NOT NULL,"
                    + "options TEXT NOT NULL DEFAULT '[]',"
                    + "answer TEXT DEFAULT NULL,"
                    + "created_at TEXT NOT NULL)",
            "CREATE TABLE IF NOT EXISTS question_jobs ("
                    + "question_key TEXT NOT NULL,"
                    + "job_uid TEXT NOT NULL,"
                    + "PRIMARY KEY (question_key, job_uid))",
            "CREATE TABLE IF NOT EXISTS settings (key TEXT PRIMARY KEY, value TEXT NOT NULL)"
    };

    private final Connection connection;

    public JobDB() {
        this(Path.of("data", "jobs.db"));
    }

    public JobDB(Path dbPath) {
        try {
            Path parent = dbPath.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            SQLiteConfig config = new SQLiteConfig();
            config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
            connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath, config.toProperties());
            connection.setAutoCommit(true);
            try (Statement statement = connection.createStatement()) {
                for (String sql : SCHEMA) statement.executeUpdate(sql);
            }
        } catch (IOException | SQLException e) {
            throw new IllegalStateException("Cannot open job database: " + dbPath, e);
        }
    }

    public static String makeQuestionKey(String label, List<String> options) {
        String normalized = QUESTION_NORMALIZE_RE.matcher(label.toLowerCase(Locale.ROOT))
                .replaceAll(" ").strip();
        List<String> normalizedOptions = options.stream()
                .map(option -> option.toLowerCase(Locale.ROOT).strip())
                .sorted(JobDB::compareCodePoints)
                .toList();
        StringBuilder raw = new StringBuilder("[")
                .append(jsonString(normalized)).append(", [");
        for (int i = 0; i < normalizedOptions.size(); i++) {
            if (i > 0) raw.append(", ");
            raw.append(jsonString(normalizedOptions.get(i)));
        }
        raw.append("]]");
        return sha256(raw.toString()).substring(0, 16);
    }

    public static String makeJobUid(String atsType, String company, String applyUrl, String title) {
        String raw = atsType.toLowerCase(Locale.ROOT).strip() + "|"
                + company.toLowerCase(Locale.ROOT).strip() + "|"
                + applyUrl.strip() + "|" + title.toLowerCase(Locale.ROOT).strip();
        return sha256(raw).substring(0, 24);
    }

    public boolean upsertNewJob(ObjectNode job) {
        String uid = Json.text(job, "job_uid");
        if (uid.isEmpty()) {
            uid = makeJobUid(requiredText(job, "ats_type"), requiredText(job, "company"),
                    requiredText(job, "apply_url"), requiredText(job, "title"));
        }
        String now = now();
        int changed = update("INSERT OR IGNORE INTO jobs ("
                        + "job_uid, source, ats_type, company, title, location, description,"
                        + "apply_url, detected_level, region_bucket, currency_hint,"
                        + "priority_bonus, status, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'new', ?, ?)",
                uid, requiredText(job, "source"), requiredText(job, "ats_type"), requiredText(job, "company"),
                requiredText(job, "title"), Json.text(job, "location"), Json.text(job, "description"),
                requiredText(job, "apply_url"), Json.text(job, "detected_level", "unknown"),
                Json.text(job, "region_bucket", "unknown"), Json.text(job, "currency_hint"),
                Json.number(job, "priority_bonus", 0.0), now, now);
        commit();
        return changed > 0;
    }

    public List<ObjectNode> fetchCandidates(int limit) {
        return query("SELECT * FROM jobs WHERE status = 'new' "
                + "ORDER BY priority_bonus DESC, created_at DESC LIMIT ?", limit);
    }

    public int countAppliedToday() {
        ObjectNode row = queryOne("SELECT COUNT(*) AS cnt FROM jobs "
                + "WHERE status IN ('applied', 'dry_run') AND applied_at LIKE ?",
                LocalDate.now(ZoneOffset.UTC) + "%");
        return row.get("cnt").asInt();
    }

    public int countSentLast24h() {
        ObjectNode row = queryOne("SELECT COUNT(*) AS cnt FROM jobs "
                        + "WHERE status IN ('applied', 'unconfirmed', 'submitting') AND applied_at >= ?",
                timestamp(Instant.now().minus(24, ChronoUnit.HOURS)));
        return row.get("cnt").asInt();
    }

    public List<ObjectNode> expireStaleClaims() {
        List<ObjectNode> rows = query("SELECT * FROM jobs WHERE status = 'submitting' AND updated_at < ?",
                timestamp(Instant.now().minus(1, ChronoUnit.HOURS)));
        for (ObjectNode row : rows) {
            finishSubmission(row.get("job_uid").asText(), "unconfirmed", "interrupted");
        }
        return rows;
    }

    public ObjectNode nextReady(boolean claim, List<String> exclude) {
        if (claim) return claimNextReady(exclude, Integer.MAX_VALUE).job();
        List<String> skip = exclude == null ? List.of() : exclude;
        String marks = String.join(",", java.util.Collections.nCopies(skip.size(), "?"));
        return queryOne("SELECT * FROM jobs WHERE status = 'ready' AND job_uid NOT IN (" + marks + ") "
                + "ORDER BY priority_bonus DESC, llm_score DESC, created_at DESC LIMIT 1", skip.toArray());
    }

    public ClaimResult claimNextReady(List<String> exclude, int dailyCap) {
        return claim(() -> nextReady(false, exclude), dailyCap);
    }

    /** Claims one specific job, if it is still ready. */
    public ClaimResult claimReady(String uid, int dailyCap) {
        return claim(() -> queryOne("SELECT * FROM jobs WHERE status = 'ready' AND job_uid = ?", uid), dailyCap);
    }

    private ClaimResult claim(java.util.function.Supplier<ObjectNode> pick, int dailyCap) {
        setAutoCommit(false);
        try {
            if (countSentLast24h() >= dailyCap) {
                commit();
                return new ClaimResult(null, "daily_cap");
            }
            ObjectNode row = pick.get();
            if (row == null) {
                commit();
                return new ClaimResult(null, "empty");
            }
            String now = now();
            int changed = update("UPDATE jobs SET status = 'submitting', applied_at = ?, updated_at = ? "
                    + "WHERE job_uid = ? AND status = 'ready'", now, now, row.get("job_uid").asText());
            commit();
            return changed == 0 ? new ClaimResult(null, "empty") : new ClaimResult(row, "ok");
        } catch (RuntimeException e) {
            rollback();
            throw e;
        } finally {
            setAutoCommit(true);
        }
    }

    public boolean finishSubmission(String uid, String status, String reason) {
        boolean maybeSent = status.equals("applied") || status.equals("unconfirmed");
        int changed = update("UPDATE jobs SET status = ?, skip_reason = ?, updated_at = ?, "
                        + "applied_at = CASE WHEN ? THEN applied_at ELSE NULL END "
                        + "WHERE job_uid = ? AND status = 'submitting'",
                status, firstCodePoints(reason, 300), now(), maybeSent, uid);
        commit();
        if (changed > 0 && status.equals("needs_answer")) requeueAnsweredJobs();
        return changed > 0;
    }

    public List<ObjectNode> readyJobs() {
        return query("SELECT * FROM jobs WHERE status = 'ready' "
                + "ORDER BY priority_bonus DESC, llm_score DESC, created_at DESC");
    }

    /** Takes a job out of the queue without sending it. Does nothing if it was claimed meanwhile. */
    public boolean closeReady(String uid, String status, String reason) {
        return update("UPDATE jobs SET status = ?, skip_reason = ?, updated_at = ? "
                + "WHERE job_uid = ? AND status = 'ready'", status, reason, now(), uid) > 0;
    }

    /** Jobs that were not sent and still could be. */
    public List<ObjectNode> unsentJobs() {
        return query("SELECT * FROM jobs WHERE status IN ('new', 'ready', 'needs_answer')");
    }

    /** Drops a job that the company closed. Does nothing if it was claimed meanwhile. */
    public boolean dropClosed(String uid) {
        return update("UPDATE jobs SET status = 'dropped', skip_reason = 'closed', updated_at = ? "
                + "WHERE job_uid = ? AND status IN ('new', 'ready', 'needs_answer')", now(), uid) > 0;
    }

    public void setNotionPage(String uid, String pageId) {
        update("UPDATE jobs SET notion_page_id = ? WHERE job_uid = ?", pageId, uid);
    }

    public String getSetting(String key) {
        ObjectNode row = queryOne("SELECT value FROM settings WHERE key = ?", key);
        return row == null ? "" : row.get("value").asText();
    }

    public void putSetting(String key, String value) {
        update("INSERT INTO settings (key, value) VALUES (?, ?) "
                + "ON CONFLICT(key) DO UPDATE SET value = excluded.value", key, value);
    }

    public ObjectNode getJob(String uid) {
        return queryOne("SELECT * FROM jobs WHERE job_uid = ?", uid);
    }

    public String savedAnswer(String label, List<String> options) {
        ObjectNode row = queryOne("SELECT answer FROM form_questions WHERE question_key = ?",
                makeQuestionKey(label, options));
        return row == null || row.get("answer").isNull() ? null : row.get("answer").asText();
    }

    public String addPendingQuestion(String uid, String label, List<String> options, boolean reset) {
        String key = makeQuestionKey(label, options);
        setAutoCommit(false);
        try {
            update("INSERT OR IGNORE INTO form_questions (question_key, label, options, created_at) VALUES (?, ?, ?, ?)",
                    key, label, Json.stringArray(options).toString(), now());
            if (reset) update("UPDATE form_questions SET answer = NULL WHERE question_key = ?", key);
            update("INSERT OR IGNORE INTO question_jobs (question_key, job_uid) VALUES (?, ?)", key, uid);
            commit();
        } catch (RuntimeException e) {
            rollback();
            throw e;
        } finally {
            setAutoCommit(true);
        }
        return key;
    }

    public List<ObjectNode> pendingQuestions() {
        List<ObjectNode> rows = query("SELECT q.question_key, q.label, q.options, COUNT(j.job_uid) AS jobs "
                + "FROM form_questions q LEFT JOIN question_jobs j USING (question_key) WHERE q.answer IS NULL "
                + "GROUP BY q.question_key ORDER BY jobs DESC, q.created_at");
        for (ObjectNode row : rows) row.set("options", parseArray(row.get("options").asText()));
        return rows;
    }

    public List<String> questionOptions(String key) {
        ObjectNode row = queryOne("SELECT options FROM form_questions WHERE question_key = ?", key);
        return row == null ? List.of() : Json.strings(parseArray(row.get("options").asText()));
    }

    public int saveAnswer(String key, String answer) {
        ObjectNode row = queryOne("SELECT options FROM form_questions WHERE question_key = ?", key);
        if (row == null) throw new IllegalArgumentException("unknown question: " + key);
        List<String> options = Json.strings(parseArray(row.get("options").asText()));
        String normalizedAnswer = answer.toLowerCase(Locale.ROOT).strip();
        if (!options.isEmpty()) {
            String match = null;
            for (String option : options) {
                if (option.toLowerCase(Locale.ROOT).strip().equals(normalizedAnswer)) {
                    match = option;
                    break;
                }
            }
            if (match == null) throw new IllegalArgumentException("answer must be one of: " + options);
            answer = match;
        }
        if (answer.strip().isEmpty()) throw new IllegalArgumentException("answer is empty");
        update("UPDATE form_questions SET answer = ? WHERE question_key = ?", answer.strip(), key);
        commit();
        return requeueAnsweredJobs();
    }

    public void updateJobResult(String uid, ObjectNode fields) {
        String now = now();
        List<String> assignments = new ArrayList<>(List.of("status = ?", "updated_at = ?"));
        List<Object> values = new ArrayList<>(List.of(requiredText(fields, "status"), now));
        addNumericField(fields, "llm_score", assignments, values);
        addTextField(fields, "llm_reason", assignments, values);
        addTextField(fields, "skip_reason", assignments, values);
        addTextField(fields, "resume_pdf_path", assignments, values);
        addTextField(fields, "screenshot_path", assignments, values);
        addTextField(fields, "notion_page_id", assignments, values);
        if (Json.bool(fields, "mark_applied", false)) {
            assignments.add("applied_at = ?");
            values.add(now);
        }
        values.add(uid);
        update("UPDATE jobs SET " + String.join(", ", assignments) + " WHERE job_uid = ?", values.toArray());
        commit();
    }

    public Map<String, List<ObjectNode>> dailySummaryRows(String sinceIso) {
        List<ObjectNode> rows = query("SELECT * FROM jobs WHERE updated_at >= ? "
                + "ORDER BY priority_bonus DESC, llm_score DESC, updated_at DESC", sinceIso);
        Map<String, List<ObjectNode>> buckets = new LinkedHashMap<>();
        for (String status : List.of("applied", "dry_run", "skipped_gate", "rejected", "failed", "new")) {
            buckets.put(status, new ArrayList<>());
        }
        for (ObjectNode row : rows) {
            buckets.computeIfAbsent(row.get("status").asText(), ignored -> new ArrayList<>()).add(row);
        }
        return buckets;
    }

    @Override
    public void close() {
        try {
            connection.close();
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot close job database", e);
        }
    }

    private int requeueAnsweredJobs() {
        int changed = update("UPDATE jobs SET status = 'ready', updated_at = ? WHERE status = 'needs_answer' "
                + "AND job_uid IN (SELECT job_uid FROM question_jobs) AND job_uid NOT IN ("
                + "SELECT j.job_uid FROM question_jobs j JOIN form_questions q USING (question_key) "
                + "WHERE q.answer IS NULL)", now());
        commit();
        return changed;
    }

    private static void addTextField(ObjectNode input, String name, List<String> assignments, List<Object> values) {
        if (input.hasNonNull(name)) {
            assignments.add(name + " = ?");
            values.add(input.get(name).asText());
        }
    }

    private static void addNumericField(ObjectNode input, String name, List<String> assignments, List<Object> values) {
        if (input.hasNonNull(name)) {
            assignments.add(name + " = ?");
            values.add(input.get(name).asDouble());
        }
    }

    private ObjectNode queryOne(String sql, Object... values) {
        List<ObjectNode> rows = query(sql, values);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private List<ObjectNode> query(String sql, Object... values) {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, values);
            try (ResultSet rows = statement.executeQuery()) {
                ResultSetMetaData metadata = rows.getMetaData();
                List<ObjectNode> result = new ArrayList<>();
                while (rows.next()) result.add(readRow(rows, metadata));
                return result;
            }
        } catch (SQLException e) {
            throw databaseError(e);
        }
    }

    private int update(String sql, Object... values) {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, values);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw databaseError(e);
        }
    }

    private void commit() {
        try {
            if (!connection.getAutoCommit()) connection.commit();
        } catch (SQLException e) {
            throw databaseError(e);
        }
    }

    private void rollback() {
        try {
            if (!connection.getAutoCommit()) connection.rollback();
        } catch (SQLException e) {
            throw databaseError(e);
        }
    }

    private void setAutoCommit(boolean autoCommit) {
        try {
            connection.setAutoCommit(autoCommit);
        } catch (SQLException e) {
            throw databaseError(e);
        }
    }

    private static void bind(PreparedStatement statement, Object... values) throws SQLException {
        for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
    }

    private static ObjectNode readRow(ResultSet rows, ResultSetMetaData metadata) throws SQLException {
        ObjectNode row = Json.obj();
        for (int i = 1; i <= metadata.getColumnCount(); i++) {
            String name = metadata.getColumnLabel(i);
            Object value = rows.getObject(i);
            if (value == null) row.putNull(name);
            else if (value instanceof Integer || value instanceof Long || value instanceof Short) {
                row.put(name, ((Number) value).longValue());
            } else if (value instanceof Number) row.put(name, ((Number) value).doubleValue());
            else row.put(name, value.toString());
        }
        return row;
    }

    private static String requiredText(ObjectNode node, String key) {
        if (node == null || !node.hasNonNull(key)) throw new IllegalArgumentException("missing field: " + key);
        return node.get(key).asText();
    }

    private static ArrayNode parseArray(String json) {
        try {
            JsonNode parsed = Json.MAPPER.readTree(json);
            if (!parsed.isArray()) throw new IllegalArgumentException("Invalid options JSON");
            return (ArrayNode) parsed;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid options JSON", e);
        }
    }

    private static String jsonString(String value) {
        try {
            return Json.MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static int compareCodePoints(String left, String right) {
        int leftLength = left.codePointCount(0, left.length());
        int rightLength = right.codePointCount(0, right.length());
        for (int leftOffset = 0, rightOffset = 0, i = 0; i < Math.min(leftLength, rightLength); i++) {
            int a = left.codePointAt(leftOffset);
            int b = right.codePointAt(rightOffset);
            if (a != b) return Integer.compare(a, b);
            leftOffset += Character.charCount(a);
            rightOffset += Character.charCount(b);
        }
        return Integer.compare(leftLength, rightLength);
    }

    private static String firstCodePoints(String value, int limit) {
        int count = value.codePointCount(0, value.length());
        if (count <= limit) return value;
        return value.substring(0, value.offsetByCodePoints(0, limit));
    }

    private static String now() {
        return timestamp(Instant.now());
    }

    private static String timestamp(Instant instant) {
        return ISO_UTC.format(instant.truncatedTo(ChronoUnit.MICROS));
    }

    private static IllegalStateException databaseError(SQLException e) {
        return new IllegalStateException("Job database operation failed", e);
    }
}
