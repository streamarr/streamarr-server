# Streamarr Server - Project Guidelines

## Commands
- Worker integration and HLS smoke tests use the immutable image in `worker-image.env`. Override with `STREAMARR_WORKER_IMAGE` or `-Dstreamarr.worker.image=<image>` for a local worker build. FFmpeg runs inside that image. Keep Node version markers out of the repository root: Paketo treats them as application dependencies.
- `./mvnw verify` — full build: unit tests (Surefire, `*Test`) + integration tests (Failsafe, `*IT`) + Checkstyle + Spotless
- `./mvnw test` — unit tests only
- One unit test: `./mvnw test -Dtest=FilepathCodecTest -Djacoco.skip=true`. One integration test: `./mvnw verify -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=ActuatorExposureIT -Djacoco.skip=true`
- `./mvnw spotless:apply` — format before committing
- `./mvnw -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Djacoco.skip=true -Dit.test=OpenApiContractIT -Dopenapi.update=true verify` — refresh `docs/openapi.json`, the REST contract as OpenAPI 3.1 that clients generate types from; springdoc serves it at `/v3/api-docs` under the dev and test profiles only, and `OpenApiContractIT` fails the build when the pin drifts
- `docs/openapi.json` is generated — never hand-edit it; change the controller or its records and refresh
- `./mvnw generate-sources -Pgenerate-jooq-code` — regenerate jOOQ classes after adding a migration. Requires the local Postgres from `docker compose --env-file worker-image.env --env-file .env up -d`; migrates it, then generates into `src/main/java/com/streamarr/server/jooq/generated` (checked in — commit regenerated files with the migration)
- Smoke tests (`@Tag("SmokeTest")`, e.g. `HlsStreamingSmokeTest`) are excluded from all normal builds; run with `./mvnw test -Dsurefire.excludedGroups= -Dgroups=SmokeTest`
- Local server: `cp .env.example .env` once (`.env` is Git-ignored and Compose fails without it), set `TMDB_API_TOKEN` for metadata enrichment, then `docker compose --env-file worker-image.env --env-file .env up -d postgres`. Host Maven does not read `.env`; from the repository root, export your trusted, shell-compatible file and map the database settings for each run:

  ```bash
  (
    set -a
    . ./.env || exit
    set +a
    SPRING_DATASOURCE_URL="jdbc:postgresql://localhost:5432/${POSTGRES_DB}" \
    SPRING_DATASOURCE_USERNAME="$POSTGRES_USER" \
    SPRING_DATASOURCE_PASSWORD="$POSTGRES_PASSWORD" \
    ./mvnw spring-boot:run
  )
  ```

  Compose's `--env-file` does not export values to a host JVM. See [Developer Setup](docs/dev-setup.adoc#_running_the_server) for `.env` quoting and Maven options. Playback and media probing require a connected worker. The listener defaults to loopback. The dev profile provides example source mappings. Production configuration requires `STREAMING_REMOTE_SOURCE_NAMESPACE_ID` and `STREAMING_REMOTE_SOURCE_ROOT`. Set the worker namespace to the same UUID and its source root to its media mount. See [Distributed Transcoding](docs/distributed-transcoding.adoc) for deployment settings.

## Engineering Philosophy

### Pre-production Compatibility
- Streamarr has no production instances. Breaking changes are acceptable during this period.
- Evolve existing APIs in place and update development clients to the new contract. Do not add versioned mutations or legacy adapters solely to preserve pre-production contracts.
- Establish supported-client compatibility requirements before production deployments begin.

### TDD: Red-Green-Refactor
- Write a failing test FIRST (RED)
- Write the minimum code to make it pass (GREEN)
- Refactor with confidence (REFACTOR)
- Every feature and bug fix starts with a test
- When fixing a defect: first write an API-level failing test, then write the smallest test that replicates the problem, then get both to pass
- Refactor only when tests are green — never refactor while red
- Use the simplest solution that could possibly work

### Root Cause First
- Before fixing a bug, reproduce it and explain the mechanism. A fix that adds a retry, sleep, widened timeout, defensive check, or call-site special case without a stated mechanism is a symptom patch, not a fix.
- If the mechanism lives in a lower layer, fix it there rather than working around it in the caller — correct behavior becomes dependent on the workaround and the underlying bug remains hidden from the next caller.
- State the root cause in the PR description so reviewers can check the diagnosis, not just the patch.

### Concurrency and Eventual Consistency
- Investigate intermittent failures and establish their root cause before dismissing them.
- Eventual consistency is an intentional design trade-off. Temporary disagreement is acceptable when the system converges correctly without intervention or unintended side effects.
- Before treating a race as a defect, identify the violated guarantee, realistic triggering conditions and observable consequences.
- A synthetic reproducer establishes possibility. Assess likelihood and severity before introducing additional synchronization, counters, flags or protocol fields.
- Recurring, realistic races suggest a design problem. Revisit state ownership and coordination before adding another defensive check.
- Prefer the simplest design that satisfies the required guarantees. Before blocking a merge, explain why the risk justifies the added complexity.

