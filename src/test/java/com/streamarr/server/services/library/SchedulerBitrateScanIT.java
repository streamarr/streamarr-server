package com.streamarr.server.services.library;

import static com.streamarr.server.domain.streaming.StreamMeasurements.CURRENT_VERSION;
import static com.streamarr.server.fixtures.BitrateScanChunkFixture.repeated;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.serverConfigurationBuilder;
import static com.streamarr.server.jooq.generated.tables.MediaFileBitrateScanChunk.MEDIA_FILE_BITRATE_SCAN_CHUNK;
import static com.streamarr.server.jooq.generated.tables.MediaFileContainerInfo.MEDIA_FILE_CONTAINER_INFO;
import static com.streamarr.server.jooq.generated.tables.MediaFileFlacMeasurement.MEDIA_FILE_FLAC_MEASUREMENT;
import static com.streamarr.server.jooq.generated.tables.MediaFileKeyframePositions.MEDIA_FILE_KEYFRAME_POSITIONS;
import static com.streamarr.server.jooq.generated.tables.MediaFileStreamMeasurement.MEDIA_FILE_STREAM_MEASUREMENT;
import static com.streamarr.server.support.PostgresLockTestSupport.awaitBlockedBackendPidRunning;
import static com.streamarr.server.support.PostgresLockTestSupport.backendPid;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.github.kagkarlsson.scheduler.event.AbstractSchedulerListener;
import com.github.kagkarlsson.scheduler.serializer.Serializer;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.schedule.Schedule;
import com.streamarr.server.config.FlacMeasurementBackfillScheduler;
import com.streamarr.server.config.KeyframePacketScanScheduler;
import com.streamarr.server.config.ProbeSchedulingConfiguration;
import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.BitrateScanChunkOutcome;
import com.streamarr.server.domain.streaming.BitrateScanChunkRequest;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.ChosenVideoStream;
import com.streamarr.server.domain.streaming.FlacMeasurement;
import com.streamarr.server.domain.streaming.FlacOutput;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePacketScanReason;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.KeyframePositionSource;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.MeasuredChunkStream;
import com.streamarr.server.domain.streaming.MeasuredStream;
import com.streamarr.server.domain.streaming.ProbeContainer;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.ProbePriority;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamMeasurementSource;
import com.streamarr.server.domain.streaming.WrittenSamples;
import com.streamarr.server.domain.task.BitrateScanKey;
import com.streamarr.server.domain.task.BitrateScanTaskRequest;
import com.streamarr.server.domain.task.KeyframeScanScheduledTasks;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.domain.task.ProbeTaskRequest;
import com.streamarr.server.exceptions.ProbeContractViolationException;
import com.streamarr.server.exceptions.ProbeExecutionException;
import com.streamarr.server.exceptions.ProbeTimedOutException;
import com.streamarr.server.exceptions.ProbeWorkersBusyException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeFfprobeService;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.BitrateScanChunkFixture;
import com.streamarr.server.fixtures.LoopbackProbeWorker;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.repositories.media.BitrateScanRepository;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.services.audit.SystemWork;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.streaming.BitrateScanner;
import com.streamarr.server.services.streaming.HlsPlaylistService;
import com.streamarr.server.services.streaming.ProbeCapacity;
import com.streamarr.server.services.streaming.remote.RemoteFfprobeService;
import com.streamarr.server.services.streaming.remote.WorkerSessionServer;
import com.streamarr.server.support.ConstraintViolations;
import com.streamarr.server.support.PostgresUuidOrder;
import com.streamarr.transcode.v1.BitrateScanChunkResult;
import com.streamarr.transcode.v1.BitrateScanChunkStream;
import com.streamarr.transcode.v1.BitrateScanChunkStreams;
import com.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.v1.ProbeAttemptResult;
import com.streamarr.transcode.v1.ProbeRequest;
import com.streamarr.transcode.v1.StreamMeasurementIntervals;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.sql.DataSource;
import lombok.NonNull;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@TestPropertySource(properties = "PROBE_KEYFRAME_PACKET_SCAN_SCHEDULER_THREADS=1")
@Tag("IntegrationTest")
@DisplayName("Bitrate scan scheduling")
class SchedulerBitrateScanIT extends AbstractProbeSchedulerIntegrationTest {

  private static final String CHUNK_FAILURES_METRIC =
      "streamarr.probes.bitrate_scan_chunk_failures";
  private static final String FINISHED_SCANS_METRIC = "streamarr.probes.bitrate_scans_finished";
  private static final int VIDEO = 0;
  private static final int AUDIO = 1;
  private static final long TICKS_PER_KEYFRAME = 90_000;
  // One chunk holds at most 4,096 keyframe intervals, so these keyframes need two chunks.
  private static final int KEYFRAME_COUNT = 4_100;
  private static final long VIDEO_BYTES_PER_INTERVAL = 1_000;
  private static final long AUDIO_BYTES_PER_INTERVAL = 100;

  @Autowired private FlacMeasurementBackfill backfill;
  @Autowired private FlacMeasurementBackfillScheduler configuredBackfill;
  @Autowired private DataSource dataSource;
  private final BlockingQueue<PageCompletion> pageCompletions = new LinkedBlockingQueue<>();
  private Instant nextPoll = Instant.now().truncatedTo(ChronoUnit.SECONDS).plusSeconds(60);
  @Autowired private BitrateScanRepository bitrateScans;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private BitrateScanRequester bitrateScanRequester;
  @Autowired private MediaFileContainerInfoRepository outcomes;
  @Autowired private KeyframePacketScanExecution keyframePacketScanExecution;
  @Autowired private ProbeSchedulingProperties probeScheduling;
  @Autowired private DSLContext dsl;
  @Autowired private Serializer taskDataSerializer;
  @Autowired private HlsPlaylistService playlists;

  private final BlockingQueue<ExecutionComplete> chunkCompletions = new LinkedBlockingQueue<>();
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private KeyframePacketScanScheduler scanScheduler;

  @AfterEach
  void stopScanScheduler() {
    if (scanScheduler != null) {
      scanScheduler.stop();
    }
  }

  @ParameterizedTest(name = "chosen video bitrate={0}")
  @MethodSource("requestPriorities")
  @DisplayName(
      "Should request the scan at the priority of the chosen video's probed bitrate when a probe"
          + " stores an outcome that needs a scan")
  void shouldRequestTheScanAtThePriorityOfTheChosenVideosProbedBitrate(
      OptionalLong videoBitrate, int priority) throws Exception {
    var request = requestUnchangedFiles(1).getFirst();

    probe(copyableOutcome(videoBitrate)).execute(request, ProbePriority.BACKGROUND);

    assertThat(scheduledScanPriorities()).containsExactly(priority);
  }

  private static Stream<Arguments> requestPriorities() {
    return Stream.of(
        arguments(OptionalLong.of(8_000_000), 20), arguments(OptionalLong.empty(), 30));
  }

  @Test
  @DisplayName("Should report each waiting bitrate scan when scans wait in the scan table")
  void shouldReportEachWaitingBitrateScanWhenScansWaitInTheScanTable() throws Exception {
    var waiting = new SimpleMeterRegistry();
    new ProbeSchedulingConfiguration().bitrateScansWaitingMeter(dsl).bindTo(waiting);
    var files = requestUnchangedFiles(3);

    probe(copyableOutcome(OptionalLong.empty())).execute(files.get(0), ProbePriority.BACKGROUND);
    probe(copyableOutcome(OptionalLong.empty())).execute(files.get(1), ProbePriority.BACKGROUND);
    probe(packetScanRequired()).execute(files.get(2), ProbePriority.BACKGROUND);

    assertThat(waiting.get("streamarr.probes.bitrate_scans_waiting").gauge().value()).isEqualTo(2);
  }

