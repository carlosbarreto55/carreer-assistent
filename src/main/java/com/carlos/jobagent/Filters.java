package com.carlos.jobagent;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Filters {
    private static final int REGEX_FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
            | Pattern.UNICODE_CHARACTER_CLASS;

    private static final Pattern STACK_RE = Pattern.compile(
            "\\b(java|spring\\s*boot|spring\\s*webflux|kotlin|jvm)\\b", REGEX_FLAGS);
    private static final Pattern BACKEND_TITLE_RE = Pattern.compile(
            "\\b(back[\\s\\-]?end|software\\s+engineer|software\\s+developer|java|kotlin|jvm|desenvolvedora?|"
                    + "engenheir[oa](?:\\(a\\))?\\s+de\\s+software|systems\\s+engineer|platform\\s+engineer|api\\s+engineer)\\b",
            REGEX_FLAGS);
    private static final Pattern EXCLUDED_TITLE_RE = Pattern.compile(
            "\\b(senior|sr\\.?|sênior|especialista|staff|principal|lead|tech\\s+lead|architect|manager|director|head\\s+of|vp|"
                    + "intern|internship|est[aá]gio|estagi[aá]ri[oa]|trainee|front[\\s\\-]?end|frontend|ios|swift|"
                    + "android\\s+developer|mobile\\s+engineer|qa\\b|quality\\s+assurance|sdet|data\\s+scientist|"
                    + "data\\s+analyst|product\\s+manager|designer|devops\\s+only|sales|recruiter|account\\s+executive)\\b",
            REGEX_FLAGS);
    private static final Pattern ANDROID_ONLY_RE = Pattern.compile("\\bandroid\\b", REGEX_FLAGS);
    private static final Pattern BACKEND_IN_TITLE_RE = Pattern.compile("back[\\s\\-]?end", REGEX_FLAGS);
    private static final Pattern JUNIOR_RE = Pattern.compile(
            "\\b(junior|jr\\.?|entry[\\s\\-]?level|associate|early\\s+career|level\\s*1|l3|i\\b|"
                    + "software\\s+engineer\\s+i\\b)\\b", REGEX_FLAGS);
    private static final Pattern MID_RE = Pattern.compile(
            "\\b(mid[\\s\\-]?level|pleno|pl\\.?|intermediate|level\\s*2|l4|ii\\b|software\\s+engineer\\s+ii\\b)\\b",
            REGEX_FLAGS);
    private static final Pattern REMOTE_POSITIVE_RE = Pattern.compile(
            "\\b(remote|remoto|work\\s+from\\s+home|anywhere|distributed|home\\s+office)\\b", REGEX_FLAGS);
    private static final Pattern NON_REMOTE_RE = Pattern.compile(
            "\\b(on[\\s\\-]?site|onsite|presencial|in[\\s\\-]?office|hybrid|h[ií]brido)\\b", REGEX_FLAGS);

    private static final String RESTRICTED_PLACE =
            "(?:the\\s+)?(?:u\\.?s\\.?a?\\.?|united\\s+states|eua|estados\\s+unidos|north\\s+america|canada|canad[aá]|mexico|"
                    + "europe(?:an)?(?:\\s+union)?|europa|uni[aã]o\\s+europeia|e\\.?u\\.?|eea|emea|u\\.?k\\.?|"
                    + "united\\s+kingdom|reino\\s+unido|ireland|germany|france|spain|portugal|italy|netherlands|poland|"
                    + "romania|switzerland|sweden|india|apac|asia|australia|new\\s+zealand|japan|singapore|philippines|israel|africa)";
    private static final Pattern TITLE_GEO_BLOCK_RE = Pattern.compile(
            "\\b" + RESTRICTED_PLACE + "[\\s\\-]*(?:only|citizens?|residents?|apenas|somente)(?!\\w)|"
                    + "\\b(?:only|apenas|somente|must\\s+(?:be\\s+based|reside|live))\\s+"
                    + "(?:(?:in|for|na|no|nos|para)\\s+)?" + RESTRICTED_PLACE + "(?!\\w)", REGEX_FLAGS);
    private static final Pattern BRAZIL_RE = Pattern.compile(
            "\\b(brazil|brasil|s[aã]o\\s+paulo|rio\\s+de\\s+janeiro|belo\\s+horizonte|curitiba|florian[oó]polis|brl|r\\$|clt|pj)\\b",
            REGEX_FLAGS);
    private static final Pattern GLOBAL_INTL_RE = Pattern.compile(
            "\\b(worldwide|global|anywhere|latam|latin\\s+america|americas|south\\s+america|international|usd|eur|gbp|us\\$|€|£)\\b",
            REGEX_FLAGS);
    private static final Pattern HARD_CURRENCY_RE = Pattern.compile(
            "(\\b(usd|eur|gbp)\\b|us\\$|\\$\\s?\\d{2,3}[,\\.]?\\d{3}|\\$\\s?\\d{2,3}k|€\\s?\\d{2,3}|£\\s?\\d{2,3})",
            REGEX_FLAGS);
    private static final Pattern DESCRIPTION_REMOTE_RE = Pattern.compile(
            "\\b(100%\\s*remot[eoa]|fully\\s+remote|remote[\\s\\-]?first|modelo\\s+(?:de\\s+trabalho\\s+)?remoto|"
                    + "trabalho\\s+remoto|vaga\\s+remota)\\b",
            REGEX_FLAGS);
    private static final Pattern FIVE_PLUS_YEARS_RE = Pattern.compile("\\b(5\\+|6\\+|7\\+|8\\+)\\s*years\\b", REGEX_FLAGS);
    private static final Pattern HIDDEN_SENIOR_RE = Pattern.compile(
            "\\b([6-9]|1[0-5])\\+?\\s*(years?|anos)\\s+(of\\s+)?(experience|experi[eê]ncia)", REGEX_FLAGS);

    private static final Map<String, Pattern> AFFIRMATIVE_TITLES = Map.of(
            "pwd", Pattern.compile("\\b(pcds?|pwds?|defici[eê]ncia|disabilit(?:y|ies)|disabled)\\b", REGEX_FLAGS),
            "women", Pattern.compile("\\b(mulher(?:es)?|for\\s+women|women\\s+(?:only|applicants))\\b", REGEX_FLAGS));
    private static final Pattern OPEN_TO_ALL_RE = Pattern.compile("\\b(tamb[eé]m|inclusive|also)\\b", REGEX_FLAGS);

    private static final Map<String, List<String>> SUPPORTED_ATS_DOMAINS = new LinkedHashMap<>();

    static {
        SUPPORTED_ATS_DOMAINS.put("greenhouse", List.of("boards.greenhouse.io", "job-boards.greenhouse.io"));
        SUPPORTED_ATS_DOMAINS.put("lever", List.of("jobs.lever.co", "jobs.eu.lever.co"));
        SUPPORTED_ATS_DOMAINS.put("ashby", List.of("jobs.ashbyhq.com"));
        SUPPORTED_ATS_DOMAINS.put("workable", List.of("apply.workable.com"));
    }

    private Filters() {}

    /** Is the job reserved, by its title, for one of the groups the user is not part of? */
    static boolean isReservedForAny(List<String> groups, String title) {
        for (String group : groups) {
            Pattern pattern = AFFIRMATIVE_TITLES.get(group);
            if (pattern == null) throw new IllegalArgumentException("skip_affirmative_for: unknown group " + group);
            if (pattern.matcher(title).find() && !OPEN_TO_ALL_RE.matcher(title).find()) return true;
        }
        return false;
    }

    public static String detectAtsFromUrl(String url) {
        try {
            URI uri = URI.create(url == null ? "" : url);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if ("https".equals(scheme)) {
                for (Map.Entry<String, List<String>> entry : SUPPORTED_ATS_DOMAINS.entrySet()) {
                    if (entry.getValue().contains(host)) return entry.getKey();
                }
            }
            if (host.equals("myworkdayjobs.com") || host.endsWith(".myworkdayjobs.com")) return "workday";
            if (host.equals("gupy.io") || host.endsWith(".gupy.io")) return "gupy";
            if (host.equals("linkedin.com") || host.endsWith(".linkedin.com")) return "linkedin";
            return "external";
        } catch (IllegalArgumentException e) { return "external"; }
    }

    public static ObjectNode evaluateJobDeterministically(String title, String location, String description,
                                                           String applyUrl, String atsHint,
                                                           boolean requireSupportedAts) {
        String titleClean = clean(title);
        String locationClean = clean(location);
        String descriptionClean = clean(description);
        String combined = titleClean + "\n" + locationClean + "\n" + descriptionClean;
        String detectedAts = detectAtsFromUrl(applyUrl);
        String atsType = atsHint == null || atsHint.isEmpty() ? detectedAts : atsHint;
        if (atsHint != null && !atsHint.isEmpty() && !atsHint.equals(detectedAts)) {
            return rejected("ats_hint_url_mismatch:" + detectedAts, atsType);
        }

        if (requireSupportedAts && !SUPPORTED_ATS_DOMAINS.containsKey(atsType)) {
            return verdict(false, "unsupported_ats:" + atsType, "mid", "global", "", 0.0, atsType);
        }
        if (EXCLUDED_TITLE_RE.matcher(titleClean).find()) {
            return rejected("excluded_title_seniority_or_role", atsType);
        }
        if (ANDROID_ONLY_RE.matcher(titleClean).find() && !BACKEND_IN_TITLE_RE.matcher(titleClean).find()) {
            return rejected("android_mobile_role", atsType);
        }
        if (!BACKEND_TITLE_RE.matcher(titleClean).find()) {
            return rejected("not_backend_title", atsType);
        }

        Set<String> stackMatches = new HashSet<>();
        Matcher stackMatcher = STACK_RE.matcher(combined);
        while (stackMatcher.find()) {
            stackMatches.add(stackMatcher.group().toLowerCase(Locale.ROOT).replace(" ", ""));
        }
        if (stackMatches.isEmpty()) return rejected("missing_java_spring_kotlin_stack", atsType);

        boolean locationIsNonRemote = NON_REMOTE_RE.matcher(locationClean).find()
                && !REMOTE_POSITIVE_RE.matcher(locationClean).find();
        boolean hasRemoteSignal = REMOTE_POSITIVE_RE.matcher(locationClean).find()
                || REMOTE_POSITIVE_RE.matcher(titleClean).find()
                || DESCRIPTION_REMOTE_RE.matcher(descriptionClean).find();
        if (locationIsNonRemote || !hasRemoteSignal) return rejected("not_confirmed_remote", atsType);
        if (TITLE_GEO_BLOCK_RE.matcher(titleClean).find()) return rejected("title_geo_restricted", atsType);

        String level;
        if (JUNIOR_RE.matcher(titleClean).find()) level = "junior";
        else if (MID_RE.matcher(titleClean).find()) level = "mid";
        else if (JUNIOR_RE.matcher(firstCodePoints(descriptionClean, 1200)).find()
                && !FIVE_PLUS_YEARS_RE.matcher(descriptionClean).find()) level = "junior";
        else level = "mid";
        if (HIDDEN_SENIOR_RE.matcher(descriptionClean).find()) {
            return rejected("hidden_senior_years_requirement", atsType);
        }

        String currencyHint = "";
        Matcher currencyMatcher = HARD_CURRENCY_RE.matcher(combined);
        if (currencyMatcher.find()) {
            String rawCurrency = currencyMatcher.group().toUpperCase(Locale.ROOT);
            if (rawCurrency.contains("EUR") || rawCurrency.contains("€")) currencyHint = "EUR";
            else if (rawCurrency.contains("GBP") || rawCurrency.contains("£")) currencyHint = "GBP";
            else currencyHint = "USD";
        }
        boolean isBrazil = BRAZIL_RE.matcher(locationClean).find()
                || (BRAZIL_RE.matcher(descriptionClean).find()
                && !GLOBAL_INTL_RE.matcher(locationClean).find() && currencyHint.isEmpty());
        String regionBucket = isBrazil ? "brazil" : "international";

        double priority;
        if (level.equals("junior") && regionBucket.equals("international")
                && List.of("USD", "EUR", "GBP").contains(currencyHint)) priority = 3.0;
        else if (level.equals("junior") && regionBucket.equals("international")) priority = 2.2;
        else if (level.equals("mid") && regionBucket.equals("international")
                && List.of("USD", "EUR", "GBP").contains(currencyHint)) priority = 1.8;
        else if (level.equals("mid") && regionBucket.equals("international")) priority = 1.4;
        else if (level.equals("junior") && regionBucket.equals("brazil")) priority = 1.0;
        else priority = 0.8;
        if (stackMatches.stream().anyMatch(match -> match.contains("kotlin"))) priority += 0.4;
        if (stackMatches.stream().anyMatch(match -> match.contains("springboot"))
                || stackMatches.stream().anyMatch(match -> match.contains("java"))) priority += 0.3;

        return verdict(true, "ok", level, regionBucket,
                currencyHint.isEmpty() && isBrazil ? "BRL" : currencyHint,
                Math.round(priority * 100.0) / 100.0, atsType);
    }

    private static ObjectNode rejected(String reason, String atsType) {
        return verdict(false, reason, "mid", "global", "", 0.0, atsType);
    }

    private static ObjectNode verdict(boolean accepted, String reason, String level, String region,
                                      String currency, double priority, String atsType) {
        ObjectNode result = Json.obj();
        result.put("accepted", accepted);
        result.put("reason", reason);
        result.put("detected_level", level);
        result.put("region_bucket", region);
        result.put("currency_hint", currency);
        result.put("priority_bonus", priority);
        result.put("ats_type", atsType);
        return result;
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }

    private static String firstCodePoints(String value, int limit) {
        int count = value.codePointCount(0, value.length());
        if (count <= limit) return value;
        return value.substring(0, value.offsetByCodePoints(0, limit));
    }
}