### Tidy First (Kent Beck)
- Separate all changes into two types:
    1. STRUCTURAL: Rearranging code without changing behavior (renaming, extracting methods, moving code)
    2. BEHAVIORAL: Adding or modifying actual functionality
- Never mix structural and behavioral changes in the same commit
- A pull request that will be squash-merged holds one kind of change, structural or behavioral, and its title takes the matching prefix
- Always make structural changes first when both are needed
- Validate structural changes don't alter behavior by running tests before and after
- Characterization tests for the behavior an extraction touches land before the extraction

### Commit Discipline
- Only commit when ALL tests pass and ALL warnings are resolved
- Each commit is a single logical unit of work
- Commit subjects start with the lowercase prefix `structural:` or `behavioral:` (e.g. `structural: extract password verifier`); this is the server repository's casing — streamarr-web and streamarr-transcode-worker use the same lowercase prefixes
- The dedicated release bot uses Release Please's `chore(main): release X` subjects for stable and snapshot version updates, with an empty squash commit body; this exception does not change human commit subjects
- Small, frequent commits over large, infrequent ones
- Commit messages must be under 200 words
- Always use signed commits (`git commit -S`)
- Keep GitHub stacked PR branches linear by rebasing dependent branches onto their updated bases. Put review fixes in ordinary commits; changes made only inside merge commits can be lost when GitHub automatically rebases the remaining stack after a merge.
- NEVER include Co-Authored-By trailers, "Generated by", "Authored by", or any AI attribution bylines in commits, PRs, issues, or any other artifacts
- Eliminate duplication ruthlessly; express intent through naming and structure

### SonarCloud Quality Gate
All PRs must pass these conditions on new code:
- **Coverage** ≥80% (aim for 90%) — write tests for new code
- **Duplicated Lines** ≤5% — extract shared logic, don't copy-paste
- **Maintainability Rating** A — no code smells
- **Reliability Rating** A — no bugs
- **Security Rating** A — no vulnerabilities
- **Security Hotspots Reviewed** 100% — review all flagged hotspots
- **New Lines** ≤2,000 — aim for ≤1,500 to leave buffer for test coverage

### Flat Control Flow
- Use early returns and guard clauses — avoid else/else-if chains
- No nested conditionals — extract to well-named private methods or use early exits
- Prefer switch expressions over if/else-if chains
- One level of indentation inside methods is ideal; two is acceptable; three means refactor
- Leave a blank line after a completed control-flow block when another statement follows; do not
  add one before `else`, `catch`, `finally`, a `do`/`while` tail, or the enclosing closing brace

### Concurrency Coordination

Choose the simplest mechanism that fits the operation:

- **Database-level upsert** (jOOQ `ON CONFLICT`): preferred when conflict resolution can be
  expressed as a single SQL statement. Push atomicity to the database — no JVM coordination
  needed. Use `ON CONFLICT ... DO NOTHING` for idempotent inserts, `DO UPDATE ... WHERE` when
  the update must be conditional (e.g., guard against regressing state). Return affected-row
  count to drive post-write logic (event publishing, etc.).
  See `GenreRepositoryCustomImpl`, `SessionProgressRepositoryCustomImpl`.
- **Unique constraint, then the stored row**: a row that several server instances can create,
  such as a media file (its path) or an item (its TMDB id in its library), is keyed by a unique
  constraint. Insert it with `ON CONFLICT DO NOTHING`, then read the stored row
  (`MediaFileRepositoryCustom.insertIfAbsent`). A create that writes several rows runs in its own
  transaction and, after a `DataIntegrityViolationException`, uses the stored row
  (`UniqueRows.createOrUseStored`). Call the metadata provider before the create, never inside
  its transaction or a lock.
- **In-memory mutex** (`MutexFactory`): only for state in one server instance's memory, such as
  a stream session (`ProducerLifecycleService`) or the local segment folder (`LocalSegmentStore`).
  It cannot coordinate server instances, so never use it to guard database rows.
- **Durable probe jobs**: db-scheduler owns claiming, heartbeats, recovery, and retry timing.
  Keep guarded probe-result publication in the domain repository. See ADR 0032.
- **Credential throttling**: every credential check runs through `CredentialAttemptGate.attempt`,
  which reserves a row in the `credential_attempt` journal under a transaction-scoped advisory lock
  keyed by the target (`JooqCredentialAttemptRepository`), runs the verifier outside any
  transaction, then completes the row — so every instance shares one limit. Never add a
  per-instance throttle. The journaled client IP is observational only. See ADR 0028.
