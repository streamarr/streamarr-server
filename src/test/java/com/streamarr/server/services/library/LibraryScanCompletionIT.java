package com.streamarr.server.services.library;

import static com.streamarr.server.fixtures.ProbeTaskRequestFixture.requestFor;
import static com.streamarr.server.fixtures.ProbeTaskRequestFixture.snapshotOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.kagkarlsson.scheduler.event.AbstractSchedulerListener;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.LibraryStatus;
import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.exceptions.ProbeExecutionException;
import com.streamarr.server.exceptions.ProbeWorkersBusyException;
import com.streamarr.server.fakes.AdvanceableSystemClock;
import com.streamarr.server.fakes.FakeFfprobeService;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.events.subtitle.ProbeOutcomeStoredEvent;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.probe.ProbeTaskRequests;
import com.streamarr.server.services.streaming.FfprobeService;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.LibraryOperationDriver;
import com.streamarr.server.support.ProbeWaitSleeper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Tag("IntegrationTest")
@DisplayName("Library scan completion")
@Import(ProbeWaitSleeper.Configuration.class)
class LibraryScanCompletionIT extends AbstractProbeSchedulerIntegrationTest {

  private static final Duration SCAN_BOUND = Duration.ofSeconds(20);
  // Well below the 30 s between the wait's checks of all pending probes.
  private static final Duration HELD_COMPLETION_BOUND = Duration.ofSeconds(10);

  @Autowired private LibraryOperationDriver libraryOperationDriver;
  @Autowired private LibraryRepository libraries;
  @Autowired private MediaFileRepository mediaFiles;
  @Autowired private MediaFileContainerInfoRepository outcomes;
  @Autowired private ProbeTaskRequests probeTaskRequests;
  @Autowired private ProbeSchedulingProperties probeScheduling;
  @Autowired private ApplicationEventPublisher applicationEventPublisher;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private ProbeWaitSleeper sleeper;

  private final List<MediaFile> matchedFiles = new ArrayList<>();
  private final List<Library> scannedLibraries = new ArrayList<>();
  private Library library;
  private MediaFile mediaFile;

  @BeforeEach
  void createMatchedFile() throws IOException {
    library = scannedLibrary(Files.createDirectories(tempDir.resolve("movies")));
    mediaFile = matchedFile(library, "Movie (2024).mkv");
  }

  @AfterEach
  void removeScannedLibraries() {
    mediaFiles.deleteAll(matchedFiles);
    libraries.deleteAll(scannedLibraries);
  }