  @Test
  @DisplayName("Should request no scan when the probe stores an outcome without a copyable video")
  void shouldRequestNoScanWhenTheProbeStoresAnOutcomeWithoutACopyableVideo() throws Exception {
    var request = requestUnchangedFiles(1).getFirst();

    probe(withVideoCodec(copyableOutcome(OptionalLong.empty()), "mpeg2video"))
        .execute(request, ProbePriority.BACKGROUND);

    assertThat(scheduledScanPriorities()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should measure every stream across two chunks when the file has more keyframe intervals"
          + " than one chunk holds")
  void shouldMeasureEveryStreamAcrossTwoChunksWhenTheFileHasMoreIntervalsThanOneChunkHolds()
      throws Exception {
    var request = probedCopyableFile();
    var chunks = new CopyOnWriteArrayList<BitrateScanChunkRequest>();

    startScanScheduler(
        chunk -> {
          chunks.add(chunk);
          return measured(chunk);
        },
        Clock.systemUTC());
    awaitChunkCompletions(2);

    assertThat(chunks)
        .extracting(
            chunk -> chunk.keyframes().size(),
            BitrateScanChunkRequest::firstChunk,
            BitrateScanChunkRequest::end)
        .containsExactly(
            tuple(4_096, true, Optional.of(keyframe(4_096))), tuple(4, false, Optional.empty()));
    assertThat(chunks.getFirst().measuredStreamIndexes()).containsExactly(VIDEO, AUDIO);
    assertThat(outcomes.findStreamMeasurements(request.mediaFileId()))
        .hasValueSatisfying(
            measurements -> {
              assertThat(measurements.source()).isEqualTo(StreamMeasurementSource.BITRATE_SCAN);
              assertThat(measurements.streams())
                  .containsExactly(
                      expectedStream(VIDEO, VIDEO_BYTES_PER_INTERVAL),
                      expectedStream(AUDIO, AUDIO_BYTES_PER_INTERVAL));
            });
    assertThat(storedChunks(request)).as("The published measurement replaces its chunks").isZero();
    assertThat(scheduledScanPriorities()).isEmpty();
    assertThat(
            meterRegistry.get(FINISHED_SCANS_METRIC).tag("outcome", "measured").counter().count())
        .isOne();
  }

  @Test
  @DisplayName(
      "Should replace the unmeasured copy cost when the final Matroska scan chunk publishes")
  void shouldReplaceTheUnmeasuredCopyCostWhenTheFinalMatroskaScanChunkPublishes() throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    var source = copyableOutcome(OptionalLong.of(8_000_000));
    var outcome =
        ProbeOutcome.Success.builder()
            .container(source.container())
            .streams(source.streams())
            .keyframes(source.keyframes())
            .chosenVideoStream(
                Optional.of(
                    new ChosenVideoStream(
                        VIDEO, VideoPlaybackFactsFixture.declaredRateRule(new Fraction(24, 1)))))
            .build();
    probe(outcome).execute(request, ProbePriority.BACKGROUND);
    assertThat(copyPlaylist(request)).contains("AVERAGE-BANDWIDTH=8000000,");

    startScanScheduler(SchedulerBitrateScanIT::measured, Clock.systemUTC());
    awaitChunkCompletions(2);

    // 4,100,000 payload bytes, 4,100 sample entries and 684 fragment headers over 4,100 s.
    assertThat(copyPlaylist(request)).contains("AVERAGE-BANDWIDTH=8257,");
  }

  private String copyPlaylist(ProbeTaskRequest request) {
    var persisted = reader.find(request.mediaFileId()).orElseThrow();
    assertThat(persisted.outcome()).isInstanceOf(ProbeOutcome.Success.class);
    var probe = ((ProbeOutcome.Success) persisted.outcome()).mediaProbe();
    var session =
        StreamSessionFixture.defaultSessionBuilder()
            .mediaFileId(request.mediaFileId())
            .mediaProbe(probe)
            .transcodeDecision(
                StreamSessionFixture.remuxDecisionBuilder()
                    .videoSource(probe.videoPlaybackFacts())
                    .audioDecision(AudioDecision.none())
                    .build())
            .build();
    return playlists.generateMultivariantPlaylist(session, "test-token");
  }

  @Test
  @DisplayName("Should run only the missing chunk when the scan scheduler restarts between chunks")
  void shouldRunOnlyTheMissingChunkWhenTheScanSchedulerRestartsBetweenChunks() throws Exception {
    var request = probedCopyableFile();
    startScanScheduler(
        chunk -> {
          if (!chunk.firstChunk()) {
            throw new ProbeWorkersBusyException("All compatible workers are busy");
          }

          return measured(chunk);
        },
        Clock.systemUTC());
    awaitChunkCompletions(2);
    scanScheduler.stop();
    assertThat(storedChunks(request)).isOne();

    var chunks = new CopyOnWriteArrayList<BitrateScanChunkRequest>();
    retryPendingScansNow();
    startScanScheduler(
        chunk -> {
          chunks.add(chunk);
          return measured(chunk);
        },
        Clock.systemUTC());
    awaitChunkCompletions(1);

    assertThat(chunks)
        .singleElement()
        .satisfies(
            chunk -> {
              assertThat(chunk.keyframes().getFirst()).isEqualTo(keyframe(4_096));
              assertThat(chunk.firstChunk()).isFalse();
            });
    assertThat(outcomes.findStreamMeasurements(request.mediaFileId())).isPresent();
  }

  @Test
  @DisplayName(
      "Should delete the stored chunks and end the scan when the source changes during a chunk")
  void shouldDeleteTheStoredChunksAndEndTheScanWhenTheSourceChangesDuringAChunk() throws Exception {
    var request = probedCopyableFile();
    startScanScheduler(
        chunk -> {
          if (!chunk.firstChunk()) {
            changeSource(request);
          }

          return measured(chunk);
        },
        Clock.systemUTC());
    awaitChunkCompletions(2);

    assertThat(storedChunks(request)).isZero();
    assertThat(outcomes.findStreamMeasurements(request.mediaFileId())).isEmpty();
    assertThat(scheduledScanPriorities())
        .as("The changed source gets a new probe, which asks for its own scan")
        .isEmpty();
  }

