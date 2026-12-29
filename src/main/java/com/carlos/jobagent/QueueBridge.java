package com.carlos.jobagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

public final class QueueBridge {
    private static final Set<String> FINAL_STATUSES = Set.of(
            "applied", "unconfirmed", "blocked", "needs_answer", "dropped", "failed");
    private static final List<String> JOB_FIELDS = List.of(
            "job_uid", "ats_type", "company", "title", "apply_url", "llm_score");
    private static final String PLACE = "(city|town|state|province|region|cidade|estado|prov[ií]ncia|munic[ií]pio)";
    private static final int REGEX_FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS;
    private static final Pattern SHORT_PLACE_RE = Pattern.compile(
            "^(current |home |your |sua |seu )*(location |address )?\\W*" + PLACE
                    + "(\\W+(and |or |e |ou )?(" + PLACE + "|country))*\\W*$", REGEX_FLAGS);
    private static final Pattern ASKED_PLACE_RE = Pattern.compile(
            "\\b(which|what|select|qual|current)\\b.*\\b" + PLACE + "\\b.*\\b(resid\\w+|live|living|located|mora\\w*)\\b",
            REGEX_FLAGS);
    private static final Pattern POSTAL_RE = Pattern.compile("\\b((postal|zip) ?code|zip|cep)\\b", REGEX_FLAGS);
    private static final Pattern OUTSIDE_RE = Pattern.compile(
            "\\b(outside|other|not listed|not applicable|n/?a|international|none|outr[oa]|fora)\\b", REGEX_FLAGS);
    private static final Pattern SAO_PAULO_RE = Pattern.compile("\\b(s[aã]o paulo)\\b", REGEX_FLAGS);
    private static final Pattern BRAZIL_RE = Pattern.compile("\\b(brazil|brasil)\\b", REGEX_FLAGS);
    private static final Pattern AGREE_RE = Pattern.compile(
            "^(yes|sim|i (agree|accept|acknowledge)|agree|accept|concordo|aceito)", REGEX_FLAGS);

    private QueueBridge() {}

    @FunctionalInterface
    public interface AnswerFn {
        ObjectNode answer(ObjectNode job, ArrayNode questions);
    }

    @FunctionalInterface
    public interface EmailCodeProvider {
        String waitForCode(ObjectNode job, Instant since);
    }

    public static ObjectNode handle(ObjectNode request, JobDB db) {
        return handle(request, db, QueueBridge::askLlm, EmailCodes::waitForEmailCode);
    }

    public static ObjectNode handle(ObjectNode request, JobDB db, AnswerFn answerFn, EmailCodeProvider emailProvider) {
        String op = Json.text(request, "op");
        return switch (op) {
            case "next" -> opNext(db, request, NotionSync::readPage, JobFetcher::isClosed);
            case "answer" -> opAnswer(db, request, answerFn);
            case "email_code" -> opEmailCode(db, request, emailProvider);
            case "report" -> opReport(db, request);
            default -> throw new IllegalArgumentException("unknown op: " + op);
        };
    }

    static ObjectNode opNext(JobDB db, ObjectNode request, Function<ObjectNode, NotionSync.Page> notion,
                             Predicate<ObjectNode> isClosed) {
        for (ObjectNode job : db.expireStaleClaims()) NotionSync.updateJobStatus(job, "unconfirmed");
        int cap = Env.integer("MAX_DAILY_APPLICATIONS", 15);
        boolean claim = Json.bool(request, "claim", false);
        List<String> exclude = Json.strings(request.get("exclude"));
        if (claim && isPaused(db)) return jobReply(null, "paused");
        if (claim && db.countSentLast24h() >= cap) return jobReply(null, "daily_cap");
        boolean notionUnavailable = false;
        while (true) {
            ObjectNode job = db.nextReady(false, exclude);
            if (job == null) return jobReply(null, notionUnavailable ? "notion_unavailable" : "empty");
            if (claim) {
                NotionSync.PageState state = syncWithNotion(db, job, notion).state();
                if (state == NotionSync.PageState.UNKNOWN) {
                    notionUnavailable = true;
                    exclude.add(job.get("job_uid").asText());
                }
                if (state != NotionSync.PageState.OPEN) continue;
                if (isClosed.test(job)) {
                    exclude.add(job.get("job_uid").asText());
                    dropClosed(db, job, notion);
                    continue;
                }
                JobDB.ClaimResult claimed = db.claimReady(job.get("job_uid").asText(), cap);
                if (claimed.reason().equals("daily_cap")) return jobReply(null, "daily_cap");
                if (claimed.job() == null) continue;
            }
            Path pdf = Path.of(Json.text(job, "resume_pdf_path"));
            if (!Files.isRegularFile(pdf)) {
                db.updateJobResult(job.get("job_uid").asText(),
                        Json.obj().put("status", "failed").put("skip_reason", "resume_missing"));
                NotionSync.updateJobStatus(job, "failed");
                continue;
            }
            ObjectNode reply = Json.obj();
            for (String field : JOB_FIELDS) reply.set(field, job.get(field));
            try {
                reply.put("resume_b64", Base64.getEncoder().encodeToString(Files.readAllBytes(pdf)));
            } catch (IOException e) {
                throw new IllegalStateException("Cannot read resume: " + pdf, e);
            }
            return jobReply(reply, "ok");
        }
    }

