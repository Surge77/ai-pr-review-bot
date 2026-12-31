# Changelog

All notable changes to this project are documented here. Format loosely follows
[Keep a Changelog](https://keepachangelog.com/); the project uses
[Semantic Versioning](https://semver.org/).

## [Unreleased]
### Fixed — review pipeline
- Default models: Groq and Gemini retired `llama-3.3-70b-versatile` and `gemini-2.0-flash`,
  so every review failed. Now `openai/gpt-oss-120b` and `gemini-3.5-flash`.
- An unusable model answer, or files whose review failed, no longer lead to
  "✅ No issues found". Failures are not cached, and the posted review names every file
  it does not cover.
- Reviews are no longer lost when GitHub rejects or times out on the post: files are
  marked as covered only after GitHub accepted the review, and the retry reuses the
  stored feedback. A delivery marker prevents posting the same review twice.
- Unchanged new files are no longer reviewed and commented on again with every push.
- PRs with more than 100 files are fetched completely, and large patches are split into
  chunks (the chunking code existed but was never called).
- LLM rate limits (429) are retried; Spring AI does not do so by default.
- Inline comments GitHub rejects (422) are posted in the review body instead; 403/429
  rate limits are waited out as GitHub instructs.
- Issues without a severity no longer crash the review.
- Dead-lettered events are committed, so a restart does not process them again, and a
  database outage no longer makes the dead-letter consumer republish to its own topic.
### Fixed — webhook
- `200 accepted` is only returned once Kafka has stored the event; otherwise `503`.
  Before, the event was lost and its redelivery rejected as a duplicate for 24 hours.
- Unsigned requests no longer use up the webhook rate limit.
### Security
- `local-dev-key` is accepted only in the `local` profile. Without `AUDIT_API_KEY`, the
  audit API, the dashboard, and `/actuator/metrics` are closed.
- The dashboard requires the API key, is read-only for clients, and no longer inserts
  file names as HTML. Its CDN scripts are pinned to exact versions with integrity hashes.
### Added
- Benchmark with planted bugs: `./mvnw test -Dtest=ReviewQualityEval`.
- `ReviewEndToEndIT`: signed webhook to posted review, with GitHub and the LLM stubbed.
- Metrics for file outcomes, review duration, and failed LLM calls.
- Pacing of LLM calls (`LLM_REQUESTS_PER_MINUTE`, default 10), so that large PRs no longer
  lose files to the provider's rate limit.
- `Dockerfile`, and `docker compose --profile app up` to run the whole bot.
- The app reads `.env` itself, as the README always implied.
- The dashboard shows parallel reviews separately.
### Changed
- The prompt shows each diff row with its line number in the new file, and marks the
  diff as untrusted data.
- Files are reviewed in parallel, with a shared cap on LLM calls and a time budget per
  review. `max.poll.interval.ms` is derived from the budget.
- Kafka retries wait 1s, 4s, 16s (was 0.2s, 0.4s, 0.8s).
- `LLM_TIMEOUT_SECONDS` defaults to 60 and includes retries. New: `LLM_MAX_CONCURRENCY`,
  `REVIEW_MAX_FILES`, `REVIEW_MAX_DURATION`.
- Spring Boot 3.4.1 → 3.4.13. Removed the unused MapStruct dependency.
- CI also runs on pull requests that target another branch than `main`.

## [0.1.1] - 2026-05-30
### Fixed
- LLM call 404'd against Groq/Gemini: `base-url` already ends in the provider's
  versioned prefix while Spring AI's default completions path is `/v1/chat/completions`,
  producing a doubled `…/v1/v1/chat/completions`. Set `spring.ai.openai.chat.completions-path`
  to `/chat/completions` for both profiles. (Caught by the first live end-to-end run;
  unit tests mock the chat client so never hit the real endpoint.)
### Added
- Webhook idempotency: `WebhookDeduplicator` claims each `X-GitHub-Delivery` id via
  Redis `SETNX` (24h TTL), so a redelivered webhook is dropped (`{"status":"duplicate"}`)
  instead of triggering a second review. Fails open if Redis is unavailable.
### Fixed
- CI: made `mvnw` executable (was `100644` → `./mvnw` failed with exit 126 on the
  Linux runner), so the pipeline runs for the first time.
- `KafkaConsumerConfig` now binds the consumer to `KafkaConnectionDetails` instead of
  the static `localhost:9092` default — the custom factory previously ignored the
  Testcontainers `@ServiceConnection` broker, so `KafkaPipelineIT` consumed nothing in CI.
- `KafkaPipelineIT` mocks the `@Primary` `reviewOrchestrator` by name (two
  `ReviewProcessor` beans exist since Phase 6.5, making a by-type mock ambiguous).
### Changed
- `githubRestClient` now has bounded connect (5s) and read (10s) timeouts so a stalled
  GitHub call can never hang a consumer thread.
- CI actions bumped to Node24-compatible majors: `checkout@v6`, `setup-java@v5`,
  `upload-artifact@v7`.
### Docs
- `.env.example` now lists all runtime knobs: `LLM_TIMEOUT_SECONDS`,
  `GITHUB_POST_COMMENTS`, `WEBHOOK_RATE_MAX`/`WEBHOOK_RATE_WINDOW`, `WS_ALLOWED_ORIGINS`
  (and corrects the default model comment).

## [0.10.0] - 2026-05-30
### Added — Phase 10: production hardening
- `WebhookRateLimiter` + `WebhookRateLimitProperties`: global fixed-window cap on
  inbound webhook deliveries (`app.webhook.rate-limit.*`, default 100/60s);
  webhook returns `429` when saturated, before any HMAC work.
- `SecurityHeadersFilter`: adds CSP, `X-Content-Type-Options`, `X-Frame-Options`
  (SAMEORIGIN), `Referrer-Policy`, and HSTS to every response. CSP whitelists the
  jsDelivr CDN for the SockJS/STOMP clients and forbids inline script.
- `GlobalExceptionHandler` (`@RestControllerAdvice` extending
  `ResponseEntityExceptionHandler`): unexpected errors map to a generic `500`
  problem detail — internals logged server-side, never returned to clients.
- `GET /api/audit/reviews` gains an optional `status` filter (PR filter still wins).
- Graceful shutdown: `server.shutdown=graceful` + 20s drain timeout.
### Changed
- Dashboard JS/CSS externalized to `static/app.js` / `static/app.css` so the CSP
  needs no `'unsafe-inline'`.
- `LLMReviewService` now shuts down its virtual-thread executor on bean destroy.
### Tests
- Rate limiter (429 path), security headers, exception handler (no detail leak),
  audit status filter. 92 unit tests; JaCoCo 80% gate met.

## [0.9.0] - 2026-05-30
### Added — Phase 9: audit log & reporting API
- `GET /api/audit/reviews?repo=&pr=&page=&size=`: paginated audit rows for a repo,
  newest first (optional PR filter); returns a `PagedModel` with page metadata.
  Page size capped at 100.
- `GET /api/audit/stats?repo=`: per-repo aggregate — total, reviewed/skipped/failed
  counts, total issues, critical count, and skip rate.
- `AuditApiKeyFilter`: constant-time `X-API-Key` check (`app.audit.api-key`),
  fails closed when unset; registered only for `/api/audit/*` via `AuditSecurityConfig`
  (no Spring Security dependency pulled in).
- `AuditQueryService` + reporting queries on `ReviewAuditLogRepository`, all leading
  on `repo_full_name` to hit the V1 covering indexes.
- DTOs: `ReviewSummaryResponse` (omits full feedback to keep lists lean),
  `AuditStatsResponse`; `AuditProperties`.
- Tests: filter (valid/wrong/missing/unconfigured), query service (mapping + skip-rate),
  controller (paged JSON, PR filter, stats, missing-repo 400).

## [0.8.0] - 2026-05-30
### Added — Phase 8: WebSocket live progress dashboard
- `WebSocketConfig`: STOMP-over-WebSocket broker — clients connect at `/ws`
  (SockJS fallback), server broadcasts on `/topic/**`; handshake origins restricted
  via `app.websocket.allowed-origins` (default `http://localhost:8080`).
- `ReviewProgressPublisher`: streams stage-tagged `ReviewProgressEvent`s to
  `/topic/progress` via `SimpMessagingTemplate` — `started` / `fileReviewed` /
  `fileSkipped` / `fileFailed` / `completed`, each carrying a files-done/total counter.
- `ReviewOrchestrator` now emits progress at every stage of the per-file loop.
- Models: `ReviewProgressEvent`, `ProgressStage`; `WebSocketProperties`.
- `static/index.html`: zero-build dashboard (SockJS + STOMP.js via CDN) showing a
  live feed and progress bar; auto-reconnects.
- Tests: publisher (destination + stage/field/timestamp per method) and orchestrator
  (started/reviewed/completed emission).

## [0.7.0] - 2026-05-30
### Added — Phase 7: post inline comments to PR
- `GitHubApiClient.postReview`: posts a consolidated review (`POST /pulls/{n}/reviews`,
  event `COMMENT`) anchored to the head SHA; failures are isolated (logged, swallowed)
  so a posting problem never aborts the pipeline. Pins `Content-Type: application/json`.
- `DiffLineMapper`: parses unified-diff hunks to the set of RIGHT-side (new-file) lines
  that can carry an inline comment — so out-of-diff issues never get GitHub-rejected.
- `ReviewCommentAssembler`: turns accumulated per-file feedback into one `PrReview` —
  in-diff issues become inline comments, line-less/out-of-diff issues fold into the body.
- `ReviewOrchestrator` now collects reviewed files and posts a single review at the end.
- `app.github.post-comments` toggle (`GITHUB_POST_COMMENTS`, default true) for dry-run.
- Models: `PrReview`, `PrReviewComment`, `ReviewedFile`.
- Tests: line mapping (added/context/removed, multi-hunk, blank), assembler (inline vs
  body split, summaries), WireMock post (payload shape + failure isolation), orchestrator
  (single consolidated post, dry-run).

## [0.6.1] - 2026-05-30
### Added — Phase 6.5: review orchestrator
- `ReviewOrchestrator` (`@Primary` `ReviewProcessor`): wires the per-file pipeline —
  fetch changed files → filter binaries → cache-check (skip) → LLM review → audit,
  then cache the result. Per-file failures are isolated and audited FAILED.
- `AuditLogService.recordReviewed` / `recordSkipped` / `recordFileFailure` persist
  per-file outcomes (status, feedback JSON, issue count, critical flag).
- Tests: orchestrator paths (review/skip/fail/non-reviewable) and the new audit methods.

## [0.6.0] - 2026-05-30
### Added — Phase 6: LLM review via Spring AI
- `LLMReviewService`: prompts the chat model per file, timeout-bounded (30s, configurable)
  on a virtual thread; failures return empty so each file can be marked FAILED in isolation.
- `PromptTemplateLoader`: loads `prompts/code-review.st`, literal `{filename}`/`{patch}`
  substitution (preserves JSON braces).
- `ReviewFeedbackParser`: extracts the JSON object (tolerant of markdown fences/prose),
  graceful `ReviewFeedback.fallback()` on malformed output — never throws.
- Models: `ReviewFeedback`, `ReviewIssue`, `Severity` (lenient: unknown → SUGGESTION).
- `LlmConfig` (ChatClient bean), `LlmProperties` (`app.llm.timeout-seconds`).
- Tests: parser (valid/fenced/unknown-severity/malformed), prompt loader, service
  (mocked ChatClient: success + failure isolation).
### Changed
- Default Groq model `qwen-2.5-coder-32b` → `llama-3.3-70b-versatile` (former not
  available on Groq; latter verified live).

## [0.5.0] - 2026-05-29
### Added — Phase 5: Redis cache (skip unchanged files)
- `CacheKeyStrategy`: `review:{repoFullName}:{filename}:{sha256(patch)}` keys.
- `CacheCheckService`: cache hit → skip LLM; `markReviewed` stores keys with a 7-day TTL.
- Fail-open: Redis unavailable → review anyway (warn); `added` files always bypass.
- Tests: key generation, hit/miss, fail-open, and TTL (unit); Testcontainers Redis
  hit-after-mark and added-bypass (CI).

## [0.4.0] - 2026-05-29
### Added — Phase 4: GitHub diff fetching & parsing
- `GitHubApiClient` (Spring `RestClient`, PAT bearer auth): fetches PR changed files
  from `/repos/{owner}/{repo}/pulls/{n}/files`; rate-limit aware — backs off until
  `X-RateLimit-Reset` when `X-RateLimit-Remaining < 10`.
- `Sleeper` abstraction (+ `ThreadSleeper`) so backoff is unit-testable without delay.
- `DiffParserService`: filters binary/empty patches; splits patches > 3000 chars into
  overlapping 2500-char chunks (200 overlap).
- `FileDiff` and `DiffChunk` models; `GitHubProperties` typed config; `githubRestClient` bean.
- Tests: chunking + filtering (unit); WireMock-stubbed fetch, field mapping, and
  rate-limit backoff behavior.

## [0.3.0] - 2026-05-29
### Added — Phase 3: Kafka pipeline
- Topic declarations: `pr.review.requested` and `pr.review.failed` (3 partitions, RF 1).
- `ReviewRequestConsumer` (group `pr-review-group`, manual `MANUAL_IMMEDIATE` ack):
  hands events to a `ReviewProcessor` seam and commits only on success.
- Retry + dead-letter: `DefaultErrorHandler` with `ExponentialBackOffWithMaxRetries(3)`
  and a `DeadLetterPublishingRecoverer` routing exhausted records to `pr.review.failed`.
- `ReviewFailedConsumer` (group `pr-review-dlt-group`): logs and records a `FAILED`
  audit entry via `AuditLogService`.
- `ReviewAuditLog` JPA entity (+ `ReviewStatus` enum), `ReviewAuditLogRepository`,
  `AuditLogService.recordFailure`.
- Producer now routes send failures to the dead-letter topic.
- Tests: consumer handlers, DLT consumer, audit service, event serialization; plus a
  Testcontainers `KafkaPipelineIT` (consume→process and failure→DLT→audit, CI-only).

## [0.2.0] - 2026-05-29
### Added — Phase 2: GitHub webhook receiver
- `POST /api/webhooks/github`: reads the raw body before deserialization,
  validates `X-Hub-Signature-256` (HMAC-SHA256, constant-time compare), filters to
  accepted PR actions, and publishes valid events to Kafka — always answering fast.
- `GitHubSignatureValidator` (standalone, testable) and `WebhookPayloadParser`
  (lenient GitHub-JSON → `PullRequestEvent` mapping).
- `PullRequestEvent` model with `partitionKey()` and `X-GitHub-Delivery` idempotency id.
- `PullRequestEventPublisher` abstraction + Kafka implementation (keyed JSON to
  `pr.review.requested`); `KafkaTopics` registry.
- `WebhookProperties` typed config (`app.webhook.secret`, `accepted-actions`);
  Kafka producer JSON serializers.
- Tests: signature validator, payload parser, controller (all branches), and a
  publisher test producing to an in-JVM Kafka broker (no Docker).

## [0.1.0] - 2026-05-29
### Added — Phase 1: Project skeleton & infrastructure
- Spring Boot 3.4 / Java 21 Maven project with the full dependency set.
- Package structure under `com.aireviewer` (webhook, kafka, diff, cache, llm,
  github, audit, websocket, config, model, exception, health).
- `docker-compose.yml` for PostgreSQL 15, Redis 7, and Kafka 3.8 (KRaft mode).
- Flyway migration `V1__init.sql` creating the unified `review_audit_log` table.
- `application.yml` with `local` (Groq) and `prod` (Gemini) profiles; LLM provider
  swap is config-only via the OpenAI-compatible API.
- Aggregate `GET /health` endpoint probing PostgreSQL, Redis, and Kafka.
- OpenAPI/Swagger UI, Spring Boot Actuator, and a JaCoCo 80% line-coverage gate.
- Unit tests for the health controller and probe service; `ApplicationContextIT`
  integration test (Testcontainers: PostgreSQL, Kafka, Redis).