  @Test
  @DisplayName("Should scan the new keyframe positions when a probe stores them during a chunk")
  void shouldScanTheNewKeyframePositionsWhenAProbeStoresThemDuringAChunk() throws Exception {
    var request = probedCopyableFile();
    var chunks = new CopyOnWriteArrayList<BitrateScanChunkRequest>();
    startScanScheduler(
        chunk -> {
          if (chunks.isEmpty()) {
            storeOutcome(request, copyableOutcome(OptionalLong.empty(), KEYFRAME_COUNT - 1));
          }

          chunks.add(chunk);
          return measured(chunk);
        },
        Clock.systemUTC());
    awaitChunkCompletions(3);

    assertThat(chunks)
        .extracting(chunk -> chunk.keyframes().size())
        .containsExactly(4_096, 4_096, 3);
    assertThat(outcomes.findStreamMeasurements(request.mediaFileId()))
        .hasValueSatisfying(
            measurements ->
                assertThat(
                        measurements.streams().getFirst().keyframeIntervalBytes().intervalCount())
                    .isEqualTo(KEYFRAME_COUNT - 1));
    assertThat(scheduledScanPriorities()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should delete the stored chunks and end the scan when the stored outcome stops needing it"
          + " during a chunk")
  void shouldDeleteTheStoredChunksAndEndTheScanWhenTheOutcomeStopsNeedingItDuringAChunk()
      throws Exception {
    var request = probedCopyableFile();
    startScanScheduler(
        chunk -> {
          storeOutcome(
              request, withVideoCodec(copyableOutcome(OptionalLong.empty()), "mpeg2video"));
          return measured(chunk);
        },
        Clock.systemUTC());
    awaitChunkCompletions(1);

    assertThat(storedChunks(request)).isZero();
    assertThat(scheduledScanPriorities()).isEmpty();
    assertThat(outcomes.findStreamMeasurements(request.mediaFileId())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should mark the measurement unavailable after three scans whose chunks measure different"
          + " streams")
  void shouldMarkTheMeasurementUnavailableAfterThreeScansWhoseChunksMeasureDifferentStreams()
      throws Exception {
    var request = probedCopyableFile();
    startScanScheduler(
        chunk -> {
          if (chunk.firstChunk()) {
            return measured(chunk);
          }

          return measuredWithoutAudio(chunk);
        },
        Clock.systemUTC());

    for (var scan = 1; scan <= 3; scan++) {
      awaitChunkCompletions(2);
      assertThat(storedChunks(request)).as("A rejected assembly starts over").isZero();
      retryPendingScansNow();
    }

    assertThat(storedMeasurementStatus(request)).isEqualTo("UNAVAILABLE FAILED_ATTEMPTS");
    assertThat(scheduledScanPriorities()).isEmpty();
    assertThat(meterRegistry.get(CHUNK_FAILURES_METRIC).tag("reason", "assembly").counter().count())
        .isEqualTo(3);
  }

  @Test
  @DisplayName(
      "Should count only the next chunk's own failures when the server stops after storing the"
          + " chunk whose attempts failed")
  void shouldCountOnlyTheNextChunksOwnFailuresWhenTheServerStopsAfterStoringTheFailedChunk()
      throws Exception {
    var request = probedCopyableFile();
    startScanScheduler(
        chunk -> {
          if (!chunk.firstChunk()) {
            throw new ProbeWorkersBusyException("All compatible workers are busy");
          }

          return measured(chunk);
        },
        Clock.systemUTC());
    awaitChunkCompletions(2);
    scanScheduler.stop();
    // Two failed attempts of the first chunk, as a server that stopped after storing the chunk and
    // before completing its execution leaves them.
    replacePendingScan(
        pending -> pending.toBuilder().failedAttempts(2).failedKeyframeInterval(0).build());

    retryPendingScansNow();
    startScanScheduler(
        _ -> {
          throw new ProbeTimedOutException(new TimeoutException());
        },
        Clock.systemUTC());
    awaitChunkCompletions(1);

    assertThat(storedChunks(request)).isOne();
    assertThat(pendingScan().failedAttempts()).isOne();
  }

  @Test
  @DisplayName(
      "Should keep the scan pending for the retry delay without a failure when every worker is"
          + " busy")
  void shouldKeepTheScanPendingForTheRetryDelayWhenEveryWorkerIsBusy() throws Exception {
    var request = probedCopyableFile();
    var clock =
        new MutableClock(
            new AtomicReference<>(Instant.now().truncatedTo(ChronoUnit.SECONDS).plusSeconds(1)));

    startScanScheduler(
        _ -> {
          throw new ProbeWorkersBusyException("All compatible workers are busy");
        },
        clock);

    var deferred = chunkCompletions.poll(30, TimeUnit.SECONDS);
    assertThat(deferred).isNotNull();
    assertThat(deferred.getResult()).isEqualTo(ExecutionComplete.Result.OK);
    assertThat(pendingScan().executionTime())
        .isEqualTo(deferred.getTimeDone().plus(probeScheduling.busyWorkerRetryDelay()));
    assertThat(pendingScan().failedAttempts()).isZero();
    assertThat(storedChunks(request)).isZero();
  }

  @Test
  @DisplayName(
      "Should retry the chunk without counting an attempt when the chunk fails transiently")
  void shouldRetryTheChunkWithoutCountingAnAttemptWhenTheChunkFailsTransiently() throws Exception {
    var request = probedCopyableFile();
    var calls = new CopyOnWriteArrayList<BitrateScanChunkRequest>();
    startScanScheduler(
        chunk -> {
          calls.add(chunk);
          if (calls.size() == 1) {
            throw new ProbeExecutionException(
                ItemFailureReason.SOURCE_INACCESSIBLE, "The worker disconnected");
          }

          return measured(chunk);
        },
        Clock.systemUTC());

    var failed = chunkCompletions.poll(30, TimeUnit.SECONDS);
    assertThat(failed).isNotNull();
    assertThat(failed.getResult()).isEqualTo(ExecutionComplete.Result.FAILED);
    assertThat(pendingScan().failedAttempts()).isZero();
    retryPendingScansNow();
    awaitChunkCompletions(2);

    assertThat(outcomes.findStreamMeasurements(request.mediaFileId())).isPresent();
    assertThat(meterRegistry.find(CHUNK_FAILURES_METRIC).counters()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should retry only the unfinished chunk on another worker when its worker disconnects")
  void shouldRetryOnlyTheUnfinishedChunkOnAnotherWorkerWhenItsWorkerDisconnects() throws Exception {
    var request = probedCopyableFile();
    try (var server = scanServer()) {
      server.start();
      try (var firstWorker = scanWorker(server.port())) {
        var scanner = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, tempDir);
        startScanScheduler(scanner::scanBitrateScanChunk, Clock.systemUTC());
        try {
          replyWithMeasurement(
              firstWorker, firstWorker.nextResponse().getStartProbe().getRequest());
          awaitChunkCompletions(1);
          assertThat(storedChunks(request)).isOne();
          var unfinished = firstWorker.nextResponse().getStartProbe().getRequest();

          firstWorker.disconnect();

          var failed = chunkCompletions.poll(30, TimeUnit.SECONDS);
          assertThat(failed).isNotNull();
          assertThat(failed.getResult()).isEqualTo(ExecutionComplete.Result.FAILED);
          assertThat(storedChunks(request)).isOne();
          assertThat(pendingScan().failedAttempts()).isZero();
          try (var replacement = scanWorker(server.port())) {
            retryPendingScansNow();
            var retried = replacement.nextResponse().getStartProbe().getRequest();
            assertThat(retried.getBitrateScanChunk()).isEqualTo(unfinished.getBitrateScanChunk());
            assertThat(retried.getBitrateScanChunk().getPresentationTimeDeltasCount()).isEqualTo(4);
            assertThat(retried.getProbeAttemptId()).isNotEqualTo(unfinished.getProbeAttemptId());

            replyWithMeasurement(replacement, retried);
            awaitChunkCompletions(1);

            assertThat(outcomes.findStreamMeasurements(request.mediaFileId()))
                .hasValueSatisfying(
                    measurements ->
                        assertThat(measurements.streams())
                            .containsExactly(
                                expectedStream(VIDEO, VIDEO_BYTES_PER_INTERVAL),
                                expectedStream(AUDIO, AUDIO_BYTES_PER_INTERVAL)));
            assertThat(scheduledScanPriorities()).isEmpty();
            assertThat(storedChunks(request)).isZero();
          }
        } finally {
          scanScheduler.stop();
        }
      }
    }
  }

  private WorkerSessionServer scanServer() {
    return WorkerSessionServer.builder()
        .eventPublisher(new CapturingEventPublisher())
        .configuration(serverConfigurationBuilder().build())
        .segmentStore(new FakeSegmentStore())
        .meterRegistry(meterRegistry)
        .build();
  }

  private static LoopbackProbeWorker scanWorker(int port) throws Exception {
    return LoopbackProbeWorker.builder()
        .port(port)
        .workerId(UUID.randomUUID())
        .probeVersion(ProbeVersion.CURRENT)
        .measurementVersion(CURRENT_VERSION)
        .availableSlots(1)
        .backgroundProbeCapacity(1)
        .build();
  }

  private static void replyWithMeasurement(LoopbackProbeWorker worker, ProbeRequest request) {
    var chunk = request.getBitrateScanChunk();
    var intervals = chunk.getPresentationTimeDeltasCount();
    var first = chunk.getPresentationTimeDeltas(0);
    var end =
        chunk.getPresentationTimeDeltasList().stream().mapToLong(Long::longValue).sum()
            + TICKS_PER_KEYFRAME;
    var streams = BitrateScanChunkStreams.newBuilder();
    var report = ProbeAttemptReport.newBuilder();
    for (var index : chunk.getMeasuredStreamIndexesList()) {
      var bytes = bytesPerInterval(index);
      report.addStreamMeasurementIntervals(
          StreamMeasurementIntervals.newBuilder()
              .setStreamIndex(index)
              .addAllKeyframeIntervalBytes(Collections.nCopies(intervals, (int) bytes))
              .addAllKeyframeIntervalPacketCounts(Collections.nCopies(intervals, 1)));
      streams.addStreams(
          BitrateScanChunkStream.newBuilder()
              .setStreamIndex(index)
              .setMeasuredBytes(bytes * intervals)
              .setPacketCount(intervals)
              .setTimeBaseNumerator(1)
              .setTimeBaseDenominator(90_000)
              .setFirstPresentationTime(first)
              .setEndTime(end));
    }

    worker.report(
        report
            .setResult(
                ProbeAttemptResult.newBuilder()
                    .setProbeAttemptId(request.getProbeAttemptId())
                    .setProbeVersion(request.getProbeVersion())
                    .setBitrateScanChunk(BitrateScanChunkResult.newBuilder().setMeasured(streams)))
            .build());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("chunkFailures")
  @DisplayName(
      "Should mark the measurement unavailable and request no further scan when a chunk fails"
          + " three times")
  void shouldMarkTheMeasurementUnavailableAndRequestNoFurtherScanWhenAChunkFailsThreeTimes(
      String reason, Supplier<BitrateScanner> failing) throws Exception {
    var request = probedCopyableFile();
    startScanScheduler(failing.get(), Clock.systemUTC());

    for (var attempt = 1; attempt <= 3; attempt++) {
      assertThat(chunkCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();
      retryPendingScansNow();
    }

    assertThat(storedMeasurementStatus(request)).isEqualTo("UNAVAILABLE FAILED_ATTEMPTS");
    assertThat(scheduledScanPriorities()).isEmpty();
    assertThat(meterRegistry.get(CHUNK_FAILURES_METRIC).tag("reason", reason).counter().count())
        .isEqualTo(3);
    assertThat(
            meterRegistry
                .get(FINISHED_SCANS_METRIC)
                .tag("outcome", "failed_attempts")
                .counter()
                .count())
        .isOne();

    bitrateScanRequester.requestIfNeeded(request.mediaFileId(), request.filepathUri());

    assertThat(scheduledScanPriorities())
        .as("An unavailable measurement of the same inputs needs no scan")
        .isEmpty();
  }

  private static Stream<Arguments> chunkFailures() {
    return Stream.of(
        arguments(
            "timed_out",
            (Supplier<BitrateScanner>)
                () ->
                    _ -> {
                      throw new ProbeTimedOutException(new TimeoutException());
                    }),
        arguments(
            "contract_violation",
            (Supplier<BitrateScanner>)
                () ->
                    _ -> {
                      throw new ProbeContractViolationException(
                          "Worker bitrate scan chunk lists a stream twice");
                    }),
        arguments(
            "media_error",
            (Supplier<BitrateScanner>)
                () -> _ -> new BitrateScanChunkOutcome.MediaError(ProbeError.INVALID_MEDIA)));
  }

  @Test
  @DisplayName(
      "Should mark the measurement unavailable after one chunk when a copy changes a stream's"
          + " packets")
  void shouldMarkTheMeasurementUnavailableAfterOneChunkWhenACopyChangesAStreamsPackets()
      throws Exception {
    var request = probedCopyableFile();
    startScanScheduler(
        _ -> new BitrateScanChunkOutcome.CopyChangesPackets(VIDEO), Clock.systemUTC());

    awaitChunkCompletions(1);

    assertThat(storedMeasurementStatus(request)).isEqualTo("UNAVAILABLE COPY_CHANGES_PACKETS");
    assertThat(scheduledScanPriorities()).isEmpty();
    assertThat(
            meterRegistry
                .get(FINISHED_SCANS_METRIC)
                .tag("outcome", "copy_changes_packets")
                .counter()
                .count())
        .isOne();
  }

  @Test
  @DisplayName(
      "Should run a waiting keyframe packet scan before the next chunk when both wait in the scan"
          + " table")
  void shouldRunAWaitingKeyframePacketScanBeforeTheNextChunkWhenBothWait() throws Exception {
    var files = requestUnchangedFiles(2);
    probe(copyableOutcome(OptionalLong.empty()))
        .execute(files.getFirst(), ProbePriority.BACKGROUND);
    probe(packetScanRequired()).execute(files.getLast(), ProbePriority.BACKGROUND);
    var order = new CopyOnWriteArrayList<String>();
    var execution =
        keyframePacketScanExecution.toBuilder()
            .scanner(
                _ -> {
                  order.add("keyframe packet scan");
                  return copyableOutcome(OptionalLong.empty());
                })
            .meterRegistry(meterRegistry)
            .build();

    startScanScheduler(
        execution,
        chunk -> {
          order.add("bitrate scan chunk");
          return measured(chunk);
        },
        Clock.systemUTC());
    awaitChunkCompletions(2);

    assertThat(order.getFirst()).isEqualTo("keyframe packet scan");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("flacOnlyFiles")
  @DisplayName("Should request every audio encode when a lossless file needs only a FLAC scan")
  void shouldRequestEveryAudioEncodeWhenALosslessFileNeedsOnlyAFlacScan(
      String ignoredName, ProbeOutcome.Success source) throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    probe(source).execute(request, ProbePriority.BACKGROUND);

    assertThat(scheduledScanPriorities()).hasSize(1);
    var key = pendingScan().request().key();
    assertThat(key.measurementVersion()).isEqualTo(3);

    var chunks = startRecordingFlacRequests();
    awaitChunkCompletions(1);

    var chunk = chunks.getFirst();
    assertThat(chunk.measuredStreamIndexes()).isEmpty();
    assertThat(chunk.flacOutputsByStreamIndex())
        .containsExactlyInAnyOrderEntriesOf(
            Map.of(
                AUDIO,
                new FlacOutput(ChannelLayout.SEVEN_POINT_ONE, new WrittenSamples(96_000, 24)),
                3,
                new FlacOutput(ChannelLayout.STEREO, new WrittenSamples(44_100, 16))));
    assertThat(bitrateScans.findFlacMeasurement(request.mediaFileId(), key))
        .hasValueSatisfying(
            outcome -> assertThat(outcome).isInstanceOf(FlacMeasurement.Measured.class));
    assertThat(scheduledScanPriorities()).isEmpty();
  }

  private static Stream<Arguments> flacOnlyFiles() {
    var source = losslessFile(2);
    return Stream.of(
        arguments("uncopyable video", uncopyable(source)),
        arguments(
            "MP4 sample tables",
            new ProbeOutcome.Success(
                ProbeContainer.builder().format(Optional.of("mov,mp4,m4a,3gp,3g2,mj2")).build(),
                source.streams(),
                source.keyframes())));
  }

  private static ProbeOutcome.Success uncopyable(ProbeOutcome.Success source) {
    var tracks = new ArrayList<>(source.streams());
    tracks.set(
        VIDEO, video(OptionalLong.empty()).toBuilder().codec(Optional.of("mpeg2video")).build());
    return new ProbeOutcome.Success(source.container(), tracks, source.keyframes());
  }

  private static ProbeOutcome.Success losslessFile(int intervals) {
    var source = copyableOutcome(OptionalLong.empty(), intervals);
    var surround =
        audio().toBuilder()
            .codec(Optional.of("truehd"))
            .comment(Optional.of(false))
            .channels(OptionalInt.of(8))
            .sampleRate(OptionalInt.of(96_000))
            .audioProperties(
                Optional.of(
                    AudioStreamProperties.builder().channelLayout(Optional.of("7.1")).build()))
            .build();
    var commentary =
        audio().toBuilder()
            .index(3)
            .channels(OptionalInt.of(2))
            .sampleRate(OptionalInt.of(44_100))
            .comment(Optional.of(true))
            .audioProperties(Optional.of(AudioStreamProperties.builder().build()))
            .bitDepth(OptionalInt.of(24))
            .build();
    return new ProbeOutcome.Success(
        source.container(),
        List.of(source.streams().getFirst(), surround, commentary),
        source.keyframes());
  }

  private List<BitrateScanChunkRequest> startRecordingFlacRequests() {
    var chunks = new CopyOnWriteArrayList<BitrateScanChunkRequest>();
    startScanScheduler(
        chunk -> {
          chunks.add(chunk);
          return flacMeasurement(chunk);
        },
        Clock.systemUTC());
    return chunks;
  }

  private static BitrateScanChunkOutcome.Measured flacMeasurement(BitrateScanChunkRequest chunk) {
    return flacMeasurement(chunk, 0);
  }

  private static BitrateScanChunkOutcome.Measured flacMeasurement(
      BitrateScanChunkRequest chunk, int offset) {
    var streams =
        chunk.flacOutputsByStreamIndex().entrySet().stream()
            .map(entry -> framesOf(chunk, entry, offset))
            .toList();
    return new BitrateScanChunkOutcome.Measured(streams);
  }

  private static MeasuredChunkStream framesOf(
      BitrateScanChunkRequest chunk, Map.Entry<Integer, FlacOutput> track, int offset) {
    var index = track.getKey();
    var output = track.getValue();
    var rate = output.samples().sampleRateHz();
    var count = chunk.keyframes().size();
    var first =
        chunk.keyframes().getFirst().presentationTime() / TICKS_PER_KEYFRAME * rate + offset;
    return BitrateScanChunkFixture.flacStream(0)
        .streamIndex(index)
        .flacOutput(Optional.of(output))
        .timeBaseDenominator(rate)
        .measuredBytes(count * 120_000L)
        .packetCount(count * 20L)
        .packetTimes(
            Optional.of(new MeasuredChunkStream.PacketTimes(first, first + (long) count * rate)))
        .keyframeIntervalBytes(repeated(120_000, count))
        .keyframeIntervalPacketCounts(repeated(20, count))
        .build();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("packetOutcomes")
  @DisplayName("Should give FLAC fresh attempts when the bitrate scan finishes measuring packets")
  void shouldGiveFlacFreshAttemptsWhenTheBitrateScanFinishesMeasuringPackets(
      String status, BitrateScanner packets) throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    probe(losslessFile(2)).execute(request, ProbePriority.BACKGROUND);
    replacePendingScan(
        pending -> pending.toBuilder().failedAttempts(2).failedAssemblies(2).build());
    var versions = new CopyOnWriteArrayList<Integer>();

    startScanScheduler(
        chunk -> {
          versions.add(chunk.measurementVersion());
          return chunk.measurementVersion() == CURRENT_VERSION
              ? packets.scanChunk(chunk)
              : new BitrateScanChunkOutcome.FlacUnavailable(OptionalInt.of(AUDIO));
        },
        Clock.systemUTC());
    awaitChunkCompletions(1);
    assertThat(storedMeasurementStatus(request)).isEqualTo(status);
    assertThat(scheduledScanPriorities()).hasSize(1);
    awaitChunkCompletions(1);

    var retry = pendingScan().request();
    assertThat(retry.failedAttempts()).isOne();
    assertThat(retry.failedAssemblies()).isZero();
    for (var attempt = 2; attempt <= 3; attempt++) {
      retryPendingScansNow();
      awaitChunkCompletions(1);
    }

    bitrateScanRequester.requestIfNeeded(request.mediaFileId(), request.filepathUri());
    assertThat(scheduledScanPriorities()).isEmpty();
    assertThat(versions).containsExactly(2, 3, 3, 3);
    assertThat(bitrateScans.findFlacMeasurement(request.mediaFileId(), retry.key()))
        .contains(FlacMeasurement.Unavailable.FAILED_ATTEMPTS);
    assertThat(storedMeasurementStatus(request)).isEqualTo(status);
    assertThat(storedChunks(request)).isZero();
  }

  private static Stream<Arguments> packetOutcomes() {
    return Stream.of(
        arguments("MEASURED null", (BitrateScanner) SchedulerBitrateScanIT::measured),
        arguments(
            "UNAVAILABLE COPY_CHANGES_PACKETS",
            (BitrateScanner) _ -> new BitrateScanChunkOutcome.CopyChangesPackets(VIDEO)),
        arguments(
            "UNAVAILABLE FAILED_ATTEMPTS",
            (BitrateScanner)
                _ -> new BitrateScanChunkOutcome.MediaError(ProbeError.INVALID_MEDIA)));
  }

  @Test
  @DisplayName(
      "Should keep FLAC deferred without an attempt when only a packet worker is connected")
  void shouldKeepFlacDeferredWithoutAnAttemptWhenOnlyAPacketWorkerIsConnected() throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    probe(uncopyable(losslessFile(2))).execute(request, ProbePriority.BACKGROUND);
    var clock =
        new MutableClock(
            new AtomicReference<>(Instant.now().truncatedTo(ChronoUnit.SECONDS).plusSeconds(1)));
    try (var server = scanServer()) {
      server.start();
      try (var worker = scanWorker(server.port())) {
        var scanner = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, tempDir);
        startScanScheduler(scanner::scanBitrateScanChunk, clock);
        awaitFlacDeferrals(clock);
        assertThat(worker.hasNoResponse()).isTrue();
      }
    }

    assertThat(storedChunks(request)).isZero();
    assertThat(
            bitrateScans.findFlacMeasurement(request.mediaFileId(), pendingScan().request().key()))
        .isEmpty();
  }

  private void awaitFlacDeferrals(MutableClock clock) throws InterruptedException {
    var previous = Duration.ZERO;
    for (long seconds : new long[] {5, 10, 20, 40, 80, 160, 300, 300}) {
      clock.advance(previous);
      previous = Duration.ofSeconds(seconds);
      awaitChunkCompletions(1);
      var pending = pendingScan();
      assertThat(pending.failedAttempts()).isZero();
      assertThat(pending.request().failedAssemblies()).isZero();
      assertThat(pending.executionTime()).isEqualTo(clock.instant().plusSeconds(seconds));
    }
  }

  @Test
  @DisplayName("Should reopen FLAC when a later probe supplies the missing sample rate")
  void shouldReopenFlacWhenALaterProbeSuppliesTheMissingSampleRate() throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    var valid = uncopyable(losslessFile(2));
    var tracks = new ArrayList<>(valid.streams());
    tracks.set(2, tracks.get(2).toBuilder().sampleRate(OptionalInt.empty()).build());
    probe(new ProbeOutcome.Success(valid.container(), tracks, valid.keyframes()))
        .execute(request, ProbePriority.BACKGROUND);
    var key = pendingScan().request().key();

    var chunks = startRecordingFlacRequests();
    awaitChunkCompletions(1);
    bitrateScanRequester.requestIfNeeded(request.mediaFileId(), request.filepathUri());

    assertThat(scheduledScanPriorities()).isEmpty();
    assertThat(chunks).isEmpty();
    assertThat(bitrateScans.findFlacMeasurement(request.mediaFileId(), key))
        .contains(FlacMeasurement.Unavailable.INVALID_SAMPLE_RATE);

    storeOutcome(request, valid);
    bitrateScanRequester.requestIfNeeded(request.mediaFileId(), request.filepathUri());
    awaitChunkCompletions(1);
    assertThat(chunks).hasSize(1);
    assertThat(bitrateScans.findFlacMeasurement(request.mediaFileId(), key))
        .hasValueSatisfying(
            outcome -> assertThat(outcome).isInstanceOf(FlacMeasurement.Measured.class));
  }

  @ParameterizedTest(name = "frame start offset {0}")
  @ValueSource(ints = {-1, 1})
  @DisplayName("Should exhaust FLAC after three assemblies when chunks skip or repeat a sample")
  void shouldExhaustFlacAfterThreeAssembliesWhenChunksSkipOrRepeatASample(int offset)
      throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    probe(losslessFile(3)).execute(request, ProbePriority.BACKGROUND);
    var packet = pendingScan().request();
    var key = packet.toBuilder().measurementVersion(3).build().key();
    var sizes = new CopyOnWriteArrayList<Integer>();

    startScanScheduler(discontinuousScanner(sizes, offset), Clock.systemUTC());
    awaitChunkCompletions(3);
    assertThat(scheduledScanPriorities()).hasSize(1);
    var packets = outcomes.findStreamMeasurements(request.mediaFileId()).orElseThrow();
    for (var attempt = 1; attempt <= 3; attempt++) {
      if (attempt > 1) {
        retryPendingScansNow();
      }

      awaitChunkCompletions(2);
      assertThat(storedChunks(request)).isZero();
    }

    assertThat(sizes).containsExactly(2, 1, 2, 1, 2, 1);
    assertThat(bitrateScans.findFlacMeasurement(request.mediaFileId(), key))
        .contains(FlacMeasurement.Unavailable.FAILED_ATTEMPTS);
    assertThat(outcomes.findStreamMeasurements(request.mediaFileId())).contains(packets);
    assertThat(scheduledScanPriorities()).isEmpty();
  }

  private static BitrateScanner discontinuousScanner(List<Integer> sizes, int offset) {
    return new BitrateScanner() {
      @Override
      public int measuredKeyframeIntervalLimit() {
        return 4;
      }

      @Override
      public BitrateScanChunkOutcome scanChunk(BitrateScanChunkRequest chunk) {
        if (chunk.measurementVersion() == CURRENT_VERSION) {
          return measured(chunk);
        }

        sizes.add(chunk.keyframes().size());
        return flacMeasurement(chunk, chunk.firstChunk() ? 0 : offset);
      }
    };
  }

  @Test
  @DisplayName("Should discard the FLAC report when the source changes during encoding")
  void shouldDiscardTheFlacReportWhenTheSourceChangesDuringEncoding() throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    probe(uncopyable(losslessFile(2))).execute(request, ProbePriority.BACKGROUND);
    var key = pendingScan().request().key();

    startScanScheduler(
        chunk -> {
          changeSource(request);
          return flacMeasurement(chunk);
        },
        Clock.systemUTC());
    awaitChunkCompletions(1);

    assertThat(bitrateScans.findFlacMeasurement(request.mediaFileId(), key)).isEmpty();
    assertThat(storedChunks(request)).isZero();
    assertThat(scheduledScanPriorities()).isEmpty();
  }

