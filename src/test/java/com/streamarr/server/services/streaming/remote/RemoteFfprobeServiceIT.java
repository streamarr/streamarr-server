package com.streamarr.server.services.streaming.remote;

import static com.google.protobuf.Duration.newBuilder;
import static com.streamarr.server.domain.streaming.StreamMeasurements.CURRENT_VERSION;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.serverConfigurationBuilder;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.streaming.BitrateScanChunkOutcome;
import com.streamarr.server.domain.streaming.BitrateScanChunkRequest;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.Chapter;
import com.streamarr.server.domain.streaming.ChapterKnowledge;
import com.streamarr.server.domain.streaming.ChosenVideoStream;
import com.streamarr.server.domain.streaming.ChromaticityCoordinates;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.ContentLightLevel;
import com.streamarr.server.domain.streaming.FlacOutput;
import com.streamarr.server.domain.streaming.KeyframeIntervalCounts;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.MasteringDisplayColorVolume;
import com.streamarr.server.domain.streaming.MeasuredChunkStream;
import com.streamarr.server.domain.streaming.MeasuredChunkStream.PacketTimes;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.ProbeExecutionRequest;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.ProbePriority;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.WrittenSamples;
import com.streamarr.server.exceptions.ProbeCancelledException;
import com.streamarr.server.exceptions.ProbeContractViolationException;
import com.streamarr.server.exceptions.ProbeExecutionException;
import com.streamarr.server.exceptions.ProbeTimedOutException;
import com.streamarr.server.exceptions.ProbeWorkersBusyException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fixtures.LoopbackProbeWorker;
import com.streamarr.server.fixtures.StreamMeasurementFixture;
import com.streamarr.server.fixtures.WorkerProbeResultFixture;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.BitrateScanChunk;
import com.streamarr.transcode.v1.BitrateScanChunkResult;
import com.streamarr.transcode.v1.BitrateScanChunkStream;
import com.streamarr.transcode.v1.BitrateScanChunkStreams;
import com.streamarr.transcode.v1.KeyframePositionSource;
import com.streamarr.transcode.v1.KeyframePositions;
import com.streamarr.transcode.v1.MeasuredStream;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.v1.ProbeAttemptResult;
import com.streamarr.transcode.v1.ProbeChapter;
import com.streamarr.transcode.v1.ProbeContainerInfo;
import com.streamarr.transcode.v1.ProbeFailure;
import com.streamarr.transcode.v1.ProbeKeyframes;
import com.streamarr.transcode.v1.ProbeMediaInfo;
import com.streamarr.transcode.v1.ProbeRequest;
import com.streamarr.transcode.v1.ProbeStreamInfo;
import com.streamarr.transcode.v1.StreamMeasurementIntervals;
import com.streamarr.transcode.v1.StreamMeasurementSource;
import com.streamarr.transcode.v1.StreamMeasurements;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VariantSpec;
import io.grpc.Status;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import lombok.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("IntegrationTest")
@DisplayName("Remote Ffprobe Service Integration Tests")
class RemoteFfprobeServiceIT {

  @TempDir Path directory;

  @Test
  @DisplayName("Should fail the probe and fence its session when the worker ignores cancellation")
  void shouldFailProbeAndFenceSessionWhenWorkerIgnoresCancellation() throws Exception {
    var configuration =
        serverConfigurationBuilder()
            .probeTimeout(Duration.ofMillis(100))
            .probeCancellationTimeout(Duration.ofMillis(100))
            .build();
    try (var server =
            WorkerSessionServer.builder()
                .eventPublisher(new CapturingEventPublisher())
                .configuration(configuration)
                .segmentStore(new FakeSegmentStore())
                .meterRegistry(new SimpleMeterRegistry())
                .build();
        var calls = Executors.newVirtualThreadPerTaskExecutor()) {
      server.start();
      try (var worker = worker(server.port(), 1)) {
        var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);
        var request = request().build();
        var result = calls.submit(() -> service.probe(request));
        try {
          assertThat(worker.nextResponse().hasStartProbe()).isTrue();
          assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS))
              .as("The probe deadline must fail the probe for a later retry")
              .hasRootCauseInstanceOf(TimeoutException.class)
              .cause()
              .isInstanceOfSatisfying(
                  ProbeTimedOutException.class,
                  failure -> assertThat(failure.reason()).isEqualTo(ItemFailureReason.TEMPORARY));
          assertThat(worker.nextResponse().getCancelProbe().getProbeAttemptId())
              .as("The deadline must ask the worker to cancel the attempt")
              .isEqualTo(toProto(request.attemptId()));
          assertThat(worker.terminated().get(5, TimeUnit.SECONDS).getCode())
              .as("Ignoring cancellation past its grace period must end the session")
              .isEqualTo(Status.Code.DEADLINE_EXCEEDED);
          assertThat(server.hasConnectedWorker(SOURCE_NAMESPACE_ID))
              .as("The fenced session must not stay connected")
              .isFalse();
          assertThat(server.availableSlots(SOURCE_NAMESPACE_ID))
              .as("The fenced session must not offer slots")
              .isZero();
        } finally {
          result.cancel(true);
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should fail only the probe whose result is too large and keep the worker's session, job"
          + " attempt and other probe")
  void shouldFailOnlyProbeWhoseResultIsTooLargeAndKeepWorkersSessionJobAttemptAndOtherProbe()
      throws Exception {
    try (var server = server()) {
      server.start();
      try (var worker =
          LoopbackProbeWorker.builder()
              .port(server.port())
              .probeVersion(1)
              .availableSlots(3)
              .backgroundProbeCapacity(2)
              .build()) {
        var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);
        assertThat(server.dispatch(variantJob())).isPresent();
        assertThat(worker.nextResponse().hasStartVariant()).isTrue();

        try (var oversized = BoundedTask.start(() -> service.probe(request().build()))) {
          var oversizedRequest = worker.nextResponse().getStartProbe().getRequest();
          try (var other = BoundedTask.start(() -> service.probe(request().build()))) {
            var otherRequest = worker.nextResponse().getStartProbe().getRequest();

            worker.report(
                answer(oversizedRequest)
                    .setFailure(ProbeFailure.PROBE_FAILURE_RESULT_TOO_LARGE)
                    .build());

            assertThat(oversized.await(Duration.ofSeconds(5)))
                .isEqualTo(new ProbeOutcome.Failure(ProbeError.RESULT_TOO_LARGE));

            worker.report(
                answer(otherRequest)
                    .setMedia(
                        ProbeMediaInfo.newBuilder()
                            .addStreams(
                                ProbeStreamInfo.newBuilder().setIndex(0).setCodecType("video")))
                    .build());

            assertThat(other.await(Duration.ofSeconds(5)))
                .as("The other probe must still deliver its result")
                .isInstanceOf(ProbeOutcome.Success.class);
          }
        }

        assertThat(worker.terminated()).as("The worker must keep its session").isNotDone();
        assertThat(server.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isTrue();
        assertThat(server.availableSlots(SOURCE_NAMESPACE_ID))
            .as("The job attempt must keep its slot")
            .isEqualTo(2);
      }
    }
  }

