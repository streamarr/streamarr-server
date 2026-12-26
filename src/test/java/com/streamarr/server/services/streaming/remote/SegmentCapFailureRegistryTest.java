package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.Fraction;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.v1.TranscodeExecution;
import com.streamarr.transcode.v1.TranscodeMode;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VariantSpec;
import com.streamarr.transcode.v1.VideoCodecFamily;
import com.streamarr.transcode.v1.VideoDecision;
import com.streamarr.transcode.v1.VideoMode;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

// ADR 0037: every replacement attempt on a copy's keyframe-merged segment list cuts the same
// segments, so a segment over the cap ends the stream session's recovery. An encode on the plain
// grid keeps ordinary recovery, even when the grid's final slot merges into its last segment.
@Tag("UnitTest")
@DisplayName("Segment Cap Failure Registry Tests")
class SegmentCapFailureRegistryTest {

  private static final UUID WORKER_ID = UUID.randomUUID();
  private static final TranscodeExecution EXACT_STARTS =
      TranscodeExecution.newBuilder()
          .setTargetSegmentDurationSeconds(6)
          .setMediaSegmentCount(3)
          .addAllSegmentStartTicks(List.of(0L, 6_006L, 18_018L))
          .setSegmentStartTimeBase(Fraction.newBuilder().setNumerator(1).setDenominator(1_000))
          .build();
  // A source whose video time base is 1/1 stores its keyframe ticks in whole seconds too.
  private static final TranscodeExecution WHOLE_SECOND_KEYFRAME_STARTS =
      TranscodeExecution.newBuilder()
          .setTargetSegmentDurationSeconds(6)
          .setMediaSegmentCount(3)
          .addAllSegmentStartTicks(List.of(0L, 7L, 19L))
          .setSegmentStartTimeBase(Fraction.newBuilder().setNumerator(1).setDenominator(1))
          .build();
  // A video of one frame every two seconds counts its keyframe ticks in the time base 2/1. These
  // open segments at 0, 12 and 24 s, although the ticks alone read like the plain grid's seconds.
  private static final TranscodeExecution TWO_SECOND_KEYFRAME_TICKS =
      TranscodeExecution.newBuilder()
          .setTargetSegmentDurationSeconds(6)
          .setMediaSegmentCount(3)
          .addAllSegmentStartTicks(List.of(0L, 6L, 12L))
          .setSegmentStartTimeBase(Fraction.newBuilder().setNumerator(2).setDenominator(1))
          .build();
  // A source with one keyframe opens one segment, which holds the whole media. Its start reads like
  // the plain grid's too.
  private static final TranscodeExecution ONLY_KEYFRAME_START =
      TranscodeExecution.newBuilder()
          .setTargetSegmentDurationSeconds(6)
          .setMediaSegmentCount(1)
          .addSegmentStartTicks(0L)
          .setSegmentStartTimeBase(Fraction.newBuilder().setNumerator(1).setDenominator(1_000))
          .build();
  // The attempts carry no list when the plain grid merges no slot (ADR 0093).
  private static final TranscodeExecution UNMERGED_PLAIN_GRID =
      TranscodeExecution.newBuilder()
          .setTargetSegmentDurationSeconds(6)
          .setMediaSegmentCount(3)
          .build();
  private static final TranscodeExecution MERGED_PLAIN_GRID_TICKS =
      TranscodeExecution.newBuilder()
          .setTargetSegmentDurationSeconds(6)
          .setMediaSegmentCount(2)
          .addAllSegmentStartTicks(List.of(0L, 6L))
          .setSegmentStartTimeBase(Fraction.newBuilder().setNumerator(1).setDenominator(1))
          .build();

  private final InProcessListener listener = InProcessListener.withDefaults();
  private final WorkerSessions sessions = listener.sessions();
  private ReportingWorker connectedWorker;

  @BeforeEach
  void connectH264Worker() {
    connectedWorker = ReportingWorker.connect(listener, h264Worker(), new DiscardingObserver());
  }

