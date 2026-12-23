package com.streamarr.server;

import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.InstanceOfAssertFactories.STRING;
import static org.awaitility.Awaitility.await;

import com.streamarr.library.v1.LibraryEvent;
import com.streamarr.scheduler.v1.SchedulerWakeUp;
import com.streamarr.server.config.ArtworkPrioritySchedulers;
import com.streamarr.server.config.BitrateScansWaiting;
import com.streamarr.server.config.KeyframePacketScanScheduler;
import com.streamarr.server.config.LibraryOperationScheduler;
import com.streamarr.server.config.ProbeSchedulerStop;
import com.streamarr.server.config.SubtitleExtractionScheduler;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePacketScanReason;
import com.streamarr.server.domain.streaming.ProbeContainer;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.task.KeyframePacketScanTaskRequest;
import com.streamarr.server.domain.task.KeyframeScanScheduledTasks;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.domain.task.ProbeTaskRequest;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.LoopbackProbeWorker;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.fixtures.ReportingLibraryWatcher;
import com.streamarr.server.fixtures.RequestHeldAfterItsServlet;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.library.KeyframePacketScanRequests;
import com.streamarr.server.services.probe.ProbeTaskRequests;
import com.streamarr.server.services.streaming.remote.WorkerSessionServer;
import com.streamarr.server.services.streaming.remote.WorkerSessions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.PostgresLockTestSupport;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import com.streamarr.server.support.ScheduledExecutionRow;
import com.streamarr.transcode.v1.ProbeAttemptResult;
import com.streamarr.transcode.v1.ProbeFailure;
import com.streamarr.transcode.v1.ProbeRequest;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.nats.client.Subscription;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerGracefulShutdownLifecycle;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;

/**
 * Starts the server as a process starts it, with its schedulers running, lets an unanswering worker
 * hold a probe and a keyframe packet scan, and shuts the server down. The test's own context only
 * stores the fixtures.
 */
@Tag("IntegrationTest")
@DisplayName("Server shutdown integration tests")
class ServerShutdownIT extends AbstractIntegrationTest {

  // The deployments give the server 15 s to stop; it stops within about 10 s in every case.
  private static final Duration STOP_BOUND = Duration.ofSeconds(10);
  // Far below the 60 s after which db-scheduler finds an execution that no server holds dead.
  private static final Duration CLAIM_BOUND = Duration.ofSeconds(20);
  private static final String PROBE_TABLE = "scheduled_tasks";
  // A new server's NATS connection and its first request can take seconds on a busy machine.
  private static final Duration WARM_UP_BOUND = Duration.ofSeconds(30);
  private static final Duration NATS_BOUND = Duration.ofSeconds(5);
  private static final String LIBRARY_EVENTS = "streamarr.library.events";
  // The probe wait limit must hold three probe polls.
  private static final String[] HOURLY_PROBE_CHECKS = {
    "--db-scheduler.polling-interval=1h", "--streaming.probe-wait-limit=3h"
  };

  @TempDir Path sourceRoot;

  @Autowired private LibraryRepository libraries;
  @Autowired private MediaFileRepository mediaFiles;
  @Autowired private MediaFileContainerInfoRepository outcomes;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private DataSource dataSource;
  @Autowired private AuthTestSupport auth;

  private final List<ConfigurableApplicationContext> servers = new ArrayList<>();
  private final List<AuthTestSupport.TestIdentity> identities = new ArrayList<>();
  private final List<MediaFile> createdFiles = new ArrayList<>();
  private UUID libraryId;

