package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.WORKER_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.variantJob;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.Duration;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VideoCodecFamily;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Optional;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Worker Capacity Meters Tests")
class WorkerCapacityMetersTest {

  private static final String MISSING_ENCODER_METRIC = "streamarr.streaming.missing_encoder";

  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final ScriptedSegmentStore store = new ScriptedSegmentStore();
  private final InProcessListener listener =
      InProcessListener.serving(
          InProcessListener.defaultSessions().meterRegistry(meterRegistry).segmentStore(store));

  @Test
  @DisplayName(
      "Should keep the replacing session's meters when the replaced session disconnects late")
  void shouldKeepTheReplacingSessionsMetersWhenTheReplacedSessionDisconnectsLate() {
    var replaced = ReportingWorker.connect(listener, registration(WORKER_ID, 1));
    ReportingWorker.connect(listener, registration(WORKER_ID, 3));

    replaced.disconnect();

    assertThat(workerGauge("streamarr.streaming.playback_slots")).isEqualTo(3);
  }

  @Test
  @DisplayName(
      "Should report no production speed when the worker reconnects during the segment's"
          + " publication")
  void shouldReportNoProductionSpeedWhenTheWorkerReconnectsDuringTheSegmentsPublication() {
    var worker = ReportingWorker.connect(listener, registration());
    var job = dispatchedJob();
    store.publishNextAs(() -> {
      ReportingWorker.connect(listener, registration());
      return SegmentPublication.PUBLISHED;
    });

    var outcome = worker.upload(timedSegmentOf(worker, job));

    assertThat(outcome.isOk()).isTrue();
    assertThat(productionSpeedCount()).isZero();
  }

  static Stream<Arguments> untimedSegments() {
    return Stream.of(
        Arguments.of(
            "no production time",
            (UnaryOperator<SegmentUploadMetadata.Builder>)
                SegmentUploadMetadata.Builder::clearProductionTime),
        Arguments.of(
            "no media duration",
            (UnaryOperator<SegmentUploadMetadata.Builder>)
                SegmentUploadMetadata.Builder::clearMediaDuration));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("untimedSegments")
  @DisplayName("Should report no production speed when a media segment carries no timing")
  void shouldReportNoProductionSpeedWhenAMediaSegmentCarriesNoTiming(
      String timing, UnaryOperator<SegmentUploadMetadata.Builder> untimed) {
    var worker = ReportingWorker.connect(listener, registration());
    var job = dispatchedJob();

    var outcome = worker.upload(untimed.apply(timedSegmentOf(worker, job)));

    assertThat(outcome.isOk()).isTrue();
    assertThat(productionSpeedCount()).isZero();
  }

  @Test
  @DisplayName(
      "Should report each codec family that the server encodes and the worker has no encoder for"
          + " when the worker connects")
  void shouldReportEachCodecFamilyThatTheServerEncodesAndTheWorkerLacksWhenTheWorkerConnects() {
    ReportingWorker.connect(
        listener,
        registration(WORKER_ID, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "x")));

    assertThat(missingEncoder("av1")).isOne();
    assertThat(missingEncoder("hevc")).isOne();
    assertThat(missingEncoder("h264")).isZero();
    assertThat(meterRegistry.find(MISSING_ENCODER_METRIC).gauges()).hasSize(3);
  }

  @Test
  @DisplayName("Should report no missing encoder when the worker reconnects with every encoder")
  void shouldReportNoMissingEncoderWhenTheWorkerReconnectsWithEveryEncoder() {
    ReportingWorker.connect(
        listener,
        registration(WORKER_ID, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "x")));

    ReportingWorker.connect(
        listener,
        registration(
            WORKER_ID,
            softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264"),
            softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC, "libx265"),
            softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "libsvtav1")));

    assertThat(missingEncoder("av1")).isZero();
    assertThat(missingEncoder("hevc")).isZero();
    assertThat(missingEncoder("h264")).isZero();
    assertThat(meterRegistry.find(MISSING_ENCODER_METRIC).gauges()).hasSize(3);
  }

  private VariantJob dispatchedJob() {
    var job = variantJob();
    assertThat(listener.sessions().dispatch(registered(job), Optional.empty())).isPresent();
    return job;
  }

  private static SegmentUploadMetadata.Builder timedSegmentOf(
      ReportingWorker worker, VariantJob job) {
    return worker
        .segmentOf(job, SegmentNames.mediaSegmentName(0))
        .setMediaDuration(Duration.newBuilder().setSeconds(6))
        .setProductionTime(Duration.newBuilder().setSeconds(2));
  }

  private double workerGauge(String name) {
    return meterRegistry.get(name).tag("worker", WORKER_ID.toString()).gauge().value();
  }

  private double missingEncoder(String codecFamily) {
    return meterRegistry
        .get(MISSING_ENCODER_METRIC)
        .tag("worker", WORKER_ID.toString())
        .tag("codec_family", codecFamily)
        .gauge()
        .value();
  }

  private long productionSpeedCount() {
    return meterRegistry
        .get("streamarr.streaming.production_speed")
        .tag("worker", WORKER_ID.toString())
        .summary()
        .count();
  }
}
