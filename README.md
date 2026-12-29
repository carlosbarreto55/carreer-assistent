# Job Agent VPS (Java 17 + Playwright + ATS + Notion + Telegram)

Pipeline para buscar vagas de backend e candidatar-se remotamente. A **VPS** descobre, avalia e prepara; o **Mac** preenche e envia. O código próprio usa **Java 17**, Maven, SQLite e Playwright Java.

## O que este projeto faz

1. **Coleta gratuita:** consulta endpoints JSON públicos de Greenhouse, Lever, Ashby, Workable, Remotive, RemoteOK e Arbeitnow, além do dataset local opcional `elliottdehn/open-jobs`.
2. **Filtro local:** backend com Java/Spring Boot/Kotlin, júnior ou pleno e remoto. Títulos com restrições como “US only” são rejeitados antes de gastar tokens.
3. **Priorização:** júnior internacional pagando em USD/EUR/GBP, depois pleno internacional e vagas remotas no Brasil.
4. **Currículo sob medida sem invenção:** PDF de uma página via Playwright, baseado somente em `config/master_resume.yaml`.
5. **Envio em duas etapas:** a VPS deixa a vaga como `ready`; o Mac abre o formulário e envia.
   * CAPTCHA invisível não impede o envio. CAPTCHA visível ou login deixa a vaga `blocked`.
   * Códigos de verificação de candidaturas podem ser lidos na caixa dedicada pela VPS e preenchidos pelo Mac. Login OTP nunca é automatizado.
   * Perguntas pessoais sem resposta ficam pendentes; não são inventadas.
   * Formulários sem opção brasileira de cidade/estado ficam `dropped`.
   * `applied` exige confirmação do site. Sem confirmação, a vaga fica `unconfirmed` e nunca é reenviada.
6. **Notion em tempo real e resumo diário no Telegram.**

## Requisitos

- Java 17.
- Ubuntu 24.04 na VPS e macOS no Mac, para a arquitetura atual.
- Chromium instalado pelo Playwright.
- O Maven Wrapper (`./mvnw`) baixa Maven e dependências. Neste projeto, use caches locais:
  ```bash
  export MAVEN_USER_HOME="$PWD/.m2"
  export PLAYWRIGHT_BROWSERS_PATH="$PWD/.playwright"
  ```

## 1. Preparar a database no Notion

Crie uma database chamada **Acompanhamento das vagas**, conecte sua integração e copie `NOTION_API_KEY` e `NOTION_DATABASE_ID` para o `.env` da VPS.

Colunas necessárias:

- `Titulo da Vaga` (**Title**)
- `Status` (**Select**): `Pronta para enviar`, `Apliquei`, `Travada`, `Pergunta pendente`, `Sem confirmacao`, `Descartada`, `Erro`
- `Empresa` (**Text**)
- `Nivel` (**Select**): `JR`, `PL`
- `Regiao/Moeda` (**Text**)
- `Score` (**Number**)
- `ATS` (**Select**): `greenhouse`, `lever`, `ashby`, `workable`
- `Link da Vaga` (**URL**)
- `Data` (**Date**)

## 2. Criar o bot do Telegram

1. Fale com `@BotFather`, use `/newbot` e copie `TELEGRAM_BOT_TOKEN`.
2. Envie uma mensagem ao bot e descubra `TELEGRAM_CHAT_ID`.
3. Preencha ambos somente no `.env` da VPS.

## 3. Configurar o e-mail de verificação

