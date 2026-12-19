package com.streamarr.server.services.library;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.serverConfigurationBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.jooq.generated.tables.MediaFileKeyframePacketScanTaskRequest.MEDIA_FILE_KEYFRAME_PACKET_SCAN_TASK_REQUEST;
import static com.streamarr.server.support.ExecutionThreads.SYSTEM_WORK;
import static com.streamarr.server.support.StoppedInstanceExecution.FEWER_THAN_FOUR_MISSED_HEARTBEATS;
import static com.streamarr.server.support.StoppedInstanceExecution.MORE_THAN_FOUR_MISSED_HEARTBEATS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.github.kagkarlsson.scheduler.event.AbstractSchedulerListener;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import com.streamarr.server.config.KeyframePacketScanScheduler;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePacketScanReason;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.KeyframePositionSource;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.KeyframesUnavailableReason;
import com.streamarr.server.domain.streaming.ProbeContainer;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.ProbeExecutionRequest;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.ProbePriority;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.task.KeyframePacketScanPublication;
import com.streamarr.server.domain.task.KeyframeScanScheduledTasks;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.domain.task.ProbeTaskRequest;
import com.streamarr.server.exceptions.ProbeContractViolationException;
import com.streamarr.server.exceptions.ProbeTimedOutException;
import com.streamarr.server.exceptions.ProbeWorkersBusyException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeFfprobeService;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.BitrateScanRequesters;
import com.streamarr.server.fixtures.LoopbackProbeWorker;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.probe.ProbeTaskRequests;
import com.streamarr.server.services.streaming.KeyframePacketScanner;
import com.streamarr.server.services.streaming.remote.WorkerSessionServer;
import com.streamarr.server.services.streaming.remote.WorkerSessions;
import com.streamarr.server.services.streaming.remote.probe.RemoteFfprobeService;
import com.streamarr.server.support.ExecutionThreads;
import com.streamarr.server.support.StoppedInstanceExecution;
import com.streamarr.transcode.v1.ProbeAttemptResult;
import com.streamarr.transcode.v1.ProbeFailure;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.jooq.DSLContext;
import org.jooq.Record1;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "PROBE_KEYFRAME_PACKET_SCAN_SCHEDULER_THREADS=1")
@Tag("IntegrationTest")
@DisplayName("Keyframe packet scan scheduling")
class SchedulerKeyframePacketScanIT extends AbstractProbeSchedulerIntegrationTest {

  private static final String FAILED_SCANS_METRIC =
      "streamarr.probes.keyframe_packet_scan_failures";
  private static final Duration WORKER_WAIT = Duration.ofSeconds(20);
  private static final ProbeOutcome.Success PACKET_SCAN_REQUIRED =
      success(
          new KeyframeKnowledge.PacketScanRequired(KeyframePacketScanReason.NO_CONTAINER_INDEX));
  private static final KeyframePositions SCANNED_POSITIONS =
      KeyframePositions.builder()
          .streamIndex(0)
          .timeBaseNumerator(1)
          .timeBaseDenominator(90_000)
          .source(KeyframePositionSource.PACKET_SCAN)
          .keyframes(List.of(new KeyframePosition(0, 0)))
          .build();
  private static final KeyframeKnowledge SCANNED = new KeyframeKnowledge.Known(SCANNED_POSITIONS);

  // What a probe of the current version reports for a file without a container index: every
  // playback fact, and no keyframe positions.
  private static final ProbeOutcome.Success UNSCANNED =
      ProbeFixture.completeProbeBuilder(defaultProbeBuilder().build())
          .keyframes(PACKET_SCAN_REQUIRED.keyframes())
          .build();
  // A probe of the unchanged file that requires a packet scan again, beside the scanned positions.
  private static final KeyframeKnowledge KEPT =
      new KeyframeKnowledge.PacketScanRequiredWithKeptPositions(
          KeyframePacketScanReason.NO_CONTAINER_INDEX, SCANNED_POSITIONS);
  private static final KeyframeKnowledge SCANNED_AGAIN =
      new KeyframeKnowledge.Known(
          KeyframePositions.builder()
              .streamIndex(0)
              .timeBaseNumerator(1)
              .timeBaseDenominator(90_000)
              .source(KeyframePositionSource.PACKET_SCAN)
              .keyframes(
                  List.of(new KeyframePosition(0, 0), new KeyframePosition(180_000, 180_000)))
              .build());

