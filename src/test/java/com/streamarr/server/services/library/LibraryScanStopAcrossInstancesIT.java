package com.streamarr.server.services.library;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.library.v1.LibraryEvent;
import com.streamarr.library.v1.LibraryStatusChanged;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.LibraryOperationKind;
import com.streamarr.server.domain.LibraryOperationStop;
import com.streamarr.server.domain.LibraryStatus;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.repositories.LibraryOperationRepository;
import com.streamarr.server.repositories.LibraryOperationRepository.StopOutcome;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.concurrency.ResultWait;
import com.streamarr.server.services.concurrency.Sleeper;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.probe.ProbeAttemptEnds;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.ControlledClockConfiguration;
import com.streamarr.server.support.LibraryOperationDriver;
import io.micrometer.core.instrument.MeterRegistry;
import io.nats.client.Connection;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Library scan stops across server instances")
// The context stays connected to the shared NATS server, so it closes with the class. Its clock
// stands still, so a scan's wait checks all pending probes again only when a test moves the clock.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import(ControlledClockConfiguration.class)
class LibraryScanStopAcrossInstancesIT extends AbstractProbeSchedulerIntegrationTest {

  private static final String LIBRARY_EVENTS = "streamarr.library.events";
  private static final Duration STOP_BOUND = Duration.ofSeconds(2);
  private static final Duration BOUND = Duration.ofSeconds(20);
  private static final Duration FULL_CHECK_INTERVAL = Duration.ofSeconds(30);

  @Autowired private LibraryOperationDriver libraryOperationDriver;
  @Autowired private LibraryRepository libraries;
  @Autowired private MediaFileRepository mediaFiles;
  @Autowired private LibraryOperationRepository libraryOperations;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private ProbeAttemptEnds attemptEnds;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private MutableClock clock;

  private Connection otherInstance;
  private Library library;
  private MediaFile mediaFile;

  @DynamicPropertySource
  static void connectToNats(DynamicPropertyRegistry registry) {
    registry.add("nats.url", () -> NatsServerContainer.shared().url());
  }

  @BeforeEach
  void connectAnotherServerInstanceAndSaveAFileToProbe() throws Exception {
    otherInstance = NatsServerContainer.shared().connect();
    awaitReceivingStatusChanges();
    var root = Files.createDirectories(tempDir.resolve("movies"));
    library =
        libraries.saveAndFlush(
            LibraryFixtureCreator.unsavedLibraryBuilder()
                .name("Scan stop " + UUID.randomUUID())
                .filepathUri(FilepathCodec.encode(root))
                .status(LibraryStatus.HEALTHY)
                .build());
    mediaFile = matchedFile(root.resolve("Movie (2024).mkv"));
  }

  @AfterEach
  void removeTheLibraryAndDisconnect() throws InterruptedException {
    mediaFiles.delete(mediaFile);
    libraries.delete(library);
    otherInstance.close();
  }

  @Test
  @DisplayName(
      "Should end a scan that waits for a probe within two seconds when another server instance"
          + " stores a stop for its library")
  void shouldEndAScanThatWaitsForAProbeWithinTwoSecondsWhenAnotherServerInstanceStoresAStop()
      throws Exception {
    try (var scan = BoundedTask.start(() -> libraryOperationDriver.scanToEnd(library.getId()))) {
      await().atMost(BOUND).until(() -> probesWaiting() == 1);

      storeStopOnAnotherServerInstance();
      otherInstance.publish(LIBRARY_EVENTS, statusChanged(library.getId()));

      scan.await(STOP_BOUND);
    }

    assertThat(statusOf(library)).isEqualTo(LibraryStatus.HEALTHY);
  }

  @Test
  @DisplayName(
      "Should end a scan that waits for a probe at the next check of all pending probes when the"
          + " status change of a stop that another server instance stores is lost")
  void shouldEndAScanThatWaitsForAProbeAtTheNextCheckOfAllPendingProbesWhenTheStatusChangeIsLost()
      throws Exception {
    try (var scan = BoundedTask.start(() -> libraryOperationDriver.scanToEnd(library.getId()))) {
      await().atMost(BOUND).until(() -> probesWaiting() == 1);
      var fullReadsBefore = fullProbeReads();
      storeStopOnAnotherServerInstance();

      clock.advance(FULL_CHECK_INTERVAL);

      scan.await(STOP_BOUND);
      assertThat(fullProbeReads() - fullReadsBefore).isOne();
    }

    assertThat(statusOf(library)).isEqualTo(LibraryStatus.HEALTHY);
  }

  // As another instance's LibraryOperationService stores a stop. Its bridge would then publish
  // the library's status change.
  private void storeStopOnAnotherServerInstance() {
    var stop = new LibraryOperationStop(library.getId(), LibraryOperationKind.SCAN);
    StopOutcome outcome =
        transactionTemplate.execute(_ -> libraryOperations.stopLibraryOperation(stop));
    assertThat(outcome).isInstanceOf(StopOutcome.Stored.class);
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
      var probe = statusChanged(UUID.randomUUID());
      NatsTraffic.publishUntil(otherInstance, LIBRARY_EVENTS, probe, waiting::isDone);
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

  private static byte[] statusChanged(UUID libraryId) {
    return LibraryEvent.newBuilder()
        .setServerInstanceId(UUID.randomUUID().toString())
        .setLibraryStatusChanged(
            LibraryStatusChanged.newBuilder().setLibraryId(libraryId.toString()))
        .build()
        .toByteArray();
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
