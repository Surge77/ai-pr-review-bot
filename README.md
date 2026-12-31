# ai-pr-review-bot

> AI-powered GitHub Pull Request code review system — an event-driven Spring Boot
> pipeline that reviews diffs with an LLM and posts inline comments back to the PR.
> Inspired by the core pipeline of tools like CodeRabbit.

[![Java](https://img.shields.io/badge/Java-21-orange)](https://openjdk.org/projects/jdk/21/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.4-brightgreen)](https://spring.io/projects/spring-boot)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue)](LICENSE)

A GitHub PR is opened → the bot validates the webhook, fetches the diff, skips
files whose review is already on the PR (Redis cache), asks an LLM to review each
changed file, posts inline comments back to the PR, records an audit trail, and
streams live progress to a dashboard over WebSocket. Files it could not review are
named in the posted review; they are never reported as clean.

---

## Architecture

```
GitHub PR opened / synchronized
        │  POST /api/webhooks/github  (X-Hub-Signature-256)
        ▼
┌──────────────────────┐   HMAC-SHA256 verify, 200 once queued
│  WebhookController    │───────────────────────────────────────┐
└──────────┬───────────┘                                         │ invalid → 401
           │ publish PullRequestEvent                            │
           ▼                                                     │
┌──────────────────────┐   topic: pr.review.requested           │
│   KafkaProducer       │   key = repoFullName + prNumber        │
└──────────┬───────────┘                                         │
           ▼                                                     │
┌──────────────────────┐   group: pr-review-group, manual commit│
│   KafkaConsumer       │   retry x3 + backoff → DLT on failure  │
└──────────┬───────────┘                                         │
           ▼                                                     │
┌──────────────────────┐   GET /repos/.../pulls/{n}/files        │
│  GitHubApiClient +    │   all pages, rate-limit aware           │
│  DiffParserService    │   line-numbered chunks                  │
└──────────┬───────────┘                                         │
           ▼                                                     │
┌──────────────────────┐   SHA-256(patch) key, TTL 7d            │
│  CacheCheckService    │   already posted → SKIP  ·  fail-open   │
└──────────┬───────────┘                                         │
           ▼                                                     │
┌──────────────────────┐   Spring AI ChatClient                  │
│  LLMReviewService     │   files in parallel, JSON feedback      │
└──────────┬───────────┘                                         │
           ▼                                                     │
┌──────────────────────┐   inline + summary comments             │
│  ReviewPublisher      │   422 → in body · 403/429 → wait, retry │
└──────────┬───────────┘                                         │
           ▼                                                     ▼
┌──────────────────────┐                          ┌──────────────────────┐
│   AuditLogService     │  PostgreSQL (Flyway)     │ ReviewProgressPublisher│
│   review_audit_log    │                          │ /topic/progress       │
└──────────────────────┘                          └──────────────────────┘
```

**Tech stack:** Java 21 (virtual threads) · Spring Boot 3.4 · Spring AI ·
Apache Kafka (KRaft) · Redis · PostgreSQL + Flyway · Spring WebSocket/STOMP ·
Testcontainers · WireMock · JUnit 5 + Mockito · Lombok · Docker Compose.

**LLM provider is swappable via config only** — `local` profile uses
[Groq](https://console.groq.com) (free), `prod` uses
[Gemini](https://aistudio.google.com) (free tier). Both speak the OpenAI-compatible
API, so switching providers is just `base-url` + key + model in `application.yml`.

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for component detail and
[docs/ROADMAP.md](docs/ROADMAP.md) for the phased build plan.

---

## How good are the reviews?

Measured on 17 small diffs in [src/test/resources/eval](src/test/resources/eval): 13 with
one planted bug (SQL injection, missing ownership check, race condition, …), 4 harmless.
One run each with `openai/gpt-oss-120b`, December 2026:

|                                         | First version of the prompt | Now |
|-----------------------------------------|----------|----------|
| Planted bugs found                      | 13 of 13 | 13 of 13 |
| … and reported within 3 lines of the bug | 9 of 13  | 13 of 13 |
| Harmless diffs with a false alarm       | 1 of 4   | 0 of 4   |

The difference is that the prompt now shows line numbers instead of letting the model
count them. The bugs are textbook cases in short diffs, so this shows that a prompt or
model change did not break anything, not how the bot does on large real-world PRs.

```bash
GROQ_API_KEY=... ./mvnw test -Dtest=ReviewQualityEval   # about a minute, 17 LLM calls
```

The report is written to `target/eval/report.md`.

---

## Run locally

First create your configuration:

```bash
cp .env.example .env        # then fill in GROQ_API_KEY + GITHUB_* values
```

**Everything in Docker** (the first build takes a few minutes):

```bash
docker compose --profile app up --build
```

**Or the app on your machine**, with JDK 21+ and only the infrastructure in Docker:

```bash
docker compose up -d
./mvnw spring-boot:run      # Windows: mvnw.cmd spring-boot:run
```

If PostgreSQL already runs on your machine, set `POSTGRES_PORT=5433` and
`DB_URL=jdbc:postgresql://localhost:5433/aireviewer` in `.env`.

Then open:
- Swagger UI → http://localhost:8080/swagger-ui.html
- Health → http://localhost:8080/health
- Live dashboard → http://localhost:8080/ (API key in the `local` profile: `local-dev-key`)

### Tests

```bash
./mvnw test       # unit tests only (no Docker required)
./mvnw verify     # unit + Testcontainers integration tests + 80% coverage gate (needs Docker)
```

Integration tests are named `*IT` and run under Failsafe; `mvn test` skips them.
`ReviewEndToEndIT` covers the whole path from a signed webhook to the posted review.

### Metrics

`/actuator/metrics/<name>`, with the API key in the `X-API-Key` header:

| Name                        | Shows                                                                 |
|-----------------------------|-----------------------------------------------------------------------|
| `review.files`              | Files by `outcome`: `reviewed`, `skipped` (cache hit), `reused`, `failed`, `too_large`, `deferred` |
| `review.duration`           | Time from picking up an event to the posted review                    |
| `review.llm.failures`       | Failed LLM calls by `reason`: `timeout`, `error`, `unusable_answer`   |
| `gen_ai.client.token.usage` | Tokens, from Spring AI                                                |
| `gen_ai.client.operation`   | LLM latency, from Spring AI                                           |

---

## Test against a real GitHub repo (ngrok)

GitHub must reach your machine, so expose port 8080 with a tunnel:

```bash
# 1. Run the app locally (see above), then:
ngrok http 8080
# ngrok prints a public URL, e.g. https://abcd-1234.ngrok-free.app
```

Configure the webhook on your repo (**Settings → Webhooks → Add webhook**):

| Field        | Value                                                         |
|--------------|---------------------------------------------------------------|
| Payload URL  | `https://<your-ngrok>.ngrok-free.app/api/webhooks/github`     |
| Content type | `application/json`                                            |
| Secret       | the same value as `GITHUB_WEBHOOK_SECRET` in your `.env`       |
| Events       | "Let me select individual events" → **Pull requests**         |

Open or push to a PR in that repo → the bot reviews it and comments back.
Watch progress live at `/` and the audit trail at `/api/audit/...`.

If a delivery fails (the bot was down, or answered `503` because Kafka was), GitHub does
not send it again by itself. Use **Settings → Webhooks → Recent Deliveries → Redeliver**.

---

## Environment variables

| Variable                 | Required        | Default                                   | Description                                        |
|--------------------------|-----------------|-------------------------------------------|----------------------------------------------------|
| `SPRING_PROFILES_ACTIVE` | no              | `local`                                   | `local` (Groq) or `prod` (Gemini)                  |
| `GROQ_API_KEY`           | local profile   | —                                         | Groq API key (free tier)                           |
| `GEMINI_API_KEY`         | prod profile    | —                                         | Google Gemini API key (free tier)                  |
| `LLM_MODEL`              | no              | `openai/gpt-oss-120b` / `gemini-3.5-flash` | Chat model id for the active provider             |
| `LLM_TIMEOUT_SECONDS`    | no              | `60`                                      | Limit per LLM call, retries included               |
| `LLM_MAX_CONCURRENCY`    | no              | `4`                                       | LLM calls in flight at once, across all PRs        |
| `LLM_REQUESTS_PER_MINUTE` | no             | `10`                                      | LLM calls started per minute (Groq free tier: 10); `0` = no limit |
| `REVIEW_MAX_FILES`       | no              | `300`                                     | Files per review; the rest wait for the next push  |
| `REVIEW_MAX_DURATION`    | no              | `10m`                                     | LLM time budget per review                         |
| `GITHUB_TOKEN`           | yes (runtime)   | —                                         | PAT with `pull_requests` read+write                |
| `GITHUB_API_BASE_URL`    | no              | `https://api.github.com`                  | Override for GitHub Enterprise                     |
| `GITHUB_WEBHOOK_SECRET`  | yes (runtime)   | —                                         | HMAC-SHA256 shared secret for webhook validation   |
| `AUDIT_API_KEY`          | prod profile    | `local-dev-key` (local profile only)      | Key for audit API, dashboard, and metrics; closed while unset |
| `DB_URL`                 | no              | `jdbc:postgresql://localhost:5432/aireviewer` | JDBC URL                                      |
| `DB_USERNAME` / `DB_PASSWORD` | no         | `aireviewer` / `aireviewer`               | PostgreSQL credentials                             |
| `REDIS_HOST` / `REDIS_PORT`   | no         | `localhost` / `6379`                      | Redis connection                                   |
| `KAFKA_BOOTSTRAP_SERVERS`| no              | `localhost:9092`                          | Kafka bootstrap servers                            |

No secret is ever hardcoded; everything is read from the environment (12-factor).

---

## Sample webhook payload (manual testing)

Minimal `pull_request` event the bot acts on (`opened` / `synchronize`):

```json
{
  "action": "opened",
  "number": 42,
  "pull_request": {
    "number": 42,
    "head": { "sha": "f00ba7c0ffee1234567890abcdef1234567890ab" },
    "base": { "sha": "deadbeefcafe1234567890abcdef1234567890ab" },
    "diff_url": "https://github.com/octocat/hello-world/pull/42.diff"
  },
  "repository": { "full_name": "octocat/hello-world", "owner": { "login": "octocat" } },
  "sender": { "login": "octocat" }
}
```

Send it locally with a valid signature. Example using `openssl`:

```bash
BODY=$(cat sample-pr.json)
SIG="sha256=$(printf '%s' "$BODY" | openssl dgst -sha256 -hmac "$GITHUB_WEBHOOK_SECRET" | awk '{print $2}')"
curl -X POST http://localhost:8080/api/webhooks/github \
  -H "Content-Type: application/json" \
  -H "X-GitHub-Event: pull_request" \
  -H "X-Hub-Signature-256: $SIG" \
  --data "$BODY"
```

---

## Project status

All ten phases in [docs/ROADMAP.md](docs/ROADMAP.md) are done. Changes since then are in
[CHANGELOG.md](CHANGELOG.md); the reasoning behind the design is in
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md). Licensed under [MIT](LICENSE).
