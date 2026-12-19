package com.streamarr.server.services.library;

import static com.streamarr.server.fixtures.ProbeTaskRequestFixture.snapshotOf;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.LibraryStatus;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.fixtures.ProxiedNatsServer;
import com.streamarr.server.graphql.subscriptions.LibraryEventBridge;
import com.streamarr.server.graphql.subscriptions.LibrarySubscriptionsInstance;
import com.streamarr.server.repositories.LibraryOperationRepository;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.concurrency.ResultWait;
import com.streamarr.server.services.concurrency.Sleeper;
import com.streamarr.server.services.events.library.LibraryStatusChangedEvent;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.mutation.MutationTransactions;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.probe.ProbeAttemptEnds;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.ControlledClockConfiguration;
import com.streamarr.server.support.LibraryOperationDriver;
import com.streamarr.server.support.ProbeWaitSleeper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.AnnotationConfigUtils;
import org.springframework.context.annotation.Import;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.event.TransactionalEventListenerFactory;

@Tag("IntegrationTest")
@DisplayName("Library scans across server instances")
// The context stays connected to the class's own NATS server, so it closes with the class. Its
// clock stands still, so a scan's wait reads all pending probes again only when woken or when a
// test moves the clock to the 30 s full read.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import({ControlledClockConfiguration.class, ProbeWaitSleeper.Configuration.class})
class LibraryScanAcrossInstancesIT extends AbstractProbeSchedulerIntegrationTest {

  private static final Duration STOP_BOUND = Duration.ofSeconds(2);
  private static final Duration BOUND = Duration.ofSeconds(20);
  private static final Duration FULL_CHECK_INTERVAL = Duration.ofSeconds(30);
  private static final ProxiedNatsServer NATS = ProxiedNatsServer.start();

  @Autowired private LibraryOperationDriver libraryOperationDriver;
  @Autowired private LibraryRepository libraries;
  @Autowired private MediaFileRepository mediaFiles;
  @Autowired private LibraryOperationRepository libraryOperations;
  @Autowired private LibraryOperationScheduling scheduling;
  @Autowired private MutationTransactions mutationTransactions;
  @Autowired private LibraryMutationTransaction libraryMutationTransaction;
  @Autowired private LibraryQueryService libraryQueries;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private MediaFileContainerInfoRepository outcomes;
  @Autowired private ProbeAttemptEnds attemptEnds;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private MutableClock clock;
  @Autowired private ProbeWaitSleeper sleeper;

  private LibrarySubscriptionsInstance otherInstance;
  private GenericApplicationContext otherInstanceEvents;
  private TestIdentity admin;
  private Library library;
  private MediaFile mediaFile;

  @DynamicPropertySource
  static void connectToNats(DynamicPropertyRegistry registry) {
    registry.add("nats.url", NATS::url);
  }

  @AfterAll
  static void stopNats() {
    NATS.close();
  }

  @BeforeEach
  void connectAnotherServerInstanceAndSaveAFileToProbe() throws Exception {
    otherInstance = new LibrarySubscriptionsInstance(NATS.server().url(), libraryQueries);
    otherInstanceEvents = springEventsOf(otherInstance);
    admin = authTestSupport.createAdminIdentity();
    awaitReceivingStatusChanges();
    var root = Files.createDirectories(tempDir.resolve("movies"));
    library =
        libraries.saveAndFlush(
            LibraryFixtureCreator.unsavedLibraryBuilder()
                .name("Scan stop " + UUID.randomUUID())
                .filepathUri(FilepathCodec.encode(root))
                // A stopped scan gives this status back; a finished scan leaves the library
                // HEALTHY.
                .status(LibraryStatus.UNHEALTHY)
                .build());
    mediaFile = matchedFile(root.resolve("Movie (2024).mkv"));
  }

  @AfterEach
  void removeTheLibraryAndDisconnect() {
    mediaFiles.delete(mediaFile);
    libraries.delete(library);
    authTestSupport.deleteIdentity(admin);
    otherInstanceEvents.close();
    otherInstance.close();
  }

  @Test
  @DisplayName(
      "Should stop a scan that waits for a probe within two seconds when another server instance"
          + " stops it")
  void shouldStopAScanThatWaitsForAProbeWithinTwoSecondsWhenAnotherServerInstanceStopsIt()
      throws Exception {
    var firstSleep = sleeper.nextProbeWaitSleeps(1);
    try (var scan = BoundedTask.start(() -> libraryOperationDriver.scanToEnd(library.getId()))) {
      awaitWithinBound(firstSleep);
      assertThat(probesWaiting()).isOne();

      var stopRequested = System.nanoTime();
      stopOnTheOtherServerInstance(otherInstanceEvents);

      scan.await(STOP_BOUND);
      assertThat(Duration.ofNanos(System.nanoTime() - stopRequested)).isLessThan(STOP_BOUND);
    }

    assertThat(statusOf(library)).isEqualTo(LibraryStatus.UNHEALTHY);
  }

  @Test
  @DisplayName(
      "Should stop a scan that waits for a probe at the next check of all pending probes when the"
          + " other server instance's status change is lost")
  void
      shouldStopAScanThatWaitsForAProbeAtTheNextCheckOfAllPendingProbesWhenTheOtherServerInstancesStatusChangeIsLost()
          throws Exception {
    var firstSleep = sleeper.nextProbeWaitSleeps(1);
    try (var scan = BoundedTask.start(() -> libraryOperationDriver.scanToEnd(library.getId()))) {
      awaitWithinBound(firstSleep);
      assertThat(probesWaiting()).isOne();
      var fullReadsBefore = fullProbeReads();
      stopOnTheOtherServerInstance(withoutStatusChanges(otherInstanceEvents));

      clock.advance(FULL_CHECK_INTERVAL);

      scan.await(STOP_BOUND);
      assertThat(fullProbeReads() - fullReadsBefore).isOne();
    }

    assertThat(statusOf(library)).isEqualTo(LibraryStatus.UNHEALTHY);
  }