    static boolean isPaused(JobDB db) { return db.getSetting("paused").equals("1"); }

    /** The user can apply by hand or give up on a job in Notion; either one takes it out of the queue. */
    static NotionSync.Page syncWithNotion(JobDB db, ObjectNode job, Function<ObjectNode, NotionSync.Page> notion) {
        NotionSync.Page page = notion.apply(job);
        String uid = job.get("job_uid").asText();
        if (page.state() == NotionSync.PageState.APPLIED) db.closeReady(uid, "applied", "manual");
        if (page.state() == NotionSync.PageState.REMOVED) db.closeReady(uid, "dropped", "removed_in_notion");
        return page;
    }

    /** Takes a closed job out of the queue, unless the user already dealt with it in Notion. */
    static boolean dropClosed(JobDB db, ObjectNode job, Function<ObjectNode, NotionSync.Page> notion) {
        if (syncWithNotion(db, job, notion).state() != NotionSync.PageState.OPEN) return false;
        if (!db.dropClosed(job.get("job_uid").asText())) return false;
        NotionSync.updateJobStatus(job, "dropped");
        return true;
    }

    private static ObjectNode opAnswer(JobDB db, ObjectNode request, AnswerFn answerFn) {
        String uid = requiredText(request, "job_uid");
        ObjectNode job = db.getJob(uid);
        if (job == null) throw new IllegalArgumentException("unknown job");
        ObjectNode defaults = (ObjectNode) loadProfile().get("application_defaults");
        boolean acceptsTerms = defaults.has("accept_application_terms")
                && defaults.get("accept_application_terms").isBoolean()
                && defaults.get("accept_application_terms").asBoolean();
        ObjectNode home = defaults.get("residence") instanceof ObjectNode value ? value : null;
        ObjectNode answers = Json.obj();
        List<ObjectNode> remaining = new ArrayList<>();
        for (JsonNode value : (ArrayNode) request.get("questions")) {
            ObjectNode question = (ObjectNode) value;
            String id = requiredText(question, "id");
            String label = requiredText(question, "label");
            List<String> options = options(question);
            if (home != null && isResidence(question)) {
                String place = Json.bool(question, "rejected", false) ? null : residenceAnswer(question, home);
                if (place == null && Json.bool(question, "required", false)) {
                    return Json.obj().put("drop", "no_brazil_option: " + label);
                }
                answers.set(id, place == null ? NullNode.instance : TextNode.valueOf(place));
                continue;
            }
            if (home != null && POSTAL_RE.matcher(label).find() && options.isEmpty()) {
                answers.put(id, requiredText(home, "postal_code"));
                continue;
            }
            if (Json.bool(question, "rejected", false)) {
                db.addPendingQuestion(uid, label, options, true);
                answers.putNull(id);
                continue;
            }
            String saved = db.savedAnswer(label, options);
            if (saved == null) remaining.add(question);
            else answers.set(id, cleanAnswer(question, TextNode.valueOf(saved)));
            if (saved == null && acceptsTerms && isTerms(question) && Json.bool(question, "required", false)) {
                remaining.remove(remaining.size() - 1);
                answers.put(id, options.get(0));
            }
        }

        ArrayNode toModel = Json.array();
        for (ObjectNode question : remaining) if (!isTerms(question)) toModel.add(question);
        ObjectNode raw = toModel.isEmpty() ? Json.obj() : answerFn.answer(job, toModel);
        for (ObjectNode question : remaining) {
            String id = question.get("id").asText();
            JsonNode answer = cleanAnswer(question, raw.get(id));
            answers.set(id, answer);
            if (answer.isNull() && Json.bool(question, "required", false)) {
                db.addPendingQuestion(uid, question.get("label").asText(), options(question), false);
            }
        }
        return Json.obj().set("answers", answers);
    }

    private static ObjectNode opEmailCode(JobDB db, ObjectNode request, EmailCodeProvider emailProvider) {
        ObjectNode job = db.getJob(requiredText(request, "job_uid"));
        if (job == null) throw new IllegalArgumentException("unknown job");
        String code;
        try {
            code = emailProvider.waitForCode(job, Instant.parse(requiredText(request, "since")));
        } catch (EmailCodes.EmailCodeError e) {
            System.err.println("[email] " + e.getMessage());
            return Json.obj().putNull("code").put("reason", "email_unavailable");
        }
        return code == null
                ? Json.obj().putNull("code").put("reason", "not_found")
                : Json.obj().put("code", code);
    }

    private static ObjectNode opReport(JobDB db, ObjectNode request) {
        String status = requiredText(request, "status");
        if (!FINAL_STATUSES.contains(status)) throw new IllegalArgumentException("invalid status: " + status);
        String uid = requiredText(request, "job_uid");
        boolean ok = db.finishSubmission(uid, status, Json.text(request, "reason"));
        if (ok) {
            ObjectNode job = db.getJob(uid);
            NotionSync.updateJobStatus(job, job.get("status").asText());
        }
        return Json.obj().put("ok", ok);
    }

