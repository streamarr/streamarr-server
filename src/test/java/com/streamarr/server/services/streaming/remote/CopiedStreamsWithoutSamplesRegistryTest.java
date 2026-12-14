package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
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
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import lombok.Builder;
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
  private final WorkerServices registry =
      WorkerServices.builder()
          .eventPublisher(events)
          .configuration(WorkerSessionServerConfiguration.builder().build())
          .meterRegistry(meterRegistry)
          .heldRequests(new HeldSegmentRequests(new SimpleMeterRegistry()))
          .build();
  private final CommandsToTheWorker worker = new CommandsToTheWorker();
  private UUID workerSessionId;

  @BeforeEach
  void connectH264Worker() {
    workerSessionId = registry.connections.register(WORKER_ID, h264Worker(), worker);
  }

  static Stream<Arguments> copiedStreamsNamedWithoutSamples() {
    return Stream.of(
        Arguments.of(
            Named.of(
                "a copied rendition beside encoded and unselected tracks",
                CopiedStreamsReport.builder()
                    .decision(copyingRenditions())
                    .named(List.of(3, 2, 9, 2))
                    .streamIndexes(Set.of(2, 3, 9))
                    .build())),
        Arguments.of(
            Named.of(
                "the copied multiplexed track and an unselected track",
                CopiedStreamsReport.builder()
                    .decision(copyingMultiplexedAudio())
                    .named(List.of(9, 1, 9))
                    .streamIndexes(Set.of(1, 9))
                    .namesCopiedVideoOrMultiplexedTrack(true)
                    .build())),
        Arguments.of(
            Named.of(
                "a copied audio rendition",
                CopiedStreamsReport.builder()
                    .decision(copyingRenditions())
                    .named(List.of(2))
                    .streamIndexes(Set.of(2))
                    .build())),
        Arguments.of(
            Named.of(
                "a copied audio rendition named twice",
                CopiedStreamsReport.builder()
                    .decision(copyingRenditions())
                    .named(List.of(2, 2))
                    .streamIndexes(Set.of(2))
                    .build())),
        Arguments.of(
            Named.of(
                "a copied audio rendition beside an encoded one",
                CopiedStreamsReport.builder()
                    .decision(copyingRenditions())
                    .named(List.of(2, 3))
                    .streamIndexes(Set.of(2, 3))
                    .build())),
        Arguments.of(
            Named.of(
                "the copied video and a copied audio rendition",
                CopiedStreamsReport.builder()
                    .decision(copyingRenditions())
                    .named(List.of(0, 2))
                    .streamIndexes(Set.of(0, 2))
                    .namesCopiedVideoOrMultiplexedTrack(true)
                    .build())),
        Arguments.of(
            Named.of(
                "the copied multiplexed track",
                CopiedStreamsReport.builder()
                    .decision(copyingMultiplexedAudio())
                    .named(List.of(1))
                    .streamIndexes(Set.of(1))
                    .namesCopiedVideoOrMultiplexedTrack(true)
                    .build())),
        Arguments.of(
            Named.of(
                "the copied multiplexed track beside the encoded video",
                CopiedStreamsReport.builder()
                    .decision(encodingTheVideoBesideACopiedTrack())
                    .named(List.of(1))
                    .streamIndexes(Set.of(1))
                    .namesCopiedVideoOrMultiplexedTrack(true)
                    .build())),
        Arguments.of(
            Named.of(
                "the encoded video and a copied audio rendition",
                CopiedStreamsReport.builder()
                    .decision(encodingTheVideoBesideCopiedRenditions())
                    .named(List.of(0, 2))
                    .streamIndexes(Set.of(0, 2))
                    .build())));
  }

  @ParameterizedTest
  @MethodSource("copiedStreamsNamedWithoutSamples")
  @DisplayName(
      "Should end the stream session's recovery and name every reported stream when a job attempt"
          + " reports a copied stream without samples")
  void shouldEndTheStreamSessionsRecoveryAndNameEveryReportedStreamWhenACopiedStreamHasNoSamples(
      CopiedStreamsReport report) {
    var job = jobRunning(report.decision());

    failWithoutSamples(job, streamsWithoutSamples(report.named()));

    var streamSessionId = fromProto(job.getStreamSessionId());
    assertThat(registry.jobs.terminalFailure(streamSessionId))
        .contains(TranscodeFailure.COPIED_STREAMS_WITHOUT_SAMPLES);
    assertThat(events.getEventsOfType(CopiedStreamsWithoutSamplesEvent.class))
        .containsExactly(
            CopiedStreamsWithoutSamplesEvent.builder()
                .streamSessionId(streamSessionId)
                .jobAttemptId(fromProto(job.getJobAttemptId()))
                .variantLabel("720p")
                .streamIndexes(report.streamIndexes())
                .namesCopiedVideoOrMultiplexedTrack(report.namesCopiedVideoOrMultiplexedTrack())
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
            streamsWithoutSamples(List.of(0, 1))),
        Arguments.of(
            Named.of(
                "a stream index that the copied video does not state", copyingUnindexedVideo()),
            streamsWithoutSamples(List.of(0))),
        Arguments.of(
            Named.of(
                "a stream index that the copied multiplexed track does not state",
                copyingUnindexedMultiplexedAudio()),
            streamsWithoutSamples(List.of(1))),
        Arguments.of(
            Named.of(
                "a stream that the job does not deliver beside its copied multiplexed track",
                copyingMultiplexedAudio()),
            streamsWithoutSamples(List.of(2))));
  }

  @ParameterizedTest
  @MethodSource("failuresThatAReplacementAttemptRecovers")
  @DisplayName(
      "Should keep ordinary recovery when a job attempt without samples names no copied stream")
  void shouldKeepOrdinaryRecoveryWhenAJobAttemptWithoutSamplesNamesNoCopiedStream(
      TranscodeDecision decision, List<SourceStreamWithoutSamples> named) {
    var job = jobRunning(decision);

    failWithoutSamples(job, named);

    assertThat(registry.jobs.terminalFailure(fromProto(job.getStreamSessionId()))).isEmpty();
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

    registry.reports.failJobAttempt(
        WORKER_ID,
        workerSessionId,
        JobAttemptFailed.newBuilder()
            .setJobAttemptId(job.getJobAttemptId())
            .setFailure(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED)
            .addAllStreamsWithoutSamples(streamsWithoutSamples(List.of(2)))
            .build());

    assertThat(registry.jobs.terminalFailure(fromProto(job.getStreamSessionId()))).isEmpty();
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

  private static TranscodeDecision copyingUnindexedMultiplexedAudio() {
    return copyingMultiplexedAudio().toBuilder()
        .setAudio(AudioDecision.newBuilder().setMode(AudioMode.AUDIO_MODE_COPY))
        .build();
  }

  private static TranscodeDecision encodingTheVideoBesideCopiedRenditions() {
    return copyingRenditions().toBuilder()
        .setMode(TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE)
        .setVideo(video(VideoMode.VIDEO_MODE_ENCODE))
        .build();
  }

  private static TranscodeDecision copyingUnindexedVideo() {
    return copyingRenditions().toBuilder()
        .setVideo(video(VideoMode.VIDEO_MODE_COPY).toBuilder().clearStreamIndex())
        .build();
  }

  private static TranscodeDecision encodingTheVideoBesideACopiedTrack() {
    return TranscodeDecision.newBuilder()
        .setMode(TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE)
        .setVideo(video(VideoMode.VIDEO_MODE_ENCODE))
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
    assertThat(registry.placement.dispatch(job, Optional.empty())).isPresent();
    assertThat(worker.commands)
        .as("the worker received the job")
        .anySatisfy(
            command ->
                assertThat(command.getStartVariant().getJob().getJobAttemptId())
                    .isEqualTo(job.getJobAttemptId()));
    return job;
  }

  private void failWithoutSamples(VariantJob job, List<SourceStreamWithoutSamples> named) {
    registry.reports.failJobAttempt(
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

  @Builder
  private record CopiedStreamsReport(
      TranscodeDecision decision,
      List<Integer> named,
      Set<Integer> streamIndexes,
      boolean namesCopiedVideoOrMultiplexedTrack) {}

  private static final class CommandsToTheWorker
      implements StreamObserver<EstablishWorkerSessionResponse> {
    private final List<EstablishWorkerSessionResponse> commands = new CopyOnWriteArrayList<>();

    @Override
    public void onNext(EstablishWorkerSessionResponse value) {
      commands.add(value);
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
