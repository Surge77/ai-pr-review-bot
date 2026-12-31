# Architecture

This document explains how the pipeline fits together and the reasoning behind
the key design decisions. For the build order see [ROADMAP.md](ROADMAP.md).

## Why event-driven?

GitHub webhooks must be answered fast (GitHub times out and retries slow
deliveries). The controller does only cheap work — verify the HMAC signature and
publish an event — then returns `200` immediately. All expensive work (network
calls to GitHub, LLM inference, DB writes) happens asynchronously off a Kafka
consumer. This decouples ingestion from processing and lets us retry, scale
consumers, and isolate poison messages in a dead-letter topic.

## Components

| Package      | Responsibility                                                                 |
|--------------|--------------------------------------------------------------------------------|
| `webhook`    | Raw-body capture, HMAC-SHA256 validation, event filtering, Kafka handoff.      |
| `kafka`      | Producer (keyed JSON), consumer (manual commit, retry+backoff), dead-letter.   |
| `github`     | `RestClient` to GitHub: fetch PR files, assemble and post reviews, rate limits. |
| `diff`       | Number diff lines, split large patches into chunks, filter binaries.           |
| `cache`      | Remember feedback and what is already posted, per PR and diff hash; fail-open. |
| `llm`        | Orchestrate a review; call the model via Spring AI; parse `ReviewFeedback`.    |
| `audit`      | Persist one row per file to PostgreSQL; paginated reporting + stats endpoints.  |
| `websocket`  | STOMP config + publisher streaming per-stage progress to the dashboard.        |
| `health`     | Aggregate `/health` endpoint probing DB, Redis, Kafka.                          |
| `config`     | Typed config properties, OpenAPI metadata, shared beans.                        |
| `model`      | JPA entity, Kafka event payload, review records, API DTOs.                     |
| `exception`  | Exception types + global `@ControllerAdvice`.                                   |

## Key decisions

### LLM provider abstraction
The OpenAI, Groq, and Gemini APIs are all OpenAI-compatible. By using Spring AI's
`spring-ai-starter-model-openai` and pointing `base-url` at the chosen provider,
swapping providers is a profile change — no code or dependency change. `local`
targets Groq (free, fast); `prod` targets Gemini (free tier).

### No answer is never "no issues"
The all-clear appears only if every file was reviewed and none has an issue. A
model answer without an `issues` list counts as a failure, not as an empty review.
Files that failed, whose diff GitHub left out because of its size, or that exceed
the per-review limit are listed in the posted review.

### Line numbers come from us, not from the model
Models are bad at counting lines in a raw diff. `DiffLineMapper` numbers every row
with its position in the new file, the prompt shows those numbers, and the same
mapping decides which lines can carry an inline comment. Large patches are split
between rows, and since each row carries its number, chunks need no offsets.

### Cache: two facts, fail-open
For each PR and file diff, Redis holds the LLM feedback and, separately, a marker
that a review covering it is on the PR. Files are skipped only on the marker, which
is written after GitHub accepted the review. If posting fails, the retry finds the
feedback, posts it, and pays for no second LLM call. New files are cached like any
other; their status stays `added` for the life of the PR.

The cache is an optimization, not a source of truth. If Redis is unavailable we
review the file anyway and log a warning.

### At-least-once with a dead-letter topic
The consumer commits offsets manually after successful processing. LLM failures
affect only their own file; GitHub and database failures propagate and the event is
retried after 1s, 4s, and 16s. Events that still fail land on `pr.review.failed`,
where they are logged and recorded as `FAILED`. Errors a retry cannot fix (bad
token, deleted PR) go there directly. The dead-letter consumer retries in place and
never publishes back to its own topic.

At-least-once means a review can be attempted twice. If the process dies after
GitHub accepted a review but before that was recorded, the retry would post it
again. Each review therefore carries an invisible marker with the delivery id, and
cached feedback is posted only if no review on the PR has it.

### Parallelism and the poll interval
Files are reviewed in parallel on virtual threads. A semaphore shared by all PRs
caps the LLM calls in flight, because the provider's rate limit is the scarce
resource. Each review has a time budget (`app.review.max-duration`); files not done
by then count as failed. Kafka's `max.poll.interval.ms` is derived from that budget,
so a slow PR cannot get the consumer evicted and its event reviewed twice. The price
is that a consumer that hangs without crashing is noticed later.

### Idempotency
GitHub redelivers webhooks. Each delivery carries an `X-GitHub-Delivery` id which
is persisted (`review_audit_log.delivery_id`) and used to deduplicate so a
redelivery does not double-post comments.

### Schema ownership
Flyway owns the schema (`spring.jpa.hibernate.ddl-auto=validate`); Hibernate never
mutates it. Migrations live in `src/main/resources/db/migration`.

## Data model

`review_audit_log` — one row per file evaluated during a review:

| Column           | Notes                                            |
|------------------|--------------------------------------------------|
| `id`             | surrogate PK                                     |
| `delivery_id`    | GitHub delivery id (idempotency)                 |
| `pr_number`      | PR number                                        |
| `repo_full_name` | `owner/repo`                                     |
| `file_path`      | reviewed file                                    |
| `commit_sha`     | head SHA the review ran against                  |
| `status`         | `REVIEWED` / `SKIPPED` / `FAILED`                |
| `llm_feedback`   | full `ReviewFeedback` JSON (`jsonb`)             |
| `issues_found`   | count of issues from the LLM                     |
| `has_critical`   | true if any `CRITICAL` issue                     |
| `created_at`     | timestamp                                        |

Indexed for the three reporting queries: list-by-repo, files-by-PR, status-stats.