  @Test
  @DisplayName("Should stay scanning until the probe succeeds when every worker is busy")
  void shouldStayScanningUntilTheProbeSucceedsWhenEveryWorkerIsBusy() throws Exception {
    var busy = new AtomicBoolean(true);
    var deferred = new CountDownLatch(1);
    var producer = new FakeFfprobeService();
    FfprobeService busyUntilReleased =
        request -> {
          if (busy.get()) {
            throw new ProbeWorkersBusyException("All compatible workers are busy");
          }

          return producer.probe(request);
        };

    var clock = new AdvanceableSystemClock();
    var retryDelay = probeScheduling.busyWorkerRetryDelay();
    var beforeDeferral = clock.instant();
    var client =
        startScheduler(
            probeExecution.toBuilder().producer(busyUntilReleased).build(),
            countingOk(deferred),
            clock);

    try (var scan =
        BoundedTask.start(() -> {
          libraryOperationDriver.scanToEnd(library.getId());
          return reader.find(mediaFile.getId()).isPresent();
        })) {
      assertThat(deferred.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(client.getScheduledExecution(instanceOf(mediaFile)))
          .hasValueSatisfying(retry ->
              assertThat(retry.getExecutionTime())
                  .isBetween(beforeDeferral.plus(retryDelay), clock.instant().plus(retryDelay)));
      busy.set(false);
      clock.advance(retryDelay);
      checkForDueExecutions();

      assertThat(scan.await(SCAN_BOUND)).as("probe outcome stored when the scan returned").isTrue();
    }

    assertThat(statusOf(library)).isEqualTo(LibraryStatus.HEALTHY);
  }

  @Test
  @DisplayName(
      "Should finish the scan when the probe's outcome commits and the attempt's completion is held")
  void shouldFinishTheScanWhenTheProbesOutcomeCommitsAndTheAttemptsCompletionIsHeld()
      throws Exception {
    var probing = new CompletableFuture<Void>();
    var held = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var producer = new FakeFfprobeService();
    startScheduler(
        probeExecution.toBuilder()
            .producer(request -> {
              probing.join();
              return producer.probe(request);
            })
            .eventPublisher(holdingAfterCommit(held, release))
            .build(),
        new AbstractSchedulerListener() {});
    var firstSleep = sleeper.nextProbeWaitSleeps(1);

    try (var scan = BoundedTask.start(() -> libraryOperationDriver.scanToEnd(library.getId()))) {
      assertThat(firstSleep.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(probesWaiting()).isOne();
      var eventReadsBefore = probeReads("event");
      var fullReadsBefore = probeReads("full");
      probing.complete(null);
      assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();

      scan.await(HELD_COMPLETION_BOUND);
      assertThat(probeReads("event")).isGreaterThan(eventReadsBefore);
      assertThat(probeReads("full")).isEqualTo(fullReadsBefore);
    } finally {
      probing.complete(null);
      release.countDown();
    }

    assertThat(statusOf(library)).isEqualTo(LibraryStatus.HEALTHY);
  }

  @Test
  @DisplayName("Should finish the scan and keep retrying when a probe failure is recorded")
  void shouldFinishTheScanAndKeepRetryingWhenAProbeFailureIsRecorded() throws Exception {
    var client =
        startScheduler(
            probeExecution.toBuilder()
                .producer(_ -> {
                  throw new ProbeExecutionException(
                      ItemFailureReason.SOURCE_INACCESSIBLE, "Worker could not read the source");
                })
                .build(),
            new AbstractSchedulerListener() {});

    scan(library);

    assertThat(statusOf(library)).isEqualTo(LibraryStatus.HEALTHY);
    assertThat(outcomes.findProbeStates(List.of(mediaFile.getId())))
        .singleElement()
        .satisfies(state ->
            assertThat(state.failure())
                .hasValueSatisfying(failure ->
                    assertThat(failure.reason()).isEqualTo(ItemFailureReason.SOURCE_INACCESSIBLE)));
    assertThat(client.getScheduledExecution(instanceOf(mediaFile))).isPresent();
  }

  @Test
  @DisplayName(
      "Should finish the scan when the source becomes unreadable while an attempt at older inputs"
          + " runs")
  void shouldFinishTheScanWhenTheSourceBecomesUnreadableWhileAnAttemptAtOlderInputsRuns()
      throws Exception {
    var probing = new CountDownLatch(1);
    var release = new CompletableFuture<Void>();
    probeTaskRequests.request(requestFor(mediaFile));
    startScheduler(
        probeExecution.toBuilder().producer(workerFailingAfter(probing, release)).build(),
        new AbstractSchedulerListener() {});
    assertThat(probing.await(10, TimeUnit.SECONDS)).isTrue();
    var source = FilepathCodec.decode(mediaFile.getFilepathUri());
    Files.writeString(source, "changed media");
    keepAnotherEntryInTheLibraryFolder();

    try (var scan = BoundedTask.start(() -> libraryOperationDriver.scanToEnd(library.getId()))) {
      var changed = snapshotOf(mediaFile);
      await().atMost(Duration.ofSeconds(10)).until(() -> isRequestedAt(mediaFile, changed));
      makeUnreadable(source);
      release.complete(null);

      scan.await(SCAN_BOUND);
    }

    assertThat(statusOf(library)).isEqualTo(LibraryStatus.HEALTHY);
  }

  @Test
  @DisplayName("Should probe a failed file again and wait for it when the library is rescanned")
  void shouldProbeAFailedFileAgainAndWaitForItWhenTheLibraryIsRescanned() throws Exception {
    var readable = new AtomicBoolean(false);
    var producer = new FakeFfprobeService();
    startScheduler(
        probeExecution.toBuilder()
            .producer(request -> {
              if (!readable.get()) {
                throw new ProbeExecutionException(
                    ItemFailureReason.SOURCE_INACCESSIBLE, "Worker could not read the source");
              }

              return producer.probe(request);
            })
            .build(),
        new AbstractSchedulerListener() {});
    scan(library);
    assertThat(reader.find(mediaFile.getId())).isEmpty();
    delayExecution(mediaFile.getId(), 1);

    readable.set(true);
    scan(library);

    assertThat(statusOf(library)).isEqualTo(LibraryStatus.HEALTHY);
    assertThat(reader.find(mediaFile.getId())).isPresent();
  }

  @Test
  @DisplayName("Should finish the scan when a requested source is removed before it is probed")
  void shouldFinishTheScanWhenARequestedSourceIsRemovedBeforeItIsProbed() throws Exception {
    keepAnotherEntryInTheLibraryFolder();
    try (var scan = BoundedTask.start(() -> libraryOperationDriver.scanToEnd(library.getId()))) {
      await().atMost(Duration.ofSeconds(10)).until(() -> isScheduled(mediaFile));
      Files.delete(FilepathCodec.decode(mediaFile.getFilepathUri()));

      startScheduler(probeExecution, new AbstractSchedulerListener() {});
      scan.await(SCAN_BOUND);
    }

    assertThat(statusOf(library)).isEqualTo(LibraryStatus.HEALTHY);
  }

  @Test
  @DisplayName(
      "Should finish the scan when the source is removed during an attempt at replaced inputs")
  void shouldFinishTheScanWhenTheSourceIsRemovedDuringAnAttemptAtReplacedInputs() throws Exception {
    var probing = new CountDownLatch(1);
    var release = new CompletableFuture<Void>();
    var producer = new FakeFfprobeService();
    probeTaskRequests.request(requestFor(mediaFile));
    startScheduler(
        probeExecution.toBuilder()
            .producer(request -> {
              probing.countDown();
              release.join();
              return producer.probe(request);
            })
            .build(),
        new AbstractSchedulerListener() {});
    assertThat(probing.await(10, TimeUnit.SECONDS)).isTrue();
    var source = FilepathCodec.decode(mediaFile.getFilepathUri());
    Files.writeString(source, "changed media");
    keepAnotherEntryInTheLibraryFolder();

    try (var scan = BoundedTask.start(() -> libraryOperationDriver.scanToEnd(library.getId()))) {
      var changed = snapshotOf(mediaFile);
      await().atMost(Duration.ofSeconds(10)).until(() -> isRequestedAt(mediaFile, changed));
      Files.delete(source);
      release.complete(null);

      scan.await(SCAN_BOUND);
    }

    assertThat(statusOf(library)).isEqualTo(LibraryStatus.HEALTHY);
  }

  @Test
  @DisplayName("Should finish the scan when another library has pending probes")
  void shouldFinishTheScanWhenAnotherLibraryHasPendingProbes() throws Exception {
    var otherLibrary = scannedLibrary(Files.createDirectories(tempDir.resolve("other")));
    probeTaskRequests.request(requestFor(matchedFile(otherLibrary, "Other (2024).mkv")));
    outcomes.publish(
        ProbePublication.builder()
            .mediaFileId(mediaFile.getId())
            .snapshot(snapshotOf(mediaFile))
            .probeVersion(ProbeVersion.CURRENT)
            .outcome(new ProbeOutcome.Failure(ProbeError.INVALID_MEDIA))
            .build());

    scan(library);

    assertThat(statusOf(library)).isEqualTo(LibraryStatus.HEALTHY);
  }

  @Test
  @DisplayName("Should finish the scan when a newer probe version already stored the outcome")
  void shouldFinishTheScanWhenANewerProbeVersionAlreadyStoredTheOutcome() throws Exception {
    outcomes.publish(
        ProbePublication.builder()
            .mediaFileId(mediaFile.getId())
            .snapshot(snapshotOf(mediaFile))
            .probeVersion(ProbeVersion.CURRENT + 1)
            .outcome(new ProbeOutcome.Failure(ProbeError.INVALID_MEDIA))
            .build());

    scan(library);

    assertThat(statusOf(library)).isEqualTo(LibraryStatus.HEALTHY);
  }

  // Holds the attempt after its outcome commits and before its completion runs, until released.
  // Registered after the event's listeners, so it runs after their after-commit callbacks.
  private ApplicationEventPublisher holdingAfterCommit(
      CountDownLatch held, CountDownLatch release) {
    return event -> {
      applicationEventPublisher.publishEvent(event);
      if (event instanceof ProbeOutcomeStoredEvent) {
        TransactionSynchronizationManager.registerSynchronization(
            new TransactionSynchronization() {
              @Override
              public void afterCompletion(int status) {
                held.countDown();
                awaitRelease(release);
              }
            });
      }
    };
  }

  private static void awaitRelease(CountDownLatch release) {
    try {
      release.await(30, TimeUnit.SECONDS);
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  // Polled because a scan's wait for probes gives a test no hook once it finds a probe pending.
  private double probesWaiting() {
    return meterRegistry.get("streamarr.probes.waiting").gauge().value();
  }

  private double probeReads(String cause) {
    return Optional.ofNullable(
            meterRegistry
                .find("streamarr.library.operations.result_reads")
                .tag("waiter", "probes")
                .tag("cause", cause)
                .counter())
        .map(Counter::count)
        .orElse(0.0);
  }

  private void scan(Library scanned) throws Exception {
    BoundedTask.runWithin(SCAN_BOUND, () -> libraryOperationDriver.scanToEnd(scanned.getId()));
  }

  private Library scannedLibrary(Path root) {
    var saved =
        libraries.saveAndFlush(
            LibraryFixtureCreator.unsavedLibraryBuilder()
                .name("Scan completion " + root.getFileName())
                .filepathUri(FilepathCodec.encode(root))
                .status(LibraryStatus.HEALTHY)
                .build());
    scannedLibraries.add(saved);
    return saved;
  }

  // A removed source must not leave the library folder empty: the library folder check fails a
  // scan whose folder is empty while the library still records files.
  private void keepAnotherEntryInTheLibraryFolder() throws IOException {
    Files.createFile(FilepathCodec.decode(library.getFilepathUri()).resolve("notes.txt"));
  }

  private MediaFile matchedFile(Library owner, String filename) throws IOException {
    var root = FilepathCodec.decode(owner.getFilepathUri());
    var source = Files.writeString(root.resolve(filename), "media");
    var saved =
        mediaFiles.saveAndFlush(
            MediaFile.builder()
                .libraryId(owner.getId())
                .filepathUri(FilepathCodec.encode(source))
                .filename(filename)
                .size(Files.size(source))
                .status(MediaFileStatus.MATCHED)
                .build());
    matchedFiles.add(saved);
    return saved;
  }

  // Polled because a scan saves its probe requests inside the service, which gives a test no hook
  // to wait on.
  private boolean isScheduled(MediaFile file) {
    return outcomes.findProbeStates(List.of(file.getId())).stream()
        .anyMatch(state -> state.requested().isPresent());
  }

  private boolean isRequestedAt(MediaFile file, SourceFileSnapshot snapshot) {
    return outcomes.findProbeStates(List.of(file.getId())).stream()
        .anyMatch(state ->
            state.requested().filter(inputs -> inputs.snapshot().equals(snapshot)).isPresent());
  }

  private LibraryStatus statusOf(Library scanned) {
    return libraries.findById(scanned.getId()).orElseThrow().getStatus();
  }
}
