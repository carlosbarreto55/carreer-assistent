# CAPTCHA repository review and compliant handoff plan

Date: 2026-12-21

## Decision

Do **not** integrate `aydinnyunus/ai-captcha-bypass` into automated applications on third-party job portals.

The reviewed snapshot contains no obvious malware, but this is not a guarantee that it is safe. It intentionally automates CAPTCHA solving and includes bot-detection evasion. Its license limits use to academic research, education, or lawful security testing explicitly authorized by the system owner. Automated job applications do not satisfy the authorized-security-testing condition without permission from each portal owner.

The repository was downloaded for static reference only at:

```text
third_party/ai-captcha-bypass/
```

Reviewed upstream commit:

```text
29228c0d08ab3f7425fb7edad085a8ff74b2fd39
```

No upstream code was executed, imported, or installed. No upstream dependency was added to this project.

## Review scope and method

The complete current snapshot was retrieved: 17 files comprising four Python files, seven GIFs, and six other text/configuration files.

Checks performed:

- Read every Python, Markdown, license, requirement, environment-example, and repository-configuration file.
- Parsed every Python file with the AST parser without importing it.
- Searched for shell execution, dynamic evaluation, obfuscation, persistence, credential access, unexpected network endpoints, and destructive file operations.
- Inspected file types, permissions, SHA-256 hashes, GIF signatures, and GIF strings for URLs or script-like payloads.
- Verified all 17 downloaded files byte-for-byte against their GitHub blob hashes at the reviewed commit.
- Checked archive paths and rejected absolute paths, traversal, links, and device entries before extraction.
- Queried OSV for the exact versions pinned in `requirements.txt`.
- Compared the repository's stated behavior and license with this project's intended use.

Not performed: dynamic execution, browser testing, API calls using real credentials, full commit-history review, or a complete transitive-dependency audit. Therefore, runtime behavior and future upstream changes remain outside this review.

## Findings

### No obvious malicious payload in this snapshot

- No `subprocess`, `os.system`, `eval`, `exec`, decoded-payload execution, persistence mechanism, SSH-key access, or credential-file harvesting was found.
- No executable files, symlinks, or obvious script/URL payloads in the bundled GIFs were found. Independent structural inspection found valid GIF89a files with proper trailers, no trailing bytes, and no suspicious metadata or visible credentials.
- `.env.example` contains placeholders, not real credentials.
- Hard-coded browser destinations are the documented `2captcha.com/demo/*` pages.
- AI traffic goes through the documented OpenAI and Google Gemini clients.
- `puzzle_solver.py` deletes only paths accumulated in its own generated-screenshot list during its cleanup block; no arbitrary recursive deletion was found.

### Security and operational concerns

1. **Intentional detection evasion** — `puzzle_solver.py:36` explicitly describes human-like dragging to avoid bot detection. This is not malware, but it is unsuitable for this project's existing compliance guardrails.
2. **Third-party data disclosure** — `ai_utils.py` sends CAPTCHA images and audio to OpenAI or Gemini. If adapted to a filled application form, screenshots or audio could disclose personal data to those providers. Full-page screenshots and solution GIFs also persist locally. Default `load_dotenv()` behavior could load a parent project's `.env` if run inside another repository, unnecessarily exposing unrelated secrets to the process.
3. **Known vulnerable dependencies** — OSV returned advisories for pinned versions of `anyio`, `certifi`, `idna`, `python-dotenv`, `requests`, `urllib3`, and `Pillow`. Examples include:
   - `requests==2.32.3`: `.netrc` credential-leak advisory, fixed in 2.32.4.
   - `urllib3==2.5.0`: compressed-response resource-consumption advisory, fixed in 2.6.0.
   - `Pillow==10.4.0`: multiple image-processing advisories; exploitability depends on the exercised parsers and inputs.
   OSV results include aliases and do not prove that every issue is reachable in this application.
