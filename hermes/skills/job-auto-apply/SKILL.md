---
name: job-auto-apply
description: >
  Autonomous zero-paid-API ATS job discovery and application workflow for Carlos Barreto
  (Java, Kotlin, Spring Boot — Junior/Mid Remote Global & Brazil).
---

# Job Auto-Apply Skill (Hermes Agent on Ubuntu VPS)

## Objective
Run the autonomous ATS pipeline on `/opt/job-agent-vps`:
1. Fetch new public ATS jobs (Greenhouse, Lever, Ashby, Workable, Remotive, RemoteOK, Arbeitnow).
2. Score, generate tailored 1-page PDFs grounded strictly in `config/master_resume.yaml`, and queue good jobs as `ready`. The user's Mac submits them.
3. Keep one Notion row per job with its current status.
4. Send **only ONE daily Telegram summary at 21:00** (never ping during the day).

## Non-Negotiable Rules
- **NEVER** log into LinkedIn or touch LinkedIn Easy Apply.
- **NEVER** attempt to bypass a CAPTCHA, Cloudflare/anti-bot wall, login OTP, or mandatory login portal (Workday/Gupy). The scripts mark the job `blocked` and go on. The only automated code flow is an ATS application verification code read by `queue_bridge.py` from the dedicated mailbox; it never includes login codes.
- **NEVER** run `java -jar target/job-agent.jar apply` on the VPS, and never retry an `unconfirmed` job: it may already have been sent.
- **NEVER** answer a pending form question for the user. Show it and save only the answer the user gives.
- **NEVER** fabricate experience, skills, employers, or credentials outside `config/master_resume.yaml`.
- **Kotlin proficiency:** Equal to or higher than Java in production (confirmed by candidate).
- **Remote disclosure rule:** Only apply to confirmed 100% remote jobs, but **NEVER** mention remote-only preference in application answers unless explicitly asked.
- **Priority:** Junior international roles paying in USD / EUR / GBP > Mid international > Junior/Mid remote Brazil.

## Commands

### Every 3 hours — Discovery & Preparation Cycle
```bash
cd /opt/job-agent-vps
java -jar target/job-agent.jar fetch
java -jar target/job-agent.jar prepare --max-batch 8
```

### On request — Questions that wait for the user
```bash
cd /opt/job-agent-vps
java -jar target/job-agent.jar bridge questions
java -jar target/job-agent.jar bridge reply KEY "the user's answer"
```

### Once daily at 21:00 — Nightly Telegram Summary
```bash
cd /opt/job-agent-vps
java -jar target/job-agent.jar telegram --hours 24
```

### Weekly (Sunday 03:00) — Refresh Open-Source ATS Company Directory
```bash
cd /opt/job-agent-vps
java -jar target/job-agent.jar sync-directory --max-per-ats 400
```