  private static ProbeAttemptResult.Builder answer(ProbeRequest request) {
    return ProbeAttemptResult.newBuilder()
        .setProbeAttemptId(request.getProbeAttemptId())
        .setProbeVersion(request.getProbeVersion());
  }

  private static VariantJob variantJob() {
    return VariantJob.newBuilder()
        .setStreamSessionId(toProto(UUID.randomUUID()))
        .setJobId(toProto(UUID.randomUUID()))
        .setJobAttemptId(toProto(UUID.randomUUID()))
        .setSource(
            MediaSourceRef.newBuilder()
                .setSourceNamespaceId(toProto(SOURCE_NAMESPACE_ID))
                .setRelativeKey("movie.mkv"))
        .setVariant(VariantSpec.newBuilder().setVariantLabel("720p"))
        .build();
  }

  @Test
  @DisplayName(
      "Should send each probe with its priority and a keyframe packet scan as a background probe"
          + " when the server dispatches them")
  // The domain and the worker contract both name a probe's priority ProbePriority.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  void shouldSendEachProbeWithItsPriorityAndAScanAsABackgroundProbeWhenDispatched()
      throws Exception {
    try (var server = server()) {
      server.start();
      try (var worker =
          LoopbackProbeWorker.builder()
              .port(server.port())
              .probeVersion(1)
              .availableSlots(1)
              .backgroundProbeCapacity(2)
              .build()) {
        var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);

        try (var playback =
                BoundedTask.start(
                    () -> service.probe(request().priority(ProbePriority.PLAYBACK).build()));
            var background = BoundedTask.start(() -> service.probe(request().build()));
            var scan =
                BoundedTask.start(
                    () ->
                        service.scanKeyframePackets(
                            request().priority(ProbePriority.PLAYBACK).build()))) {
          var priorities = new ArrayList<com.streamarr.transcode.v1.ProbePriority>();
          for (var sent = 0; sent < 3; sent++) {
            var started = worker.nextResponse().getStartProbe().getRequest();
            priorities.add(started.getPriority());
            worker.report(
                answer(started).setFailure(ProbeFailure.PROBE_FAILURE_INVALID_MEDIA).build());
          }

          assertThat(priorities)
              .containsExactlyInAnyOrder(
                  com.streamarr.transcode.v1.ProbePriority.PROBE_PRIORITY_PLAYBACK,
                  com.streamarr.transcode.v1.ProbePriority.PROBE_PRIORITY_BACKGROUND,
                  com.streamarr.transcode.v1.ProbePriority.PROBE_PRIORITY_BACKGROUND);
          playback.await(Duration.ofSeconds(5));
          background.await(Duration.ofSeconds(5));
          scan.await(Duration.ofSeconds(5));
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should defer the probe without a failure when the worker reports no free capacity for it")
  void shouldDeferTheProbeWithoutAFailureWhenTheWorkerReportsNoFreeCapacityForIt()
      throws Exception {
    try (var server = server()) {
      server.start();
      try (var worker = worker(server.port(), 1)) {
        var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);

        try (var probe = BoundedTask.start(() -> service.probe(request().build()))) {
          var started = worker.nextResponse().getStartProbe().getRequest();
          worker.report(
              answer(started).setFailure(ProbeFailure.PROBE_FAILURE_NO_FREE_CAPACITY).build());

          var deadline = Duration.ofSeconds(5);
          assertThatThrownBy(() -> probe.await(deadline))
              .isExactlyInstanceOf(ProbeWorkersBusyException.class);
        }
      }
    }
  }

  @Test
  @DisplayName("Should cancel the packet scan on the worker when the keyframe scan timeout elapses")
  void shouldCancelThePacketScanOnTheWorkerWhenTheKeyframeScanTimeoutElapses() throws Exception {
    var configuration =
        serverConfigurationBuilder()
            .probeTimeout(Duration.ofMinutes(10))
            .keyframeScanTimeout(Duration.ofMillis(100))
            .build();
    try (var server =
            WorkerSessionServer.builder()
                .eventPublisher(new CapturingEventPublisher())
                .configuration(configuration)
                .segmentStore(new FakeSegmentStore())
                .meterRegistry(new SimpleMeterRegistry())
                .build();
        var calls = Executors.newVirtualThreadPerTaskExecutor()) {
      server.start();
      try (var worker = worker(server.port(), 1)) {
        var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);
        var request = request().build();
        var result = calls.submit(() -> service.scanKeyframePackets(request));
        try {
          var dispatched = worker.nextResponse().getStartProbe().getRequest();
          assertThat(dispatched.getScanKeyframePackets()).isTrue();
          assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS))
              .as("The keyframe scan deadline must fail the scan as timed out")
              .hasCauseInstanceOf(ProbeTimedOutException.class)
              .hasRootCauseInstanceOf(TimeoutException.class);
          assertThat(worker.nextResponse().getCancelProbe().getProbeAttemptId())
              .as("The deadline must ask the worker to cancel the scan")
              .isEqualTo(toProto(request.attemptId()));
        } finally {
          result.cancel(true);
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should reject the keyframe packet scan as a contract violation when the worker's keyframe"
          + " decode times do not increase")
  void shouldRejectTheKeyframePacketScanAsAContractViolationWhenTheWorkersDecodeTimesDoNotIncrease()
      throws Exception {
    try (var server = server()) {
      server.start();
      try (var worker = worker(server.port(), 1)) {
        var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);
        var request = request().build();
        try (var scan = BoundedTask.start(() -> service.scanKeyframePackets(request))) {
          var dispatched = worker.nextResponse().getStartProbe().getRequest();
          worker.report(
              ProbeAttemptReport.newBuilder()
                  .addAllKeyframePresentationTimeDeltas(List.of(0L, 90_000L))
                  .addAllKeyframeDecodeTimeDeltas(List.of(0L, 0L))
                  .setResult(
                      answer(dispatched)
                          .setMedia(
                              ProbeMediaInfo.newBuilder()
                                  .addStreams(
                                      ProbeStreamInfo.newBuilder()
                                          .setIndex(0)
                                          .setCodecType("video"))
                                  .setKeyframes(
                                      ProbeKeyframes.newBuilder()
                                          .setPositions(
                                              KeyframePositions.newBuilder()
                                                  .setStreamIndex(0)
                                                  .setTimeBaseNumerator(1)
                                                  .setTimeBaseDenominator(90_000)
                                                  .setSource(
                                                      KeyframePositionSource
                                                          .KEYFRAME_POSITION_SOURCE_PACKET_SCAN)
                                                  .setKeyframeCount(2)))))
                  .build());

          var bound = Duration.ofSeconds(5);
          assertThatThrownBy(() -> scan.await(bound))
              .isInstanceOf(ProbeContractViolationException.class)
              .hasMessage("Worker probe keyframe decode times do not increase");
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should return each stream's measurement when the worker measures the streams beside the"
          + " keyframe positions")
  void shouldReturnEachStreamsMeasurementWhenTheWorkerMeasuresTheStreamsBesideTheKeyframePositions()
      throws Exception {
    try (var server = server()) {
      server.start();
      try (var worker = worker(server.port(), ProbeVersion.CURRENT)) {
        var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);
        var request = request().probeVersion(ProbeVersion.CURRENT).build();
        try (var probe = BoundedTask.start(() -> service.probe(request))) {
          var dispatched = worker.nextResponse().getStartProbe().getRequest();
          worker.report(
              ProbeAttemptReport.newBuilder()
                  .addAllKeyframePresentationTimeDeltas(List.of(0L, 90_000L))
                  .addAllKeyframeDecodeTimeDeltas(List.of(0L, 90_000L))
                  .addStreamMeasurementIntervals(
                      intervals(0)
                          .addAllKeyframeIntervalBytes(List.of(700, -1))
                          .addAllKeyframeIntervalPacketCounts(List.of(12, 36)))
                  .addStreamMeasurementIntervals(
                      intervals(1)
                          .addAllKeyframeIntervalBytes(List.of(40, 60))
                          .addAllKeyframeIntervalPacketCounts(List.of(46, 48)))
                  .setResult(
                      answer(dispatched)
                          .setMedia(
                              WorkerProbeResultFixture.version4MediaBuilder()
                                  .addStreams(
                                      ProbeStreamInfo.newBuilder()
                                          .setIndex(1)
                                          .setCodecType("audio"))
                                  .setKeyframes(
                                      ProbeKeyframes.newBuilder()
                                          .setPositions(
                                              KeyframePositions.newBuilder()
                                                  .setStreamIndex(0)
                                                  .setTimeBaseNumerator(1)
                                                  .setTimeBaseDenominator(90_000)
                                                  .setSource(
                                                      KeyframePositionSource
                                                          .KEYFRAME_POSITION_SOURCE_CONTAINER_INDEX)
                                                  .setKeyframeCount(2)))
                                  .setStreamMeasurements(
                                      StreamMeasurements.newBuilder()
                                          .setSource(
                                              StreamMeasurementSource
                                                  .STREAM_MEASUREMENT_SOURCE_SAMPLE_TABLE)
                                          .addStreams(
                                              MeasuredStream.newBuilder()
                                                  .setStreamIndex(0)
                                                  .setMeasuredBytes(700L + 0xFFFF_FFFFL)
                                                  .setPacketCount(48)
                                                  .setTimeBaseNumerator(1)
                                                  .setTimeBaseDenominator(12_288)
                                                  .setMeasuredDuration(24_576))
                                          .addStreams(
                                              MeasuredStream.newBuilder()
                                                  .setStreamIndex(1)
                                                  .setMeasuredBytes(100)
                                                  .setPacketCount(94)
                                                  .setTimeBaseNumerator(1)
                                                  .setTimeBaseDenominator(48_000)
                                                  .setMeasuredDuration(96_000)))))
                  .build());

          var outcome = probe.await(Duration.ofSeconds(5));

          assertThat(outcome)
              .isInstanceOfSatisfying(
                  ProbeOutcome.Success.class,
                  success ->
                      assertThat(success.streamMeasurements())
                          .contains(StreamMeasurementFixture.measurement()));
        }
      }
    }
  }

  private static StreamMeasurementIntervals.Builder intervals(int streamIndex) {
    return StreamMeasurementIntervals.newBuilder().setStreamIndex(streamIndex);
  }

  @Test
  @DisplayName(
      "Should send the chunk's keyframes and return each stream's bytes in every keyframe interval"
          + " when a worker measures a bitrate scan chunk")
  // The domain and the worker contract both name a probe's priority ProbePriority.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  void shouldSendTheChunksKeyframesAndReturnEachStreamsIntervalsWhenAWorkerMeasuresAChunk()
      throws Exception {
    try (var server = server()) {
      server.start();
      try (var worker = chunkWorker(server.port(), CURRENT_VERSION)) {
        var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);
        var request = chunkRequest().build();
        try (var scan = BoundedTask.start(() -> service.scanBitrateScanChunk(request))) {
          var dispatched = worker.nextResponse().getStartProbe().getRequest();
          worker.report(
              ProbeAttemptReport.newBuilder()
                  .addStreamMeasurementIntervals(
                      intervals(0)
                          .addAllKeyframeIntervalBytes(List.of(700, 300))
                          .addAllKeyframeIntervalPacketCounts(List.of(12, 36)))
                  .addStreamMeasurementIntervals(
                      intervals(1)
                          .addAllKeyframeIntervalBytes(List.of(40, 60))
                          .addAllKeyframeIntervalPacketCounts(List.of(46, 48)))
                  .setResult(
                      answer(dispatched)
                          .setBitrateScanChunk(
                              BitrateScanChunkResult.newBuilder()
                                  .setMeasured(
                                      BitrateScanChunkStreams.newBuilder()
                                          .addStreams(chunkVideoStream())
                                          .addStreams(chunkAudioStream()))))
                  .build());

          var outcome = scan.await(Duration.ofSeconds(5));

          assertThat(dispatched)
              .isEqualTo(
                  ProbeRequest.newBuilder()
                      .setProbeAttemptId(toProto(request.attemptId()))
                      .setProbeVersion(ProbeVersion.CURRENT)
                      .setSource(
                          MediaSourceRef.newBuilder()
                              .setSourceNamespaceId(toProto(SOURCE_NAMESPACE_ID))
                              .setRelativeKey("movie.mkv"))
                      .setPriority(
                          com.streamarr.transcode.v1.ProbePriority.PROBE_PRIORITY_BACKGROUND)
                      .setBitrateScanChunk(
                          BitrateScanChunk.newBuilder()
                              .setMeasurementVersion(CURRENT_VERSION)
                              .setChosenVideoStreamIndex(0)
                              .addAllMeasuredStreamIndexes(List.of(0, 1))
                              .setTimeBaseNumerator(1)
                              .setTimeBaseDenominator(90_000)
                              .addAllPresentationTimeDeltas(List.of(183_000L, 87_000L))
                              .addAllDecodeTimeDeltas(List.of(180_000L, 90_000L))
                              .setEndPresentationTime(363_000L)
                              .setEndDecodeTime(360_000L))
                      .build());
          assertThat(outcome)
              .isEqualTo(
                  new BitrateScanChunkOutcome.Measured(
                      List.of(
                          MeasuredChunkStream.builder()
                              .streamIndex(0)
                              .measuredBytes(1_000)
                              .packetCount(48)
                              .timeBaseNumerator(1)
                              .timeBaseDenominator(90_000)
                              .packetTimes(Optional.of(new PacketTimes(180_000, 363_000)))
                              .keyframeIntervalBytes(KeyframeIntervalCounts.of(700, 300))
                              .keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(12, 36))
                              .build(),
                          MeasuredChunkStream.builder()
                              .streamIndex(1)
                              .measuredBytes(100)
                              .packetCount(94)
                              .timeBaseNumerator(1)
                              .timeBaseDenominator(48_000)
                              .packetTimes(Optional.of(new PacketTimes(97_600, 193_600)))
                              .keyframeIntervalBytes(KeyframeIntervalCounts.of(40, 60))
                              .keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(46, 48))
                              .build())));
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should count the crossing frame in the chunk when its FLAC encode ends past the next keyframe")
  void shouldCountTheCrossingFrameInTheChunkWhenItsFlacEncodeEndsPastTheNextKeyframe()
      throws Exception {
    var output = new FlacOutput(ChannelLayout.STEREO, new WrittenSamples(48_000, 16));
    var request =
        chunkRequest()
            .measurementVersion(3)
            .measuredStreamIndexes(List.of())
            .flacOutput(1, output)
            .build();
    var stream =
        chunkAudioStream()
            .setFirstPresentationTime(98_400)
            .setEndTime(194_400)
            .setMeasuredBytes(40_000)
            .setPacketCount(40);
    var counts =
        intervals(1)
            .addAllKeyframeIntervalBytes(List.of(19_000, 21_000))
            .addAllKeyframeIntervalPacketCounts(List.of(19, 21));

    var result = scanFlac(request, stream, counts);

    assertThat(result.chunk().getEndPresentationTime()).isEqualTo(363_000);
    assertThat(result.outcome())
        .isEqualTo(
            new BitrateScanChunkOutcome.Measured(
                List.of(
                    MeasuredChunkStream.builder()
                        .streamIndex(1)
                        .flacOutput(Optional.of(output))
                        .measuredBytes(40_000)
                        .packetCount(40)
                        .timeBaseNumerator(1)
                        .timeBaseDenominator(48_000)
                        .packetTimes(Optional.of(new PacketTimes(98_400, 194_400)))
                        .keyframeIntervalBytes(KeyframeIntervalCounts.of(19_000, 21_000))
                        .keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(19, 21))
                        .build())));
  }

  @ParameterizedTest(name = "{0} bytes in {1} frames ending at sample {2}")
  @CsvSource({"10, 1, 2400", "9924, 1, 1", "4000, 2, 98400"})
  @DisplayName("Should reject the FLAC report when its frames cannot fit the payload or interval")
  void shouldRejectTheFlacReportWhenItsFramesCannotFitThePayloadOrInterval(
      int bytes, int frames, long end) {
    var request =
        chunkRequest()
            .measurementVersion(3)
            .measuredStreamIndexes(List.of())
            .flacOutput(1, new FlacOutput(ChannelLayout.STEREO, new WrittenSamples(48_000, 16)))
            .keyframes(List.of(new KeyframePosition(0, 0), new KeyframePosition(90_000, 90_000)))
            .firstChunk(true)
            .end(Optional.empty())
            .build();
    var stream =
        chunkAudioStream()
            .setFirstPresentationTime(0)
            .setEndTime(end)
            .setMeasuredBytes(bytes)
            .setPacketCount(frames);
    var counts =
        intervals(1)
            .addAllKeyframeIntervalBytes(List.of(bytes, 0))
            .addAllKeyframeIntervalPacketCounts(List.of(frames, 0));

    assertThatThrownBy(() -> scanFlac(request, stream, counts))
        .isInstanceOf(ProbeContractViolationException.class);
  }

  private record FlacScan(
      @NonNull BitrateScanChunk chunk, @NonNull BitrateScanChunkOutcome outcome) {}

  private FlacScan scanFlac(
      BitrateScanChunkRequest request,
      BitrateScanChunkStream.Builder stream,
      StreamMeasurementIntervals.Builder counts)
      throws Exception {
    try (var server = server()) {
      server.start();
      var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);
      try (var worker = chunkWorker(server.port(), 3);
          var scan = BoundedTask.start(() -> service.scanBitrateScanChunk(request))) {
        var dispatched = worker.nextResponse().getStartProbe().getRequest();
        var chunk = dispatched.getBitrateScanChunk();
        stream.setFlacOutput(chunk.getFlacOutputsByStreamIndexOrThrow(stream.getStreamIndex()));
        worker.report(
            ProbeAttemptReport.newBuilder()
                .addStreamMeasurementIntervals(counts)
                .setResult(
                    answer(dispatched)
                        .setBitrateScanChunk(
                            BitrateScanChunkResult.newBuilder()
                                .setMeasured(
                                    BitrateScanChunkStreams.newBuilder().addStreams(stream))))
                .build());
        return new FlacScan(chunk, scan.await(Duration.ofSeconds(5)));
      }
    }
  }

  private static LoopbackProbeWorker chunkWorker(int port, int measurementVersion)
      throws Exception {
    return LoopbackProbeWorker.builder()
        .port(port)
        .probeVersion(ProbeVersion.CURRENT)
        .availableSlots(1)
        .backgroundProbeCapacity(1)
        .measurementVersion(measurementVersion)
        .build();
  }

  private BitrateScanChunkRequest.BitrateScanChunkRequestBuilder chunkRequest() {
    return BitrateScanChunkRequest.builder()
        .sourcePath(directory.resolve("movie.mkv"))
        .attemptId(UUID.randomUUID())
        .measurementVersion(CURRENT_VERSION)
        .chosenVideoStreamIndex(0)
        .measuredStreamIndexes(List.of(0, 1))
        .timeBaseNumerator(1)
        .timeBaseDenominator(90_000)
        .keyframes(
            List.of(new KeyframePosition(183_000, 180_000), new KeyframePosition(270_000, 270_000)))
        .end(Optional.of(new KeyframePosition(363_000, 360_000)))
        .firstChunk(false);
  }

  private static BitrateScanChunkStream.Builder chunkVideoStream() {
    return BitrateScanChunkStream.newBuilder()
        .setStreamIndex(0)
        .setMeasuredBytes(1_000)
        .setPacketCount(48)
        .setTimeBaseNumerator(1)
        .setTimeBaseDenominator(90_000)
        .setFirstPresentationTime(180_000)
        .setEndTime(363_000);
  }

  private static BitrateScanChunkStream.Builder chunkAudioStream() {
    return BitrateScanChunkStream.newBuilder()
        .setStreamIndex(1)
        .setMeasuredBytes(100)
        .setPacketCount(94)
        .setTimeBaseNumerator(1)
        .setTimeBaseDenominator(48_000)
        .setFirstPresentationTime(97_600)
        .setEndTime(193_600);
  }

  @Test
  @DisplayName("Should fail for persisted retry when the worker disconnects during probing")
  void shouldFailForPersistedRetryWhenTheWorkerDisconnectsDuringProbing() throws Exception {
    try (var server = server();
        var calls = Executors.newVirtualThreadPerTaskExecutor()) {
      server.start();
      try (var worker = worker(server.port(), 1)) {
        var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);
        var request = request().build();
        var result = calls.submit(() -> service.probe(request));
        assertThat(worker.nextResponse().hasStartProbe()).isTrue();

        worker.disconnect();

        assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS))
            .cause()
            .isInstanceOfSatisfying(
                ProbeExecutionException.class,
                failure -> assertThat(failure.reason()).isEqualTo(ItemFailureReason.TEMPORARY));
      }
    }
  }

  @Test
  @DisplayName(
      "Should fail for persisted retry and keep the worker session when the worker ends the probe"
          + " attempt without a probe report")
  void shouldFailForPersistedRetryAndKeepWorkerSessionWhenWorkerEndsAttemptWithoutProbeReport()
      throws Exception {
    try (var server = server();
        var calls = Executors.newVirtualThreadPerTaskExecutor()) {
      server.start();
      try (var worker = worker(server.port(), 1)) {
        var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);
        var request = request().build();
        var result = calls.submit(() -> service.probe(request));
        try {
          var started = worker.nextResponse().getStartProbe().getRequest();

          worker.endWithoutReport(started.getProbeAttemptId());

          assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS))
              .cause()
              .isInstanceOfSatisfying(
                  ProbeExecutionException.class,
                  failure -> assertThat(failure.reason()).isEqualTo(ItemFailureReason.TEMPORARY));
          assertThat(worker.terminated()).isNotDone();
          assertThat(server.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isTrue();
        } finally {
          result.cancel(true);
        }
      }
    }
  }

  @Test
  @DisplayName("Should defer the probe without a failure when no worker is available")
  void shouldDeferTheProbeWithoutAFailureWhenNoWorkerIsAvailable() throws Exception {
    try (var server = server()) {
      server.start();
      var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);
      var request = request().build();

      assertThatThrownBy(() -> service.probe(request))
          .isExactlyInstanceOf(ProbeWorkersBusyException.class)
          .hasMessage("No worker is connected to probe the media source");
    }
  }

  @Test
  @DisplayName(
      "Should defer the probe without a failure when the connected worker lacks the requested probe"
          + " version")
  void shouldDeferTheProbeWithoutAFailureWhenConnectedWorkerLacksRequestedProbeVersion()
      throws Exception {
    try (var server = server()) {
      server.start();
      try (var _ = worker(server.port(), 7)) {
        var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);
        var request = request().probeVersion(1).build();

        assertThatThrownBy(() -> service.probe(request))
            .isExactlyInstanceOf(ProbeWorkersBusyException.class)
            .hasMessage(
                "No connected worker can read the source namespace at the requested probe"
                    + " version");
      }
    }
  }

  @Test
  @DisplayName(
      "Should report busy workers when the only unit of compatible probe capacity is already"
          + " probing")
  void shouldReportBusyWorkersWhenTheOnlyUnitOfCompatibleProbeCapacityIsAlreadyProbing()
      throws Exception {
    try (var server = server();
        var calls = Executors.newVirtualThreadPerTaskExecutor()) {
      server.start();
      try (var worker = worker(server.port(), 1)) {
        var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);
        var held = calls.submit(() -> service.probe(request().build()));
        try {
          assertThat(worker.nextResponse().hasStartProbe()).isTrue();
          var request = request().build();

          assertThatThrownBy(() -> service.probe(request))
              .isExactlyInstanceOf(ProbeWorkersBusyException.class)
              .hasMessage("All compatible workers are busy");
        } finally {
          held.cancel(true);
        }
      }
    }
  }

  @Test
  @DisplayName("Should cancel the remote attempt when its waiting claim is interrupted")
  void shouldCancelTheRemoteAttemptWhenItsWaitingClaimIsInterrupted() throws Exception {
    try (var server = server();
        var calls = Executors.newVirtualThreadPerTaskExecutor()) {
      server.start();
      try (var worker = worker(server.port(), 1)) {
        var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);
        var request = request().build();
        var execution = new AtomicReference<Thread>();
        var interrupted = new AtomicBoolean();
        var result =
            calls.submit(
                () -> {
                  execution.set(Thread.currentThread());
                  try {
                    return service.probe(request);
                  } finally {
                    interrupted.set(Thread.currentThread().isInterrupted());
                  }
                });
        assertThat(worker.nextResponse().hasStartProbe()).isTrue();

        execution.get().interrupt();

        assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS))
            .hasCauseInstanceOf(ProbeCancelledException.class);
        assertThat(interrupted).isTrue();
        var cancellation = worker.nextResponse();
        assertThat(cancellation.hasCancelProbe()).isTrue();
        assertThat(cancellation.getCancelProbe().getProbeAttemptId())
            .isEqualTo(toProto(request.attemptId()));
      }
    }
  }

  @Test
  @DisplayName("Should preserve the attempt and version when a worker returns a complete probe")
  void shouldPreserveTheAttemptAndVersionWhenAWorkerReturnsACompleteProbe() throws Exception {
    try (var server = server();
        var calls = Executors.newVirtualThreadPerTaskExecutor()) {
      server.start();
      try (var worker = worker(server.port(), 7)) {
        var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);
        var request = request().probeVersion(7).build();

        var result = calls.submit(() -> service.probe(request));

        var dispatched = worker.nextResponse().getStartProbe().getRequest();
        assertThat(dispatched.getProbeAttemptId()).isEqualTo(toProto(request.attemptId()));
        assertThat(dispatched.getProbeVersion()).isEqualTo(7);
        assertThat(dispatched.getScanKeyframePackets()).isFalse();
        assertThat(dispatched.getSource().getSourceNamespaceId())
            .isEqualTo(toProto(SOURCE_NAMESPACE_ID));
        assertThat(dispatched.getSource().getRelativeKey()).isEqualTo("movie.mkv");
        worker.report(
            ProbeAttemptResult.newBuilder()
                .setProbeAttemptId(dispatched.getProbeAttemptId())
                .setProbeVersion(dispatched.getProbeVersion())
                .setMedia(
                    WorkerProbeResultFixture.version4MediaBuilder()
                        .setStreams(
                            0,
                            ProbeStreamInfo.newBuilder()
                                .setIndex(0)
                                .setCodecType("video")
                                .setWidth(1920)))
                .build());

        assertThat(result.get(5, TimeUnit.SECONDS))
            .isInstanceOfSatisfying(
                ProbeOutcome.Success.class,
                success -> {
                  assertThat(success.streams())
                      .singleElement()
                      .satisfies(stream -> assertThat(stream.width()).hasValue(1920));
                  assertThat(success.chosenVideoStream().map(ChosenVideoStream::streamIndex))
                      .contains(0);
                  assertThat(success.keyframes()).isEqualTo(new KeyframeKnowledge.NotReported());
                });
      }
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {5, 99, -1})
  @DisplayName("Should fail the probe when a worker reports an unrecognized compatible base")
  void shouldFailTheProbeWhenAWorkerReportsAnUnrecognizedCompatibleBase(int compatibleBase) {
    var media = WorkerProbeResultFixture.version4MediaBuilder();
    media.getStreamsBuilder(0).getDynamicRangeBuilder().setCompatibleBaseValue(compatibleBase);

    assertThatThrownBy(() -> replyToVersion4Probe(media))
        .isInstanceOfSatisfying(
            ProbeContractViolationException.class,
            failure -> assertThat(failure.reason()).isEqualTo(ItemFailureReason.TEMPORARY));
  }

  @Test
  @DisplayName(
      "Should retain unspecified transfer when a worker reports the explicit compatible base")
  void shouldRetainUnspecifiedTransferWhenAWorkerReportsTheExplicitCompatibleBase()
      throws Exception {
    var media = WorkerProbeResultFixture.version4MediaBuilder();
    media.getStreamsBuilder(0).getDynamicRangeBuilder().setCompatibleBaseValue(0);

    var outcome = replyToVersion4Probe(media);

    assertThat(outcome)
        .isInstanceOfSatisfying(
            ProbeOutcome.Success.class,
            success ->
                assertThat(success.streams().getFirst().dynamicRange())
                    .map(VideoDynamicRange::compatibleBase)
                    .contains(CompatibleBase.UNSPECIFIED));
  }

  @Test
  @DisplayName("Should return the chapters when a probe version 4 worker reports them")
  void shouldReturnTheChaptersWhenAProbeVersion4WorkerReportsThem() throws Exception {
    try (var server = server()) {
      server.start();
      try (var worker = worker(server.port(), ProbeVersion.FIRST_TO_REPORT_CHAPTERS)) {
        var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);
        var request = request().probeVersion(ProbeVersion.FIRST_TO_REPORT_CHAPTERS).build();
        try (var result = BoundedTask.start(() -> service.probe(request))) {
          var dispatched = worker.nextResponse().getStartProbe().getRequest();
          var titled =
              ProbeChapter.newBuilder()
                  .setStartTime(newBuilder().setNanos(-46_000_000))
                  .setEndTime(newBuilder().setSeconds(300))
                  .setTitle("Opening Credits");
          var untitled =
              ProbeChapter.newBuilder()
                  .setStartTime(newBuilder().setSeconds(300))
                  .setEndTime(newBuilder().setSeconds(1_500));
          worker.report(
              ProbeAttemptResult.newBuilder()
                  .setProbeAttemptId(dispatched.getProbeAttemptId())
                  .setProbeVersion(dispatched.getProbeVersion())
                  .setMedia(
                      WorkerProbeResultFixture.version4MediaBuilder()
                          .setContainer(
                              ProbeContainerInfo.newBuilder()
                                  .addChapters(titled)
                                  .addChapters(untitled)))
                  .build());

          var outcome = result.await(Duration.ofSeconds(5));

          assertThat(outcome)
              .isInstanceOfSatisfying(
                  ProbeOutcome.Success.class,
                  success ->
                      assertThat(success.container().chapters())
                          .isEqualTo(
                              new ChapterKnowledge.Known(
                                  List.of(
                                      Chapter.builder()
                                          .startTime(Optional.of(Duration.ofMillis(-46)))
                                          .endTime(Optional.of(Duration.ofSeconds(300)))
                                          .title(Optional.of("Opening Credits"))
                                          .build(),
                                      Chapter.builder()
                                          .startTime(Optional.of(Duration.ofSeconds(300)))
                                          .endTime(Optional.of(Duration.ofSeconds(1_500)))
                                          .build()))));
        }
      }
    }
  }

  @Test
  @DisplayName("Should summarize first tracks when later worker streams have default flags")
  void shouldSummarizeFirstTracksWhenLaterWorkerStreamsHaveDefaultFlags() throws Exception {
    var media =
        ProbeMediaInfo.newBuilder()
            .setContainer(
                ProbeContainerInfo.newBuilder()
                    .setFormat("matroska")
                    .setDuration(newBuilder().setSeconds(90).setNanos(123))
                    .setBitrateBitsPerSecond(6_000_000))
            .addStreams(
                ProbeStreamInfo.newBuilder()
                    .setIndex(0)
                    .setCodecType("video")
                    .setCodec("h264")
                    .setWidth(1920)
                    .setHeight(1080)
                    .setFramerate(24))
            .addStreams(
                ProbeStreamInfo.newBuilder()
                    .setIndex(1)
                    .setCodecType("audio")
                    .setCodec("ac3")
                    .setChannels(6)
                    .setBitrateBitsPerSecond(384_000))
            .addStreams(
                ProbeStreamInfo.newBuilder()
                    .setIndex(2)
                    .setCodecType("video")
                    .setCodec("hevc")
                    .setWidth(3840)
                    .setHeight(2160)
                    .setFramerate(60)
                    .setIsDefault(true))
            .addStreams(
                ProbeStreamInfo.newBuilder()
                    .setIndex(3)
                    .setCodecType("audio")
                    .setCodec("aac")
                    .setChannels(2)
                    .setIsDefault(true))
            .addStreams(
                ProbeStreamInfo.newBuilder()
                    .setIndex(4)
                    .setCodecType("subtitle")
                    .setCodec("subrip")
                    .setLanguage("eng")
                    .setIsForced(true))
            .addStreams(ProbeStreamInfo.newBuilder().setIndex(5).setCodecType("data"))
            .addStreams(ProbeStreamInfo.newBuilder().setIndex(6).setCodecType("attachment"))
            .build();

    var complete = remoteOutcome(media);
    var probe = complete.mediaProbe();

    assertThat(probe.duration()).isEqualTo(Duration.ofSeconds(90, 123));
    assertThat(probe.bitrate()).isEqualTo(6_000_000);
    assertThat(probe.containerFormat()).contains("matroska");
    assertThat(probe.videoCodec()).isEqualTo("h264");
    assertThat(probe.width()).isEqualTo(1920);
    assertThat(probe.height()).isEqualTo(1080);
    assertThat(probe.framerate()).hasValue(24);
    assertThat(probe.audioCodec()).isEqualTo("ac3");
    assertThat(probe.audioChannels()).hasValue(6);
    assertThat(probe.audioBitrate()).hasValue(384_000);
    assertThat(probe.streams()).isEqualTo(complete.streams());
    assertThat(probe.streams())
        .extracting(StreamInfo::codecType)
        .containsExactly("video", "audio", "video", "audio", "subtitle", "data", "attachment");
    assertThat(probe.audioStreams()).extracting(StreamInfo::index).containsExactly(1, 3);
    assertThat(probe.subtitleStreams()).extracting(StreamInfo::index).containsExactly(4);
    assertThat(probe.subtitleStreams().getFirst().language()).contains("eng");
    assertThat(probe.subtitleStreams().getFirst().forcedDisposition()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @DisplayName("Should preserve absent summary fields when worker metadata omits optional values")
  void shouldPreserveAbsentSummaryFieldsWhenWorkerMetadataOmitsOptionalValues(boolean hasAudio)
      throws Exception {
    var media =
        ProbeMediaInfo.newBuilder().addStreams(ProbeStreamInfo.newBuilder().setCodecType("video"));
    if (hasAudio) {
      media.addStreams(ProbeStreamInfo.newBuilder().setIndex(1).setCodecType("audio"));
    }

    var probe = remoteOutcome(media.build()).mediaProbe();

    assertThat(probe.duration()).isEqualTo(Duration.ZERO);
    assertThat(probe.bitrate()).isZero();
    assertThat(probe.containerFormat()).isEmpty();
    assertThat(probe.videoCodec()).isNull();
    assertThat(probe.width()).isZero();
    assertThat(probe.height()).isZero();
    assertThat(probe.framerate()).isEmpty();
    assertThat(probe.audioCodec()).isNull();
    assertThat(probe.audioChannels()).isEmpty();
    assertThat(probe.audioBitrate()).isEmpty();
    assertThat(probe.audioStreams()).hasSize(hasAudio ? 1 : 0);
    assertThat(probe.subtitleStreams()).isEmpty();
    assertThat(probe.streams().getFirst().language()).isEmpty();
    assertThat(probe.streams().getFirst().isDefault()).isFalse();
    assertThat(probe.streams().getFirst().forcedDisposition()).isFalse();
  }

  @ParameterizedTest
  @CsvSource({
    "PROBE_FAILURE_INVALID_MEDIA,INVALID_MEDIA",
    "PROBE_FAILURE_NO_VIDEO_STREAM,NO_VIDEO_STREAM",
    "PROBE_FAILURE_RESULT_TOO_LARGE,RESULT_TOO_LARGE"
  })
  @DisplayName("Should return a terminal media outcome when the worker rejects the media")
  void shouldReturnATerminalMediaOutcomeWhenTheWorkerRejectsTheMedia(
      ProbeFailure failure, ProbeError expected) throws Exception {
    var outcome = remoteReply(ProbeAttemptResult.newBuilder().setFailure(failure));

    assertThat(outcome).isEqualTo(new ProbeOutcome.Failure(expected));
  }

  @ParameterizedTest
  @CsvSource({
    "PROBE_FAILURE_SOURCE_UNAVAILABLE,SOURCE_INACCESSIBLE",
    "PROBE_FAILURE_UNSUPPORTED_VERSION,MISCONFIGURED",
    "PROBE_FAILURE_EXECUTION_FAILED,TEMPORARY",
    "PROBE_FAILURE_UNSPECIFIED,TEMPORARY"
  })
  @DisplayName(
      "Should fail for persisted retry with the worker's reason when a probe attempt fails")
  void shouldFailForPersistedRetryWithTheWorkersReasonWhenAProbeAttemptFails(
      ProbeFailure failure, ItemFailureReason expected) {
    assertThatThrownBy(() -> remoteReply(ProbeAttemptResult.newBuilder().setFailure(failure)))
        .isInstanceOfSatisfying(
            ProbeExecutionException.class,
            thrown -> assertThat(thrown.reason()).isEqualTo(expected));
  }

  @Test
  @DisplayName(
      "Should fail for persisted retry as temporary when the worker reports an unknown failure")
  void shouldFailForPersistedRetryAsTemporaryWhenTheWorkerReportsAnUnknownFailure() {
    assertThatThrownBy(() -> remoteReply(ProbeAttemptResult.newBuilder().setFailureValue(999)))
        .isInstanceOfSatisfying(
            ProbeExecutionException.class,
            thrown -> assertThat(thrown.reason()).isEqualTo(ItemFailureReason.TEMPORARY));
  }

  @Test
  @DisplayName(
      "Should fail for persisted retry as misconfigured when the worker replies at another probe"
          + " version")
  void shouldFailForPersistedRetryAsMisconfiguredWhenTheWorkerRepliesAtAnotherProbeVersion() {
    assertThatThrownBy(
            () ->
                remoteReply(
                    dispatched ->
                        ProbeAttemptResult.newBuilder()
                            .setProbeAttemptId(dispatched.getProbeAttemptId())
                            .setProbeVersion(dispatched.getProbeVersion() + 1)
                            .setMedia(ProbeMediaInfo.getDefaultInstance())))
        .isInstanceOfSatisfying(
            ProbeExecutionException.class,
            thrown -> assertThat(thrown.reason()).isEqualTo(ItemFailureReason.MISCONFIGURED));
  }

  private ProbeOutcome replyToVersion4Probe(ProbeMediaInfo.Builder media) throws Exception {
    try (var server = server()) {
      server.start();
      try (var worker = worker(server.port(), ProbeVersion.FIRST_TO_REPORT_PLAYBACK_FACTS)) {
        var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);
        var request = request().probeVersion(ProbeVersion.FIRST_TO_REPORT_PLAYBACK_FACTS).build();
        try (var result = BoundedTask.start(() -> service.probe(request))) {
          var dispatched = worker.nextResponse().getStartProbe().getRequest();
          worker.report(
              ProbeAttemptResult.newBuilder()
                  .setProbeAttemptId(dispatched.getProbeAttemptId())
                  .setProbeVersion(dispatched.getProbeVersion())
                  .setMedia(media)
                  .build());
          return result.await(Duration.ofSeconds(5));
        }
      }
    }
  }

  @Test
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  @DisplayName("Should retain every version 4 fact when the worker reports a complete result")
  void shouldRetainEveryVersion4FactWhenWorkerReportsCompleteResult() throws Exception {
    var media = WorkerProbeResultFixture.version4MediaBuilder();
    media
        .getStreamsBuilder(0)
        .setEndTime(newBuilder().setSeconds(250).setNanos(123))
        .setMasteringDisplay(
            com.streamarr.transcode.v1.MasteringDisplayColorVolume.newBuilder()
                .setRed(coordinates(35400, 14600))
                .setGreen(coordinates(8500, 39850))
                .setBlue(coordinates(6550, 2300))
                .setWhitePoint(coordinates(15635, 16450))
                .setMaxLuminance(0xffff_ffff)
                .setMinLuminance(50))
        .setContentLightLevel(
            com.streamarr.transcode.v1.ContentLightLevel.newBuilder()
                .setMaxContentLightLevel(0)
                .setMaxFrameAverageLightLevel(65535));
    media.addStreams(
        ProbeStreamInfo.newBuilder()
            .setIndex(1)
            .setCodecType("audio")
            .setEndTime(newBuilder().setSeconds(90).setNanos(250_000_000))
            .setTitle("English SDH")
            .setHandlerName("")
            .setIsHearingImpaired(false));
    media.addStreams(
        ProbeStreamInfo.newBuilder()
            .setIndex(2)
            .setCodecType("subtitle")
            .setTitle("Français")
            .setHandlerName("SubtitleHandler")
            .setIsHearingImpaired(true));
    try (var server = server()) {
      server.start();
      try (var worker = worker(server.port(), 4)) {
        var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);
        try (var result =
            BoundedTask.start(() -> service.probe(request().probeVersion(4).build()))) {
          var dispatched = worker.nextResponse().getStartProbe().getRequest();
          worker.report(answer(dispatched).setMedia(media).build());
          var outcome = result.await(Duration.ofSeconds(5));
          assertThat(outcome).isInstanceOf(ProbeOutcome.Success.class);
          var success = (ProbeOutcome.Success) outcome;
          assertThat(success.streamTitlesOmitted()).contains(false);
          var video = success.streams().getFirst();
          assertThat(video.endTime()).contains(Duration.ofSeconds(250, 123));
          assertThat(video.masteringDisplay())
              .contains(
                  MasteringDisplayColorVolume.builder()
                      .red(new ChromaticityCoordinates(35400, 14600))
                      .green(new ChromaticityCoordinates(8500, 39850))
                      .blue(new ChromaticityCoordinates(6550, 2300))
                      .whitePoint(new ChromaticityCoordinates(15635, 16450))
                      .maxLuminance(4_294_967_295L)
                      .minLuminance(50)
                      .build());
          assertThat(video.contentLightLevel()).contains(new ContentLightLevel(0, 65535));
          assertThat(video.title()).isEmpty();
          assertThat(video.handlerName()).isEmpty();
          assertThat(video.hearingImpaired()).isEmpty();
          var audio = success.streams().get(1);
          assertThat(audio.endTime()).contains(Duration.ofMillis(90_250));
          assertThat(audio.title()).contains("English SDH");
          assertThat(audio.handlerName()).contains("");
          assertThat(audio.hearingImpaired()).contains(false);
          var subtitle = success.streams().get(2);
          assertThat(subtitle.title()).contains("Français");
          assertThat(subtitle.handlerName()).contains("SubtitleHandler");
          assertThat(subtitle.hearingImpaired()).contains(true);
          assertThat(subtitle.endTime()).isEmpty();
        }
      }
    }
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.streamarr.transcode.v1.ChromaticityCoordinates coordinates(int x, int y) {
    return com.streamarr.transcode.v1.ChromaticityCoordinates.newBuilder().setX(x).setY(y).build();
  }

  private ProbeOutcome.Success remoteOutcome(ProbeMediaInfo media) throws Exception {
    var outcome = remoteReply(ProbeAttemptResult.newBuilder().setMedia(media));
    assertThat(outcome).isInstanceOf(ProbeOutcome.Success.class);
    return (ProbeOutcome.Success) outcome;
  }

  private ProbeOutcome remoteReply(ProbeAttemptResult.Builder reply) throws Exception {
    return remoteReply(
        dispatched ->
            reply
                .setProbeAttemptId(dispatched.getProbeAttemptId())
                .setProbeVersion(dispatched.getProbeVersion()));
  }

  /** Answers the dispatched request with the reply built from it, and returns the outcome. */
  private ProbeOutcome remoteReply(Function<ProbeRequest, ProbeAttemptResult.Builder> reply)
      throws Exception {
    try (var server = server()) {
      server.start();
      try (var worker = worker(server.port(), 1)) {
        var service = new RemoteFfprobeService(server, SOURCE_NAMESPACE_ID, directory);
        var request = request().build();
        try (var result = BoundedTask.start(() -> service.probe(request))) {
          var dispatched = worker.nextResponse().getStartProbe().getRequest();
          worker.report(reply.apply(dispatched).build());
          return result.await(Duration.ofSeconds(5));
        }
      }
    }
  }

  private static LoopbackProbeWorker worker(int port, int probeVersion) throws Exception {
    return LoopbackProbeWorker.builder()
        .port(port)
        .probeVersion(probeVersion)
        .availableSlots(1)
        .backgroundProbeCapacity(1)
        .build();
  }

  private WorkerSessionServer server() {
    return WorkerSessionServer.builder()
        .eventPublisher(new CapturingEventPublisher())
        .configuration(serverConfigurationBuilder().build())
        .segmentStore(new FakeSegmentStore())
        .meterRegistry(new SimpleMeterRegistry())
        .build();
  }

  private ProbeExecutionRequest.ProbeExecutionRequestBuilder request() {
    return ProbeExecutionRequest.builder()
        .sourcePath(directory.resolve("movie.mkv"))
        .attemptId(UUID.randomUUID())
        .probeVersion(1)
        .priority(ProbePriority.BACKGROUND);
  }
}
