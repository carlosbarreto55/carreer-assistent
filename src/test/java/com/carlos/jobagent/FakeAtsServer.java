package com.carlos.jobagent;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class FakeAtsServer implements AutoCloseable {
    record Submission(String slug, String body) {}
    final List<Submission> received = new ArrayList<>();
    private final HttpServer server;
    final String base;

    private static final String BASE_FIELDS = """
<label for="first_name">First Name *</label><input id="first_name" name="first_name" required>
<label for="last_name">Last Name *</label><input id="last_name" name="last_name" required>
<label for="email">Email *</label><input id="email" name="email" type="email" required>
<label for="phone">Phone</label><input id="phone" name="phone" type="tel">
<label for="resume">Resume/CV *</label><input id="resume" name="resume" type="file" required>
<label for="cover">Cover Letter</label><input id="cover" name="cover_letter" type="file">
<div style="position:absolute;left:-9999px"><label for="hp">Leave empty</label><input id="hp" name="website_trap"></div>
""";
    private static final String QUESTIONS = """
<label for="li">LinkedIn Profile</label><input id="li" name="linkedin">
<label for="why">Why do you want to work here? *</label><textarea id="why" name="why" required></textarea>
<label for="visa">Do you require sponsorship? *</label>
<select id="visa" name="visa" required><option value="">Select...</option><option value="1">Yes</option><option value="0">No</option></select>
<fieldset><legend>Are you authorized to work in the US? *</legend>
<label><input type="radio" name="auth" value="y" required> Yes</label>
<label><input type="radio" name="auth" value="n" required> No</label></fieldset>
<fieldset><legend>Which languages do you use?</legend>
<label><input type="checkbox" name="langs" value="java"> Java</label>
<label><input type="checkbox" name="langs" value="kotlin"> Kotlin</label>
<label><input type="checkbox" name="langs" value="php"> PHP</label></fieldset>
""";
    private static final String COMBOBOX = """
<label id="src-l">How did you hear about us? *</label>
<input id="src" role="combobox" aria-labelledby="src-l" aria-required="true" autocomplete="off">
<input type="hidden" name="source" id="src-v"><div id="src-o"></div>
<script>
const box = document.getElementById('src'), list = document.getElementById('src-o');
const show = () => { list.innerHTML = ''; for (const t of ['LinkedIn', 'Company Careers Page', 'Friend']) {
  if (!t.toLowerCase().includes(box.value.toLowerCase())) continue;
  const d = document.createElement('div'); d.setAttribute('role', 'option'); d.textContent = t;
  d.onclick = () => { box.value = t; document.getElementById('src-v').value = t; list.innerHTML = ''; };
  list.append(d); } };
box.onclick = show; box.oninput = show; box.onkeydown = e => { if (e.key === 'Escape') { list.innerHTML = ''; } };
</script>
<div><p>Can you start within 30 days? *</p><div><button type="button" class="yn">Yes</button><button type="button" class="yn">No</button>
<input type="checkbox" name="start" style="display:none"></div></div>
<script>document.querySelectorAll('.yn').forEach(b => b.onclick = () => {
  const i = document.querySelector('[name=start]'); i.checked = true; i.value = b.textContent; });</script>
""";
    private static final String REAL_LIKE = """
<title>Job</title><input placeholder="Search by job title">
<div style="position:fixed;inset:0;background:#fff8" id="ck">We use cookies <button onclick="document.getElementById('ck').remove()">I Do Not Accept</button></div>
<form method="post" action="/submit/real_like" enctype="multipart/form-data">
<label for="fn">Legal First Name (required)</label><input id="fn" name="fn">
<label for="em">Email (required)</label><input id="em" name="em" type="email">
<p>Resume/CV *</p><button type="button">Attach</button><label for="resume" class="h">Attach</label>
<input id="resume" type="file" class="h"><span id="shown"></span>
<label id="c1">Country *</label><div class="select__control"><input role="combobox" aria-labelledby="c1" aria-required="true" data-o="Brazil +55|Canada +1"></div>
<input type="hidden" name="country">
<label id="c2">Location (City) *</label><div class="select__control"><input role="combobox" aria-labelledby="c2" aria-required="true" data-o="Brazil, Indiana, United States|Manaus, State of Amazonas, Brazil"></div>
<input type="hidden" name="city">
<p>Privacy statement</p><label><input type="checkbox" name="terms" required> Accept</label>
<p>Slow box</p><label><input type="checkbox" id="slow" name="slow" required> I consent to the processing of my data</label>
<button type="submit">Apply now!</button></form>
<script>document.getElementById('slow').onclick = e => { const b = e.target, v = b.dataset.v !== '1'; b.dataset.v = v ? '1' : '0';
e.preventDefault(); setTimeout(() => { b.checked = v; }, 150); };</script>
<style>.h{position:absolute;width:1px;height:1px;overflow:hidden}</style>
<script>
setTimeout(() => document.getElementById('resume').onchange = e => { document.getElementById('shown').textContent = e.target.files[0].name; }, 3500);
document.querySelectorAll('[role=combobox]').forEach(box => {
  const list = document.createElement('div'); box.parentElement.after(list);
  const show = () => setTimeout(() => { list.innerHTML = ''; for (const t of box.dataset.o.split('|')) {
    if (!t.toLowerCase().includes(box.value.toLowerCase().split(',')[0])) continue;
    const d = document.createElement('div'); d.setAttribute('role', 'option'); d.textContent = t;
    d.onclick = () => { list.parentElement.querySelector(box.dataset.o.includes('+') ? '[name=country]' : '[name=city]').value = t; list.innerHTML = ''; };
    list.append(d); } }, 500);
  box.onclick = show; box.oninput = show; box.onkeydown = e => { if (e.key === 'Escape') { list.innerHTML = ''; } };
});
</script>
""";

    private static String form(String slug, String extra) {
        return "<title>Job</title><h1>Backend Engineer</h1><p>This site is protected by reCAPTCHA. Experience with login and Cloudflare is a plus.</p>"
            + "<form method='post' action='/submit/" + slug + "' enctype='multipart/form-data'>" + BASE_FIELDS + extra
            + "<button type='submit'>Submit application</button></form>";
    }

    private static String captcha(String size, String style) {
        return "<iframe src='/recaptcha/api2/anchor?size=" + size + "' width='300' height='78' style='" + style + "'></iframe>";
    }

    private static Map<String, String> pages() {
        Map<String, String> p = new HashMap<>();
        p.put("real_like", REAL_LIKE);
        p.put("simple", form("simple", QUESTIONS));
        p.put("combobox", form("combobox", COMBOBOX));
        p.put("embedded", "<title>Careers</title><h1>Join us</h1><input name='q' placeholder='Search'><iframe src='/job/simple' width='900' height='1200'></iframe>");
        p.put("landing", "<title>Job</title><h1>Backend Engineer</h1><a href='/job/simple'>Apply now</a>");
        p.put("unknown", form("unknown", "<label for='cpf'>CPF *</label><input id='cpf' name='cpf' required>"));
        p.put("consent", form("consent", "<label><input type='checkbox' name='ok' required> I agree to the privacy policy *</label>"));
        p.put("captcha_visible", form("captcha_visible", "") + captcha("normal", ""));
        p.put("captcha_invisible", form("captcha_invisible", "") + captcha("invisible", ""));
        p.put("captcha_on_submit", form("captcha_on_submit", "") + captcha("normal", "visibility:hidden").replace("anchor?size=normal", "bframe")
            + "<script>document.querySelector('form').onsubmit = e => { e.preventDefault(); document.querySelector('iframe').style.visibility = 'visible'; };</script>");
        p.put("silent", form("silent", ""));
        p.put("preexisting_thanks", form("preexisting_thanks", "") + "<p>Thank you for your interest</p>");
        p.put("code", form("code", ""));
        p.put("code_checked", form("code_checked", ""));
        p.put("code_split", form("code_split", ""));
        p.put("code_thanks", form("code_thanks", ""));
        p.put("passwordless_after_submit", form("passwordless_after_submit", ""));
        p.put("spam", form("spam", ""));
        p.put("rejects", form("rejects", ""));
        p.put("login", "<title>Sign in</title><form><input name='user'><input type='password' name='pw'></form>");
        p.put("bot_wall", "<title>Just a moment...</title><p>Checking your browser</p>");
        p.put("closed", "<title>Jobs</title><p>This job is no longer available.</p>");
        return p;
    }

    private static Map<String, String> results() {
        Map<String, String> r = new HashMap<>();
        r.put("silent", "<title>Jobs</title><p>See our open jobs</p>");
        r.put("preexisting_thanks", "<title>Jobs</title><p>Thank you for your interest</p>");
        r.put("code", "<title>Verify</title><p>We sent you an email.</p><label for='c'>Please enter your validation code:</label><input id='c'><button onclick=\"document.body.innerHTML='<h1>Thank you for applying!</h1>'\">Verify</button>");
        r.put("code_checked", "<title>Verify</title><p>We sent you an email.</p><label for='c'>Please enter your validation code:</label><input id='c'><button onclick=\"if (document.getElementById('c').value === 'AB12CD34') document.body.innerHTML='<h1>Thank you for applying!</h1>'; else document.querySelector('p').textContent='Incorrect validation code'\">Verify</button>");
        StringBuilder split = new StringBuilder("<title>Verify</title><p>We sent you an email.</p><fieldset><legend>Security code</legend>");
        for (int i = 0; i < 8; i++) split.append("<input id='security-input-").append(i).append("' maxlength='1' aria-label='Security code digit ").append(i + 1).append("'>");
        split.append("</fieldset><button onclick=\"const code=[...document.querySelectorAll('[id^=security-input-]')].map(e => e.value).join(''); if (code === 'AB12CD34') document.body.innerHTML='<h1>Thank you for applying!</h1>'; else document.querySelector('p').textContent='Incorrect security code'\">Submit application</button>");
        r.put("code_split", split.toString());
        r.put("code_thanks", "<title>Verify</title><p>Thank you for applying! Enter your validation code to complete your application.</p><label for='c'>Validation code</label><input id='c'><button onclick=\"if (document.getElementById('c').value === 'AB12CD34') document.body.innerHTML='<h1>Application successfully submitted</h1>'\">Verify</button>");
        r.put("passwordless_after_submit", "<title>Sign in to MyGreenhouse</title><p>Enter the code we sent to sign in.</p><label for='c'>Verification code</label><input id='c'><button>Verify</button>");
        r.put("spam", "<title>Job</title><p>Your application was flagged as possible spam.</p>");
        r.put("rejects", form("rejects", "").replace("id=\"phone\"", "id=\"phone\" aria-invalid=\"true\""));
        return r;
    }

    private static final Map<String, String> PAGES = pages();
    private static final Map<String, String> RESULTS = results();
    private static final String CONFIRMATION = "<title>Done</title><h1>Thank you for applying!</h1><p>Your application has been received.</p>";

    FakeAtsServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort() + "/job/";
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if ("POST".equals(exchange.getRequestMethod())) {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1);
            String slug = path.substring(path.lastIndexOf('/') + 1);
            synchronized (received) { received.add(new Submission(slug, body)); }
            send(exchange, RESULTS.getOrDefault(slug, CONFIRMATION), 200);
            return;
        }
        String page = PAGES.get(path.replaceFirst("^/job/", ""));
        if (page != null) send(exchange, page, 200);
        else send(exchange, "<p>I'm not a robot</p>", path.contains("recaptcha") ? 200 : 404);
    }

    private static void send(HttpExchange exchange, String body, int status) throws IOException {
        byte[] data = ("<!doctype html><meta charset='utf-8'>" + body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.sendResponseHeaders(status, data.length);
        exchange.getResponseBody().write(data);
        exchange.close();
    }

    @Override public void close() { server.stop(0); }
}
