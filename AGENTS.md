# Streamarr Server

Java 25, Spring Boot, PostgreSQL. The server scans media libraries, stores metadata and
dispatches probe and transcode jobs over gRPC. FFmpeg runs in a standalone worker.

## Before you change anything

- **Naming a concept** — read `../streamarr-adr/GLOSSARY.md` if present, otherwise fetch the
  [shared glossary](https://github.com/streamarr/streamarr-adr/blob/main/GLOSSARY.md).
  Use a glossary term when you mean that concept. Its _Avoid_ list names words that are
  wrong **for that concept** only. Ordinary words such as `job`, `status` or `task` are
  fine in their usual software meaning. Most classes need no glossary term. Prefer a plain,
  common name, and if the glossary forces an odd one, propose changing the glossary.
  Propose new or refined terms by PR to `streamarr-adr`, with an ADR if the term settles a
  decision. Never create a local glossary.
- **Changing a settled decision** — read the relevant
  [ADR](https://github.com/streamarr/streamarr-adr/tree/main/adr) first. Record decisions
  there using `adr/template.adoc` and the next repository-wide number.
- **Changing a contract** — breaking changes are acceptable during pre-production.
  Evolve contracts in place and update development clients. Never add versioned mutations
  or adapters solely for old development clients. Define supported clients before production.
- **Changing a method or type** — find its callers with a text search.
  Name the affected callers in the PR.
- **Planning changes** — separate structural work from behavior changes. Do structural
  work first, with tests green before and after. Land characterization tests before extraction.
- **Fixing a bug** — reproduce it with a failing public API test, then the smallest failing
  test that isolates the cause. Explain the mechanism before editing the implementation.
  Fix it in the layer that owns it. Explain the cause in the PR and how any retry,
  sleep, longer timeout, defensive check or caller workaround addresses it.
- **TDD** — start every feature and fix with a failing test. Make the smallest change
  that gets all relevant tests green. Only then refactor and remove duplication.

## Rules that cross layers

- Controllers and GraphQL adapters translate the protocol and pass identity explicitly
  to services. Services enforce authorization through `AuthorizationService` with a typed
  intent and use repository contracts. Keep jOOQ in persistence and domain types independent.
- Consume passwords and raw tokens synchronously and release references. Never store,
  cache, publish, log or trace them. Keep them out of exceptions and diagnostics.
  Override secret-bearing records' `toString()` and never log builders carrying secrets.
- Never edit a Flyway migration on `main`. Add a higher version and commit regenerated
  jOOQ sources with it. Regenerate `docs/openapi.json` from controllers, never by hand.
- Test service outcomes with fakes. No Mockito verification or spies. Use real PostgreSQL
  through Testcontainers for database tests. Wait on conditions, never sleeps.

## Task guides

Read and follow every matching guide before editing or reviewing. After context
compaction, reopen the guides for the active task.

| Task | Guide |
| --- | --- |
| Java, package dependencies, builders, comments, review responses, YAML or SQL style | [Java and source conventions](docs/agents/java.md) |
| Tests, fixtures, async waits, redaction, smoke or nightly runs | [Testing](docs/agents/testing.md) |
| JPA, jOOQ, migrations, audit columns, database locks or concurrent writes | [Persistence](docs/agents/persistence.md) |
| Intermittent failures, races, threads, System actor, events, jobs, library changes, outbound HTTP, logging or configuration | [Services and concurrency](docs/agents/services.md) |
| GraphQL, REST controllers, OpenAPI, pagination, cursors or protobuf | [API contracts](docs/agents/api.md) |
| Authentication, credential throttling, PINs, secrets, sessions, authorization, Cedar, Profiles or Households | [Identity and security](docs/agents/identity.md) |
| Local server, Compose, worker image or host Maven environment | [Developer setup](docs/dev-setup.adoc) |
| Playback, probes, worker deployment or source mappings | [Distributed transcoding](docs/distributed-transcoding.adoc) |

## Build and verify

Run from the repository root. Docker is required for integration tests. Keep Node version
markers out of the root because Paketo treats them as application dependencies.

- Unit tests — `./mvnw test`
- One unit test — `./mvnw test -Dtest=FilepathCodecTest -Djacoco.skip=true`
- One integration test — `./mvnw verify -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=ActuatorExposureIT -Djacoco.skip=true`
- Before committing, run `./mvnw spotless:apply` then `./mvnw verify` for Checkstyle,
  Spotless, unit and integration tests. Smoke and nightly suites run separately.

## Commits and pull requests

- Commit only after all tests pass and warnings are resolved.
  Sign with `git commit -S`. Keep each commit to one small logical change and its
  message under 200 words.
- Prefix subjects and squash PR titles with `structural:` or `behavioral:`. Keep each
  commit and each squash PR to one kind. Only the release bot uses `chore(main): release X`
  for stable and snapshot updates with an empty squash body.
- Never add `Co-Authored-By` trailers, `Generated by`, `Generated with`, `Authored by`
  or AI attribution to commits, issues, PRs or other artifacts.
- Rebase stacked branches onto updated bases. Put review fixes in ordinary commits so
  automatic rebases preserve them.
- SonarCloud on new code requires ≥80% coverage (aim for 90%), ≤5% duplication, A ratings
  for maintainability, reliability and security, all hotspots reviewed and ≤2,000 lines
  (aim for ≤1,500). Keep Sonar configuration in `pom.xml`.