    private static JsonNode cleanAnswer(ObjectNode question, JsonNode value) {
        Map<String, String> options = new LinkedHashMap<>();
        for (String option : options(question)) options.put(option.toLowerCase(Locale.ROOT).strip(), option);
        if (Json.text(question, "type").equals("checkboxes")) {
            List<JsonNode> items = new ArrayList<>();
            if (value != null && value.isArray()) value.forEach(items::add);
            else items.add(value);
            ArrayNode picked = Json.array();
            for (JsonNode item : items) {
                String text = item == null || item.isNull() ? "" : item.asText();
                String option = options.get(text.toLowerCase(Locale.ROOT).strip());
                if (option == null) return NullNode.instance;
                picked.add(option);
            }
            return picked.isEmpty() ? NullNode.instance : picked;
        }
        String text = value == null || value.isNull() ? "" : value.asText().strip();
        if (text.isEmpty() || text.contains(LlmClient.UNKNOWN_ANSWER)) return NullNode.instance;
        String option = options.get(text.toLowerCase(Locale.ROOT));
        if (!options.isEmpty() && option == null) return NullNode.instance;
        return TextNode.valueOf(option == null ? text : option);
    }

    private static boolean isResidence(ObjectNode question) {
        Set<String> options = new java.util.HashSet<>();
        for (String option : options(question)) options.add(option.toLowerCase(Locale.ROOT));
        String type = Json.text(question, "type");
        if (!Set.of("text", "select", "combobox", "radio").contains(type)
                || !Set.of("yes", "no", "sim", "não").stream().filter(options::contains).toList().isEmpty()) {
            return false;
        }
        String label = Json.text(question, "label");
        return SHORT_PLACE_RE.matcher(label).find() || ASKED_PLACE_RE.matcher(label).find();
    }

    private static String residenceAnswer(ObjectNode question, ObjectNode home) {
        List<String> options = options(question);
        if (!options.isEmpty()) {
            for (Pattern pattern : List.of(SAO_PAULO_RE, BRAZIL_RE)) {
                for (String option : options) if (pattern.matcher(option).find()) return option;
            }
            for (String option : options) if (OUTSIDE_RE.matcher(option).find()) return option;
            return null;
        }
        return Json.text(question, "type").equals("text")
                ? requiredText(home, "city")
                : requiredText(home, "city") + ", " + requiredText(home, "country");
    }

    private static boolean isTerms(ObjectNode question) {
        List<String> options = options(question);
        boolean onlyAgree = options.size() == 1 && AGREE_RE.matcher(options.get(0)).find();
        return Json.text(question, "type").equals("consent") || onlyAgree;
    }

    private static List<String> options(ObjectNode question) {
        return Json.strings(question.get("options"));
    }

    private static ObjectNode jobReply(ObjectNode job, String reason) {
        ObjectNode reply = Json.obj().put("reason", reason);
        if (job == null) reply.putNull("job");
        else reply.set("job", job);
        return reply;
    }

    private static ObjectNode loadProfile() {
        Path path = Path.of(Env.get("PROFILE_PATH", "config/profile.json"));
        try {
            return Json.parse(Files.readString(path));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read " + path, e);
        }
    }

    private static ObjectNode askLlm(ObjectNode job, ArrayNode questions) {
        return new LlmClient().answerCustomFormQuestions(job, questions, loadProfile(),
                ResumeBuilder.loadMasterResume(Path.of("config", "master_resume.yaml")));
    }

    private static String requiredText(ObjectNode node, String key) {
        if (node == null || !node.hasNonNull(key)) throw new IllegalArgumentException("missing field: " + key);
        return node.get(key).asText();
    }

    public static void main(String[] args) {
        int exitCode = 0;
        Env.load(Path.of("."));
        String dbPath = Env.get("JOB_DB_PATH", "data/jobs.db");
        try (JobDB db = new JobDB(Path.of(dbPath))) {
            if (args.length > 0 && args[0].equals("questions")) {
                for (ObjectNode question : db.pendingQuestions()) {
                    System.out.println(question.get("question_key").asText() + "  ("
                            + question.get("jobs").asText() + " vagas)  " + question.get("label").asText());
                    ArrayNode options = (ArrayNode) question.get("options");
                    if (!options.isEmpty()) System.out.println("    opcoes: " + String.join(" | ", Json.strings(options)));
                }
                return;
            }
            if (args.length == 3 && args[0].equals("reply")) {
                System.out.println("Resposta salva. Vagas de volta na fila: " + db.saveAnswer(args[1], args[2]));
                return;
            }
            ObjectNode request = Json.MAPPER.readValue(System.in, ObjectNode.class);
            System.out.println(handle(request, db));
        } catch (Exception e) {
            String message = e.getClass().getSimpleName() + ": " + e.getMessage();
            System.out.println(Json.obj().put("error", message.length() <= 300 ? message : message.substring(0, 300)));
            exitCode = 1;
        }
        if (exitCode != 0) System.exit(exitCode);
    }
}