  @BeforeEach
  void setUp() {
    deleteScheduledWork();
    libraryId = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary()).getId();
  }

  @AfterEach
  void tearDown() {
    servers.forEach(ConfigurableApplicationContext::close);
    identities.forEach(auth::deleteIdentity);
    deleteScheduledWork();
    mediaFiles.deleteAll(createdFiles);
    libraries.deleteById(libraryId);
  }

  @Test
  @DisplayName(
      "Should stop within ten seconds with both schedulers' grace periods overlapping, release the"
          + " cut-off work without a failure and run it at once after a restart, when an"
          + " unanswering worker holds a probe and a keyframe packet scan")
  void shouldStopWithinTenSecondsAndReleaseTheCutOffWorkWhenAnUnansweringWorkerHoldsIt()
      throws Exception {
    var held = heldWork();
    var server = startServer();
    var gracePeriod =
        server
            .getEnvironment()
            .getRequiredProperty("db-scheduler.shutdown-max-wait", Duration.class);
    ScheduledExecutionRow probeAtStop;
    ScheduledExecutionRow scanAtStop;
    try (var worker = connectedWorker(server)) {
      requestHeldWork(server, held);
      awaitStartedProbeAndScan(worker, held);
      probeAtStop = scheduledRow(PROBE_TABLE, held.probed());
      scanAtStop = scheduledRow(KeyframeScanScheduledTasks.TABLE_NAME, held.scanned());

      var stopping = System.nanoTime();
      BoundedTask.runWithin(STOP_BOUND, server::close);
      var stopped = Duration.ofNanos(System.nanoTime() - stopping);

      assertThat(stopped)
          .as("Both schedulers wait their grace period at once, not one after the other")
          .isLessThan(gracePeriod.multipliedBy(2));
    }

    assertThat(scheduledRow(PROBE_TABLE, held.probed()))
        .as("The probe is claimable at once, at its due time, and counts no failure")
        .isEqualTo(new ScheduledExecutionRow(false, 0, probeAtStop.executionTime()));
    assertThat(scheduledRow(KeyframeScanScheduledTasks.TABLE_NAME, held.scanned()))
        .as("The keyframe packet scan is claimable at once, at its due time, and counts no failure")
        .isEqualTo(new ScheduledExecutionRow(false, 0, scanAtStop.executionTime()));

    var restarted = startServer();
    try (var worker = connectedWorker(restarted)) {
      awaitStartedProbeAndScan(worker, held);
    }
  }

  // The worker answers that it has no free unit, so the probe stores nothing, and its completion
  // locks the media file's row to defer it.
  @Test
  @DisplayName(
      "Should release a probe without a failure, at its due time, when its completion began before"
          + " the shutdown and waits until the shutdown's interrupt")
  void shouldReleaseAProbeWhenItsCompletionBeganBeforeTheShutdownAndWaitsUntilTheInterrupt()
      throws Exception {
    var probed = createMediaFile("probed.mkv");

    var atStart =
        stopTheServerWhileTheProbeWaitsForItsFileRow(
            probed, ProbeFailure.PROBE_FAILURE_NO_FREE_CAPACITY);

    assertThat(scheduledRow(PROBE_TABLE, probed))
        .as("The probe is claimable at once, at its due time, and counts no failure")
        .isEqualTo(new ScheduledExecutionRow(false, 0, atStart.executionTime()));
  }

  // The worker reports a failure that the probe retries, so the probe's failure handler locks the
  // media file's row to store the failure. The shutdown's interrupt ends that wait, and the server
  // leaves the probe for db-scheduler to find dead.
  @Test
  @DisplayName(
      "Should leave a probe marked as running, and run it again with one failure once db-scheduler"
          + " finds it dead, when the shutdown's interrupt cuts off its failure handler")
  void shouldLeaveAProbeRunningUntilFoundDeadWhenTheShutdownsInterruptCutsOffItsFailureHandler()
      throws Exception {
    var probed = createMediaFile("probed.mkv");

    var atStart =
        stopTheServerWhileTheProbeWaitsForItsFileRow(
            probed, ProbeFailure.PROBE_FAILURE_EXECUTION_FAILED);

    assertThat(scheduledRow(PROBE_TABLE, probed))
        .as("The probe stays marked as running, at its due time, and counts no failure")
        .isEqualTo(new ScheduledExecutionRow(true, 0, atStart.executionTime()));

    ageTheLastHeartbeat(probed);
    var restarted = startServer();
    try (var worker = connectedWorker(restarted)) {
      var again = worker.nextResponse(CLAIM_BOUND);
      assertThat(again).as("The restarted server runs the probe again").isNotNull();
      assertThat(again.hasStartProbe()).as("The server starts a probe: %s", again).isTrue();
      assertThat(scheduledRow(PROBE_TABLE, probed).consecutiveFailures())
          .as("db-scheduler counts one failure when it finds the probe dead")
          .isOne();
    }
  }

  // Spring stops the lifecycles of one phase together and waits for them all for at most the
  // phase's timeout. A lifecycle in another phase stops only after that wait.
  @Test
  @DisplayName(
      "Should put every background scheduler, the scheduled tasks and the waiting bitrate scans'"
          + " count in the web server's graceful shutdown phase when the server starts")
  void shouldPutTheBackgroundWorkInTheWebServersGracefulShutdownPhaseWhenTheServerStarts() {
    var server = startServer();

    var webServerPhase = server.getBean(WebServerGracefulShutdownLifecycle.class).getPhase();
    assertThat(
            Stream.of(
                    LibraryOperationScheduler.class,
                    ArtworkPrioritySchedulers.class,
                    KeyframePacketScanScheduler.class,
                    SubtitleExtractionScheduler.class,
                    ProbeSchedulerStop.class,
                    SimpleAsyncTaskScheduler.class,
                    BitrateScansWaiting.class)
                .map(lifecycle -> server.getBean(lifecycle).getPhase()))
        .containsOnly(webServerPhase);
  }

  @Test
  @DisplayName(
      "Should publish a library's removal to NATS when the removal ends while the web server waits"
          + " for its requests")
  void shouldPublishALibrarysRemovalToNatsWhenTheRemovalEndsWhileTheWebServerWaitsForItsRequests()
      throws Exception {
    try (var nats = NatsServerContainer.dedicated()) {
      nats.start();
      var server = startServerOn(nats);

      assertThat(removeTheLibraryWhileTheServerStops(server, nats, () -> {}))
          .as("NATS carries the removal that ended during the web server's graceful shutdown")
          .contains(libraryId);
    }
  }

  // The library watcher reports the change once the web server waits for the removal. JetStream
  // delivers the change to the stopping server instance while its NATS connection stays open.
  @Test
  @DisplayName(
      "Should leave a file change for another server instance when it arrives while the web server"
          + " waits for its requests")
  void
      shouldLeaveAFileChangeForAnotherServerInstanceWhenItArrivesWhileTheWebServerWaitsForItsRequests()
          throws Exception {
    var folder = FilepathCodec.decode(libraries.findById(libraryId).orElseThrow().getFilepathUri());
    try (var nats = NatsServerContainer.dedicated()) {
      nats.start();
      var server = startServerOn(nats);
      try (var watcher = ReportingLibraryWatcher.connect(nats)) {
        var removal =
            removeTheLibraryWhileTheServerStops(
                server,
                nats,
                () -> {
                  watcher.reportDeleted(libraryId, folder.resolve("Movie (2024).mkv"));
                  watcher.awaitDelivered();
                });

        assertThat(removal)
            .as("NATS carries the removal, so the server instance stayed connected")
            .contains(libraryId);
        assertThat(watcher.waitingMessages())
            .as("The file change waits in the work queue for another server instance")
            .isOne();
      }
    }
  }

  // A graceful shutdown stops waiting for a request once its servlet and the filters have returned.
  // Without ResponseCompletionFilter, Tomcat then still holds the whole short answer and the last
  // chunk of the long answer. Spring Security writes the refusal, outside the handlers.
  @Test
  @DisplayName(
      "Should answer every request when the web server stops its connector right after the"
          + " requests' servlets have returned")
  void shouldAnswerEveryRequestWhenTheWebServerStopsItsConnectorRightAfterTheirServletsReturned()
      throws Exception {
    var administrator = auth.createAdminIdentity();
    identities.add(administrator);
    var held = new RequestHeldAfterItsServlet(3);
    var server = startServerWith(held);
    // One client could send a request on a held connection, where the server does not read it.
    try (var remover = HttpClient.newHttpClient();
        var reader = HttpClient.newHttpClient();
        var stranger = HttpClient.newHttpClient()) {
      var removal =
          remover.sendAsync(removeLibrary(server, administrator), BodyHandlers.ofString());
      var longAnswer = reader.sendAsync(longQuery(server, administrator), BodyHandlers.ofString());
      var refusal = stranger.sendAsync(withoutCredentials(server), BodyHandlers.ofString());
      held.awaitServletsReturned();

      BoundedTask.runWithin(STOP_BOUND, server::close);

      assertThat(removal)
          .as("The short answer")
          .succeedsWithin(STOP_BOUND)
          .extracting(HttpResponse::body, STRING)
          .contains("\"removedLibraryId\":\"" + libraryId + "\"");
      assertThat(longAnswer)
          .as("The long answer")
          .succeedsWithin(STOP_BOUND)
          .extracting(HttpResponse::body, STRING)
          .endsWith("\"last\":\"Query\"}}");
      assertThat(refusal)
          .as("The refusal")
          .succeedsWithin(STOP_BOUND)
          .extracting(HttpResponse::body, STRING)
          .contains("AUTHENTICATION_REQUIRED");
    }
  }

  // The other server instance checks for due probes at its start, when prompted and once an hour.
  // Its worker's capacity prompts a check before the shutdown, so only the wake-up that the release
  // sends can start the probe there within the bound. The stopping instance sent no earlier one.
  @Test
  @DisplayName(
      "Should start a probe that a shutdown releases on another server instance when that"
          + " instance's next periodic check is an hour away")
  void shouldStartAProbeThatAShutdownReleasesOnAnotherServerInstanceWhenItsNextCheckIsAnHourAway()
      throws Exception {
    var probed = createMediaFile("probed.mkv");
    try (var nats = NatsServerContainer.dedicated()) {
      nats.start();
      var stopping = startServerOn(nats, HOURLY_PROBE_CHECKS);
      var other = startServerOn(nats, HOURLY_PROBE_CHECKS);
      awaitReceivingWakeUps(nats, stopping);
      awaitReceivingWakeUps(nats, other);
      try (var stoppingWorker = connectedWorker(stopping)) {
        requestProbe(other, probed);
        assertStartedProbe(stoppingWorker, probed);
        try (var otherWorker = connectedWorker(other)) {
          await().atMost(CLAIM_BOUND).until(() -> capacityChecks(other) > 0);

          BoundedTask.runWithin(STOP_BOUND, stopping::close);

          assertStartedProbe(otherWorker, probed);
        }
      }
    }
  }

  // A probe of one file and a keyframe packet scan of another. The scan's file holds a stored
  // outcome that needs the scan.
  private HeldWork heldWork() throws IOException {
    var probed = createMediaFile("probed.mkv");
    var scanned = createMediaFile("scanned.mkv");
    assertThat(
            outcomes.publish(
                ProbePublication.builder()
                    .mediaFileId(scanned.getId())
                    .snapshot(snapshotOf(scanned))
                    .probeVersion(ProbeVersion.CURRENT)
                    .outcome(
                        new ProbeOutcome.Success(
                            ProbeContainer.builder()
                                .format(Optional.of("mpegts"))
                                .duration(Optional.of(Duration.ofSeconds(60)))
                                .build(),
                            List.of(),
                            new KeyframeKnowledge.PacketScanRequired(
                                KeyframePacketScanReason.NO_CONTAINER_INDEX)))
                    .build()))
        .isTrue();
    return new HeldWork(probed, scanned);
  }

  private static void requestHeldWork(ConfigurableApplicationContext server, HeldWork held)
      throws IOException {
    requestProbe(server, held.probed());
    server
        .getBean(KeyframePacketScanRequests.class)
        .request(
            KeyframePacketScanTaskRequest.builder()
                .mediaFileId(held.scanned().getId())
                .filepathUri(held.scanned().getFilepathUri())
                .snapshot(snapshotOf(held.scanned()))
                .probeVersion(ProbeVersion.CURRENT)
                .build());
  }

  private static void requestProbe(ConfigurableApplicationContext server, MediaFile file)
      throws IOException {
    server
        .getBean(ProbeTaskRequests.class)
        .request(
            ProbeTaskRequest.builder()
                .mediaFileId(file.getId())
                .libraryId(file.getLibraryId())
                .filepathUri(file.getFilepathUri())
                .snapshot(snapshotOf(file))
                .probeVersion(ProbeVersion.CURRENT)
                .build());
  }

  // The worker never answers, so the probe and the scan run until the shutdown cuts them off.
  private static void awaitStartedProbeAndScan(LoopbackProbeWorker worker, HeldWork held)
      throws Exception {
    var started = new ArrayList<ProbeRequest>();
    while (started.size() < 2) {
      var response = worker.nextResponse(CLAIM_BOUND);
      assertThat(response).as("The server starts a probe").isNotNull();
      assertThat(response.hasStartProbe()).as("The server starts a probe: %s", response).isTrue();
      started.add(response.getStartProbe().getRequest());
    }

    assertThat(started)
        .extracting(
            request -> request.getSource().getRelativeKey(), ProbeRequest::getScanKeyframePackets)
        .containsExactlyInAnyOrder(
            tuple(held.probed().getFilename(), false), tuple(held.scanned().getFilename(), true));
  }

  // The test holds the media file's row while the worker answers the started probe. The probe locks
  // that row to store the answer, so the probe waits from before the shutdown until the shutdown's
  // interrupt ends the wait. Returns the probe's scheduled row as the probe started.
  private ScheduledExecutionRow stopTheServerWhileTheProbeWaitsForItsFileRow(
      MediaFile probed, ProbeFailure answer) throws Exception {
    var server = startServer();
    try (var worker = connectedWorker(server)) {
      requestProbe(server, probed);
      var started = worker.nextResponse(CLAIM_BOUND);
      assertThat(started.hasStartProbe()).as("The server starts a probe: %s", started).isTrue();
      var atStart = scheduledRow(PROBE_TABLE, probed);

      try (var held = PostgresLockTestSupport.lockRow(mediaFileRow(probed));
          var observer = dataSource.getConnection()) {
        worker.report(failed(started.getStartProbe().getRequest(), answer));
        PostgresLockTestSupport.awaitBlockedBackendPid(
            observer, held.backendPid(), "transactionid");

        BoundedTask.runWithin(STOP_BOUND, server::close);
      }

      return atStart;
    }
  }

  private static LoopbackProbeWorker connectedWorker(ConfigurableApplicationContext server)
      throws Exception {
    return LoopbackProbeWorker.builder()
        .sessions(server.getBean(WorkerSessions.class))
        .port(server.getBean(WorkerSessionServer.class).port())
        .probeVersion(ProbeVersion.CURRENT)
        .availableSlots(1)
        .backgroundProbeCapacity(1)
        .keyframePacketScanCapacity(1)
        .build();
  }

  // The server runs as a process runs it, with db-scheduler on. Spring Boot's test initializer
  // keeps the test's own configuration classes out of its component scan.
  private ConfigurableApplicationContext startServer(String... settings) {
    return startServer(new SpringApplicationBuilder(StreamarrServerApplication.class), settings);
  }

  private ConfigurableApplicationContext startServerWith(RequestHeldAfterItsServlet held) {
    return startServer(
        new SpringApplicationBuilder(StreamarrServerApplication.class)
            .initializers(context ->
                context.getBeanFactory().registerSingleton("requestHeldAfterItsServlet", held)));
  }

  private ConfigurableApplicationContext startServer(
      SpringApplicationBuilder application, String... settings) {
    var arguments =
        Stream.concat(
                Stream.of(
                    "--spring.datasource.url=" + postgres.getJdbcUrl(),
                    "--spring.datasource.username=" + postgres.getUsername(),
                    "--spring.datasource.password=" + postgres.getPassword(),
                    "--db-scheduler.enabled=true",
                    "--server.port=0",
                    "--streaming.remote.source-root=" + sourceRoot,
                    "--spring.main.banner-mode=off"),
                Stream.of(settings))
            .toArray(String[]::new);
    var server = application.profiles("test").run(arguments);
    servers.add(server);
    return server;
  }

  private ConfigurableApplicationContext startServerOn(
      NatsServerContainer nats, String... settings) {
    var server =
        startServer(
            Stream.concat(Stream.of("--nats.url=" + nats.url()), Stream.of(settings))
                .toArray(String[]::new));
    // The server's receivers subscribe once the server has connected.
    await().atMost(WARM_UP_BOUND).until(() -> nats.clientSubscriptions() > 0);
    return server;
  }

  // A wake-up from a process that is no server instance prompts a check that finds no work.
  private static void awaitReceivingWakeUps(
      NatsServerContainer nats, ConfigurableApplicationContext server) throws Exception {
    var wakeUp =
        SchedulerWakeUp.newBuilder()
            .setServerInstanceId(UUID.randomUUID().toString())
            .setScheduler("library-operation")
            .build();
    var meters = server.getBean(MeterRegistry.class);
    try (var otherProcess = nats.connect()) {
      NatsTraffic.publishUntil(
          otherProcess,
          "streamarr.scheduler.wake.library-operation",
          wakeUp.toByteArray(),
          () -> meters.find("streamarr.scheduler.wake_ups_received").counter() != null);
    }
  }

  private static double capacityChecks(ConfigurableApplicationContext server) {
    return Optional.ofNullable(
            server
                .getBean(MeterRegistry.class)
                .find("streamarr.scheduler.checks")
                .tags("scheduler", "probe", "cause", "capacity")
                .counter())
        .map(Counter::count)
        .orElse(0.0);
  }

  private static void assertStartedProbe(LoopbackProbeWorker worker, MediaFile file)
      throws Exception {
    var response = worker.nextResponse(CLAIM_BOUND);
    assertThat(response).as("The server starts a probe").isNotNull();
    assertThat(response.hasStartProbe()).as("The server starts a probe: %s", response).isTrue();
    assertThat(response.getStartProbe().getRequest().getSource().getRelativeKey())
        .isEqualTo(file.getFilename());
  }

  // The test holds the library's row, which the removal locks first, until the web server waits
  // for the removal to end. Runs the action while the web server waits, and returns the removal
  // that NATS carries to another process.
  private Optional<UUID> removeTheLibraryWhileTheServerStops(
      ConfigurableApplicationContext server,
      NatsServerContainer nats,
      Runnable whileTheWebServerWaits)
      throws Exception {
    var administrator = auth.createAdminIdentity();
    identities.add(administrator);
    try (var otherProcess = nats.connect();
        var http = HttpClient.newHttpClient();
        var held = PostgresLockTestSupport.lockRow(libraryRow());
        var observer = dataSource.getConnection()) {
      var libraryEvents = otherProcess.subscribe(LIBRARY_EVENTS);
      otherProcess.flush(NATS_BOUND);
      var removal = http.sendAsync(removeLibrary(server, administrator), BodyHandlers.ofString());
      await()
          .atMost(WARM_UP_BOUND)
          .until(() -> PostgresLockTestSupport.waitersBehind(observer, held.backendPid(), "%") > 0);
      var webServer = server.getBean(WebServerGracefulShutdownLifecycle.class);

      try (var stopping = BoundedTask.start(server::close)) {
        await().atMost(STOP_BOUND).until(() -> !webServer.isRunning());
        whileTheWebServerWaits.run();
        held.release();
        stopping.await(STOP_BOUND);
      }

      assertThat(removal.get(STOP_BOUND.toMillis(), TimeUnit.MILLISECONDS).body())
          .as("The ServerAdmin removes the library")
          .contains("\"removedLibraryId\":\"" + libraryId + "\"");
      return nextLibraryRemoval(libraryEvents);
    }
  }

  private HttpRequest removeLibrary(
      ConfigurableApplicationContext server, AuthTestSupport.TestIdentity administrator) {
    var mutation =
        """
        {"query": "mutation { removeLibrary(input: {libraryId: \\"%s\\"}) { removedLibraryId } }"}
        """
            .formatted(libraryId);
    return graphQl(server, mutation)
        .header(HttpHeaders.AUTHORIZATION, "Bearer " + auth.profileBearer(administrator))
        .build();
  }

  // The answer is longer than Tomcat's response buffer of 8 KiB, so Tomcat sends it in chunks.
  private HttpRequest longQuery(
      ConfigurableApplicationContext server, AuthTestSupport.TestIdentity administrator) {
    var fields =
        IntStream.range(0, 1000).mapToObj("field%d: __typename "::formatted).collect(joining());
    return graphQl(server, "{\"query\": \"{ " + fields + "last: __typename }\"}")
        .header(HttpHeaders.AUTHORIZATION, "Bearer " + auth.profileBearer(administrator))
        .build();
  }

  private static HttpRequest withoutCredentials(ConfigurableApplicationContext server) {
    return graphQl(server, "{\"query\": \"{ __typename }\"}").build();
  }

  private static HttpRequest.Builder graphQl(ConfigurableApplicationContext server, String body) {
    var port = server.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
    return HttpRequest.newBuilder(URI.create("http://localhost:%d/graphql".formatted(port)))
        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
        .POST(HttpRequest.BodyPublishers.ofString(body));
  }

  private static Optional<UUID> nextLibraryRemoval(Subscription libraryEvents) throws Exception {
    for (var message = libraryEvents.nextMessage(NATS_BOUND);
        message != null;
        message = libraryEvents.nextMessage(NATS_BOUND)) {
      var event = LibraryEvent.parseFrom(message.getData());
      if (event.hasLibraryRemoved()) {
        return Optional.of(UUID.fromString(event.getLibraryRemoved().getLibraryId()));
      }
    }

    return Optional.empty();
  }

  private MediaFile createMediaFile(String filename) throws IOException {
    var source = Files.write(sourceRoot.resolve(filename), new byte[] {1, 2, 3});
    var file =
        mediaFiles.saveAndFlush(
            MediaFile.builder()
                .libraryId(libraryId)
                .status(MediaFileStatus.MATCHED)
                .filename(filename)
                .filepathUri(FilepathCodec.encode(source))
                .size(3)
                .build());
    createdFiles.add(file);
    return file;
  }

  private static SourceFileSnapshot snapshotOf(MediaFile file) throws IOException {
    return SourceFileSnapshot.of(
        Files.readAttributes(
            FilepathCodec.decode(file.getFilepathUri()), BasicFileAttributes.class));
  }

  private RowLockTarget mediaFileRow(MediaFile file) {
    return RowLockTarget.builder()
        .dataSource(dataSource)
        .table("media_file")
        .rowId(file.getId())
        .build();
  }

  private RowLockTarget libraryRow() {
    return RowLockTarget.builder().dataSource(dataSource).table("library").rowId(libraryId).build();
  }

  private static ProbeAttemptResult failed(ProbeRequest request, ProbeFailure failure) {
    return ProbeAttemptResult.newBuilder()
        .setProbeAttemptId(request.getProbeAttemptId())
        .setProbeVersion(request.getProbeVersion())
        .setFailure(failure)
        .build();
  }

  private ScheduledExecutionRow scheduledRow(String table, MediaFile file) {
    return ScheduledExecutionRow.rowOf(jdbc, table, file.getId().toString());
  }

  // Stands in for the minute without a heartbeat after which db-scheduler finds an execution dead.
  private void ageTheLastHeartbeat(MediaFile file) {
    var aged =
        jdbc.update(
            "UPDATE "
                + PROBE_TABLE
                + " SET last_heartbeat = now() - interval '1 hour' WHERE task_instance = ?",
            file.getId().toString());
    assertThat(aged).isOne();
  }

  private void deleteScheduledWork() {
    jdbc.update("DELETE FROM " + PROBE_TABLE);
    jdbc.update("DELETE FROM " + KeyframeScanScheduledTasks.TABLE_NAME);
  }

  private record HeldWork(MediaFile probed, MediaFile scanned) {}
}