  @Test
  @DisplayName(
      "Should finish a scan that waits for a probe at the next check of all pending probes when"
          + " another server instance stores the probe's outcome while NATS is down")
  void
      shouldFinishAScanThatWaitsForAProbeAtTheNextCheckOfAllPendingProbesWhenAnotherServerInstanceStoresTheProbesOutcomeWhileNatsIsDown()
          throws Exception {
    NATS.cut();
    var firstSleep = sleeper.nextProbeWaitSleeps(1);
    try (var scan = BoundedTask.start(() -> libraryOperationDriver.scanToEnd(library.getId()))) {
      awaitWithinBound(firstSleep);
      assertThat(probesWaiting()).isOne();
      var fullReadsBefore = fullProbeReads();
      storeOutcomeOnAnotherServerInstance();

      clock.advance(FULL_CHECK_INTERVAL);

      scan.await(STOP_BOUND);
      assertThat(fullProbeReads() - fullReadsBefore).isOne();
    } finally {
      NATS.restore();
    }

    assertThat(statusOf(library)).isEqualTo(LibraryStatus.HEALTHY);
  }

  // As another instance's probe task stores the outcome. Its attempt end would reach this instance
  // only through NATS.
  private void storeOutcomeOnAnotherServerInstance() throws IOException {
    outcomes.publish(
        ProbePublication.builder()
            .mediaFileId(mediaFile.getId())
            .snapshot(snapshotOf(mediaFile))
            .probeVersion(ProbeVersion.CURRENT)
            .outcome(new ProbeOutcome.Failure(ProbeError.INVALID_MEDIA))
            .build());
  }

  // Stops the scan through the other instance's own service, which publishes its events to them.
  private void stopOnTheOtherServerInstance(ApplicationEventPublisher events) {
    var otherService =
        LibraryOperationService.builder()
            .libraryOperations(libraryOperations)
            .scheduling(scheduling)
            .mutationTransactions(mutationTransactions)
            .libraryMutationTransaction(libraryMutationTransaction)
            .eventPublisher(events)
            .metrics(new LibraryOperationMetrics(new SimpleMeterRegistry()))
            .build();

    var stopped = otherService.stopLibraryScan(authTestSupport.identityOf(admin), library.getId());

    assertThat(stopped).isInstanceOf(Outcome.Accepted.class);
  }

  // The other instance's Spring events, so its bridge sends a status change once the stop commits.
  private static GenericApplicationContext springEventsOf(LibrarySubscriptionsInstance instance) {
    var events = new GenericApplicationContext();
    AnnotationConfigUtils.registerAnnotationConfigProcessors(events);
    events.registerBean(TransactionalEventListenerFactory.class);
    events.registerBean(LibraryEventBridge.class, instance::getBridge);
    events.refresh();
    return events;
  }

  private static ApplicationEventPublisher withoutStatusChanges(ApplicationEventPublisher events) {
    return event -> {
      if (!(event instanceof LibraryStatusChangedEvent)) {
        events.publishEvent(event);
      }
    };
  }

  // The instance subscribes on threads of its own, so the test publishes status changes until one
  // wakes a wait that a wake alone can end.
  private void awaitReceivingStatusChanges() throws Exception {
    var firstRead = new AtomicBoolean(true);
    var wait =
        ResultWait.<UUID>builder()
            .events(attemptEnds.forScans())
            .clock(clock)
            .sleeper(Sleeper.parking())
            .checkInterval(Duration.ofHours(1))
            .pending(Set.of(UUID.randomUUID()))
            .readAll(pending -> firstRead.getAndSet(false) ? pending : Set.of())
            .readNamed(UnaryOperator.identity())
            .build();
    try (var waiting = BoundedTask.start(wait::await)) {
      var probe = new LibraryStatusChangedEvent(UUID.randomUUID());
      NatsTraffic.publishUntil(
          () -> otherInstance.getBridge().onLibraryStatusChanged(probe), waiting::isDone);
      waiting.await(BOUND);
    }
  }

  private MediaFile matchedFile(Path path) throws IOException {
    var source = Files.writeString(path, "media");
    return mediaFiles.saveAndFlush(
        MediaFile.builder()
            .libraryId(library.getId())
            .filepathUri(FilepathCodec.encode(source))
            .filename(source.getFileName().toString())
            .size(Files.size(source))
            .status(MediaFileStatus.MATCHED)
            .build());
  }

  private static void awaitWithinBound(CountDownLatch latch) throws InterruptedException {
    assertThat(latch.await(BOUND.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
  }

  private double probesWaiting() {
    return meterRegistry.get("streamarr.probes.waiting").gauge().value();
  }

  private double fullProbeReads() {
    return meterRegistry
        .get("streamarr.library.operations.result_reads")
        .tag("waiter", "probes")
        .tag("cause", "full")
        .counter()
        .count();
  }

  private LibraryStatus statusOf(Library stopped) {
    return libraries.findById(stopped.getId()).orElseThrow().getStatus();
  }
}