  static Stream<Arguments> encodesOnAMergedPlainGrid() {
    return Stream.of(
        Arguments.of(TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE, MERGED_PLAIN_GRID_TICKS),
        Arguments.of(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE, MERGED_PLAIN_GRID_TICKS));
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"TRANSCODE_MODE_REMUX", "TRANSCODE_MODE_AUDIO_TRANSCODE"})
  @DisplayName("Should end the stream session's recovery when a copy passes the segment cap")
  void shouldEndTheStreamSessionsRecoveryWhenACopyPassesTheSegmentCap(TranscodeMode mode) {
    var job = jobRunning(mode, VideoMode.VIDEO_MODE_COPY, EXACT_STARTS);

    failOverTheCap(job);

    assertThat(sessions.terminalFailure(reg(fromProto(job.getStreamSessionId())), "720p"))
        .contains(TranscodeFailure.SEGMENT_CAP_EXCEEDED);
  }

  @ParameterizedTest
  @MethodSource("encodesOnAMergedPlainGrid")
  @DisplayName(
      "Should keep ordinary recovery when an encode on a plain grid with a merged last segment"
          + " passes the segment cap")
  void shouldKeepOrdinaryRecoveryWhenAnEncodeOnAMergedPlainGridPassesTheSegmentCap(
      TranscodeMode mode, TranscodeExecution execution) {
    var job = jobRunning(mode, VideoMode.VIDEO_MODE_ENCODE, execution);

    failOverTheCap(job);

    assertThat(sessions.terminalFailure(reg(fromProto(job.getStreamSessionId())), "720p"))
        .isEmpty();
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"TRANSCODE_MODE_VIDEO_TRANSCODE", "TRANSCODE_MODE_FULL_TRANSCODE"})
  @DisplayName(
      "Should keep ordinary recovery when an encode on a plain grid without a merged segment passes"
          + " the segment cap")
  void shouldKeepOrdinaryRecoveryWhenAnEncodeOnAnUnmergedPlainGridPassesTheSegmentCap(
      TranscodeMode mode) {
    var job = jobRunning(mode, VideoMode.VIDEO_MODE_ENCODE, UNMERGED_PLAIN_GRID);
    var replacement = job.toBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build();

    failOverTheCap(job);

    assertThat(sessions.terminalFailure(reg(fromProto(job.getStreamSessionId())), "720p"))
        .isEmpty();
    assertThat(sessions.dispatch(registered(replacement), Optional.empty())).isPresent();
  }

  // In Auto, an encoded lower variant beside a copy carries the copy's keyframe-merged starts
  // (ADR 0050), so every replacement attempt cuts the same oversized segment.
  static Stream<Arguments> lowerVariantsOnACopysSegmentList() {
    return Stream.of(
        Arguments.of(TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE, EXACT_STARTS),
        Arguments.of(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE, EXACT_STARTS),
        Arguments.of(TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE, WHOLE_SECOND_KEYFRAME_STARTS),
        Arguments.of(TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE, TWO_SECOND_KEYFRAME_TICKS),
        Arguments.of(TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE, ONLY_KEYFRAME_START));
  }

  @ParameterizedTest
  @MethodSource("lowerVariantsOnACopysSegmentList")
  @DisplayName(
      "Should end the stream session's recovery when a lower variant's encode on the copy's"
          + " segment list passes the segment cap")
  void shouldEndTheStreamSessionsRecoveryWhenALowerVariantOnTheCopysListPassesTheSegmentCap(
      TranscodeMode mode, TranscodeExecution execution) {
    var job = jobRunning(mode, VideoMode.VIDEO_MODE_ENCODE, execution);

    failOverTheCap(job);

    assertThat(sessions.terminalFailure(reg(fromProto(job.getStreamSessionId())), "720p"))
        .contains(TranscodeFailure.SEGMENT_CAP_EXCEEDED);
  }

  // The copy runs another decision than the lower variants beside it (ADR 0050), so the failure
  // that every attempt of a lower variant repeats must not end the copy's recovery.
  @Test
  @DisplayName(
      "Should keep the copy's recovery and end only the lower variants' when a lower variant beside"
          + " the copy passes the segment cap")
  void shouldKeepTheCopysRecoveryAndEndOnlyTheLowerVariantsWhenALowerVariantPassesTheSegmentCap() {
    var lowerVariant =
        jobRunning(
            TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE,
            VideoMode.VIDEO_MODE_ENCODE,
            EXACT_STARTS);
    var streamSession = reg(fromProto(lowerVariant.getStreamSessionId()));
    var copyReplacement =
        job(TranscodeMode.TRANSCODE_MODE_REMUX, VideoMode.VIDEO_MODE_COPY, EXACT_STARTS).toBuilder()
            .setStreamSessionId(lowerVariant.getStreamSessionId())
            .setVariant(VariantSpec.newBuilder().setVariantLabel(StreamSession.defaultVariant()))
            .build();
    var otherLowerVariant =
        lowerVariant.toBuilder()
            .setJobAttemptId(toProto(UUID.randomUUID()))
            .setVariant(VariantSpec.newBuilder().setVariantLabel("480p"))
            .build();

    failOverTheCap(lowerVariant);

    assertThat(sessions.terminalFailure(streamSession, StreamSession.defaultVariant())).isEmpty();
    assertThat(sessions.terminalFailure(streamSession, "480p"))
        .contains(TranscodeFailure.SEGMENT_CAP_EXCEEDED);
    assertThat(sessions.dispatch(registered(copyReplacement), Optional.empty())).isPresent();
    assertThat(sessions.dispatch(registered(otherLowerVariant), Optional.empty())).isEmpty();
  }

  private VariantJob jobRunning(
      TranscodeMode mode, VideoMode videoMode, TranscodeExecution execution) {
    var job = job(mode, videoMode, execution);
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    return job;
  }

  private static VariantJob job(
      TranscodeMode mode, VideoMode videoMode, TranscodeExecution execution) {
    return VariantJob.newBuilder()
        .setStreamSessionId(toProto(UUID.randomUUID()))
        .setJobId(toProto(UUID.randomUUID()))
        .setJobAttemptId(toProto(UUID.randomUUID()))
        .setSource(
            MediaSourceRef.newBuilder()
                .setSourceNamespaceId(toProto(SOURCE_NAMESPACE_ID))
                .setRelativeKey("movie.mkv"))
        .setVariant(VariantSpec.newBuilder().setVariantLabel("720p"))
        .setDecision(
            TranscodeDecision.newBuilder()
                .setMode(mode)
                .setVideo(
                    VideoDecision.newBuilder()
                        .setMode(videoMode)
                        .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264)))
        .setExecution(execution)
        .build();
  }

  private void failOverTheCap(VariantJob job) {
    connectedWorker.reportFailed(
        JobAttemptFailed.newBuilder()
            .setJobAttemptId(job.getJobAttemptId())
            .setFailure(JobAttemptFailure.JOB_ATTEMPT_FAILURE_SEGMENT_CAP_EXCEEDED)
            .build());
  }

  private static WorkerRegistration h264Worker() {
    return WorkerRegistration.newBuilder()
        .setWorker(
            WorkerIdentity.newBuilder()
                .setWorkerId(toProto(WORKER_ID))
                .setBootId(toProto(UUID.randomUUID())))
        .setCapabilities(
            WorkerCapabilities.newBuilder()
                .addSourceNamespaceIds(toProto(SOURCE_NAMESPACE_ID))
                .addVideoEncoders(
                    softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264")))
        .setAvailableSlots(1)
        .build();
  }

  private static final class DiscardingObserver
      implements StreamObserver<EstablishWorkerSessionResponse> {
    @Override
    public void onNext(EstablishWorkerSessionResponse value) {
      // The tests read the outcome from the server, not from the commands sent to the worker.
    }

    @Override
    public void onError(Throwable throwable) {
      throw new AssertionError("The worker should remain connected", throwable);
    }

    @Override
    public void onCompleted() {
      throw new AssertionError("The worker should remain connected");
    }
  }
}
