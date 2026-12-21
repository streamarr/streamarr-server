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
- Nightly Compose — on Linux with Bash 4.4+, GNU sed, Docker Compose, Buildx, OpenSSL, NSS
  tools and Java 25, follow the [workflow](../../.github/workflows/nightly-compose.yml).
  Run the browser phases without concurrent Docker network changes on the host.
  Chromium can interrupt active requests when an unrelated network appears or disappears.
  Build the server as `STREAMARR_SERVER_IMAGE`, select the web revision with
  `python3 deploy/compose/web-release.py --nightly < web-image.json` and export its output.
  Set `WEB_SOURCE` to the absolute path of the matching built web checkout with Chromium
  installed. Run `bash deploy/compose/nightly.sh` for disposable origins, certificates,
  trust stores, browser checks and the `NightlyComposeTest` group. Only a record containing
  solely `testWebRevision` allows this suite to build a local fixture.

## Verify a Compose release pair

Use a disposable Linux host matching the deployment's architecture, with no existing installation, operator environment files,
real media or concurrent Docker network changes. Install Bash 4.4+, Git, Python 3,
GNU sed, curl, OpenSSL, NSS tools (`certutil`), JDK 25, Docker with Compose 2.24.4+
and Buildx, and the Chromium system dependencies. Use Node.js and npm matching the
web checkout's `.nvmrc`. The Maven wrapper downloads the required Maven version.

On that host, set `STREAMARR_SERVER_IMAGE` to the full pinned server reference printed
by [Select a release](../distributed-transcoding.adoc#_select_a_release).
Set `WEB_RELEASE` to the absolute path of a copy of the same published `images.json`.
Run this block in Bash. It selects the server checkout by the image's source label
and the browser suite by the verified web revision. The production selector rejects
source fixtures even if the checked-out server still carries one.

```bash
(
  set -euo pipefail
  unset STREAMARR_BUILD_TEST_WEB STREAMARR_WEB_IMAGE STREAMARR_WEB_REVISION
  unset STREAMARR_WORKER_IMAGE DOCKER_DEFAULT_PLATFORM
  [[ ${WEB_RELEASE:-} = /* && -f $WEB_RELEASE ]] || { echo 'Set WEB_RELEASE to an absolute release file path'; exit 1; }
  [[ ${STREAMARR_SERVER_IMAGE:-} =~ @sha256:[0-9a-f]{64}$ ]] || { echo 'Pin STREAMARR_SERVER_IMAGE by digest'; exit 1; }
  export STREAMARR_SERVER_IMAGE
  docker pull "$STREAMARR_SERVER_IMAGE"
  revision=$(docker image inspect --format '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$STREAMARR_SERVER_IMAGE")
  [[ $revision =~ ^[0-9a-f]{40}$ ]] || { echo 'Missing server source revision'; exit 1; }
  work=$(mktemp -d)
  git clone --no-checkout https://github.com/streamarr/streamarr-server.git "$work/server"
  cd "$work/server"
  git checkout --detach "$revision"
  python3 deploy/compose/web-release.py < "$WEB_RELEASE" > "$work/web.env"
  set -a
  . "$work/web.env"
  set +a
  export WEB_SOURCE="$work/web"
  git clone --no-checkout https://github.com/streamarr/streamarr-web.git "$WEB_SOURCE"
  (
    cd "$WEB_SOURCE"
    git checkout --detach "$STREAMARR_WEB_REVISION"
    npm ci --ignore-scripts
    npm run build
    node_modules/.bin/playwright install chromium
  )
  bash deploy/compose/nightly.sh
)
```

Require a successful exit including both browser modes, web replacement and rollback,
and the Java playback tests. Record the platform, server and web digests and revisions
with the result, then discard the host. A failed or incomplete run leaves the pair
unverified. Keep the current installation running or postpone initial startup.
