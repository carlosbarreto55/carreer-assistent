#!/usr/bin/env bash
set -euo pipefail

APP_DIR="${1:-/opt/job-agent-vps}"

echo "==> Installing system dependencies (Ubuntu)..."
sudo apt-get update -y
sudo apt-get install -y curl git sqlite3 ca-certificates libatomic1 openjdk-17-jdk-headless unzip

echo "==> Building Java application & installing Playwright Chromium in $APP_DIR..."
cd "$APP_DIR"
export MAVEN_USER_HOME="${MAVEN_USER_HOME:-$APP_DIR/.m2}"
export PLAYWRIGHT_BROWSERS_PATH="${PLAYWRIGHT_BROWSERS_PATH:-$APP_DIR/.playwright}"
./mvnw -q -DskipTests package
./mvnw -q org.codehaus.mojo:exec-maven-plugin:3.5.0:java -Dexec.mainClass=com.microsoft.playwright.CLI -Dexec.args="install chromium"
sudo ./mvnw -q org.codehaus.mojo:exec-maven-plugin:3.5.0:java -Dexec.mainClass=com.microsoft.playwright.CLI -Dexec.args="install-deps chromium"

echo "==> Installing Hermes Agent (if not installed)..."
if ! command -v hermes >/dev/null 2>&1; then
  curl -fsSL https://raw.githubusercontent.com/NousResearch/hermes-agent/main/scripts/install.sh | bash
fi

echo "==> Copying Hermes skill..."
mkdir -p "$HOME/.hermes/skills/job-auto-apply"
cp "$APP_DIR/hermes/skills/job-auto-apply/SKILL.md" "$HOME/.hermes/skills/job-auto-apply/SKILL.md"

if [ ! -f "$APP_DIR/.env" ]; then
  cp "$APP_DIR/.env.example" "$APP_DIR/.env"
  echo "Created $APP_DIR/.env — edit it with your OpenCode Go, Notion, Telegram and Gmail settings."
fi

echo ""
echo "Setup complete! Next steps:"
echo "  1. Edit $APP_DIR/.env and $APP_DIR/config/profile.json (phone + salary expectations)"
echo "  2. Run: java -jar target/job-agent.jar sync-directory --max-per-ats 300"
echo "  3. Fetch and prepare jobs:"
echo "       java -jar target/job-agent.jar fetch"
echo "       java -jar target/job-agent.jar prepare --max-batch 5"
echo "  4. Inspect the PDFs in $APP_DIR/data/resumes/"
echo "  5. Set up the Mac step and the cron jobs (see README.md)."