1. Ative a verificação em duas etapas na conta dedicada e gere uma [senha de aplicativo do Google](https://support.google.com/accounts/answer/185833). Não use a senha principal.
2. Edite `/opt/job-agent-vps/.env` diretamente na VPS:
   ```bash
   EMAIL_USERNAME=seu_email_de_candidaturas@gmail.com
   EMAIL_APP_PASSWORD=sua_senha_de_aplicativo
   EMAIL_IMAP_HOST=imap.gmail.com
   EMAIL_IMAP_PORT=993
   EMAIL_CODE_TIMEOUT_SECONDS=180
   EMAIL_CODE_POLL_SECONDS=10
   ```
3. Não copie essa senha para o Mac, o chat ou o Git.

O leitor consulta somente `INBOX` e `[Gmail]/Spam`, com TLS validado e leitura sem alteração de flags. Exige SPF ou DKIM válido no mesmo bloco do domínio autorizado, assunto de candidatura, código recente, remetente do ATS, empresa e destinatário esperados. Entre várias mensagens, escolhe a mais recente.

## Instalar com Docker

Precisa apenas do Docker com Compose. A mesma imagem tem dois papéis:

- **`server`**: busca, avalia e prepara as vagas. Guarda todas as chaves de API.
- **`apply`**: abre os formulários no navegador. Não recebe as chaves de API; vê só o perfil, a pasta de screenshots e a pasta `ssh/`.

Prepare os arquivos (nenhum deles vai para o Git nem para a imagem) e preencha-os conforme as seções 1 a 3:

```bash
cp -n .env.example .env
cp -n config/profile.example.json config/profile.json
cp -n config/master_resume.example.yaml config/master_resume.yaml
mkdir -p data/screenshots ssh
```

No Linux, o container usa o UID 1000. Se o seu for outro, libere a escrita com `sudo chown -R 1000:1000 data`.

### Tudo na mesma máquina

```bash
docker compose up -d --build server

docker compose exec server java -jar /app/job-agent.jar sync-directory --max-per-ats 300
docker compose exec server java -jar /app/job-agent.jar fetch
docker compose exec server java -jar /app/job-agent.jar prepare --max-batch 5

# Preenche formulários reais, sem enviar
docker compose run --rm apply --limit 3

# Envio real
docker compose run --rm apply --live --limit 5
```

`docker compose up` nunca envia candidaturas: o `apply` só roda quando chamado. O `server` não abre portas para fora do Compose.

### Server em outra máquina

Use uma chave SSH que só consegue executar a ponte. Na máquina do `apply`:

```bash
ssh-keygen -t ed25519 -N '' -C job-agent-bridge -f ssh/id_ed25519
ssh-keyscan SEU_IP_VPS > ssh/known_hosts   # confira a impressão digital antes de confiar
```

Na outra máquina, adicione a chave pública a `~/.ssh/authorized_keys`, em uma linha só. Com ela não dá para abrir terminal, copiar arquivos nem criar túneis:

```text
restrict,command="cd /opt/job-agent-vps && java -jar target/job-agent.jar bridge" ssh-ed25519 AAAA... job-agent-bridge
```

Se o `server` de lá também roda no Docker, troque o comando por `cd /opt/job-agent-vps && docker compose exec -T server java -jar /app/job-agent.jar bridge`.

Depois defina `APPLY_BRIDGE_CMD` no `.env` (e `DOCKER_IPV6=true`, se ela só responde por IPv6). O modelo está em `.env.example`.

### Isolamento e limites

- Os containers rodam sem root e sem ganhar privilégios.
- O sandbox do Chromium fica ligado. O perfil `docker/seccomp-chromium.json` é o [oficial do Playwright](https://github.com/microsoft/playwright/blob/v1.50.0/utils/docker/seccomp_profile.json) (Apache 2.0). Se o Chromium não abrir por causa das regras do seu Linux, `CHROMIUM_SANDBOX=false` desliga essa proteção.
- O navegador do container não tem janela, então `--wait-person` só serve fora do Docker.
- Se o computador dormir, os containers param junto.

As seções 4 a 7 descrevem a instalação sem Docker.

## 4. Instalar na VPS

No Mac, dentro do projeto, crie seu perfil e currículo a partir dos exemplos fictícios. Preencha somente fatos verdadeiros; os dois arquivos são ignorados pelo Git:

```bash
cp -n config/profile.example.json config/profile.json
cp -n config/master_resume.example.yaml config/master_resume.yaml
```

Depois copie o projeto:

```bash
scp -r . usuario@SEU_IP_VPS:/opt/job-agent-vps
```

Na VPS:

```bash
cd /opt/job-agent-vps
chmod +x setup_vps.sh mvnw
./setup_vps.sh
```

Edite `.env` e `config/profile.json` diretamente na VPS. O Hermes é opcional e continua sendo um componente externo ao código Java.

## 5. Build e testes

```bash
export MAVEN_USER_HOME="$PWD/.m2"
export PLAYWRIGHT_BROWSERS_PATH="$PWD/.playwright"

# Instala o Chromium local uma vez
./mvnw -q org.codehaus.mojo:exec-maven-plugin:3.5.0:java \
  -Dexec.mainClass=com.microsoft.playwright.CLI -Dexec.args="install chromium"

# Testes unitários e integração com ATS, IMAP, HTTP e ponte falsos
./mvnw test

# Gera o JAR completo
./mvnw -DskipTests package
```

Nenhum teste acessa Gmail, Notion, OpenCode, Telegram ou vagas reais.

## 6. Rodar

### VPS: descoberta e preparação

```bash
java -jar target/job-agent.jar sync-directory --max-per-ats 300
java -jar target/job-agent.jar fetch
java -jar target/job-agent.jar prepare --max-batch 10
```

Opções de descoberta:

```bash
java -jar target/job-agent.jar fetch --limit-per-ats 20 --no-public-boards
```

### Mac: preencher e enviar

O `.env` do Mac contém somente `JOB_BRIDGE_CMD`:

```bash
JOB_BRIDGE_CMD=ssh -6 -o BatchMode=yes -o StrictHostKeyChecking=yes -o HostKeyAlias=SEU_IP root@SEU_IPV6 'cd /opt/job-agent-vps && java -jar target/job-agent.jar bridge'
```

Depois:

```bash
# Preenche formulários reais, sem enviar e sem alterar a fila
java -jar target/job-agent.jar apply --limit 3

# Envio real, limitado por MAX_DAILY_APPLICATIONS
java -jar target/job-agent.jar apply --live --limit 5

# Mantém a janela aberta para conclusão manual se necessário
java -jar target/job-agent.jar apply --live --wait-person 600
```

O teste sem `--live` abre sites reais e anexa o currículo; alguns sites podem receber o arquivo nesse momento.

### Currículo isolado

```bash
java -jar target/job-agent.jar resume \
  --track backend_general \
  --out data/resumes/Carlos_Barreto_Backend.pdf
```

### Perguntas pendentes

Na VPS:

```bash
java -jar target/job-agent.jar bridge questions
java -jar target/job-agent.jar bridge reply CHAVE "sua resposta"
```

### Resumo diário

```bash
java -jar target/job-agent.jar telegram --hours 24
java -jar target/job-agent.jar telegram --hours 24 --stdout-only
```

## 7. Agendar na VPS

Exemplo para `crontab -e`:

```cron
CRON_TZ=America/Manaus
0 */3 * * * cd /opt/job-agent-vps && java -jar target/job-agent.jar fetch >> data/cron.log 2>&1 && java -jar target/job-agent.jar prepare --max-batch 8 >> data/cron.log 2>&1
0 21 * * * cd /opt/job-agent-vps && java -jar target/job-agent.jar telegram --hours 24 >> data/cron.log 2>&1
0 3 * * 0 cd /opt/job-agent-vps && java -jar target/job-agent.jar sync-directory --max-per-ats 400 >> data/cron.log 2>&1
```

O agendamento do Mac ainda precisa ser configurado separadamente.

## Estrutura

- `src/main/java/com/carlos/jobagent/`: aplicação Java.
- `src/test/java/com/carlos/jobagent/`: testes JUnit e ATS falso.
- `config/`: diretório ATS e exemplos de perfil e currículo-fonte; os arquivos reais não são versionados.
- `Dockerfile`, `docker-compose.yml`, `docker/`: imagem e papéis `server` e `apply`.
- `data/`: banco SQLite, PDFs e screenshots, não versionados.

## Licença

Distribuído sob a licença [MIT](LICENSE).
