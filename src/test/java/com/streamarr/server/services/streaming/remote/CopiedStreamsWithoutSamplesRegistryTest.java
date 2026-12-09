package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.services.streaming.HeldSegmentRequests;
import com.streamarr.server.services.streaming.events.CopiedStreamsWithoutSamplesEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.transcode.v1.AudioDecision;
import com.streamarr.transcode.v1.AudioFeature;
import com.streamarr.transcode.v1.AudioMode;
import com.streamarr.transcode.v1.AudioRendition;
import com.streamarr.transcode.v1.AudioRenditions;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.SourceStreamWithoutSamples;
import com.streamarr.transcode.v1.TranscodeDecision;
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
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

// ADR 0094: a replacement attempt copies the same packets, so a copied stream without a sample
// fails it again. A stream that the job encodes is padded, which a replacement attempt can do.
@Tag("UnitTest")
@DisplayName("Copied Streams Without Samples Registry Tests")
class CopiedStreamsWithoutSamplesRegistryTest {

  private static final UUID WORKER_ID = UUID.randomUUID();
  private static final String TERMINAL_FAILURES =
      "streamarr.streaming.terminal_job_attempt_failures";

  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final LiveWorkerConnectionRegistry registry =
      LiveWorkerConnectionRegistry.builder()
          .eventPublisher(events)
          .configuration(WorkerSessionServerConfiguration.builder().build())
          .meterRegistry(meterRegistry)
          .heldRequests(new HeldSegmentRequests(new SimpleMeterRegistry()))
          .build();
  private UUID workerSessionId;

  @BeforeEach
  void connectH264Worker() {
    workerSessionId = registry.register(WORKER_ID, h264Worker(), new DiscardingObserver());
  }

  static Stream<Arguments> copiedStreamsNamedWithoutSamples() {
    return Stream.of(
        Arguments.of(
            Named.of("a copied audio rendition", copyingRenditions()), List.of(2), Set.of(2)),
        Arguments.of(
            Named.of("the copied video and a copied audio rendition", copyingRenditions()),
            List.of(0, 2),
            Set.of(0, 2)),
        Arguments.of(
            Named.of("a copied audio rendition beside an encoded one", copyingRenditions()),
            List.of(2, 3),
            Set.of(2)),
        Arguments.of(
            Named.of("the copied multiplexed track", copyingMultiplexedAudio()),
            List.of(1),
            Set.of(1)));
  }