4. **Unreproducible dependency set** — `requirements.txt` mixes pinned and unpinned entries and repeats `openai`, `python-dotenv`, `selenium`, `webdriver-manager`, and `requests`. Unpinned installs can resolve to different code over time. There is no hash-locked requirements file, and `browser_use/text.py` imports `browser_use` without declaring that package in `requirements.txt`.
5. **Unnecessary input-control dependency** — `pynput` is listed but not imported by the reviewed Python files. It should not be installed without a demonstrated need.
6. **Restrictive license** — `LICENSE:6-10` does not grant general production use for this intended purpose and explicitly prohibits commercial or unlawful use.
7. **Demo-oriented implementation** — selectors and workflows target demo pages, not the project's Playwright-based Greenhouse, Lever, Ashby, and Workable flows. It uses Selenium/Firefox while this project uses Playwright/Chromium, so integration would add a second browser stack rather than reuse the existing one.
8. **Fixed screenshot filenames** — generated files use predictable names under `screenshots/`. Pre-existing files with identical names could be overwritten and, during puzzle cleanup, deleted. Cleanup is limited to locally generated paths and does not accept deletion paths from an AI response or remote server.

## Existing project behavior

`README.md` and `FormFiller.java` already require CAPTCHA, Cloudflare, login OTP, and mandatory-login gates to abort cleanly. `findGate()` detects them, and `ApplyAts.java` records `blocked`, stores a screenshot, and synchronizes the outcome to Notion.

That behavior should remain unchanged.

## Recommended implementation: human completion handoff

This plan preserves the existing gate policy and does not use the downloaded solver.

### 1. Add a manual-action notification

- Add a small Telegram formatter for gate events containing company, job title, gate reason, application URL, generated resume path, and screenshot path.
- Reuse the existing Telegram credentials and HTTP client pattern from `TelegramSummary.java`.
- Send the notification only after the database transaction succeeds, preventing a notification for an unrecorded job.
- Document that immediate gate alerts are separate from the existing nightly summary; if the one-message-per-day constraint must remain strict, instead add gated-job links to that summary.

Verification: unit-test the formatter with Markdown-sensitive company/title text and confirm no API token, resume contents, or screenshot bytes appear in the message.

### 2. Trigger the handoff from the existing gate outcome

- In `run_apply_cycle()`, detect `status == "skipped_gate"` after `db.update_job_result()`.
- Emit at most one manual-action notification for that job and outcome.
- Keep the application URL as the handoff destination; the user completes verification and submission in their own browser.
- Do not import code or dependencies from `third_party/ai-captcha-bypass`.

Verification: mock Telegram and assert exactly one alert for a gate, and zero alerts for `applied`, `dry_run`, `rejected`, and `failed` outcomes.

### 3. Reconcile manually completed applications

- Add a small CLI command that accepts a `job_uid` and an outcome (`applied` or `skipped`).
- For a manually applied job, update SQLite with `applied`, set `applied_at`, and update the existing Notion page rather than creating a duplicate.
- Reject invalid job IDs and invalid transitions without contacting external services.

Verification: test valid manual completion, unknown IDs, repeated reconciliation, and Notion failure without losing the local result.

### 4. Update operator documentation

- Explain that `skipped_gate` means manual action is required, not that automation should retry the gate.
- Document where the tailored resume and screenshot are stored and how to reconcile the result.
- Keep `DRY_RUN=true` as the default and preserve the daily application cap for automated submissions.

### 5. Run regression checks

- Add unit tests before implementation for notification formatting, alert count, and database reconciliation.
- Run `./mvnw test` and require all existing and new tests to pass.
- Perform one mocked end-to-end gate test and one manual dry-run handoff without submitting a real application.

## Cleanup recommendation

The downloaded directory is not needed at runtime. Keep it only as an audited reference snapshot, or remove it before deployment so it cannot accidentally enter the production Python path or dependency installation process.