  @Test
  @DisplayName("Should replace the FLAC scan when the probe changes keyframes during encoding")
  void shouldReplaceTheFlacScanWhenTheProbeChangesKeyframesDuringEncoding() throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    probe(uncopyable(losslessFile(2))).execute(request, ProbePriority.BACKGROUND);
    var oldKey = pendingScan().request().key();
    var updated = new AtomicReference<BitrateScanKey>();
    var sizes = new CopyOnWriteArrayList<Integer>();

    startScanScheduler(
        chunk -> {
          sizes.add(chunk.keyframes().size());
          if (sizes.size() == 1) {
            storeOutcome(request, uncopyable(losslessFile(3)));
            updated.set(
                bitrateScans.findBitrateScanInputs(request.mediaFileId()).orElseThrow().key());
          }

          return flacMeasurement(chunk);
        },
        Clock.systemUTC());
    awaitChunkCompletions(2);

    assertThat(sizes).containsExactly(2, 3);
    assertThat(bitrateScans.findFlacMeasurement(request.mediaFileId(), oldKey)).isEmpty();
    assertThat(bitrateScans.findFlacMeasurement(request.mediaFileId(), updated.get()))
        .hasValueSatisfying(
            outcome -> assertThat(outcome).isInstanceOf(FlacMeasurement.Measured.class));
    assertThat(scheduledScanPriorities()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should resume the scheduled task for packet measurements when its stored request predates FLAC")
  void shouldResumeTheScheduledTaskForPacketMeasurementsWhenItsStoredRequestPredatesFlac()
      throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    probe(losslessFile(2)).execute(request, ProbePriority.BACKGROUND);
    var packet = pendingScan().request();
    Map<?, ?> fields =
        taskDataSerializer.deserialize(Map.class, taskDataSerializer.serialize(packet));
    fields.remove("flacDeferrals");
    dsl.update(DSL.table(KeyframeScanScheduledTasks.TABLE_NAME))
        .set(DSL.field("task_data", byte[].class), taskDataSerializer.serialize(fields))
        .where(
            DSL.field("task_name", String.class)
                .eq(KeyframeScanScheduledTasks.BITRATE_SCAN_TASK_NAME))
        .execute();

    assertThat(pendingScan().request()).isEqualTo(packet);
    startScanScheduler(
        chunk -> chunk.measurementVersion() == 2 ? measured(chunk) : flacMeasurement(chunk),
        Clock.systemUTC());
    awaitChunkCompletions(2);

    assertThat(scheduledScanPriorities()).isEmpty();
    assertThat(outcomes.findStreamMeasurements(request.mediaFileId())).isPresent();
    var key = packet.toBuilder().measurementVersion(3).build().key();
    assertThat(bitrateScans.findFlacMeasurement(request.mediaFileId(), key))
        .hasValueSatisfying(
            outcome -> assertThat(outcome).isInstanceOf(FlacMeasurement.Measured.class));
  }

