# Changelog

## Unreleased

- Pass crawls whose only issues are cosmetic or source-quality glitches, such
  as stray characters, date formatting, a metadata title that differs from a
  coherent page, or duplicate thank-you pages. The LLM verifier mentions them
  in its reasoning and keeps `caution` and `fail` for issues that make
  retrieval wrong at scale or unsafe on any page. The new system prompt
  changes every verification input hash, so earlier attestations are not
  reused.
- Report a moved URL only under `moved_urls`, no longer also under
  `added_urls` and, for its previous URL, `removed_urls`. The diff summary
  gains `moved_from_count`, the number of documents that left their previous
  URL. The removal thresholds of the deterministic gate add it to
  `removed_count`, so a mass move trips them as before.
- Keep a German ordinal date such as "14. Mai 2031" in one sentence when
  chunking. Chunks containing such a date get a new content hash and are
  embedded again once.

## 0.2.0 - 2026-12-08

**Breaking container changes:**

- The published image no longer includes Chromium or ChromeDriver. Configure
  `ALIDA_WEBDRIVER_URL` and run a separately maintained WebDriver service for
  browser-backed sources, with at least one browser session per worker.
- The image entrypoint is now `java -jar /opt/alida-vector/alida-vector.jar` and
  no longer contains the `alida-vector` executable or `dumb-init`. Pass Alida
  CLI arguments as the container command or Kubernetes `args`, and update any
  command or entrypoint override that names either removed executable.
- The image no longer reads `JAVA_OPTS`; use `JAVA_TOOL_OPTIONS` for JVM
  settings.
- The image's default UID/GID changes from `10001` to the distroless non-root
  identity `65532:65532`. Kubernetes may continue to override it with another
  non-root identity when mounted files and writable volumes allow that user.

- Publish a distroless, browser-free application image and allow
  browser-backed sources to use an independently maintained remote WebDriver
  service through `ALIDA_WEBDRIVER_URL`.
- Refresh production Clojure and JVM dependencies and the pinned builder image.

## 0.1.6 - 2026-09-14

- Refresh the Clojure builder and Debian runtime image digests and upgrade
  runtime OS packages during builds to incorporate available security fixes for
  Chromium and Debian system libraries and utilities.

## 0.1.5 - 2026-08-12

- Summarize substantive corpus changes for passing crawls in Slack, using
  bounded previous-versus-current content evidence and deterministic fallbacks.
- Keep change summaries concise across batched verification while retaining
  complete findings and raw provider responses for inspection.
- Retry transient website and Jira Service Management HTTP failures with
  bounded exponential backoff, jitter, and `Retry-After` support.
- Add configurable retry attempts, initial delay, jitter, and maximum delay for
  source, embedding, and verification requests.
- Classify exhausted transient discovery failures for scheduler retries and
  include sanitized request context in failure reports and run metadata.

## 0.1.4 - 2026-08-10

- Reuse semantically identical LLM verification attestations across runs and
  optional trusted metadata stores, with explicit provenance and safe pruning.
- Make multi-batch verification reports concise while retaining every finding
  and raw provider response with its batch attribution.
- Preserve standalone external links from Jira Service Management content as
  useful Markdown links in indexed documents.
- Update verifier configuration examples to the current GPT-5.6 model family.
- Harden Chromium runtime-directory, profile, and cache handling for non-root,
  read-only-root container deployments.
- Refresh the Debian and Chromium runtime, jsoup, and container publishing
  dependencies for their current security fixes.

## 0.1.3 - 2026-07-29

- Fetch Jira Service Management article titles and rendered bodies from the
  Confluence v2 pages API, preserving useful link content in indexed documents.
- Restrict Confluence short-link resolution to configured source origins.
- Detect a complete page-API collapse and let `auto` mode fall back to the
  rendered crawler.
- Focus LLM verification on crawl correctness and safety instead of editorial
  quality.
- Include LLM reasoning in Slack notifications for caution and fail verdicts.

## 0.1.2 - 2026-07-23

- Preserve document-level added, changed, and moved metadata across batched LLM
  verification prompts so large crawl diffs are evaluated consistently.
- Add opt-in age-based crawl-history retention after successful crawls.
- Allow manual pruning to be limited to one index with `--index`.
- Harden the container identity and example Kubernetes batch workloads with
  explicit non-root security contexts, a read-only root filesystem, dropped
  capabilities, writable-volume bounds, and resource limits.

## 0.1.1 - 2026-07-22

- Return exit status `75` when every failed crawl index exhausted a retryable
  provider or transport error, allowing an orchestrator to distinguish
  temporary failures from permanent failures.
- Document application-level and Kubernetes Job retry behavior.
- Expand the Kubernetes CronJob example with one bounded retry for temporary
  failures while failing permanent errors immediately.
- Update the PostgreSQL JDBC driver to 42.7.13 to address a channel-binding
  authentication downgrade vulnerability.

## 0.1.0 - 2026-07-21

First release of Alida Vector.

- Crawl websites, JavaScript-rendered pages, Jira Service Management knowledge
  bases, local files, S3, and Google Cloud Storage.
- Extract, normalize, chunk, and embed content into PostgreSQL with pgvector.
- Build isolated candidate indexes and compare them with the current live run.
- Apply deterministic checks and optional LLM verification before activation.
- Inspect, activate, reject, roll back, search, and prune runs from the CLI.
- Deploy as a container or Kubernetes CronJob.
- Try the pipeline locally with the API-key-free Docker Compose quick start.

This is an early release. Configuration and CLI details may change as the project develops.