  @ParameterizedTest
  @MethodSource("copiedStreamsNamedWithoutSamples")
  @DisplayName(
      "Should end the stream session's recovery and name the copied streams when a job attempt"
          + " reports a copied stream without samples")
  void shouldEndTheStreamSessionsRecoveryAndNameTheCopiedStreamsWhenACopiedStreamHasNoSamples(
      TranscodeDecision decision, List<Integer> named, Set<Integer> copied) {
    var job = jobRunning(decision);

    failWithoutSamples(job, streamsWithoutSamples(named));

    var streamSessionId = fromProto(job.getStreamSessionId());
    assertThat(registry.terminalFailure(streamSessionId))
        .contains(TranscodeFailure.COPIED_STREAMS_WITHOUT_SAMPLES);
    assertThat(events.getEventsOfType(CopiedStreamsWithoutSamplesEvent.class))
        .containsExactly(
            CopiedStreamsWithoutSamplesEvent.builder()
                .streamSessionId(streamSessionId)
                .jobAttemptId(fromProto(job.getJobAttemptId()))
                .variantLabel("720p")
                .streamIndexes(copied)
                .build());
    assertThat(events.getEventsOfType(TerminalTranscodeFailureEvent.class)).isEmpty();
    assertThat(
            meterRegistry
                .get(TERMINAL_FAILURES)
                .tag("reason", "copied_streams_without_samples")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  static Stream<Arguments> failuresThatAReplacementAttemptRecovers() {
    var withoutIndex = SourceStreamWithoutSamples.getDefaultInstance();
    return Stream.of(
        Arguments.of(Named.of("no stream", copyingRenditions()), List.of()),
        Arguments.of(
            Named.of("only entries without a stream index", copyingRenditions()),
            List.of(withoutIndex, withoutIndex)),
        Arguments.of(
            Named.of("only an encoded audio rendition", copyingRenditions()),
            streamsWithoutSamples(List.of(3))),
        Arguments.of(
            Named.of("only the encoded video and its encoded track", encodingEverything()),
            streamsWithoutSamples(List.of(0, 1))));
  }

  @ParameterizedTest
  @MethodSource("failuresThatAReplacementAttemptRecovers")
  @DisplayName(
      "Should keep ordinary recovery when a job attempt without samples names no copied stream")
  void shouldKeepOrdinaryRecoveryWhenAJobAttemptWithoutSamplesNamesNoCopiedStream(
      TranscodeDecision decision, List<SourceStreamWithoutSamples> named) {
    var job = jobRunning(decision);

    failWithoutSamples(job, named);

    assertThat(registry.terminalFailure(fromProto(job.getStreamSessionId()))).isEmpty();
    assertThat(events.getEventsOfType(CopiedStreamsWithoutSamplesEvent.class)).isEmpty();
    assertThat(events.getEventsOfType(TerminalTranscodeFailureEvent.class)).isEmpty();
    assertThat(meterRegistry.find(TERMINAL_FAILURES).counters()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep ordinary recovery when a job attempt that failed another way names a copied"
          + " stream without samples")
  void shouldKeepOrdinaryRecoveryWhenAJobAttemptThatFailedAnotherWayNamesACopiedStream() {
    var job = jobRunning(copyingRenditions());

    registry.failJobAttempt(
        WORKER_ID,
        workerSessionId,
        JobAttemptFailed.newBuilder()
            .setJobAttemptId(job.getJobAttemptId())
            .setFailure(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED)
            .addAllStreamsWithoutSamples(streamsWithoutSamples(List.of(2)))
            .build());

    assertThat(registry.terminalFailure(fromProto(job.getStreamSessionId()))).isEmpty();
    assertThat(events.getEventsOfType(CopiedStreamsWithoutSamplesEvent.class)).isEmpty();
  }

  // Stream 0 is the copied video, streams 1 and 2 are copied renditions, and stream 3 is encoded.
  private static TranscodeDecision copyingRenditions() {
    return TranscodeDecision.newBuilder()
        .setMode(TranscodeMode.TRANSCODE_MODE_REMUX)
        .setVideo(video(VideoMode.VIDEO_MODE_COPY))
        .setAudioRenditions(
            AudioRenditions.newBuilder()
                .setDefaultTrackStreamIndex(1)
                .putAllRenditionsByStreamIndex(
                    Map.of(
                        1, rendition(AudioMode.AUDIO_MODE_COPY),
                        2, rendition(AudioMode.AUDIO_MODE_COPY),
                        3, rendition(AudioMode.AUDIO_MODE_TRANSCODE))))
        .build();
  }

  private static TranscodeDecision copyingMultiplexedAudio() {
    return TranscodeDecision.newBuilder()
        .setMode(TranscodeMode.TRANSCODE_MODE_REMUX)
        .setVideo(video(VideoMode.VIDEO_MODE_COPY))
        .setAudio(AudioDecision.newBuilder().setMode(AudioMode.AUDIO_MODE_COPY).setStreamIndex(1))
        .build();
  }

  private static TranscodeDecision encodingEverything() {
    return TranscodeDecision.newBuilder()
        .setMode(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE)
        .setVideo(video(VideoMode.VIDEO_MODE_ENCODE))
        .setAudio(
            AudioDecision.newBuilder().setMode(AudioMode.AUDIO_MODE_TRANSCODE).setStreamIndex(1))
        .build();
  }

  private static VideoDecision video(VideoMode mode) {
    return VideoDecision.newBuilder()
        .setMode(mode)
        .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264)
        .setStreamIndex(0)
        .build();
  }

  private static AudioRendition rendition(AudioMode mode) {
    return AudioRendition.newBuilder()
        .setDecision(AudioDecision.newBuilder().setMode(mode))
        .build();
  }

  private static List<SourceStreamWithoutSamples> streamsWithoutSamples(List<Integer> indexes) {
    return indexes.stream()
        .map(index -> SourceStreamWithoutSamples.newBuilder().setStreamIndex(index).build())
        .toList();
  }

  private VariantJob jobRunning(TranscodeDecision decision) {
    var job =
        VariantJob.newBuilder()
            .setStreamSessionId(toProto(UUID.randomUUID()))
            .setJobId(toProto(UUID.randomUUID()))
            .setJobAttemptId(toProto(UUID.randomUUID()))
            .setSource(
                MediaSourceRef.newBuilder()
                    .setSourceNamespaceId(toProto(SOURCE_NAMESPACE_ID))
                    .setRelativeKey("movie.mkv"))
            .setVariant(VariantSpec.newBuilder().setVariantLabel("720p"))
            .setDecision(decision)
            .build();
    assertThat(registry.dispatch(job)).isPresent();
    return job;
  }

  private void failWithoutSamples(VariantJob job, List<SourceStreamWithoutSamples> named) {
    registry.failJobAttempt(
        WORKER_ID,
        workerSessionId,
        JobAttemptFailed.newBuilder()
            .setJobAttemptId(job.getJobAttemptId())
            .setFailure(JobAttemptFailure.JOB_ATTEMPT_FAILURE_STREAM_WITHOUT_SAMPLES)
            .addAllStreamsWithoutSamples(named)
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
                .addAudioFeatures(AudioFeature.AUDIO_FEATURE_RENDITIONS)
                .addVideoEncoders(
                    softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264")))
        .setAvailableSlots(1)
        .build();
  }

  private static final class DiscardingObserver
      implements StreamObserver<EstablishWorkerSessionResponse> {
    @Override
    public void onNext(EstablishWorkerSessionResponse value) {
      // The tests read the outcome from the registry and its events.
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
