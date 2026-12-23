package com.carlos.jobagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.microsoft.playwright.ElementHandle;
import com.microsoft.playwright.Frame;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.LoadState;
import com.microsoft.playwright.options.WaitUntilState;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public final class FormFiller {
    public record Outcome(String status, String reason) {}
    public interface AskFn { ObjectNode answer(ArrayNode questions); }
    public interface CodeFn { String get(Instant submittedAt); }
    private record FoundForm(Frame frame, ArrayNode fields) {}
    private record OpenedForm(Page page, Frame frame, ArrayNode fields) {}

    public static class NotEligible extends RuntimeException {
        public NotEligible(String message) { super(message); }
    }

    private static final Pattern CAPTCHA_FRAME_RE = Pattern.compile("recaptcha/(api2|enterprise)/|hcaptcha\\.com|/hcaptcha|challenges\\.cloudflare\\.com|/turnstile", Pattern.CASE_INSENSITIVE);
    private static final Pattern INTERSTITIAL_RE = Pattern.compile("^(just a moment|attention required|access denied)|verify(ing)? you are human", Pattern.CASE_INSENSITIVE);
    private static final Pattern LOGIN_URL_RE = Pattern.compile("my\\.greenhouse\\.(?:io|com)|/(?:sign[-_]?in|log[-_]?in)(?:[/?#]|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern LOGIN_TITLE_RE = Pattern.compile("\\b(sign in|log in|entrar|iniciar sess[aã]o)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern CONFIRMED_RE = Pattern.compile("thank(s| you) for (applying|your application|your interest|submitting)|application (has been |was |is )?(successfully )?(submitted|received)|we('ve| have) received your application|obrigad[oa] por se candidatar|candidatura (foi )?(enviada|recebida)|inscri[cç][aã]o (foi )?(enviada|recebida)", Pattern.CASE_INSENSITIVE);
    private static final Pattern SPAM_RE = Pattern.compile("(flagged|marked|detected) as (possible |potential )?spam|suspicious activity", Pattern.CASE_INSENSITIVE);
    private static final Pattern CODE_LABEL_RE = Pattern.compile("\\b(security|verification|validation|confirmation|one.?time) ?(pass)?code\\b|one.?time password|c[oó]digo de (seguran[cç]a|verifica[cç][aã]o|valida[cç][aã]o|confirma[cç][aã]o)", Pattern.CASE_INSENSITIVE);
    private static final Pattern CONSENT_RE = Pattern.compile("\\b(agree|consent|privacy|terms|accept|acknowledge|certify|gdpr|lgpd|concordo|aceito|autorizo|declaro)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern APPLY_RE = Pattern.compile("^\\s*(apply( now| for this job| for this position| here)?|candidatar-se|quero me candidatar)\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SUBMIT_RE = Pattern.compile("^\\s*(submit( application| my application)?|send application|apply( now)?!?|enviar( candidatura)?)\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CODE_SUBMIT_RE = Pattern.compile("^\\s*(verify|validate|confirm|submit( application)?|verificar|validar|confirmar|enviar( candidatura)?)\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern DECLINE_COOKIES_RE = Pattern.compile("^\\s*(i do not accept|(reject|decline|refuse)( all)?( cookies)?|(only |use )?(strictly )?necessary( cookies)?( only)?|(rejeitar|recusar)( todos)?( os)?( cookies)?)\\s*$", Pattern.CASE_INSENSITIVE);
    private static final int MAX_LISTED_OPTIONS = 100;
    public static double settleSeconds = 4.0;

    private FormFiller() {}

    private static final String COLLECT_JS = """
() => {
  const text = el => (el ? (el.innerText || el.textContent || '') : '').replace(/\\s+/g, ' ').trim();
  const visible = el => {
    if (!el) return false;
    const r = el.getBoundingClientRect(), s = getComputedStyle(el);
    return r.width > 1 && r.height > 1 && s.visibility !== 'hidden' && s.display !== 'none' && r.right > 0;
  };
  const own = el => {
    const by = el.getAttribute('aria-labelledby');
    if (by) { const t = by.split(/\\s+/).map(i => text(document.getElementById(i))).join(' ').trim(); if (t) return t; }
    if (el.id) { const t = text(document.querySelector(`label[for="${CSS.escape(el.id)}"]`)); if (t) return t; }
    return text(el.closest('label')) || el.getAttribute('aria-label') || '';
  };
  const groupLabel = els => {
    const set = els[0].closest('fieldset, [role=radiogroup], [role=group]');
    if (set && els.every(e => set.contains(e))) {
      const t = text(set.querySelector('legend')) || own(set);
      if (t) return t;
    }
    const first = els[0].closest('label') || els[0];
    let node = first;
    for (let hops = 0; node && node.tagName !== 'BODY' && hops < 6; node = node.parentElement, hops++) {
      for (let prev = node.previousSibling; prev; prev = prev.previousSibling) {
        if (prev.nodeType === 1 && (['SCRIPT', 'STYLE'].includes(prev.tagName) || prev.querySelector('input, select, textarea'))) continue;
        const t = (prev.textContent || '').replace(/\\s+/g, ' ').trim();
        if (/\\w/.test(t)) return t;
      }
    }
    return '';
  };
  const out = [], done = new Set();
  let n = 0;
  const add = (els, field) => {
    const id = 'f' + n++;
    els.forEach((e, i) => e.setAttribute('data-agent-id', els.length > 1 || field.grouped ? `${id}_${i}` : id));
    const req = els.some(e => e.required || e.getAttribute('aria-required') === 'true')
      || !!els[0].closest('[aria-required=true]') || /(\\*|✱|\\(required\\)|\\(obrigat[oó]rio\\))\\s*$/i.test(field.label);
    out.push({ id, options: [], name: els[0].name || els[0].id || '', auto: els[0].autocomplete || '',
      hint: els[0].placeholder || '', required: req, filled: false, ...field, form: [...document.forms].indexOf(els[0].closest('form')),
      label: field.label.replace(/(\\s|\\*|✱|\\(required\\)|\\(obrigat[oó]rio\\))+$/i, '').slice(0, 400) });
  };
  for (const yes of document.querySelectorAll('button')) {
    if (!/^(yes|sim)$/i.test(text(yes)) || !visible(yes)) continue;
    const no = [...yes.parentElement.querySelectorAll('button')].find(b => /^(no|n[aã]o)$/i.test(text(b)));
    if (!no) continue;
    yes.parentElement.querySelectorAll('input').forEach(i => done.add(i));
    add([yes, no], { type: 'buttons', label: groupLabel([yes, no]), options: [text(yes), text(no)] });
  }
  for (const el of document.querySelectorAll('input, textarea, select')) {
    const type = (el.tagName === 'INPUT' ? el.type : el.tagName).toLowerCase();
    if (done.has(el) || el.disabled || el.getAttribute('aria-hidden') === 'true') continue;
    if (['hidden', 'submit', 'button', 'image', 'reset', 'password', 'search'].includes(type)) continue;
    if (type === 'file') { add([el], { type: 'file', label: own(el) || groupLabel([el]) }); continue; }
    if (type === 'radio' || type === 'checkbox') {
      const box = el.closest('fieldset, [role=group]');
      const same = [...document.querySelectorAll(`input[type=${type}]`)].filter(o =>
        o === el || (el.name && o.name === el.name) || (type === 'checkbox' && box && box.contains(o)));
      same.forEach(o => done.add(o));
      const shown = same.filter(o => visible(o) || visible(o.closest('label'))
        || visible(o.id && document.querySelector(`label[for="${CSS.escape(o.id)}"]`)));
      if (!shown.length) continue;
      if (type === 'checkbox' && shown.length === 1) {
        const short = own(shown[0]);
        add(shown, { type: 'checkbox', label: short.length > 15 ? short : `${groupLabel(shown)} ${short}`.trim(), options: ['Yes', 'No'], filled: el.checked });
      } else {
        add(shown, { type: type === 'radio' ? 'radio' : 'checkboxes', grouped: true, label: groupLabel(shown),
          options: shown.map(o => own(o) || o.value), filled: shown.some(o => o.checked) });
      }
      continue;
    }
    if (!visible(el)) continue;
    const label = own(el) || groupLabel([el]) || el.placeholder || el.name || '';
    if (type === 'select') {
      const opts = [...el.options].filter(o => o.value && !o.disabled).map(o => text(o));
      add([el], { type: 'select', label, options: opts, filled: !!el.value && el.selectedIndex > 0 });
    } else if (el.getAttribute('role') === 'combobox') {
      const box = el.closest('[class*=control]');
      add([el], { type: 'combobox', label, filled: !!(box && box.querySelector('[class*=single-value], [class*=singleValue]')) });
    } else {
      add([el], { type: type === 'textarea' ? 'textarea' : type, label, filled: !!el.value.trim() });
    }
  }
  return out;
}
""";

    private static ArrayNode collect(Frame frame) {
        return Json.MAPPER.valueToTree(frame.evaluate(COLLECT_JS));
    }

    private static String visibleText(Page page) {
        List<String> parts = new ArrayList<>();
        for (Frame frame : page.frames()) {
            if (CAPTCHA_FRAME_RE.matcher(frame.url()).find()) continue;
            try { parts.add(frame.locator("body").innerText(new Locator.InnerTextOptions().setTimeout(1500))); }
            catch (PlaywrightException ignored) {}
        }
        return String.join("\n", parts);
    }

    private static boolean captchaSolved(Page page) {
        String js = "() => [...document.querySelectorAll('[name=g-recaptcha-response], [name=h-captcha-response], [name=cf-turnstile-response]')].some(e => e.value)";
        for (Frame frame : page.frames()) {
            try { if (Boolean.TRUE.equals(frame.evaluate(js))) return true; }
            catch (PlaywrightException ignored) {}
        }
        return false;
    }

    public static boolean visibleChallenge(Page page) {
        for (Frame frame : page.frames()) {
            String url = frame.url();
            if (!CAPTCHA_FRAME_RE.matcher(url).find() || url.contains("size=invisible")) continue;
            try {
                ElementHandle holder = frame.frameElement();
                var box = holder.boundingBox();
                if (!holder.isVisible() || box == null || box.width < 50 || box.height < 50 || box.y < -500) continue;
            } catch (PlaywrightException e) { continue; }
            if (!captchaSolved(page)) return true;
        }
        return false;
    }

    public static String findGate(Page page) {
        if (visibleChallenge(page)) return "captcha";
        try {
            if (INTERSTITIAL_RE.matcher(page.title()).find()) return "bot_wall";
            if (LOGIN_URL_RE.matcher(page.url()).find() || LOGIN_TITLE_RE.matcher(page.title()).find()) return "login";
        } catch (PlaywrightException e) { return null; }
        for (Frame frame : page.frames()) {
            try {
                if (frame.locator("input[type=password]:visible").count() > 0) return "login";
                for (JsonNode field : collect(frame)) {
                    String type = Json.text(field, "type");
                    if (Set.of("text", "tel", "number").contains(type) && CODE_LABEL_RE.matcher(Json.text(field, "label")).find()) return "emailed_code";
                }
            } catch (PlaywrightException ignored) {}
        }
        return null;
    }

    private static FoundForm findForm(Page page) {
        FoundForm best = null;
        for (Frame frame : page.frames()) {
            if (CAPTCHA_FRAME_RE.matcher(frame.url()).find()) continue;
            ArrayNode fields;
            try { fields = collect(frame); } catch (PlaywrightException e) { continue; }
            ObjectNode key = null;
            for (JsonNode field : fields) {
                if ("file".equals(Json.text(field, "type"))) { key = (ObjectNode) field; break; }
                if (key == null && ("email".equals(Json.text(field, "type")) || (Json.text(field, "name") + Json.text(field, "label")).toLowerCase().contains("email"))) key = (ObjectNode) field;
            }
            if (key != null && key.get("form").asInt() >= 0) {
                ArrayNode sameForm = Json.array();
                for (JsonNode field : fields) if (field.get("form").asInt() == key.get("form").asInt()) sameForm.add(field);
                fields = sameForm;
            }
            if (key != null && fields.size() >= 3 && (best == null || fields.size() > best.fields.size())) best = new FoundForm(frame, fields);
        }
        return best;
    }

    private static void declineCookies(Page page) {
        Locator button = page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName(DECLINE_COOKIES_RE)).first();
        try { if (button.count() > 0 && button.isVisible()) button.click(new Locator.ClickOptions().setTimeout(2000)); }
        catch (PlaywrightException ignored) {}
    }

    private static OpenedForm openForm(Page page, double timeout) {
        double deadline = System.nanoTime() / 1e9 + timeout;
        boolean clicked = false;
        while (System.nanoTime() / 1e9 < deadline) {
            List<Page> pages = page.context().pages();
            page = pages.get(pages.size() - 1);
            FoundForm found = findForm(page);
            if (found != null) {
                declineCookies(page);
                try { page.waitForLoadState(LoadState.LOAD, new Page.WaitForLoadStateOptions().setTimeout(10000)); }
                catch (PlaywrightException ignored) {}
                page.waitForTimeout(settleSeconds * 1000);
                FoundForm settled = findForm(page);
                return new OpenedForm(page, settled != null ? settled.frame : found.frame, settled != null ? settled.fields : found.fields);
            }
            if (findGate(page) != null) return null;
            declineCookies(page);
            if (!clicked) {
                for (AriaRole role : List.of(AriaRole.LINK, AriaRole.BUTTON)) {
                    Locator button = page.getByRole(role, new Page.GetByRoleOptions().setName(APPLY_RE)).first();
                    if (button.count() > 0 && button.isVisible()) {
                        clicked = true;
                        try { button.click(new Locator.ClickOptions().setTimeout(4000)); }
                        catch (PlaywrightException e) { clicked = false; }
                        break;
                    }
                }
            }
            page.waitForTimeout(400);
        }
        return null;
    }

    private static String standardValue(ObjectNode field, ObjectNode personal) {
        String type = Json.text(field, "type");
        if (!Set.of("text", "email", "tel", "url").contains(type)) return null;
        String label = Json.text(field, "label").toLowerCase().replaceAll("[^\\w]+", " ").trim();
        String name = Json.text(field, "name").toLowerCase().replaceAll("[^a-z]+", " ").trim();
        if ("email".equals(type) || "email".equals(Json.text(field, "auto")) || label.matches("(your )?e ?mail( address)?")) return Json.text(personal, "email");
        if (label.length() > 40) return null;
        String[][] rules = {
            {"(legal )?first name|given name|nome", "first name", "first_name"},
            {"(legal )?last name|surname|family name|sobrenome", "last name", "last_name"},
            {"(your |full |legal |full legal )?name|nome completo", "name", "full_name"},
            {"(mobile |cell )?phone( number)?|telefone|celular", "phone", "phone"},
            {"linkedin( profile)?( url| link)?|linkedin", "urls linkedin", "linkedin_url"},
            {"github( profile)?( url| link)?", "urls github", "github_url"},
            {"(personal )?(website|portfolio)( url| link)?", "urls portfolio", "portfolio_url"},
            {"location|current location|country|pa[ií]s", "location", "location"}
        };
        for (String[] rule : rules) {
            if (label.matches(rule[0]) || (label.isEmpty() && name.equals(rule[1]))) {
                if (rule[2].equals("location") && Pattern.compile("city|cidade", Pattern.CASE_INSENSITIVE).matcher(Json.text(field, "hint")).find()) return Json.text(personal, "location_city");
                return Json.text(personal, rule[2]);
            }
        }
        return null;
    }

    private static void openList(Locator loc) {
        try { loc.click(new Locator.ClickOptions().setTimeout(1500)); }
        catch (PlaywrightException e) {
            loc.focus(new Locator.FocusOptions().setTimeout(1500));
            loc.press("ArrowDown", new Locator.PressOptions().setTimeout(1500));
        }
    }

    private static List<String> comboboxOptions(Frame frame, Locator loc) {
        openList(loc);
        Locator options = frame.locator("[role=option]:visible");
        for (int i = 0; i < 8; i++) {
            frame.page().waitForTimeout(250);
            if (options.count() > 0) break;
        }
        List<String> result = options.allInnerTexts().stream().map(String::trim).toList();
        loc.press("Escape");
        return result;
    }

    private static boolean comboboxIsFilled(Frame frame, ObjectNode field) {
        return Boolean.TRUE.equals(frame.locator("[data-agent-id='" + Json.text(field, "id") + "']").evaluate("e => !!e.closest('[class*=control]')?.querySelector('[class*=single-value], [class*=singleValue]')"));
    }

    private static String norm(String text) { return String.join(" ", text.toLowerCase().replaceAll("\\+\\d+", "").split("\\W+")); }

    public static Integer pickOption(String value, List<String> options) {
        String wanted = norm(value).trim();
        List<String> names = options.stream().map(FormFiller::norm).map(String::trim).toList();
        int exact = names.indexOf(wanted);
        if (exact >= 0) return exact;
        Set<String> words = new HashSet<>(List.of(wanted.split(" ")));
        if (words.size() < 2) return null;
        for (int i = 0; i < names.size(); i++) if (Set.of(names.get(i).split(" ")).containsAll(words)) return i;
        return null;
    }

    private static boolean fillCombobox(Frame frame, Locator loc, String value) {
        openList(loc);
        loc.pressSequentially(value, new Locator.PressSequentiallyOptions().setDelay(20).setTimeout(8000));
        Locator options = frame.locator("[role=option]:visible");
        for (int i = 0; i < 14; i++) {
            frame.page().waitForTimeout(250);
            Integer index = pickOption(value, options.allInnerTexts().stream().map(String::trim).toList());
            if (index != null) {
                try { options.nth(index).click(new Locator.ClickOptions().setTimeout(1500)); }
                catch (PlaywrightException e) { options.nth(index).dispatchEvent("click"); }
                return true;
            }
        }
        loc.press("Escape");
        return false;
    }

    private static boolean check(Locator box) {
        if (box.isChecked()) return true;
        try { box.click(new Locator.ClickOptions().setForce(true).setTimeout(1500)); } catch (PlaywrightException ignored) {}
        box.page().waitForTimeout(400);
        if (box.isChecked()) return true;
        box.press("Space", new Locator.PressOptions().setTimeout(1500));
        box.page().waitForTimeout(400);
        return box.isChecked();
    }

    private static boolean fillField(Frame frame, ObjectNode field, JsonNode value) {
        String kind = Json.text(field, "type"), id = Json.text(field, "id");
        Locator loc = frame.locator("[data-agent-id='" + id + "']");
        List<String> options = Json.strings(field.get("options"));
        try {
            switch (kind) {
                case "select": loc.selectOption(value.asText(), new Locator.SelectOptionOptions().setTimeout(3000)); return !loc.inputValue().isEmpty();
                case "combobox": return fillCombobox(frame, loc, value.asText());
                case "checkbox", "consent": return "Yes".equals(value.asText()) ? check(loc) : !loc.isChecked();
                case "radio", "checkboxes":
                    Iterable<JsonNode> wanted = value.isArray() ? value : Json.array().add(value.asText());
                    for (JsonNode item : wanted) {
                        Locator option = frame.locator("[data-agent-id='" + id + "_" + options.indexOf(item.asText()) + "']");
                        if (!check(option)) return false;
                    }
                    return true;
                case "buttons":
                    frame.locator("[data-agent-id='" + id + "_" + options.indexOf(value.asText()) + "']").click(new Locator.ClickOptions().setTimeout(3000));
                    return true;
                default: loc.fill(value.asText(), new Locator.FillOptions().setTimeout(3000)); return !loc.inputValue().trim().isEmpty();
            }
        } catch (PlaywrightException | IllegalArgumentException e) { return false; }
    }

    private static boolean attachResume(Frame frame, ArrayNode fields, Path resume) {
        List<ObjectNode> uploads = new ArrayList<>();
        for (JsonNode field : fields) if ("file".equals(Json.text(field, "type"))) uploads.add((ObjectNode) field);
        if (uploads.isEmpty()) return true;
        ObjectNode target = null;
        for (ObjectNode upload : uploads) {
            if (Pattern.compile("resume|résumé|\\bcv\\b|curr[ií]culo", Pattern.CASE_INSENSITIVE).matcher(Json.text(upload, "label") + " " + Json.text(upload, "name")).find()) { target = upload; break; }
        }
        if (target == null) {
            if (uploads.size() > 1) return false;
            target = uploads.get(0);
        }
        Locator loc = frame.locator("[data-agent-id='" + Json.text(target, "id") + "']");
        boolean nativeInput = Boolean.TRUE.equals(loc.evaluate("e => e.getBoundingClientRect().width > 5"));
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                if (attempt > 0) loc.setInputFiles(new Path[0], new Locator.SetInputFilesOptions().setTimeout(8000));
                loc.setInputFiles(resume, new Locator.SetInputFilesOptions().setTimeout(8000));
            } catch (PlaywrightException ignored) {}
            for (int i = 0; i < 10; i++) {
                frame.page().waitForTimeout(500);
                if (nativeInput && loc.count() > 0 && Boolean.TRUE.equals(loc.evaluate("e => e.files.length > 0"))) return true;
                if (frame.locator("body").innerText().contains(resume.getFileName().toString())) return true;
            }
            if (loc.count() == 0) break;
        }
        return false;
    }

    private static Locator submitButton(Frame frame) {
        Locator form = frame.locator("form:has([data-agent-id])");
        List<Locator> groups = List.of(
            form.locator("button[type=submit]:visible, input[type=submit]:visible"),
            form.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName(SUBMIT_RE)),
            frame.getByRole(AriaRole.BUTTON, new Frame.GetByRoleOptions().setName(SUBMIT_RE))
        );
        for (Locator group : groups) for (int i = 0; i < group.count(); i++) if (group.nth(i).isVisible() && group.nth(i).isEnabled()) return group.nth(i);
        return null;
    }

    private static boolean enterEmailCode(Page page, String code) {
        for (Frame frame : page.frames()) {
            if (CAPTCHA_FRAME_RE.matcher(frame.url()).find()) continue;
            ArrayNode fields;
            try { fields = collect(frame); } catch (PlaywrightException e) { continue; }
            List<ObjectNode> codeFields = new ArrayList<>();
            for (JsonNode field : fields) if (Set.of("text", "tel", "number").contains(Json.text(field, "type")) && CODE_LABEL_RE.matcher(Json.text(field, "label")).find()) codeFields.add((ObjectNode) field);
            if (codeFields.isEmpty()) continue;
            boolean filled;
            if (codeFields.size() > 1) {
                if (code.length() != codeFields.size()) return false;
                filled = true;
                for (int i = 0; i < codeFields.size(); i++) filled &= fillField(frame, codeFields.get(i), Json.MAPPER.getNodeFactory().textNode(code.substring(i, i + 1)));
            } else filled = fillField(frame, codeFields.get(0), Json.MAPPER.getNodeFactory().textNode(code));
            if (!filled) continue;
            Locator button = frame.getByRole(AriaRole.BUTTON, new Frame.GetByRoleOptions().setName(CODE_SUBMIT_RE)).first();
            try {
                if (button.count() > 0 && button.isVisible()) {
                    button.click(new Locator.ClickOptions().setTimeout(5000));
                    return true;
                }
            } catch (PlaywrightException ignored) {}
        }
        return false;
    }

    private static Outcome waitForResult(Page page, String before, double timeout, double personTimeout, CodeFn codeProvider, Instant submittedAt) {
        String waitingFor = null;
        boolean codeAttempted = false;
        double deadline = System.nanoTime() / 1e9 + timeout;
        boolean hadPhrase = CONFIRMED_RE.matcher(before).find();
        while (System.nanoTime() / 1e9 < deadline) {
            page.waitForTimeout(500);
            String text = visibleText(page);
            if (SPAM_RE.matcher(text).find() && !SPAM_RE.matcher(before).find()) return new Outcome("blocked", "flagged_as_spam");
            String gate = findGate(page);
            FoundForm form = findForm(page);
            if (gate == null && form == null && !hadPhrase && CONFIRMED_RE.matcher(text).find()) return new Outcome("applied", "confirmed_by_site");
            if (gate == null && form != null && !hadPhrase && CONFIRMED_RE.matcher(text).find()) return new Outcome("applied", "confirmed_by_site");
            if ("emailed_code".equals(gate) && codeProvider != null && !codeAttempted) {
                codeAttempted = true;
                String code;
                try { code = codeProvider.get(submittedAt); }
                catch (RuntimeException e) { System.out.println("[email] " + e.getMessage()); code = null; }
                if (code != null && enterEmailCode(page, code)) {
                    deadline = System.nanoTime() / 1e9 + timeout;
                    continue;
                }
            }
            if (gate != null && personTimeout == 0) return new Outcome("blocked", gate);
            if (gate != null && waitingFor == null) {
                waitingFor = gate;
                deadline = System.nanoTime() / 1e9 + personTimeout;
                System.out.printf("[esperando voce] %s: complete na janela aberta em ate %.0fs%n", gate, personTimeout);
            }
            if (form != null && gate == null) {
                Locator invalid = form.frame.locator("[aria-invalid=true]:visible, :user-invalid:visible");
                if (invalid.count() > 0) return new Outcome("failed", "form_rejected_fields");
            }
        }
        if (waitingFor != null && findGate(page) != null) return new Outcome("blocked", waitingFor);
        return new Outcome("unconfirmed", "no_confirmation_seen");
    }

    private static Object fillForm(Page page, String url, ObjectNode personal, Path resume, AskFn ask, double formTimeout) {
        page.navigate(url, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(45000));
        OpenedForm opened = openForm(page, formTimeout);
        List<Page> pages = page.context().pages();
        page = pages.get(pages.size() - 1);
        if (opened == null) {
            String gate = findGate(page);
            return gate != null ? new Outcome("blocked", gate) : new Outcome("failed", "form_not_found");
        }
        Frame frame = opened.frame;
        ArrayNode fields = opened.fields;
        if (!attachResume(frame, fields, resume)) return new Outcome("failed", "resume_not_attached");
        ArrayNode questions = Json.array();
        for (JsonNode item : fields) {
            ObjectNode field = (ObjectNode) item;
            if ("file".equals(Json.text(field, "type"))) continue;
            String value = standardValue(field, personal);
            if (value != null && !value.isEmpty()) {
                if (!fillField(frame, field, Json.MAPPER.getNodeFactory().textNode(value)) && Json.bool(field, "required", false)) return new Outcome("failed", "field_not_filled:" + Json.text(field, "label").substring(0, Math.min(80, Json.text(field, "label").length())));
                continue;
            }
            if (Json.bool(field, "filled", false)) continue;
            if ("checkbox".equals(Json.text(field, "type")) && CONSENT_RE.matcher(Json.text(field, "label")).find()) field.put("type", "consent");
            if ("combobox".equals(Json.text(field, "type"))) {
                if ("country".equals(Json.text(field, "label").toLowerCase()) && comboboxIsFilled(frame, field)) continue;
                List<String> options;
                try { options = comboboxOptions(frame, frame.locator("[data-agent-id='" + Json.text(field, "id") + "']")); }
                catch (PlaywrightException e) { options = List.of(); }
                field.set("options", options.size() <= MAX_LISTED_OPTIONS ? Json.stringArray(options) : Json.array());
            }
            questions.add(field);
        }
        if (!questions.isEmpty()) {
            ArrayNode keys = Json.array();
            for (JsonNode question : questions) {
                ObjectNode shortQuestion = Json.obj();
                for (String key : List.of("id", "label", "type", "options", "required")) shortQuestion.set(key, question.get(key));
                keys.add(shortQuestion);
            }
            ObjectNode answers = ask.answer(keys);
            List<String> missing = new ArrayList<>();
            for (JsonNode question : questions) if (Json.bool(question, "required", false) && (!answers.has(Json.text(question, "id")) || answers.get(Json.text(question, "id")).isNull())) missing.add(Json.text(question, "label"));
            for (JsonNode item : questions) {
                ObjectNode question = (ObjectNode) item;
                String id = Json.text(question, "id");
                if (!answers.has(id) || answers.get(id).isNull()) continue;
                if (!fillField(frame, question, answers.get(id)) && Json.bool(question, "required", false)) {
                    if (!"combobox".equals(Json.text(question, "type"))) return new Outcome("failed", "field_not_filled:" + Json.text(question, "label"));
                    ObjectNode rejected = Json.obj();
                    for (String key : List.of("id", "label", "type", "options", "required")) rejected.set(key, question.get(key));
                    rejected.put("rejected", true);
                    ask.answer(Json.array().add(rejected));
                    missing.add(Json.text(question, "label"));
                }
            }
            if (!missing.isEmpty()) return new Outcome("needs_answer", String.join(" | ", missing));
        }
        declineCookies(page);
        String gate = findGate(page);
        if (gate != null) return new Outcome("blocked", gate);
        Locator button = submitButton(frame);
        if (button == null) return new Outcome("failed", "submit_button_not_found");
        return new Object[]{page, button};
    }

    public static Outcome applyToJob(Page page, String url, ObjectNode personal, Path resume, AskFn ask, boolean submit,
                                     double formTimeout, double resultTimeout, double personTimeout, CodeFn codeProvider) {
        Object filled;
        try { filled = fillForm(page, url, personal, resume, ask, formTimeout); }
        catch (NotEligible e) { return new Outcome("dropped", e.getMessage()); }
        catch (PlaywrightException | IllegalStateException e) { return new Outcome("failed", "before_submit:" + e.getMessage().substring(0, Math.min(150, e.getMessage().length()))); }
        if (filled instanceof Outcome outcome) return outcome;
        if (!submit) return new Outcome("dry_run", "filled_not_sent");
        Object[] pair = (Object[]) filled;
        page = (Page) pair[0];
        Locator button = (Locator) pair[1];
        Instant submittedAt = Instant.now();
        try {
            String before = visibleText(page);
            boolean trialSucceeded = false;
            try { button.click(new Locator.ClickOptions().setTimeout(5000).setTrial(true)); trialSucceeded = true; }
            catch (PlaywrightException e) { button.press("Enter", new Locator.PressOptions().setTimeout(5000)); }
            if (trialSucceeded) button.click(new Locator.ClickOptions().setTimeout(5000));
            return waitForResult(page, before, resultTimeout, personTimeout, codeProvider, submittedAt);
        } catch (PlaywrightException e) { return new Outcome("unconfirmed", "after_submit:" + e.getMessage().substring(0, Math.min(150, e.getMessage().length()))); }
    }

    public static Outcome applyToJob(Page page, String url, ObjectNode personal, Path resume, AskFn ask, boolean submit) {
        return applyToJob(page, url, personal, resume, ask, submit, 20, 30, 0, null);
    }
}
