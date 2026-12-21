# Testing

## Choose the lightest test that proves the behavior

- Exercise business rules and orchestration at the public service boundary. Use fakes
  such as `FakeMovieRepository` without Spring. Test parsers, validators and other
  pure logic directly.
- Limit resolver and controller tests to delegation and protocol behavior such as
  filters, cursor encoding and Relay connections. Use a narrow
  `@SpringBootTest(classes = {…})` for resolvers. No test slices.
- Prove queries, constraints, transactions and contention against PostgreSQL.
  Extend `AbstractIntegrationTest` for its shared, reusable Compose-matched container
  wired with `@ServiceConnection`. No H2 or in-memory substitutes.
- Unit tests use `*Test.java` and `@Tag("UnitTest")`. Integration tests use `*IT.java`
  and `@Tag("IntegrationTest")`. Pair `shouldExpectedBehaviorWhenCondition()` with a
  human-readable `@DisplayName("Should ... when ...")`.

## Assertions

- Assert returns, persisted state, published events, metrics or health. Never widen
  method visibility for a test, access internals through reflection or assert
  implementation details.
- Use Mockito only for canned answers when a fake cannot reach the path, such as a
  static `ImageIO` failure. No `verify()`, `ArgumentCaptor`, `@MockitoSpyBean` or `spy()`.
- A log-only failure needs an observable outcome. The sole exception for log assertions
  is redaction of secrets, credentials, personal data or attacker-controlled input.
  Use `LogCapture`, prove `renderedEvents()` is nonempty and assert the value is absent
  from every rendered event. Leave levels, wording and counts unspecified.

## Async work and shared state

- Test helpers that start the scheduler preserve queued work. Reset shared state
  in setup before arranging fixtures. Stop and await background work before deleting
  anything it uses.
- Keep shared cleanup in the base class. Superclass `@BeforeEach` runs first and
  superclass `@AfterEach` runs last.
- Use Awaitility or a bounded future. To pause a race, hold the next PostgreSQL lock
  with `PostgresLockTestSupport.lockRow`, then call `awaitBlockedBackendPid`.

## Separate suites

- HLS smoke tests (`HlsStreamingSmokeTest`) — run
  `./mvnw test -Dsurefire.excludedGroups= -Dgroups=SmokeTest`.
  For the worker image pin and local build overrides see
  [Running Tests](../dev-setup.adoc#_running_tests).
- Nightly Compose — on Linux with Bash 4+, GNU sed, Docker Compose, Buildx, OpenSSL, NSS
  tools and Java 25, follow the [workflow](../../.github/workflows/nightly-compose.yml).
  Run the browser phases without concurrent Docker network changes on the host.
  Chromium can interrupt active requests when an unrelated network appears or disappears.
  Build the server as `STREAMARR_SERVER_IMAGE`, select the web revision with
  `python3 deploy/compose/web-release.py --nightly < web-image.json` and export its output.
  Set `WEB_SOURCE` to the absolute path of the matching built web checkout with Chromium
  installed. Run `bash deploy/compose/nightly.sh` for disposable origins, certificates,
  trust stores, browser checks and the `NightlyComposeTest` group. Only a record containing
  solely `testWebRevision` allows this suite to build a local fixture.
