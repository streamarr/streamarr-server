package com.streamarr.server.services.library;

import static com.streamarr.server.domain.streaming.StreamMeasurements.CURRENT_VERSION;
import static com.streamarr.server.fixtures.BitrateScanChunkFixture.repeated;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.serverConfigurationBuilder;
import static com.streamarr.server.fixtures.StreamMeasurementFixture.concat;
import static com.streamarr.server.fixtures.StreamMeasurementFixture.everySecond;
import static com.streamarr.server.fixtures.StreamMeasurementFixture.repeat;
import static com.streamarr.server.jooq.generated.tables.MediaFileBitrateScanChunk.MEDIA_FILE_BITRATE_SCAN_CHUNK;
import static com.streamarr.server.jooq.generated.tables.MediaFileBitrateScanTaskRequest.MEDIA_FILE_BITRATE_SCAN_TASK_REQUEST;
import static com.streamarr.server.jooq.generated.tables.MediaFileStreamMeasurement.MEDIA_FILE_STREAM_MEASUREMENT;
import static com.streamarr.server.support.SessionAudioDeliveryTestSupport.renditionsOf;
import static com.streamarr.server.support.StoppedInstanceExecution.FEWER_THAN_FOUR_MISSED_HEARTBEATS;
import static com.streamarr.server.support.StoppedInstanceExecution.MORE_THAN_FOUR_MISSED_HEARTBEATS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.github.kagkarlsson.scheduler.event.AbstractSchedulerListener;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import com.streamarr.server.config.KeyframePacketScanScheduler;
import com.streamarr.server.config.ProbeSchedulingConfiguration;
import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.BitrateScanChunkOutcome;
import com.streamarr.server.domain.streaming.BitrateScanChunkRequest;
import com.streamarr.server.domain.streaming.ChosenVideoStream;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePacketScanReason;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.KeyframePositionSource;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.MeasuredStream;
import com.streamarr.server.domain.streaming.ProbeContainer;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.ProbePriority;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamMeasurementSource;
import com.streamarr.server.domain.streaming.StreamMeasurements;
import com.streamarr.server.domain.streaming.WrittenSamples;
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
import com.streamarr.server.fakes.MutableNanoClock;
import com.streamarr.server.fixtures.BitrateScanChunkFixture;
import com.streamarr.server.fixtures.LoopbackProbeWorker;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamMeasurementFixture;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.repositories.media.BitrateScanRepository;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.streaming.BitrateScanner;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionRequest;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.streaming.remote.WorkerSessionServer;
import com.streamarr.server.services.streaming.remote.WorkerSessions;
import com.streamarr.server.services.streaming.remote.probe.RemoteFfprobeService;
import com.streamarr.server.support.StoppedInstanceExecution;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.jooq.DSLContext;
import org.jooq.ExecuteListener;
import org.jooq.Record1;
import org.jooq.impl.DSL;
import org.jooq.impl.DefaultExecuteListenerProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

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

  @Autowired private BitrateScanRepository bitrateScans;
  @Autowired private BitrateScanRequester bitrateScanRequester;
  @Autowired private MediaFileContainerInfoRepository outcomes;
  @Autowired private KeyframePacketScanExecution keyframePacketScanExecution;
  @Autowired private ProbeSchedulingProperties probeScheduling;
  @Autowired private DSLContext dsl;
  @Autowired private HlsPlaylistService playlists;
  @Autowired private TranscodeDecisionService decisions;
  @Autowired private JdbcTemplate jdbcTemplate;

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
    var registry = new SimpleMeterRegistry();
    var begunCounts = new Semaphore(0);
    var waiting =
        new ProbeSchedulingConfiguration()
            .bitrateScansWaiting(
                DSL.using(
                    dsl.configuration()
                        .derive(
                            new DefaultExecuteListenerProvider(
                                ExecuteListener.onExecuteStart(_ -> begunCounts.release())))),
                Duration.ofMillis(50),
                new MutableNanoClock());
    waiting.bindTo(registry);
    var files = requestUnchangedFiles(3);

    probe(copyableOutcome(OptionalLong.empty())).execute(files.get(0), ProbePriority.BACKGROUND);
    probe(copyableOutcome(OptionalLong.empty())).execute(files.get(1), ProbePriority.BACKGROUND);
    probe(packetScanRequired()).execute(files.get(2), ProbePriority.BACKGROUND);

    waiting.start();
    try {
      // The gauge begins its next count only after it stores the last count's answer.
      assertThat(begunCounts.tryAcquire(2, 10, TimeUnit.SECONDS)).isTrue();

      assertThat(registry.get("streamarr.probes.bitrate_scans_waiting").gauge().value())
          .isEqualTo(2);
    } finally {
      waiting.stop();
    }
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
        .hasValueSatisfying(measurements -> {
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

  // Video averages and peaks at 4,003,200 b/s. The FLAC encode adds 962,646 on average and
  // peaks at 1,603,739 (121 frames of 9,924 bytes plus framing). The copy wins the average in
  // the first case and the peak in the second, whose first segment counts seven intervals.
  @ParameterizedTest(name = "FLAC bytes per second in each segment: {0}, {1}")
  @CsvSource({
    "130000, 130000, 'BANDWIDTH=5606939,AVERAGE-BANDWIDTH=5047286,'",
    "200000, 20000, 'BANDWIDTH=5634624,AVERAGE-BANDWIDTH=4965846,'"
  })
  @DisplayName("Should reuse the packet measurement when copying FLAC and encoding AAC to FLAC")
  void shouldReuseThePacketMeasurementWhenCopyingFlacAndEncodingAacToFlac(
      long first, long last, String bandwidths) throws IOException {
    var request = requestUnchangedFiles(1).getFirst();
    probe(measuredFlacAndAac(first, last)).execute(request, ProbePriority.BACKGROUND);
    var stored = reader.find(request.mediaFileId()).orElseThrow();
    var probe = ((ProbeOutcome.Success) stored.outcome()).mediaProbe();
    var declaration =
        defaultDeclarationBuilder()
            .audio(List.of(aacEntryBuilder().build(), audioEntryBuilder(AudioCodec.FLAC).build()))
            .build();

    var decision =
        decisions
            .decide(
                TranscodeDecisionRequest.builder()
                    .source(probe)
                    .capabilityDeclaration(declaration)
                    .encodableVideoCodecFamilies(Set.of("h264"))
                    .audioRenditionsDeliverable(true)
                    .build())
            .orElseThrow();
    var session =
        StreamSessionFixture.defaultSessionBuilder()
            .mediaFileId(request.mediaFileId())
            .mediaProbe(probe)
            .transcodeDecision(decision)
            .build();

    var tracks = renditionsOf(session).renditions();
    assertThat(tracks).hasSize(2);
    assertThat(tracks.getFirst().decision().mode()).isEqualTo(AudioMode.COPY);
    var encode = tracks.getLast().decision();
    assertThat(encode.codec()).isEqualTo("flac");
    assertThat(encode.writtenSamples()).contains(new WrittenSamples(48_000, 16));
    assertThat(encode.bitrate()).isEqualTo(960_000L);
    assertThat(playlists.generateMultivariantPlaylist(session, "t")).contains(bandwidths);
    assertThat(scheduledScanPriorities()).isEmpty();
  }

  private static ProbeOutcome.Success measuredFlacAndAac(long first, long last) {
    var packets = List.of(32L, 31L, 31L, 31L);
    var source =
        StreamMeasurementFixture.CopySource.builder()
            .duration(Duration.ofSeconds(12))
            .keyframeMillis(everySecond(12))
            .videoBytes(repeat(12, 500_000L))
            .audioCodec("flac")
            .audioBytes(concat(repeat(6, first), repeat(6, last)))
            .audioPackets(concat(packets, packets, packets))
            .build()
            .probe();
    var measured = source.streamMeasurements().orElseThrow().streams();
    var aac =
        StreamMeasurementFixture.measuredStreamBuilder(2, 192_000L)
            .packetCount(564)
            .measuredDuration(12_000)
            .keyframeIntervalBytes(repeated(16_000, 12))
            .keyframeIntervalPacketCounts(repeated(47, 12))
            .build();
    var measurement =
        new StreamMeasurements(
            StreamMeasurementSource.BITRATE_SCAN,
            List.of(measured.getFirst(), measured.getLast(), aac));
    return ProbeFixture.completeProbeBuilder(source)
        .streams(
            List.of(
                source.streams().getFirst(),
                stereo("flac", 1).isDefault(true).build(),
                stereo("aac", 2).build()))
        .streamMeasurements(Optional.of(measurement))
        .build();
  }

  private static StreamInfo.StreamInfoBuilder stereo(String codec, int index) {
    return ProbeFixture.audioStreamBuilder(codec)
        .index(index)
        .sampleRate(OptionalInt.of(48_000))
        .channels(OptionalInt.of(2));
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
        .satisfies(chunk -> {
          assertThat(chunk.keyframes().getFirst()).isEqualTo(keyframe(4_096));
          assertThat(chunk.firstChunk()).isFalse();
        });
    assertThat(outcomes.findStreamMeasurements(request.mediaFileId())).isPresent();
  }

  @Test
  @DisplayName(
      "Should scan again only the scan whose server instance missed four heartbeats when another"
          + " instance starts")
  void shouldScanAgainOnlyTheScanWhoseServerInstanceMissedFourHeartbeatsWhenAnotherStarts()
      throws Exception {
    var requests = requestUnchangedFiles(2);
    var probe = probe(copyableOutcome(OptionalLong.empty()));
    for (var request : requests) {
      probe.execute(request, ProbePriority.BACKGROUND);
    }

    var stopped = requests.getFirst();
    var recent = requests.getLast();
    leftPicked(stopped, MORE_THAN_FOUR_MISSED_HEARTBEATS).leave(jdbcTemplate);
    var stillHeartbeating = leftPicked(recent, FEWER_THAN_FOUR_MISSED_HEARTBEATS);
    stillHeartbeating.leave(jdbcTemplate);

    startScanScheduler(chunk -> measured(chunk), Clock.systemUTC());
    awaitChunkCompletions(2);

    assertThat(outcomes.findStreamMeasurements(stopped.mediaFileId())).isPresent();
    assertThat(outcomes.findStreamMeasurements(recent.mediaFileId())).isEmpty();
    assertThat(storedChunks(recent)).isZero();
    assertThat(stillHeartbeating.stillPicked(jdbcTemplate)).isTrue();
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
        .hasValueSatisfying(measurements ->
            assertThat(measurements.streams().getFirst().keyframeIntervalBytes().intervalCount())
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
    var pending = MEDIA_FILE_BITRATE_SCAN_TASK_REQUEST;
    assertThat(
            dsl.update(pending)
                .set(pending.FAILED_ATTEMPTS, 2)
                .set(pending.FAILED_KEYFRAME_INTERVAL, 0)
                .where(pending.MEDIA_FILE_ID.eq(request.mediaFileId()))
                .execute())
        .isOne();

    retryPendingScansNow();
    startScanScheduler(
        _ -> {
          throw new ProbeTimedOutException(new TimeoutException());
        },
        Clock.systemUTC());
    awaitChunkCompletions(1);

    assertThat(storedChunks(request)).isOne();
    assertThat(failedChunkAttempts(request)).contains(1);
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
    assertThat(pendingScanExecutionTime())
        .isEqualTo(deferred.getTimeDone().plus(probeScheduling.busyWorkerRetryDelay()));
    assertThat(failedChunkAttempts(request)).contains(0);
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
    assertThat(failedChunkAttempts(request)).contains(0);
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
    var configuration = serverConfigurationBuilder().build();
    var server = new WorkerSessionServer(configuration);
    try (var sessions =
        WorkerSessions.builder()
            .eventPublisher(new CapturingEventPublisher())
            .configuration(configuration)
            .listener(server)
            .segmentStore(new FakeSegmentStore())
            .meterRegistry(meterRegistry)
            .build()) {
      sessions.start();
      try (var firstWorker = scanWorker(server.port(), sessions)) {
        var scanner = new RemoteFfprobeService(sessions, SOURCE_NAMESPACE_ID, tempDir);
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
          assertThat(failedChunkAttempts(request)).contains(0);
          try (var replacement = scanWorker(server.port(), sessions)) {
            retryPendingScansNow();
            var retried = replacement.nextResponse().getStartProbe().getRequest();
            assertThat(retried.getBitrateScanChunk()).isEqualTo(unfinished.getBitrateScanChunk());
            assertThat(retried.getBitrateScanChunk().getPresentationTimeDeltasCount()).isEqualTo(4);
            assertThat(retried.getProbeAttemptId()).isNotEqualTo(unfinished.getProbeAttemptId());

            replyWithMeasurement(replacement, retried);
            awaitChunkCompletions(1);

            assertThat(outcomes.findStreamMeasurements(request.mediaFileId()))
                .hasValueSatisfying(measurements ->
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

  private static LoopbackProbeWorker scanWorker(int port, WorkerSessions sessions)
      throws Exception {
    return LoopbackProbeWorker.builder()
        .sessions(sessions)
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

  @Test
  @DisplayName("Should store the pending scan with its failed attempts until the scan ends")
  void shouldStoreThePendingScanWithItsFailedAttemptsUntilTheScanEnds() throws Exception {
    var request = probedCopyableFile();
    var requested = failedChunkAttempts(request);
    startScanScheduler(
        _ -> {
          throw new ProbeTimedOutException(new TimeoutException());
        },
        Clock.systemUTC());

    var counted = new ArrayList<Optional<Integer>>();
    for (var attempt = 1; attempt <= 3; attempt++) {
      assertThat(chunkCompletions.poll(30, TimeUnit.SECONDS)).isNotNull();
      counted.add(failedChunkAttempts(request));
      retryPendingScansNow();
    }

    assertThat(requested).contains(0);
    assertThat(counted).containsExactly(Optional.of(1), Optional.of(2), Optional.empty());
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
            .scanner(_ -> {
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

  private static StoppedInstanceExecution leftPicked(ProbeTaskRequest request, Duration ago) {
    return StoppedInstanceExecution.builder()
        .table(KeyframeScanScheduledTasks.TABLE_NAME)
        .instance(
            TaskInstanceId.of(
                KeyframeScanScheduledTasks.BITRATE_SCAN_TASK_NAME,
                request.mediaFileId().toString()))
        .lastHeartbeatAgo(ago)
        .build();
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

  private Instant pendingScanExecutionTime() {
    return dsl.select(DSL.field("execution_time", Instant.class))
        .from(DSL.table(KeyframeScanScheduledTasks.TABLE_NAME))
        .where(
            DSL.field("task_name", String.class)
                .eq(KeyframeScanScheduledTasks.BITRATE_SCAN_TASK_NAME))
        .and(DSL.field("picked", Boolean.class).isFalse())
        .fetchSingle()
        .value1();
  }

  private Optional<Integer> failedChunkAttempts(ProbeTaskRequest request) {
    var pending = MEDIA_FILE_BITRATE_SCAN_TASK_REQUEST;
    return dsl.select(pending.FAILED_ATTEMPTS)
        .from(pending)
        .where(pending.MEDIA_FILE_ID.eq(request.mediaFileId()))
        .fetchOptional(Record1::value1);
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