  @Autowired private ProbeTaskRequests scheduling;
  @Autowired private MediaFileContainerInfoRepository outcomes;
  @Autowired private ProbeSchedulingProperties probeScheduling;
  @Autowired private DSLContext dsl;
  @Autowired private MediaFileProbeTaskScheduler probeTaskScheduler;
  @Autowired private BitrateScanExecution bitrateScanExecution;
  @Autowired private KeyframePacketScanExecution keyframePacketScanExecution;
  @Autowired private JdbcTemplate jdbcTemplate;

  private final BlockingQueue<ExecutionComplete> scanCompletions = new LinkedBlockingQueue<>();
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final ExecutionThreads scanThreads = new ExecutionThreads();
  private KeyframePacketScanScheduler scanScheduler;

  @Test
  @DisplayName(
      "Should leave further scans pending when the configured scheduler ceiling is reached")
  void shouldLeaveFurtherScansPendingWhenConfiguredSchedulerCeilingIsReached() throws Exception {
    var requests = requestUnchangedFiles(3);
    for (var request : requests) {
      packetScanRequiredProbe().execute(request, ProbePriority.BACKGROUND);
    }

    var started = new LinkedBlockingQueue<ProbeExecutionRequest>();
    var release = new CountDownLatch(1);
    startScanScheduler(
        request -> {
          started.add(request);
          awaitRelease(release);
          return success(SCANNED);
        },
        Clock.systemUTC());

    try {
      assertThat(started.poll(10, TimeUnit.SECONDS)).isNotNull();
      // A poll that finds every scan thread busy tells no listener, so wait out five intervals.
      var fiveIntervals = scanSchedulerPollingInterval().multipliedBy(5);
      assertThat(started.poll(fiveIntervals.toMillis(), TimeUnit.MILLISECONDS))
          .as("No second scan starts within five polling intervals")
          .isNull();
    } finally {
      release.countDown();
    }

    for (var _ : requests) {
      assertThat(scanCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();
    }

    assertThat(requests)
        .allSatisfy(request -> assertThat(storedKeyframes(request)).isEqualTo(SCANNED));
    assertThat(scheduledScans()).isZero();
  }

  @Test
  @DisplayName("Should keep the scan scheduled when the server restarts")
  void shouldKeepTheScanScheduledWhenTheServerRestarts() throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    var probed = new CountDownLatch(1);
    startScheduler(packetScanRequiredProbe(), countingCompletions(probed));
    assertThat(probed.await(30, TimeUnit.SECONDS)).isTrue();
    stopScheduler();
    assertThat(scheduledScans()).as("The probe's publication schedules the scan").isOne();

    startScanScheduler(_ -> success(SCANNED), Clock.systemUTC());

    assertThat(scanCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(storedKeyframes(request)).isEqualTo(SCANNED);
    assertThat(scheduledScans()).isZero();
  }

  @Test
  @DisplayName(
      "Should scan again only the scan whose server instance missed four heartbeats when another"
          + " instance starts")
  void shouldScanAgainOnlyTheScanWhoseServerInstanceMissedFourHeartbeatsWhenAnotherStarts()
      throws Exception {
    var requests = requestUnchangedFiles(2);
    for (var request : requests) {
      packetScanRequiredProbe().execute(request, ProbePriority.BACKGROUND);
    }

    var stopped = requests.getFirst();
    var recent = requests.getLast();
    leftPicked(stopped, MORE_THAN_FOUR_MISSED_HEARTBEATS).leave(jdbcTemplate);
    var stillHeartbeating = leftPicked(recent, FEWER_THAN_FOUR_MISSED_HEARTBEATS);
    stillHeartbeating.leave(jdbcTemplate);

    startScanScheduler(_ -> success(SCANNED), Clock.systemUTC());

    assertThat(scanCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(storedKeyframes(stopped)).isEqualTo(SCANNED);
    assertThat(storedKeyframes(recent)).isEqualTo(PACKET_SCAN_REQUIRED.keyframes());
    assertThat(stillHeartbeating.stillPicked(jdbcTemplate)).isTrue();
  }

  @Test
  @DisplayName(
      "Should run each scan on a virtual thread as the System actor when the scan scheduler starts"
          + " again after a stop")
  void shouldRunEachScanOnAVirtualThreadAsTheSystemActorWhenTheScanSchedulerStartsAgain()
      throws Exception {
    var requests = requestUnchangedFiles(2);
    packetScanRequiredProbe().execute(requests.getFirst(), ProbePriority.BACKGROUND);
    startScanScheduler(_ -> success(SCANNED), Clock.systemUTC());
    assertThat(scanCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();
    scanScheduler.stop();
    packetScanRequiredProbe().execute(requests.getLast(), ProbePriority.BACKGROUND);

    scanScheduler.start();

    assertThat(scanCompletions.poll(30, TimeUnit.SECONDS))
        .as("The scan scheduled while the scheduler was stopped completes")
        .isNotNull();
    assertThat(scanThreads.started()).containsExactly(SYSTEM_WORK, SYSTEM_WORK);
  }

  @Test
  @DisplayName("Should scan the newer outcome again when the source changes during a scan")
  void shouldScanTheNewerOutcomeAgainWhenTheSourceChangesDuringAScan() throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    packetScanRequiredProbe().execute(request, ProbePriority.BACKGROUND);
    var scanning = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var scans = new AtomicInteger();
    KeyframePacketScanner scanner =
        _ -> {
          if (scans.incrementAndGet() == 1) {
            scanning.countDown();
            awaitRelease(release);
          }

          return success(SCANNED);
        };
    startScanScheduler(scanner, Clock.systemUTC());
    assertThat(scanning.await(30, TimeUnit.SECONDS)).isTrue();

    var changed = changeSource(request);
    scheduling.request(changed);
    packetScanRequiredProbe().execute(changed, ProbePriority.BACKGROUND);
    release.countDown();

    assertThat(scanCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(scanCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(scans).hasValue(2);
    assertThat(reader.find(request.mediaFileId()))
        .hasValueSatisfying(stored -> {
          assertThat(stored.snapshot()).isEqualTo(changed.snapshot());
          assertThat(stored.outcome()).isEqualTo(success(SCANNED));
        });
    assertThat(scheduledScans()).isZero();
  }

  @Test
  @DisplayName("Should end the scan without storing positions when the source changes during it")
  void shouldEndTheScanWithoutStoringPositionsWhenTheSourceChangesDuringIt() throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    packetScanRequiredProbe().execute(request, ProbePriority.BACKGROUND);

    startScanScheduler(
        _ -> {
          changeSource(request);
          return success(SCANNED);
        },
        Clock.systemUTC());

    assertThat(scanCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(storedKeyframes(request)).isEqualTo(PACKET_SCAN_REQUIRED.keyframes());
    assertThat(scheduledScans())
        .as("The changed source gets a new probe, which asks for its own scan")
        .isZero();
  }

  @Test
  @DisplayName("Should keep the scan pending for the retry delay when every worker is busy")
  void shouldKeepTheScanPendingForTheRetryDelayWhenEveryWorkerIsBusy() throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    packetScanRequiredProbe().execute(request, ProbePriority.BACKGROUND);
    var clock =
        new MutableClock(
            new AtomicReference<>(Instant.now().truncatedTo(ChronoUnit.SECONDS).plusSeconds(1)));

    startScanScheduler(
        _ -> {
          throw new ProbeWorkersBusyException("All compatible workers are busy");
        },
        clock);

    var deferred = scanCompletions.poll(30, TimeUnit.SECONDS);
    assertThat(deferred).isNotNull();
    assertThat(deferred.getResult()).isEqualTo(ExecutionComplete.Result.OK);
    assertThat(pendingScanExecutionTime())
        .isEqualTo(deferred.getTimeDone().plus(probeScheduling.busyWorkerRetryDelay()));
    assertThat(storedKeyframes(request)).isEqualTo(PACKET_SCAN_REQUIRED.keyframes());
  }

  @Test
  @DisplayName("Should keep probing on every probe thread while a keyframe packet scan runs")
  void shouldKeepProbingOnEveryProbeThreadWhileAKeyframePacketScanRuns() throws Exception {
    var files = createUnchangedFiles(3);
    packetScanRequiredProbe().execute(files.getFirst(), ProbePriority.BACKGROUND);
    var scanning = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    KeyframePacketScanner blockedScanner =
        _ -> {
          scanning.countDown();
          awaitRelease(release);
          return success(SCANNED);
        };
    var probing = new CountDownLatch(2);
    var bothProbing = new CountDownLatch(1);
    var producer =
        new FakeFfprobeService() {
          @Override
          public ProbeOutcome probe(ProbeExecutionRequest request) {
            probing.countDown();
            if (probing.getCount() == 0) {
              bothProbing.countDown();
            }

            awaitRelease(release);
            return super.probe(request);
          }
        };
    producer.answerWith(PACKET_SCAN_REQUIRED);
    var probes = probeExecution.toBuilder().producer(producer).build();
    startScheduler(probes, countingCompletions(new CountDownLatch(0)));
    startScanScheduler(blockedScanner, Clock.systemUTC());
    assertThat(scanning.await(30, TimeUnit.SECONDS)).isTrue();

    files.stream().skip(1).forEach(scheduling::request);

    try {
      assertThat(bothProbing.await(10, TimeUnit.SECONDS))
          .as("Both probes run while the scan holds its slot")
          .isTrue();
    } finally {
      release.countDown();
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("scanFailures")
  @DisplayName("Should store unavailable keyframes and stop scanning when every scan fails")
  void shouldStoreUnavailableKeyframesAndStopScanningWhenEveryScanFails(
      String reason, Supplier<RuntimeException> failure) throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    packetScanRequiredProbe().execute(request, ProbePriority.BACKGROUND);
    var scans = new AtomicInteger();
    startScanScheduler(
        _ -> {
          scans.incrementAndGet();
          throw failure.get();
        },
        Clock.systemUTC());

    for (var attempt = 1; attempt <= 3; attempt++) {
      assertThat(scanCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();
      retryPendingScansNow();
    }

    assertThat(scans).hasValue(3);
    assertThat(storedKeyframes(request))
        .isEqualTo(
            new KeyframeKnowledge.Unavailable(KeyframesUnavailableReason.PACKET_SCAN_FAILED));
    assertThat(scheduledScans()).isZero();
    assertThat(meterRegistry.get(FAILED_SCANS_METRIC).tag("reason", reason).counter().count())
        .isEqualTo(3);
  }

  @Test
  @DisplayName("Should store the pending scan with its failed scans until the scan ends")
  void shouldStoreThePendingScanWithItsFailedScansUntilTheScanEnds() throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    packetScanRequiredProbe().execute(request, ProbePriority.BACKGROUND);
    var requested = pendingScanFailures(request);
    startScanScheduler(
        _ -> {
          throw new ProbeTimedOutException(new TimeoutException());
        },
        Clock.systemUTC());

    var counted = new ArrayList<Optional<Integer>>();
    for (var attempt = 1; attempt <= 3; attempt++) {
      assertThat(scanCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();
      counted.add(pendingScanFailures(request));
      retryPendingScansNow();
    }

    assertThat(requested).contains(0);
    assertThat(counted).containsExactly(Optional.of(1), Optional.of(2), Optional.empty());
  }

  @Test
  @DisplayName(
      "Should give the new inputs three scans of their own when the outcome changes after two"
          + " failed scans")
  void shouldGiveTheNewInputsThreeScansOfTheirOwnWhenTheOutcomeChangesAfterTwoFailedScans()
      throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    packetScanRequiredProbe().execute(request, ProbePriority.BACKGROUND);
    var scans = new AtomicInteger();
    startScanScheduler(
        _ -> {
          scans.incrementAndGet();
          throw new ProbeTimedOutException(new TimeoutException());
        },
        Clock.systemUTC());
    assertThat(scanCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();
    retryPendingScansNow();
    assertThat(scanCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();

    var changed = changeSource(request);
    scheduling.request(changed);
    packetScanRequiredProbe().execute(changed, ProbePriority.BACKGROUND);
    retryPendingScansNow();
    // One completion moves the scan to the new inputs without a scan, and three scans fail.
    for (var completion = 1; completion <= 4; completion++) {
      assertThat(scanCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();
      retryPendingScansNow();
    }

    assertThat(scans).hasValue(5);
    assertThat(storedKeyframes(request))
        .isEqualTo(
            new KeyframeKnowledge.Unavailable(KeyframesUnavailableReason.PACKET_SCAN_FAILED));
    assertThat(pendingScanFailures(request)).isEmpty();
  }

  private static Stream<Arguments> scanFailures() {
    return Stream.of(
        arguments(
            "timed_out",
            (Supplier<RuntimeException>) () -> new ProbeTimedOutException(new TimeoutException())),
        arguments(
            "contract_violation",
            (Supplier<RuntimeException>)
                () ->
                    new ProbeContractViolationException(
                        "Worker probe keyframe decode times do not increase")));
  }

  @Test
  @DisplayName(
      "Should keep rescheduling the scan without counting a failed scan when every worker reply is"
          + " for another probe version")
  void shouldKeepReschedulingTheScanWithoutCountingAFailedScanWhenEveryReplyIsForAnotherVersion()
      throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    packetScanRequiredProbe().execute(request, ProbePriority.BACKGROUND);
    var configuration = serverConfigurationBuilder().build();
    var server = new WorkerSessionServer(configuration);
    try (var sessions =
        WorkerSessions.builder()
            .eventPublisher(new CapturingEventPublisher())
            .configuration(configuration)
            .listener(server)
            .segmentStore(new FakeSegmentStore())
            .meterRegistry(new SimpleMeterRegistry())
            .build()) {
      sessions.start();
      try (var worker =
          LoopbackProbeWorker.builder()
              .sessions(sessions)
              .port(server.port())
              .probeVersion(ProbeVersion.CURRENT)
              .availableSlots(1)
              .backgroundProbeCapacity(1)
              .build()) {
        var remote = new RemoteFfprobeService(sessions, SOURCE_NAMESPACE_ID, tempDir);
        startScanScheduler(remote::scanKeyframePackets, Clock.systemUTC());

        for (var attempt = 1; attempt <= 3; attempt++) {
          if (attempt > 1) {
            retryPendingScansNow();
          }

          var dispatched = worker.nextResponse(WORKER_WAIT).getStartProbe().getRequest();
          worker.report(
              ProbeAttemptResult.newBuilder()
                  .setProbeAttemptId(dispatched.getProbeAttemptId())
                  .setProbeVersion(dispatched.getProbeVersion() + 1)
                  .setFailure(ProbeFailure.PROBE_FAILURE_INVALID_MEDIA)
                  .build());

          var completion = scanCompletions.poll(30, TimeUnit.SECONDS);
          assertThat(completion).isNotNull();
          assertThat(completion.getResult()).isEqualTo(ExecutionComplete.Result.FAILED);
        }

        assertThat(storedKeyframes(request)).isEqualTo(PACKET_SCAN_REQUIRED.keyframes());
        assertThat(scheduledScans())
            .as("A reply for another probe version retries until the deployment is fixed")
            .isOne();
        assertThat(meterRegistry.find(FAILED_SCANS_METRIC).counters()).isEmpty();
      }
    }
  }

  @Test
  @DisplayName(
      "Should scan a source again when it returns unchanged after its scan found it missing")
  void shouldScanASourceAgainWhenItReturnsUnchangedAfterItsScanFoundItMissing() throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    packetScanRequiredProbe().execute(request, ProbePriority.BACKGROUND);
    var source = FilepathCodec.decode(request.filepathUri());
    var away = Files.move(source, source.resolveSibling(source.getFileName() + ".away"));
    startScanScheduler(_ -> success(SCANNED), Clock.systemUTC());
    assertThat(scanCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(storedKeyframes(request)).isEqualTo(PACKET_SCAN_REQUIRED.keyframes());

    Files.move(away, source);
    probeTaskScheduler.schedule(request.mediaFileId());

    assertThat(scanCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(storedKeyframes(request)).isEqualTo(SCANNED);
  }

  @Test
  @DisplayName("Should store no outcome when the packet scan the outcome needs cannot be requested")
  void shouldStoreNoOutcomeWhenThePacketScanTheOutcomeNeedsCannotBeRequested() throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    var probe =
        packetScanRequiredProbe().toBuilder()
            .packetScans(_ -> {
              throw new IllegalStateException("The scan table is unavailable");
            })
            .bitrateScans(BitrateScanRequesters.none())
            .build();

    assertThatIllegalStateException()
        .isThrownBy(() -> probe.execute(request, ProbePriority.BACKGROUND));

    assertThat(reader.find(request.mediaFileId())).isEmpty();
    assertThat(outcomes.findKeyframeKnowledge(request.mediaFileId())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep the scanned positions and schedule a new scan when the unchanged file is probed"
          + " again")
  void shouldKeepScannedPositionsAndScheduleNewScanWhenUnchangedFileIsProbedAgain()
      throws Exception {
    var request = requestFileScannedAt(ProbeVersion.CURRENT - 1);

    unscannedProbe().execute(request, ProbePriority.BACKGROUND);

    assertThat(reader.find(request.mediaFileId()))
        .hasValueSatisfying(stored -> {
          assertThat(stored.probeVersion()).isEqualTo(ProbeVersion.CURRENT);
          assertThat(stored.outcome())
              .isInstanceOfSatisfying(
                  ProbeOutcome.Success.class,
                  success -> assertThat(success.keyframes()).isEqualTo(KEPT));
        });
    assertThat(scheduledScans()).isOne();
  }

  @Test
  @DisplayName("Should replace the kept positions when the new scan publishes")
  void shouldReplaceKeptPositionsWhenNewScanPublishes() throws Exception {
    var request = requestFileScannedAt(ProbeVersion.CURRENT - 1);
    unscannedProbe().execute(request, ProbePriority.BACKGROUND);
    var scans = new AtomicInteger();

    startScanScheduler(
        _ -> {
          scans.incrementAndGet();
          return success(SCANNED_AGAIN);
        },
        Clock.systemUTC());

    assertThat(scanCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(scans).as("Kept positions do not stand in for the new scan").hasValue(1);
    assertThat(storedKeyframes(request)).isEqualTo(SCANNED_AGAIN);
    assertThat(scheduledScans()).isZero();
  }

  @Test
  @DisplayName("Should drop the scanned positions at once when the file changes")
  void shouldDropScannedPositionsAtOnceWhenFileChanges() throws Exception {
    var request = requestFileScannedAt(ProbeVersion.CURRENT - 1);

    var changed = changeSource(request);
    scheduling.request(changed);

    assertThat(outcomes.findKeyframeKnowledge(request.mediaFileId())).isEmpty();
    unscannedProbe().execute(changed, ProbePriority.BACKGROUND);
    assertThat(storedKeyframes(request)).isEqualTo(UNSCANNED.keyframes());
    assertThat(scheduledScans()).isOne();
  }

  @Test
  @DisplayName(
      "Should drop the scanned positions when the unchanged file is probed again across the"
          + " keyframe timeline's first version")
  void shouldDropScannedPositionsWhenUnchangedFileIsProbedAgainAcrossKeyframeTimelinesFirstVersion()
      throws Exception {
    var request = requestFileScannedAt(ProbeVersion.FIRST_ON_CURRENT_KEYFRAME_TIMELINE - 1);

    unscannedProbe().execute(request, ProbePriority.BACKGROUND);

    assertThat(storedKeyframes(request)).isEqualTo(UNSCANNED.keyframes());
    assertThat(scheduledScans()).isOne();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("scanFailures")
  @DisplayName(
      "Should store the kept positions as known keyframes and stop scanning when every new scan"
          + " fails")
  void shouldStoreKeptPositionsAsKnownKeyframesAndStopScanningWhenEveryNewScanFails(
      String reason, Supplier<RuntimeException> failure) throws Exception {
    var request = requestFileScannedAt(ProbeVersion.CURRENT - 1);
    unscannedProbe().execute(request, ProbePriority.BACKGROUND);
    var scans = new AtomicInteger();
    startScanScheduler(
        _ -> {
          scans.incrementAndGet();
          throw failure.get();
        },
        Clock.systemUTC());

    for (var attempt = 1; attempt <= 3; attempt++) {
      assertThat(scanCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();
      retryPendingScansNow();
    }

    assertThat(scans).hasValue(3);
    assertThat(storedKeyframes(request)).isEqualTo(SCANNED);
    assertThat(scheduledScans()).isZero();
    assertThat(meterRegistry.get(FAILED_SCANS_METRIC).tag("reason", reason).counter().count())
        .isEqualTo(3);
  }

  // Bytes that an earlier scan read to the end and that no longer decode have changed under an
  // unchanged size and modified time, so the kept positions go and playback encodes.
  @Test
  @DisplayName("Should drop the kept positions when the new scan ends in a media error")
  void shouldDropKeptPositionsWhenNewScanEndsInMediaError() throws Exception {
    var request = requestFileScannedAt(ProbeVersion.CURRENT - 1);
    unscannedProbe().execute(request, ProbePriority.BACKGROUND);
    var scans = new AtomicInteger();
    startScanScheduler(
        _ -> {
          scans.incrementAndGet();
          return new ProbeOutcome.Failure(ProbeError.INVALID_MEDIA);
        },
        Clock.systemUTC());

    assertThat(scanCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(scans).hasValue(1);
    assertThat(storedKeyframes(request))
        .isEqualTo(
            new KeyframeKnowledge.Unavailable(KeyframesUnavailableReason.PACKET_SCAN_MEDIA_ERROR));
    assertThat(scheduledScans()).isZero();
  }

  // A file whose stored outcome of the given probe version holds positions that its packet scan
  // read, with a request for the current version, as a scan after an upgrade makes it.
  private ProbeTaskRequest requestFileScannedAt(int probeVersion) throws IOException {
    var request = createUnchangedFiles(1).getFirst();
    assertThat(
            outcomes.publish(
                ProbePublication.builder()
                    .mediaFileId(request.mediaFileId())
                    .snapshot(request.snapshot())
                    .probeVersion(probeVersion)
                    .outcome(UNSCANNED)
                    .build()))
        .isTrue();
    assertThat(
            outcomes.publishKeyframePacketScan(
                KeyframePacketScanPublication.builder()
                    .mediaFileId(request.mediaFileId())
                    .snapshot(request.snapshot())
                    .probeVersion(probeVersion)
                    .keyframes(SCANNED)
                    .build()))
        .isTrue();
    scheduling.request(request);
    return request;
  }

  private ProbeExecution unscannedProbe() {
    var producer = new FakeFfprobeService();
    producer.answerWith(UNSCANNED);
    return probeExecution.toBuilder().producer(producer).build();
  }

  private ProbeExecution packetScanRequiredProbe() {
    var producer = new FakeFfprobeService();
    producer.answerWith(PACKET_SCAN_REQUIRED);
    return probeExecution.toBuilder().producer(producer).build();
  }

  private void startScanScheduler(KeyframePacketScanner scanner, Clock clock) {
    var execution =
        keyframePacketScanExecution.toBuilder()
            .scanner(scanner)
            .meterRegistry(meterRegistry)
            .build();
    scanScheduler =
        scanSchedulerBuilder()
            .execution(execution)
            .bitrateScanExecution(bitrateScanExecution)
            .meterRegistry(meterRegistry)
            .clock(clock)
            .listeners(List.of(recordingScanCompletions(), scanThreads))
            .build();
    scanScheduler.start();
  }

  @AfterEach
  void stopScanScheduler() {
    if (scanScheduler != null) {
      scanScheduler.stop();
    }
  }

  private AbstractSchedulerListener recordingScanCompletions() {
    return new AbstractSchedulerListener() {
      @Override
      public void onExecutionComplete(ExecutionComplete executionComplete) {
        if (executionComplete
            .getExecution()
            .taskInstance
            .getTaskName()
            .equals(KeyframeScanScheduledTasks.KEYFRAME_PACKET_SCAN_TASK_NAME)) {
          scanCompletions.add(executionComplete);
        }
      }
    };
  }

  private static StoppedInstanceExecution leftPicked(ProbeTaskRequest request, Duration ago) {
    return StoppedInstanceExecution.builder()
        .table(KeyframeScanScheduledTasks.TABLE_NAME)
        .instance(
            TaskInstanceId.of(
                KeyframeScanScheduledTasks.KEYFRAME_PACKET_SCAN_TASK_NAME,
                request.mediaFileId().toString()))
        .lastHeartbeatAgo(ago)
        .build();
  }

  private KeyframeKnowledge storedKeyframes(ProbeTaskRequest request) {
    return outcomes.findKeyframeKnowledge(request.mediaFileId()).orElseThrow();
  }

  private Optional<Integer> pendingScanFailures(ProbeTaskRequest request) {
    var pending = MEDIA_FILE_KEYFRAME_PACKET_SCAN_TASK_REQUEST;
    return dsl.select(pending.FAILED_SCANS)
        .from(pending)
        .where(pending.MEDIA_FILE_ID.eq(request.mediaFileId()))
        .fetchOptional(Record1::value1);
  }

  private int scheduledScans() {
    return dsl.fetchCount(
        DSL.table(KeyframeScanScheduledTasks.TABLE_NAME),
        DSL.field("task_name", String.class)
            .eq(KeyframeScanScheduledTasks.KEYFRAME_PACKET_SCAN_TASK_NAME));
  }

  // Stands in for the retry delay elapsing.
  private void retryPendingScansNow() {
    dsl.update(DSL.table(KeyframeScanScheduledTasks.TABLE_NAME))
        .set(DSL.field("execution_time", Instant.class), Instant.now())
        .where(DSL.field("picked", Boolean.class).isFalse())
        .execute();
  }

  private Instant pendingScanExecutionTime() {
    return dsl.select(DSL.field("execution_time", Instant.class))
        .from(DSL.table(KeyframeScanScheduledTasks.TABLE_NAME))
        .where(
            DSL.field("task_name", String.class)
                .eq(KeyframeScanScheduledTasks.KEYFRAME_PACKET_SCAN_TASK_NAME))
        .and(DSL.field("picked", Boolean.class).isFalse())
        .and(DSL.coalesce(DSL.field("consecutive_failures", Integer.class), 0).eq(0))
        .fetchSingle()
        .value1();
  }

  private static ProbeTaskRequest changeSource(ProbeTaskRequest request) {
    try {
      var path = FilepathCodec.decode(request.filepathUri());
      Files.write(path, new byte[] {9}, StandardOpenOption.APPEND);
      var attributes = Files.readAttributes(path, BasicFileAttributes.class);
      return request.toBuilder()
          .snapshot(
              new SourceFileSnapshot(attributes.size(), attributes.lastModifiedTime().toInstant()))
          .build();
    } catch (IOException exception) {
      throw new UncheckedIOException(exception);
    }
  }

  private static void awaitRelease(CountDownLatch release) {
    try {
      assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(exception);
    }
  }

  private static ProbeOutcome.Success success(KeyframeKnowledge keyframes) {
    return new ProbeOutcome.Success(
        ProbeContainer.builder().build(),
        List.of(StreamInfo.builder().codecType("video").build()),
        keyframes);
  }
}