  @Test
  @DisplayName("Should leave FLAC backfill stopped when db-scheduler is disabled")
  void shouldLeaveFlacBackfillStoppedWhenDbSchedulerIsDisabled() {
    assertThat(configuredBackfill.isAutoStartup()).isFalse();
    assertThat(configuredBackfill.isRunning()).isFalse();
    assertThat(dsl.fetchCount(DSL.table(FlacMeasurementBackfillScheduler.TABLE_NAME))).isZero();
  }

  private static Stream<Arguments> noBackgroundUnits() {
    var playbackAndScans =
        ProbeCapacity.builder().freePlaybackProbeUnits(1).freeKeyframePacketScanUnits(1).build();
    return Stream.of(0, 16)
        .flatMap(
            others ->
                Stream.of(
                    arguments("no workers", ProbeCapacity.NONE, others),
                    arguments(
                        "only playback and keyframe packet scan units", playbackAndScans, others)));
  }

  @ParameterizedTest(name = "{0}, {2} other successful probes")
  @MethodSource("noBackgroundUnits")
  @DisplayName("Should queue FLAC and leave a probe pending when no background units are free")
  void shouldQueueFlacAndLeaveAProbePendingWhenNoBackgroundUnitsAreFree(
      String ignoredName, ProbeCapacity capacity, int others) throws Exception {
    var requests = requestUnchangedFiles(others + 1);
    var file = afterUnrelatedProbes(requests, others).getFirst();
    storeOutcome(file, uncopyable(losslessFile(2)));

    var probes = probeSchedulerStarter().toBuilder().probeCapacity(() -> capacity).build();
    startScheduler(probes, probeExecution, Clock.fixed(nextPoll, ZoneOffset.UTC));
    finishBackfill(capacity, pageStarts());
    stopScheduler();

    assertThat(queuedFlacFiles()).containsOnlyOnce(file.mediaFileId());
    assertThat(
            dsl.selectCount()
                .from(DSL.table("scheduled_tasks"))
                .where(DSL.field("task_name", String.class).eq(MediaProbeTask.NAME))
                .and(DSL.field("picked", Boolean.class).isFalse())
                .fetchSingle()
                .value1())
        .isEqualTo(requests.size());
  }