- **Transaction-scoped advisory locks**: serialize a short, multi-statement database mutation
  when the logical resource has no stable row to lock. Repository implementations use
  `repositories.PostgresTransactionLocks` for advisory locks and transaction-local lock timeouts.
  The caller must establish the transaction; the helper does not start one. Numeric `lock` methods
  preserve the transaction's existing timeout, so callers must configure the required bound with
  `limitLockWait` before acquiring locks. `lockNormalizedKey` applies its supplied timeout before
  acquiring the advisory lock. The timeout also bounds subsequent row-lock waits in that transaction.
  Acquire advisory locks before row locks, and keep external calls, file I/O, and retry/backoff
  outside the transaction. Every writer for the same logical resource must use the same key,
  normalization, and lock ordering. Preserve that protocol during refactors and prove contention
  behavior with real PostgreSQL integration tests. The helper stays inside persistence; services
  express the required atomic operation through repository contracts. See [ADR 0031](https://github.com/streamarr/streamarr-adr/blob/main/adr/0031-transaction-scoped-artwork-replacement-locking.adoc).
- **Outbound HTTP throttling/retry**: use the client's native interceptors (Methanol `RetryInterceptor` + `RateLimitingInterceptor`) — never a hand-rolled `Semaphore` + sleep loop. Never hold a permit, lock, or database connection across a retry backoff sleep; that pattern caused cascading Hikari pool exhaustion (four fix PRs in ten days).
- **Virtual threads are the async model**: virtual-thread executors in try-with-resources, plus `spring.threads.virtual.enabled: true`. System work takes them from `SystemWork` (next rule); request code uses `Executors.newVirtualThreadPerTaskExecutor()`. No `@Async`, no reactive/actor frameworks.
- **System work runs as the System actor**: scans, refreshes, the file changes that the library watcher reports, artwork and scheduled tasks record the System actor in audit columns. A thread does not inherit that binding, so the root `services` package, `services.artwork`, `services.library` and `config`, where system work runs, take every thread from `SystemWork` (`newExecutorRunningAsSystemActor`, `newThreadFactoryRunningAsSystemActor`, `startThreadRunningAsSystemActor`) (`ArchitectureTest`). Request code in other packages starts ordinary threads. Every db-scheduler built from the overrides of `SchedulerOverridesFactory` already runs as the System actor. Start system work outside any transaction, after-commit callbacks included: `runAsSystemActor` throws `SystemWorkInsideTransactionException` inside one.
- **Async boundary policy**: library-mutating GraphQL mutations (scan/refresh) are async and return immediately. Apply this uniformly — don't flip individual mutations between sync and async.

**Anti-pattern:** reading a row, checking a condition in Java, then writing back is a
check-then-act race unless a unique constraint settles the conflict or the read-check-write is
a single atomic SQL statement. Prefer pushing the condition into a `WHERE` clause on the upsert/delete.

### Spring Application Events
Use Spring's `ApplicationEventPublisher` to decouple side effects from core operations. See [ADR 0010](https://github.com/streamarr/streamarr-adr/blob/main/adr/0010-spring-application-events.adoc) for full rationale.

**When to use events:**
- Breaking circular dependencies between services
- Decoupling fire-and-forget side effects (publishing to NATS, session cleanup, orphaned file removal) from the operation that triggers them
- When adding a new reaction to an operation should not require modifying the publishing service

**When NOT to use events:**
- Synchronous request-response where the caller needs the result
- Simple method calls within the same service where no decoupling benefit exists

**Listener annotations:**
- `@EventListener` — for publishers that are non-transactional (synchronous, same thread)
- `@TransactionalEventListener(phase = AFTER_COMMIT)` — for publishers inside a transaction; side effects only execute if the transaction commits
- `@EventListener` for a publisher inside a transaction — when the listener's only effect is a database write that must commit or roll back with the publisher's writes. The write joins the publisher's transaction, so a stop after the commit cannot lose it, and a failed write undoes the publisher's writes (`BitrateScanRequester`)

**Conventions:**
- Events are Java records in a `services.<domain>.events` package while every listener lives in that same domain
- An event listened to from another service domain moves to `services.events.<domain>` (e.g. `services.events.library`), which sits below all domains — otherwise the listener's domain has to import the publisher's domain, which is the coupling the event was meant to remove, and it forms a package cycle (`ArchitectureTest.shouldKeepServiceDomainsAcyclicWhenDependenciesCrossDomainBoundaries`)
- Events carry only the data listeners need (IDs, paths) — not full entities
- Testing: use `CapturingEventPublisher` fake to assert events published; test listeners by direct method invocation

### Defensive Programming
- Fail fast with meaningful exceptions at system boundaries
- Use custom exceptions that convey intent (not generic RuntimeException)
- Validate inputs at the API boundary; trust internal code
- Use Optional for values that may be absent — never return null

### Plaintext Secret Handling
- Passwords and raw tokens are short-lived boundary values: consume them synchronously, then
  release every application reference. Never persist, cache, publish in events, log, trace, or
  include them in exception messages or diagnostic context.
- Use the framework-native `String`/`CharSequence` path at Spring/Jackson boundaries. Do not
  convert one layer to `char[]` or `byte[]` and claim secure erasure while another layer retains
  or recreates a `String`.
- Secret-bearing records must override `toString()` to omit raw secrets. Treat generated builder
  `toString()` methods as a separate leakage surface; never log builders carrying secrets.
- Mutable password buffers are justified only as an end-to-end design in which the boundary,
  validation, and hashing APIs avoid immutable copies and every owned buffer is cleared. Revisit
  [ADR 0016](https://github.com/streamarr/streamarr-adr/blob/main/adr/0016-authentication-mechanisms-and-session-security.adoc) before introducing
  that pipeline.

### Code Style
- Google Java Format enforced via Spotless (runs on build)
- Checkstyle also runs at `validate` and fails the build (`checkstyle.xml`)
- No manual formatting debates — the formatter is always right
- Comments explain non-obvious contracts or why an implementation must be unusual; they do not
  narrate names, control flow, tests, or duplicate ADR and policy text
- Use Javadoc only for caller-visible contracts; keep implementation rationale as a concise local
  comment beside the relevant code
- A comment, Javadoc included, holds at most three lines of text. Its tags count. A line does not
  count when it holds nothing but whitespace and at most one delimiter: `/*`, `/**`, `*/` or a lone
  `*` in a block comment, `//` or `///` in a line comment. The lint check fails the build past the
  limit; generated code is exempt, and so is a license notice that is a file's first comment, before
  any code
- Answer a review finding, or a comment that defends fragile code, with a change to the code, a
  test, an ADR or an issue — never with a new or longer comment. Prefer tests and static
  enforcement over prose that can drift
- Delete unused code rather than commenting it out; Git keeps it
- Don't add Javadoc/comments to code you didn't change
- The check also reads YAML files and new SQL migrations, where a line of nothing but whitespace and
  a lone `#` (YAML) or `--` (SQL) is a delimiter line too
- `.proto` files carry no comments. A field's name and type (`optional`, `oneof`, an enum) carry
  its meaning, and its decisions live in ADRs and issues (`WorkerContractCommentTest`)

### Java Language
- Leverage Lombok: `@Slf4j`, `@Builder`, `@Getter`, `@RequiredArgsConstructor`, etc.
- Use Lombok `@NonNull` for required record components and method or constructor parameters instead of `Objects.requireNonNull`; in tests, use AssertJ null assertions for required fixtures and resources
- Prefer Builders over passing args to constructors — use `@Builder` for domain objects, DTOs, and any class with more than 2-3 fields
- The builder preference applies to methods too: no method, factory, or test helper should take more than 2-3 positional arguments. Accept a builder-built object instead, or (for fixtures/helpers) return a pre-populated builder the caller customizes with named setters — e.g. `StreamSessionFixture.defaultSessionBuilder().sessionId(id).build()`, never `buildSession(id, 3600, 50.0, 7200)`
- Prefer `var` for local variables unless the type isn't obvious or would lead to misinterpretation
- Use records for immutable data carriers (DTOs, value objects, embeddables)
- Use sealed interfaces/classes when the set of subtypes is known and fixed
- Don't widen known types to `Object` and cast them back; isolate unavoidable unchecked casts to
  the smallest private boundary and document the invariant
- Prefer `Optional` over nullable returns — never return null from a public method
- Use `switch` expressions (not statements) with exhaustive pattern matching
- Use record deconstruction patterns when switching over sealed types (see `ProbeTaskCompletion`'s switch over `ProbeExecutionResult`)
- Use `_` (unnamed variable) for unused caught exceptions and lambda parameters — `catch (IOException _)`
- Prefer `Stream.toList()` over `Collectors.toList()` when an unmodifiable list is acceptable
- Use text blocks (`"""`) for multi-line strings in tests (GraphQL queries, JSON fixtures); production code has no string SQL (jOOQ DSL) or inline GraphQL (schema-first)

## Architecture Rules
- Resolvers depend on Services; Services depend on Repositories; Domain depends on nothing
- Domain entities must NEVER import from services, repositories, graphql, or exceptions packages; an exception that a domain type throws lives in that type's domain package
- Services must NEVER import from the graphql package
- Nothing in the `graphql` package, including data loaders and subscription listeners, may import from the repositories package; like controllers, GraphQL classes read and write through services
- Repositories must NEVER import from the services package; a type that services and repositories both use, such as `Seek`, `LibraryOperation` or `StoredArtworkRequest`, lives in `domain`
- `services.artwork` (artwork requests, steps, runs and image storage) must NEVER import from the root `services` package, whose catalog services request artwork
- Nothing outside `config` may import from `config`, which wires the application and may import every layer. `@ConfigurationProperties` records and `CanonicalBaseUrl` live in `properties`, which imports nothing from the project. HTTP helpers that controllers and `config` share, such as `StreamarrBearerTokenResolver` and `AuthCookies`, live in `web`.
- Services never import jOOQ — `DSLContext` stays in the repository layer
- External API types (TMDB DTOs) must NEVER leak into the service/domain layer
- Resolvers and controllers resolve the authenticated identity and translate protocol inputs and
  outputs, then pass the identity explicitly to an application service. Authorization guarding a
  use case is enforced in the service layer.
- Identity stack direction: `services.identity` (Profile selection, Household switching, playback gate, Me, refresh composition) → `services.authorization` (Cedar) → `services.auth` (authentication, sessions, token minting, password/PIN verification, throttles); dependencies point one way only (ArchUnit). Profile and Household facts come from ADR 0024's relationships (`UserAccount.householdId/householdRole/personalProfileId`, `profile_household_share`, `profile_manager`); the PIN safety rule is `ProfileSafetyRule`, evaluated at selection, refresh, and the picker — never stored
- Authorization: every point decision goes through `AuthorizationService.decide(identity, intent)` (resource operation whose denial is a typed payload error) or `requireAllowed(identity, intent)` (whole-surface gate → top-level FORBIDDEN) with a typed `Intent`; callers never name a Cedar action, assemble entities, or pass their own reading of authority. Only `services.authorization.cedar` imports Cedar/JNE, only the facade knows `AuthorizationDecider`, and the engine's actions/checks/contributors are package-private. Live ServerAdmin authority is a PostgreSQL fact contributed for the actions that need it; ServerAdmin is never carried in tokens. `Failed` decisions surface as `AUTHORIZATION_UNAVAILABLE`; diagnostics are logged and metered (`streamarr.authorization.fail_closed`), never returned. The module is held at 100% line/branch coverage by a JaCoCo check (ADR 0025)
- Administrative overrides are distinct mutations, service methods, typed intents, and Cedar actions;
  never widen the ordinary path with ServerAdmin authority. Name an explicit override consistently
  with the `administrativelyVerbNoun` form end to end. The prefix distinguishes an override from
  its ordinary or self-service counterpart; do not add it merely because an operation requires
  administrative authority. Resolver classes remain organized by domain.
- Authorization fact requirements and contributors name the semantic fact family without a
  redundant `Fact` or `Facts` suffix — for example, `PROFILE_MANAGEMENT` and
  `ProfileManagementContributor`. Reserve the `Facts` suffix for data carriers containing multiple
  fact values, such as `AccountAuthorityFacts`.
- These rules are enforced by ArchUnit tests (`ArchitectureTest`)

## Domain Language
- The shared glossary is [`CONTEXT.md`](https://github.com/streamarr/streamarr-adr/blob/main/CONTEXT.md) in the canonical
  [`streamarr/streamarr-adr`](https://github.com/streamarr/streamarr-adr) repository, next to the ADRs. It is one vocabulary
  for the server, the transcode worker, and the web and Apple clients, so this repository keeps no `CONTEXT.md` of its own.
- Read it before naming a concept, and use its terms in code, tests, issues, and pull requests; each term's `_Avoid_` list
  names the words not to use. Read it from the sibling checkout `../streamarr-adr/CONTEXT.md` when one exists; otherwise
  fetch it from GitHub.
- A new or sharpened term is a pull request to `streamarr-adr`, together with an ADR when the term settles a decision. Never
  add a local glossary here: the agent skills treat a root `CONTEXT.md` as the glossary, and a partial local copy would
  become the wrong source of truth.

## Settled Decisions (do not revisit without an ADR)
- Architectural decisions are recorded in the canonical
  [`streamarr/streamarr-adr`](https://github.com/streamarr/streamarr-adr) repository.
  Read the relevant ADR before revisiting a decision,
  and record newly settled decisions there using its `adr/template.adoc` and next available
  repository-wide number.
- **Concurrency runtime**: virtual threads (Loom). Akka and Vert.x were each adopted and removed in 2022 — don't reintroduce reactive/actor frameworks.
- **Outbound HTTP**: Methanol over JDK `HttpClient` with interceptors (retry, rate limit, cache). Don't introduce `RestTemplate`/`RestClient`/`WebClient`.
- **Delivery protocol**: GraphQL only. A complete REST/JSON:API layer was built and deleted within 24 hours — keep transport experiments on spike branches; extract protocol-agnostic services (`ListPage`/`Row` pattern) but don't merge speculative protocol surfaces.
- **Sonar config** lives in `pom.xml` properties, not a `sonar-project.properties` file (tried and reverted).
- **`LibraryManagementService` is a thin orchestrator** — it is the repository's most frequently changed file. New scanning/refresh/watching/cleanup behavior goes in dedicated collaborators (`*FileProcessor`, event listeners) wired via events, not more injected dependencies.

## Persistence (JPA + jOOQ Hybrid)
- Spring Data JPA repositories own CRUD; complex or conflict-handling queries use jOOQ via the Spring Data fragment convention: `{Repository}Custom` interface + `{Repository}CustomImpl` class with an injected `DSLContext` — Spring Data auto-discovers the implementation by naming convention
- **Audit columns**: the `fill_audit_columns` trigger (`V079`) fills `created_by`, `created_on`,
  `last_modified_by` and `last_modified_on` from the actor each read-write Spring transaction names
  as it begins, and rejects a write when none is named. Leave those columns to the trigger and make
  every audited write inside a read-write transaction. A migration that adds an audited table
  attaches the trigger (`AuditColumnCatalogIT`); one that writes audited rows first runs
  `set_config('streamarr.actor_id', '<System actor id>', true)`
- **No `@Query` JPQL**: every repository query is either a derived method (`findBySeriesIdOrderBySeasonNumber`) or jOOQ on the `{Repository}Custom` fragment. JPQL strings break silently on entity refactors; derived signatures are validated at startup and jOOQ at compile time
- **Reads**: jOOQ builds the SQL, but execute through `JooqQueryHelper.nativeQuery(…)` (JPA `EntityManager` native query) so results map to JPA entities — don't `context.fetch*()` for entity reads
- **Writes**: execute jOOQ DSL directly (`context.update(…).returning()`, `INSERT … ON CONFLICT`) and map records to entities manually
- **Stale managed entities after jOOQ writes**: Hibernate's persistence context is not invalidated by jOOQ DML. Within one transaction, a JPA read of a row you (or a concurrently-committed transaction) mutated via jOOQ returns the *stale managed copy* — Hibernate keeps the first-loaded field state and won't refresh it on re-query, even though the SQL fetched fresh values. `JooqQueryHelper.nativeQuery` does **not** escape this (native entity queries still return the already-managed instance). So don't JPA-load a row you're about to jOOQ-mutate and then JPA-re-read it in the same transaction expecting fresh state — read the discriminating value (id, status) with a jOOQ **scalar** fetch (see `RefreshTokenService.redeem` → `RefreshTokenRepositoryCustom.findSessionIdByDigest`, which avoids caching the token it then rotates via jOOQ), or `em.refresh()` it. Not statically enforceable (temporal data-flow, not structural); the safety net is concurrency integration tests (`RefreshRotationConcurrencyIT`, `RefreshRevocationRaceIT`). Single-thread happy paths hide it; it surfaces under concurrency.
- **Pagination**: keyset/seek only — no OFFSET pagination. A new cursor list implements `services.pagination.PagedList` (its order, and its rows beyond a position) and pages through `Pager`, which owns limits, page flags and removed-item positions; its repository reads rows through `repositories.Keyset`, and its IT extends `PagedListContract`. The order, seek, position and row types that a list shares with its repository live in `domain.pagination`. Every list pages in SQL: never load a list's rows to sort or slice a page in Java. When a rule needs facts beyond the page, read those facts in a second small query and keep the rule in one place (`IdentityQueryService.selectableProfiles` reads the Household's Kid Profiles for `ProfileSafetyRule`). Cursor decoding is total: any client cursor decodes or fails with `INVALID_CURSOR`, and every decoder has a test fed by `MalformedCursors` rather than a hand-picked list of bad inputs. Don't write per-list anchor lookups, over-fetching or reverse handling (ADR 0014).
- No optimistic locking (`@Version`)
- **Entity equality**: `BaseAuditableEntity` defaults to equality by non-null `id` (e.g. `Review`).
  Concrete subclasses can override it with a business key: `MediaFile` uses `filepathUri`;
  `Genre`, `Person`, and `Company` use `sourceId`. These implementations require the same runtime
  class and a non-null key for distinct instances; an instance always equals itself.
  They use `hashCode() = getClass().hashCode()`, so assigning an id or business key does not change the hash.
  See `BaseAuditableEntityTest`, `MediaFileTest`, `GenreTest`, `PersonTest`, and `CompanyTest` for the contracts.

### Flyway
- **NEVER edit a migration that exists on `main`** — in-place edits break checksum validation on every existing database; write a new incremental migration instead
- **Before merging, re-check your `V###` number against `main`** — parallel branches have collided (two V039s); renumber yours if taken
- CI rejects a pull request that adds a migration at or below the base branch's highest version, or a `V` file not named `V<digits>__<description>.sql` or `.java` (`.github/actions/flyway-migration-order.py`): a database that applied the higher version refuses to start
- SQL migrations in `src/main/resources/db/migration`; Java migrations (data transforms) in `src/main/java/db/migration`
- When changing a stored value's representation (e.g. path → URI), define the encode/decode contract in one codec class with a round-trip test first, then migrate call sites

## GraphQL (Netflix DGS)
- Schema-first: `.graphqls` files in `src/main/resources/schema/`; GraphiQL and introspection disabled
- Association fields resolve via `@DgsData(parentType = …)` field resolvers
- Batch list-valued association fields with a `@DgsDataLoader` (`MappedBatchLoader`, as done for images) — per-parent queries in field resolvers are an N+1
- Relay connections are built via `RelayConnectionAdapter` over the protocol-agnostic `ListPage` type in `services.pagination` and `Row` type in `domain.pagination`; resolvers decode and encode cursors only through `PositionCursorCodec`, scoped by a `ListIdentity`

## Testing

### Strategy (Hexagonal)
- Test behavior at the highest public API — the **service layer**, protocol-agnostic (swap GraphQL for REST and these tests still pass); test inputs → outputs, not internal wiring
- Use the lightest test that proves the behavior:
    - **Unit tests with Fakes** for business logic, orchestration, and behavioral contracts — fast, no Spring context
    - **Mockito stubs** when Fakes can't reach a code path (e.g., `mockStatic` for `ImageIO` IOException) — stubs provide canned answers ([Mocks Aren't Stubs](https://martinfowler.com/articles/mocksArentStubs.html))
    - **Integration tests** (TestContainers + real PostgreSQL) when behavior depends on real database interactions (query correctness, constraints, transactions)
- **Protocol-layer tests** (resolvers, controllers) verify delegation to services plus protocol-specific adapter logic (cursor encoding, Relay connection building, filter validation) — don't duplicate business-logic tests there
- **Pure logic unit tests** (no database, no Spring) for parsers, validators, and stateless utilities with meaningful complexity (e.g., pagination math)

### Hard Rules
- Mockito **mocks for verification** and **spies** are banned — no `verify()`, no `ArgumentCaptor`, no `@MockitoSpyBean`, no `spy()`. Observe outcomes through Fakes (e.g., `FakeMovieRepository`) instead. To park a race at a chosen point, hold the PostgreSQL lock the operation takes next (`PostgresLockTestSupport.lockRow`, then `awaitBlockedBackendPid`)
- Tests assert outcomes (returned values, persisted state, published events, metrics, health), never log output. The one exception is a **redaction test** proving that a secret, credential, personal data, or attacker-controlled input stays out of the logs: capture with `LogCapture`, assert `renderedEvents()` is not empty (so the check cannot pass vacuously) and that no rendered event contains the value, and never pin a level, wording, or event count. A failure whose only trace is a log line is a missing outcome: give it a metric, health signal, persisted record, or event and test that instead
- NEVER make a method public or package-private solely for testing, break encapsulation via reflection (`FieldUtils.writeField`), or test implementation details that would break on refactoring
- All database tests use TestContainers — no H2

### Conventions
- Integration tests: `*IT.java`, `@Tag("IntegrationTest")`; extend `AbstractIntegrationTest` — singleton reusable PostgreSQL container that runs the same image as `docker-compose.yml`, wired via `@ServiceConnection`
- Reset shared test state in lifecycle setup before arranging fixtures; scheduler-start helpers
  preserve queued work. During teardown, stop and await background work before deleting the state
  it accesses. Account for inherited lifecycle ordering: superclass `@BeforeEach` runs before
  subclass setup, while superclass `@AfterEach` runs after subclass teardown. Keep shared cleanup
  in the test base rather than duplicating it in subclasses.
- Unit tests: `*Test.java`, `@Tag("UnitTest")`
- Resolver tests use a narrowed `@SpringBootTest(classes = {…})` — no test slices (`@DataJpaTest`, `@WebMvcTest`, etc.)
- Wait on conditions with Awaitility or a bounded future — never a bare `Thread.sleep`
- Test naming: `shouldExpectedBehaviorWhenCondition()` + `@DisplayName` in the same human-readable `Should ... when ...` phrasing

## Twelve-Factor Principles ([12factor.net](https://12factor.net))
We follow these factors from the Twelve-Factor App methodology:

- **III. Config** — All environment-specific config via environment variables, never hardcoded. Spring profiles for behavioral switches, env vars for secrets and connection strings.
- **IV. Backing Services** — PostgreSQL, TMDB API, OTel Collector are attached resources swappable via config. No code changes to point at a different database or metadata provider.
- **VI. Processes** — Application processes are stateless. In-memory session state (streaming sessions) is designed behind interfaces (`SegmentStore`, `TranscodeExecutor`) to allow externalization when scaling horizontally.
- **IX. Disposability** — Fast startup and graceful shutdown. The server closes worker sessions. Each standalone worker stops its FFmpeg processes and cleans up its temporary files.
- **X. Dev/Prod Parity** — TestContainers runs real PostgreSQL in tests. Docker Compose gives identical infrastructure locally and in production. No H2 or in-memory database substitutes.
- **XI. Logs** — Treat logs as event streams. No file-based logging. Structured output via OTel, consumed by the collector. Human-readable console output in dev.

## Tech Stack
- Java 25 (LTS), Spring Boot 4.x, PostgreSQL — exact versions live in `pom.xml` and `docker-compose.yml` (Renovate keeps them current; don't pin patch versions here)
- GraphQL via Netflix DGS, jOOQ for complex queries, Flyway for migrations
- Methanol (JDK `HttpClient`) for outbound HTTP; virtual threads for concurrency
- The server reads persisted probe results and dispatches probe and transcode jobs to standalone workers over gRPC.

<!-- gitnexus:start -->
# GitNexus — Code Intelligence

This project is indexed by GitNexus as **streamarr-server**.

> Index stale? Run `node .gitnexus/run.cjs analyze --index-only` from the project root. These instructions use GitNexus 1.6.12 and require Node `^22.18.0 || >=24.11.0`, including when using Bun as the package runner. Before using the generated runner, install `npm install --global gitnexus@1.6.12` and verify `gitnexus --version` reports `1.6.12`; its automatic fallbacks can otherwise fetch `latest`. Without that global install or `.gitnexus/run.cjs`, replace `node .gitnexus/run.cjs` with `npx gitnexus@1.6.12`, `bunx gitnexus@1.6.12`, or (pnpm 10.2+) `pnpm --allow-build=@ladybugdb/core --allow-build=gitnexus --allow-build=tree-sitter dlx gitnexus@1.6.12`. See `.claude/skills/gitnexus-cli/SKILL.md` for setup and npm 11 recovery.

## Always Do

- **Bind the checkout before MCP checks.** Use `list_repos` to select the intended repository; when more than one is indexed, pass `repo` on subsequent calls. Use `repo: "streamarr-server"` only when that name identifies one checkout; otherwise use the intended registered absolute path. For `detect_changes`, also pass the absolute `worktree` path when the MCP server starts outside the linked worktree being edited. Apply these arguments to the examples below; CLI `--repo .` selects the current checkout.
- **MUST run impact before editing.** Use `impact({target: "symbolName", direction: "upstream"})` or `node .gitnexus/run.cjs impact "symbolName" --direction upstream --repo .`; report callers, processes, and risk. Never substitute grep for graph analysis.
- **MUST analyze graph changes before committing.** Use `detect_changes({scope: "all"})` (MCP) or `node .gitnexus/run.cjs detect-changes --scope all --repo .` (CLI fallback). `partial: true` or `truncated: true` is not a clean check — a zero means unseen, not unaffected; re-run it. For regression review: `detect_changes({scope: "compare", base_ref: "main"})` or `node .gitnexus/run.cjs detect-changes --scope compare --base-ref "main" --repo .`.
- MUST warn on HIGH/CRITICAL `risk` pre-edit; never use `riskSharedAxes` to waive a HIGH/CRITICAL `risk` warning. Compare File/symbol: MCP File omits axes; Graph-RAG expands File.
- **MUST treat `risk: UNKNOWN` as unresolved, not as low.** An empty caller set is not evidence the symbol is unused — it can also mean the callers are not resolvable by the index (plain-object property access, dynamic dispatch, cross-language calls). `impact` pairs `UNKNOWN` with a `riskNote` saying so. Confirm with a text search before treating the symbol as safe to change or delete; do not proceed on the strength of a zero.
- **MUST use `query({search_query: "concept"})` for concepts/flows, `context({name: "symbolName"})` for a named symbol, or `impact` for blast radius, on read-only callers, dependencies, imports, or execution flow.** Graph first; text search only for empty/`UNKNOWN`/literals.
- For security review, `explain({target: "fileOrSymbol"})` lists taint findings (source→sink flows; needs `analyze --pdg`).

## Never Do

- NEVER edit a function, class, or method before MCP/CLI impact analysis.
- NEVER ignore HIGH or CRITICAL risk warnings from impact analysis, and never read `UNKNOWN` as an all-clear — it means the walk could not answer, which is the one verdict that requires confirming by other means.
- NEVER rename symbols with find-and-replace — use `rename` which understands the call graph.
- NEVER commit before MCP/CLI graph change analysis.

## Resources

| Resource | Use for |
| --- | --- |
| `gitnexus://repo/streamarr-server/context` | Codebase overview, check index freshness |
| `gitnexus://repo/streamarr-server/clusters` | All functional areas |
| `gitnexus://repo/streamarr-server/processes` | All execution flows |
| `gitnexus://repo/streamarr-server/process/{name}` | Step-by-step execution trace |

## CLI

| Task | Read this skill file |
| --- | --- |
| Understand architecture / "How does X work?" | `.claude/skills/gitnexus-exploring/SKILL.md` |
| Blast radius / "What breaks if I change X?" | `.claude/skills/gitnexus-impact-analysis/SKILL.md` |
| Trace bugs / "Why is X failing?" | `.claude/skills/gitnexus-debugging/SKILL.md` |
| Rename / extract / split / refactor | `.claude/skills/gitnexus-refactoring/SKILL.md` |
| Tools, resources, schema reference | `.claude/skills/gitnexus-guide/SKILL.md` |
| Index, status, clean, wiki CLI commands | `.claude/skills/gitnexus-cli/SKILL.md` |

<!-- gitnexus:end -->