  private static Stream<Arguments> unusablePositions() {
    var positions = MEDIA_FILE_KEYFRAME_POSITIONS;
    return Stream.of(0, 16)
        .flatMap(
            others ->
                Stream.of(
                    arguments(
                        "unknown encoding",
                        Map.of(positions.ENCODED_TIMES, new byte[] {2}),
                        others),
                    arguments(
                        "two positions recorded as three",
                        Map.of(positions.KEYFRAME_COUNT, 3),
                        others)));
  }

  @ParameterizedTest(name = "{0}, {2} other successful probes")
  @MethodSource("unusablePositions")
  @DisplayName("Should queue the next file when stored keyframe positions are unusable")
  void shouldQueueTheNextFileWhenStoredKeyframePositionsAreUnusable(
      String ignoredName, Map<Field<?>, Object> damage, int others) throws Exception {
    var files = afterUnrelatedProbes(createUnchangedFiles(others + 2), others);
    var broken = files.getFirst();
    var id = broken.mediaFileId();
    var healthy = files.getLast().mediaFileId();
    var source = uncopyable(losslessFile(2));
    storeOutcome(broken, source);
    storeOutcome(files.getLast(), source);
    var key = bitrateScans.findBitrateScanInputs(id).orElseThrow().key();
    dsl.update(MEDIA_FILE_KEYFRAME_POSITIONS)
        .set(damage)
        .where(MEDIA_FILE_KEYFRAME_POSITIONS.MEDIA_FILE_ID.eq(id))
        .execute();

    finishBackfill(ProbeCapacity.NONE, pageStarts());

    assertThat(queuedFlacFiles()).contains(healthy).doesNotContain(id);
    assertThat(bitrateScans.findBitrateScanInputs(id)).isEmpty();
    new TransactionTemplate(transactionManager)
        .executeWithoutResult(_ -> assertThat(bitrateScans.lockBitrateScanInputs(id)).isEmpty());
    assertThat(
            dsl.fetchExists(
                MEDIA_FILE_FLAC_MEASUREMENT, MEDIA_FILE_FLAC_MEASUREMENT.MEDIA_FILE_ID.eq(id)))
        .isFalse();
    assertThat(
            dsl.fetchExists(
                MEDIA_FILE_STREAM_MEASUREMENT, MEDIA_FILE_STREAM_MEASUREMENT.MEDIA_FILE_ID.eq(id)))
        .isFalse();

    storeOutcome(broken, source);
    bitrateScanRequester.requestIfNeeded(id, broken.filepathUri());

    assertThat(bitrateScans.findBitrateScanInputs(id).orElseThrow().key()).isEqualTo(key);
    assertThat(queuedFlacFiles()).containsOnlyOnce(id, healthy);
  }

  @ParameterizedTest(name = "{0} other successful probes")
  @ValueSource(ints = {0, 14, 16})
  @DisplayName("Should replay the same page after restart when a scan cannot be queued")
  void shouldReplayTheSamePageAfterRestartWhenAScanCannotBeQueued(int others) throws Exception {
    var files = afterUnrelatedProbes(createUnchangedFiles(others + 2), others);
    files.forEach(file -> storeOutcome(file, uncopyable(losslessFile(2))));
    var first = files.getFirst().mediaFileId();
    var last = files.getLast().mediaFileId();
    var remaining = advanceToPageContaining(last);
    var table = DSL.table(KeyframeScanScheduledTasks.TABLE_NAME);
    dsl.execute(
        "ALTER TABLE {0} ADD CONSTRAINT refuse_last_scan CHECK (task_instance <> {1})",
        table, DSL.inline(last.toString()));
    try {
      startBackfill(ProbeCapacity.NONE);
      var failed = awaitPage(remaining.getFirst(), ExecutionComplete.Result.FAILED);
      assertThat(ConstraintViolations.constraintName(failed.getCause().orElseThrow()))
          .isEqualTo("refuse_last_scan");
    } finally {
      stopBackfills();
      dsl.execute("ALTER TABLE {0} DROP CONSTRAINT refuse_last_scan", table);
    }

    assertThat(queuedFlacFiles()).contains(first).doesNotContain(last);

    finishBackfill(ProbeCapacity.NONE, remaining);

    assertThat(queuedFlacFiles()).containsOnlyOnce(first, last);
  }

  @ParameterizedTest(name = "{0} other successful probes")
  @ValueSource(ints = {0, 17})
  @DisplayName("Should resume FLAC backfill at the next file when two servers contend then restart")
  void shouldResumeFlacBackfillAtTheNextFileWhenTwoServersContendThenRestart(int others)
      throws Exception {
    var probed = createUnchangedFiles(others + 17);
    var fixtureIds = probed.stream().map(ProbeTaskRequest::mediaFileId).toList();
    var files = afterUnrelatedProbes(probed, others);
    files.forEach(file -> storeOutcome(file, uncopyable(losslessFile(2))));
    var eligible = files.stream().map(ProbeTaskRequest::mediaFileId).toList();
    var remaining = advanceToPageContaining(eligible.getFirst());
    var pageEnd = remaining.get(1);

    contendForPage(files.getFirst());
    awaitPage(remaining.getFirst(), ExecutionComplete.Result.OK);

    assertThat(queuedFlacFiles())
        .filteredOn(fixtureIds::contains)
        .containsExactlyInAnyOrderElementsOf(
            eligible.stream()
                .filter(id -> PostgresUuidOrder.ORDER.compare(id, pageEnd) <= 0)
                .toList());

    finishBackfill(ProbeCapacity.NONE, remaining.subList(1, remaining.size()));

    assertThat(queuedFlacFiles())
        .filteredOn(fixtureIds::contains)
        .containsExactlyInAnyOrderElementsOf(eligible);
    startBackfill(ProbeCapacity.NONE);
    assertThat(backfillTime()).isEqualTo(Schedule.NEVER);
    assertThat(pageCompletions).isEmpty();
  }

  private List<ProbeTaskRequest> afterUnrelatedProbes(List<ProbeTaskRequest> files, int others) {
    var ordered =
        files.stream()
            .sorted(Comparator.comparing(ProbeTaskRequest::mediaFileId, PostgresUuidOrder.ORDER))
            .toList();
    var unrelated = uncopyable(copyableOutcome(OptionalLong.empty(), 2));
    ordered.stream().limit(others).forEach(file -> storeOutcome(file, unrelated));
    return ordered.subList(others, ordered.size());
  }

  // Park an insert while a second server tries to claim the same scheduled task.
  private void contendForPage(ProbeTaskRequest first) throws SQLException {
    bitrateScanRequester.requestIfNeeded(first.mediaFileId(), first.filepathUri());
    try (var lock = dataSource.getConnection();
        var observer = dataSource.getConnection()) {
      lock.setAutoCommit(false);
      var connection = DSL.using(lock, SQLDialect.POSTGRES);
      connection.execute(
          "LOCK TABLE {0} IN SHARE MODE", DSL.table(KeyframeScanScheduledTasks.TABLE_NAME));
      var blocker = backendPid(lock);
      startBackfill(ProbeCapacity.NONE);
      awaitBlockedBackendPidRunning(observer, blocker, "%keyframe_scan_scheduled_tasks%");
      startBackfill(ProbeCapacity.NONE);
      lock.commit();
    }
  }

  private void startBackfill(ProbeCapacity capacity) {
    var listener =
        new AbstractSchedulerListener() {
          @Override
          public void onExecutionComplete(ExecutionComplete complete) {
            pageCompletions.add(new PageCompletion(complete, SystemWork.isRunningAsSystemActor()));
          }
        };
    // Use one clock for both the scheduler and the backfill's retry delay.
    var clock = Clock.fixed(nextPoll, ZoneOffset.UTC);
    var starter = probeSchedulerStarter().toBuilder().probeCapacity(() -> capacity).build();
    startBackfill(
        backfillSchedulerBuilder(starter)
            .backfill(backfill)
            .clock(clock)
            .listener(listener)
            .build());
  }

  // Snapshot the ordered identifiers once. A full final page needs one more claim to finish.
  private List<UUID> pageStarts() {
    var probes = MEDIA_FILE_CONTAINER_INFO;
    var ids =
        dsl.select(probes.MEDIA_FILE_ID)
            .from(probes)
            .where(probes.PROBE_ERROR.isNull())
            .orderBy(probes.MEDIA_FILE_ID)
            .fetch(probes.MEDIA_FILE_ID);
    var cursors = new ArrayList<UUID>();
    cursors.add(new UUID(0, 0));
    for (var i = 15; i < ids.size(); i += 16) {
      cursors.add(ids.get(i));
    }

    return cursors;
  }

  private List<UUID> advanceToPageContaining(UUID id) throws InterruptedException {
    var cursors = pageStarts();
    var prior =
        Math.toIntExact(
                cursors.stream()
                    .takeWhile(cursor -> PostgresUuidOrder.ORDER.compare(cursor, id) < 0)
                    .count())
            - 1;
    runPages(ProbeCapacity.NONE, cursors.subList(0, prior));
    return cursors.subList(prior, cursors.size());
  }

  private void finishBackfill(ProbeCapacity capacity, List<UUID> cursors)
      throws InterruptedException {
    runPages(capacity, cursors);
    assertThat(backfillTime()).isEqualTo(Schedule.NEVER);
  }

  private void runPages(ProbeCapacity capacity, List<UUID> cursors) throws InterruptedException {
    for (var cursor : cursors) {
      startBackfill(capacity);
      awaitPage(cursor, ExecutionComplete.Result.OK);
    }
  }

  private record PageCompletion(@NonNull ExecutionComplete execution, boolean systemActor) {}

  private ExecutionComplete awaitPage(UUID cursor, ExecutionComplete.Result expected)
      throws InterruptedException {
    var page = pageCompletions.poll(30, TimeUnit.SECONDS);
    stopBackfills();
    assertThat(page).isNotNull();
    assertThat(page.systemActor()).isTrue();
    assertThat(pageCompletions).isEmpty();
    var complete = page.execution();
    assertThat(complete.getResult()).isEqualTo(expected);
    assertThat(complete.getExecution().getId()).isEqualTo("3");
    assertThat(complete.getExecution().taskInstance.getData()).isEqualTo(cursor);
    var scheduled = backfillTime();
    if (!scheduled.equals(Schedule.NEVER)) {
      nextPoll = scheduled;
    }

    return complete;
  }

  private Instant backfillTime() {
    return dsl.select(DSL.field("execution_time", Instant.class))
        .from(DSL.table(FlacMeasurementBackfillScheduler.TABLE_NAME))
        .where(DSL.field("task_name", String.class).eq(FlacMeasurementBackfill.NAME))
        .and(DSL.field("task_instance", String.class).eq("3"))
        .fetchSingle()
        .value1();
  }

  private List<UUID> queuedFlacFiles() {
    var data = DSL.field("task_data", byte[].class);
    return dsl
        .select(data)
        .from(DSL.table(KeyframeScanScheduledTasks.TABLE_NAME))
        .where(
            DSL.field("task_name", String.class)
                .eq(KeyframeScanScheduledTasks.BITRATE_SCAN_TASK_NAME))
        .fetch(row -> taskDataSerializer.deserialize(BitrateScanTaskRequest.class, row.get(data)))
        .stream()
        .filter(request -> request.measurementVersion() == 3)
        .map(BitrateScanTaskRequest::mediaFileId)
        .toList();
  }

  private ProbeTaskRequest probedCopyableFile() throws IOException {
    var request = requestUnchangedFiles(1).getFirst();
    probe(copyableOutcome(OptionalLong.empty())).execute(request, ProbePriority.BACKGROUND);
    return request;
  }

  private ProbeExecution probe(ProbeOutcome outcome) {
    var producer = new FakeFfprobeService();
    producer.answerWith(outcome);
    return probeExecution.toBuilder().producer(producer).build();
  }

  private void startScanScheduler(BitrateScanner scanner, Clock clock) {
    startScanScheduler(keyframePacketScanExecution, scanner, clock);
  }

  private void startScanScheduler(
      KeyframePacketScanExecution keyframeScans, BitrateScanner scanner, Clock clock) {
    var execution =
        BitrateScanExecution.builder()
            .scans(bitrateScans)
            .scanner(scanner)
            .fileSystem(FileSystems.getDefault())
            .meterRegistry(meterRegistry)
            .build();
    scanScheduler =
        scanSchedulerBuilder()
            .execution(keyframeScans)
            .bitrateScanExecution(execution)
            .meterRegistry(meterRegistry)
            .clock(clock)
            .listeners(List.of(recordingChunkCompletions()))
            .build();
    scanScheduler.start();
  }

  private AbstractSchedulerListener recordingChunkCompletions() {
    return new AbstractSchedulerListener() {
      @Override
      public void onExecutionComplete(ExecutionComplete executionComplete) {
        if (executionComplete
            .getExecution()
            .taskInstance
            .getTaskName()
            .equals(KeyframeScanScheduledTasks.BITRATE_SCAN_TASK_NAME)) {
          chunkCompletions.add(executionComplete);
        }
      }
    };
  }

  private void awaitChunkCompletions(int count) throws InterruptedException {
    for (var completed = 0; completed < count; completed++) {
      assertThat(chunkCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();
    }
  }

  // A worker that measures every interval of each requested stream with one packet.
  private static BitrateScanChunkOutcome measured(BitrateScanChunkRequest chunk) {
    return BitrateScanChunkFixture.measured(chunk, SchedulerBitrateScanIT::bytesPerInterval);
  }

  // A worker that leaves the audio stream out of a later chunk.
  private static BitrateScanChunkOutcome measuredWithoutAudio(BitrateScanChunkRequest chunk) {
    var measured = (BitrateScanChunkOutcome.Measured) measured(chunk);
    return new BitrateScanChunkOutcome.Measured(measured.streams().subList(0, 1));
  }

  private static MeasuredStream expectedStream(int index, long bytesPerInterval) {
    return MeasuredStream.builder()
        .streamIndex(index)
        .measuredBytes(bytesPerInterval * KEYFRAME_COUNT)
        .packetCount(KEYFRAME_COUNT)
        .timeBaseNumerator(1)
        .timeBaseDenominator(90_000)
        .measuredDuration(TICKS_PER_KEYFRAME * KEYFRAME_COUNT)
        .keyframeIntervalBytes(repeated(bytesPerInterval, KEYFRAME_COUNT))
        .keyframeIntervalPacketCounts(repeated(1, KEYFRAME_COUNT))
        .build();
  }

  private static long bytesPerInterval(int streamIndex) {
    if (streamIndex == VIDEO) {
      return VIDEO_BYTES_PER_INTERVAL;
    }

    return AUDIO_BYTES_PER_INTERVAL;
  }

  private static KeyframePosition keyframe(int index) {
    return new KeyframePosition(index * TICKS_PER_KEYFRAME, index * TICKS_PER_KEYFRAME);
  }

  private static ProbeOutcome.Success copyableOutcome(OptionalLong videoBitrate) {
    return copyableOutcome(videoBitrate, KEYFRAME_COUNT);
  }

  private static ProbeOutcome.Success copyableOutcome(OptionalLong videoBitrate, int keyframes) {
    return new ProbeOutcome.Success(
        ProbeContainer.builder()
            .format(Optional.of("matroska,webm"))
            .duration(Optional.of(Duration.ofSeconds(KEYFRAME_COUNT)))
            .build(),
        List.of(video(videoBitrate), audio()),
        new KeyframeKnowledge.Known(
            KeyframePositions.builder()
                .streamIndex(VIDEO)
                .timeBaseNumerator(1)
                .timeBaseDenominator(90_000)
                .source(KeyframePositionSource.CONTAINER_INDEX)
                .keyframes(
                    IntStream.range(0, keyframes).mapToObj(index -> keyframe(index)).toList())
                .build()));
  }

  private static ProbeOutcome.Success withVideoCodec(ProbeOutcome.Success outcome, String codec) {
    return new ProbeOutcome.Success(
        outcome.container(),
        List.of(
            StreamInfo.builder().index(VIDEO).codecType("video").codec(Optional.of(codec)).build(),
            audio()),
        outcome.keyframes());
  }

  // Stores the outcome as a probe of the request's inputs would, without requesting a scan.
  private void storeOutcome(ProbeTaskRequest request, ProbeOutcome outcome) {
    outcomes.publish(
        ProbePublication.builder()
            .mediaFileId(request.mediaFileId())
            .snapshot(request.snapshot())
            .probeVersion(request.probeVersion())
            .outcome(outcome)
            .build());
  }

  private static ProbeOutcome.Success packetScanRequired() {
    var copyable = copyableOutcome(OptionalLong.empty());
    return new ProbeOutcome.Success(
        copyable.container(),
        copyable.streams(),
        new KeyframeKnowledge.PacketScanRequired(KeyframePacketScanReason.NO_CONTAINER_INDEX));
  }

  private static StreamInfo video(OptionalLong bitrate) {
    return StreamInfo.builder()
        .index(VIDEO)
        .codecType("video")
        .codec(Optional.of("h264"))
        .codecString(Optional.of("avc1.640028"))
        .bitrate(bitrate)
        .build();
  }

  private static StreamInfo audio() {
    return StreamInfo.builder().index(AUDIO).codecType("audio").codec(Optional.of("aac")).build();
  }

  private List<Integer> scheduledScanPriorities() {
    return dsl.select(DSL.field("priority", Integer.class))
        .from(DSL.table(KeyframeScanScheduledTasks.TABLE_NAME))
        .where(
            DSL.field("task_name", String.class)
                .eq(KeyframeScanScheduledTasks.BITRATE_SCAN_TASK_NAME))
        .fetch(DSL.field("priority", Integer.class));
  }

  private int storedChunks(ProbeTaskRequest request) {
    return dsl.fetchCount(
        MEDIA_FILE_BITRATE_SCAN_CHUNK,
        MEDIA_FILE_BITRATE_SCAN_CHUNK.MEDIA_FILE_ID.eq(request.mediaFileId()));
  }

  private String storedMeasurementStatus(ProbeTaskRequest request) {
    var measurement = MEDIA_FILE_STREAM_MEASUREMENT;
    return dsl.select(measurement.STATUS, measurement.UNAVAILABLE_REASON)
        .from(measurement)
        .where(measurement.MEDIA_FILE_ID.eq(request.mediaFileId()))
        .fetchSingle(row -> row.value1() + " " + row.value2());
  }

  private record PendingScan(Instant executionTime, BitrateScanTaskRequest request) {
    int failedAttempts() {
      return request.failedAttempts();
    }
  }

  private PendingScan pendingScan() {
    var row =
        dsl.select(DSL.field("execution_time", Instant.class), DSL.field("task_data", byte[].class))
            .from(DSL.table(KeyframeScanScheduledTasks.TABLE_NAME))
            .where(
                DSL.field("task_name", String.class)
                    .eq(KeyframeScanScheduledTasks.BITRATE_SCAN_TASK_NAME))
            .and(DSL.field("picked", Boolean.class).isFalse())
            .fetchSingle();
    return new PendingScan(
        row.value1(), taskDataSerializer.deserialize(BitrateScanTaskRequest.class, row.value2()));
  }

  private void replacePendingScan(UnaryOperator<BitrateScanTaskRequest> change) {
    var data = DSL.field("task_data", byte[].class);
    var table = DSL.table(KeyframeScanScheduledTasks.TABLE_NAME);
    var taskName =
        DSL.field("task_name", String.class).eq(KeyframeScanScheduledTasks.BITRATE_SCAN_TASK_NAME);
    var pending =
        taskDataSerializer.deserialize(
            BitrateScanTaskRequest.class,
            dsl.select(data).from(table).where(taskName).fetchSingle().value1());
    dsl.update(table)
        .set(data, taskDataSerializer.serialize(change.apply(pending)))
        .where(taskName)
        .execute();
  }

  // Stands in for the retry delay elapsing.
  private void retryPendingScansNow() {
    dsl.update(DSL.table(KeyframeScanScheduledTasks.TABLE_NAME))
        .set(DSL.field("execution_time", Instant.class), Instant.now())
        .where(DSL.field("picked", Boolean.class).isFalse())
        .execute();
  }

  private static void changeSource(ProbeTaskRequest request) {
    try {
      Files.write(
          FilepathCodec.decode(request.filepathUri()), new byte[] {9}, StandardOpenOption.APPEND);
    } catch (IOException exception) {
      throw new UncheckedIOException(exception);
    }
  }
}
