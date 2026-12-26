package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.fixtures.StoredSegments.acceptedStreamSessionIn;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.ByteString;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamSessionFolders;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.events.AudioRenditionSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.JobAttemptProgressedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import com.streamarr.transcode.v1.AudioDecision;
import com.streamarr.transcode.v1.AudioFeature;
import com.streamarr.transcode.v1.AudioMode;
import com.streamarr.transcode.v1.AudioRendition;
import com.streamarr.transcode.v1.AudioRenditionSegment;
import com.streamarr.transcode.v1.AudioRenditions;
import com.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.JobAttemptStopped;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.SegmentContentType;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import com.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.v1.TranscodeExecution;
import com.streamarr.transcode.v1.TranscodeMode;
import com.streamarr.transcode.v1.UploadSegmentRequest;
import com.streamarr.transcode.v1.UploadSegmentResponse;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VariantSpec;
import com.streamarr.transcode.v1.VideoCodecFamily;
import com.streamarr.transcode.v1.VideoDecision;
import com.streamarr.transcode.v1.VideoMode;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import com.streamarr.transcode.v1.WorkerVerifiedVideoEncoder;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Audio Rendition Upload Tests")
class AudioRenditionUploadTest {

  private static final String ENCODED_VARIANT = "720p";
  private static final WorkerVerifiedVideoEncoder LIBX264 =
      softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264");

  @TempDir Path segmentFolder;

  @Test
  @DisplayName(
      "Should store each audio rendition's segments under its stream index beside the variant's"
          + " segments when a job attempt uploads them")
  void shouldStoreEachAudioRenditionsSegmentsUnderItsStreamIndexWhenAJobAttemptUploadsThem()
      throws Exception {
    var worker = RenditionWorker.connect(segmentFolder);
    var job = worker.dispatch(ENCODED_VARIANT);
    var stereoInit = "ftyp moov of the stereo track".getBytes();
    var surroundInit = "ftyp moov of the 5.1 track".getBytes();
    var surroundSegment = "moof mdat of the 5.1 track's segment 0".getBytes();
    var videoSegment = "moof mdat of the 720p video's segment 0".getBytes();

    var answers =
        List.of(
            worker.upload(rendition(worker, job, 1).setSegmentName("init.mp4"), stereoInit),
            worker.upload(rendition(worker, job, 2).setSegmentName("init.mp4"), surroundInit),
            worker.upload(
                rendition(worker, job, 2).setSegmentName("segment0.m4s"), surroundSegment),
            worker.upload(
                variantSegment(worker, job).setSegmentName("segment0.m4s"), videoSegment));

    assertThat(answers)
        .extracting(Answer::acceptedLengthBytes)
        .containsExactly(
            (long) stereoInit.length,
            (long) surroundInit.length,
            (long) surroundSegment.length,
            (long) videoSegment.length);
    assertThat(worker.stored("audio/1/init.mp4")).isEqualTo(stereoInit);
    assertThat(worker.stored("audio/2/init.mp4")).isEqualTo(surroundInit);
    assertThat(worker.stored("audio/2/segment0.m4s")).isEqualTo(surroundSegment);
    assertThat(worker.stored("720p/segment0.m4s")).isEqualTo(videoSegment);
    assertThat(worker.isRunning(job)).isTrue();
  }

  // Every running variant writes every audio track, and the copy that arrives first is the one
  // that players fetch (#1025).
  @Test
  @DisplayName(
      "Should keep the first copy of an audio rendition's segment and accept the upload's whole"
          + " length when another variant's job attempt uploads the segment again")
  void shouldKeepTheFirstCopyOfARenditionsSegmentWhenAnotherVariantsJobAttemptUploadsItAgain()
      throws Exception {
    var worker = RenditionWorker.connect(segmentFolder);
    var copiedVideo = worker.dispatch(StreamSession.defaultVariant());
    var encodedVideo = worker.dispatch(ENCODED_VARIANT);
    var firstCopy = "moof mdat of segment 3".getBytes();
    var laterCopy = "moof mdat of segment 3 from the 720p variant".getBytes();
    worker.upload(rendition(worker, copiedVideo, 2).setSegmentName("segment3.m4s"), firstCopy);

    var answer =
        worker.upload(rendition(worker, encodedVideo, 2).setSegmentName("segment3.m4s"), laterCopy);

    assertThat(answer.acceptedLengthBytes()).isEqualTo(laterCopy.length);
    assertThat(worker.stored("audio/2/segment3.m4s")).isEqualTo(firstCopy);
    assertThat(worker.events().getEventsOfType(AudioRenditionSegmentStoredEvent.class))
        .containsExactly(
            storedEvent(copiedVideo, 2, "segment3.m4s"),
            storedEvent(encodedVideo, 2, "segment3.m4s"));
    assertThat(worker.isRunning(encodedVideo)).isTrue();
  }

  @Test
  @DisplayName(
      "Should accept an audio rendition's initialization segment from another variant's job"
          + " attempt when it matches the stored one")
  void shouldAcceptARenditionsInitializationSegmentFromAnotherVariantWhenItMatchesTheStoredOne()
      throws Exception {
    var worker = RenditionWorker.connect(segmentFolder);
    var copiedVideo = worker.dispatch(StreamSession.defaultVariant());
    var encodedVideo = worker.dispatch(ENCODED_VARIANT);
    var initialization = "ftyp moov of the 5.1 track".getBytes();
    worker.upload(rendition(worker, copiedVideo, 2).setSegmentName("init.mp4"), initialization);

    var answer =
        worker.upload(
            rendition(worker, encodedVideo, 2).setSegmentName("init.mp4"), initialization);

    assertThat(answer.acceptedLengthBytes()).isEqualTo(initialization.length);
    assertThat(worker.isRunning(encodedVideo)).isTrue();
    assertThat(InitializationSegmentMismatchMetric.count(worker.meterRegistry())).isZero();
  }

  @Test
  @DisplayName(
      "Should refuse an audio rendition's initialization segment and stop its job attempt when it"
          + " differs from the one another variant stored")
  void shouldRefuseARenditionsInitializationSegmentAndStopItsJobAttemptWhenItDiffers()
      throws Exception {
    var worker = RenditionWorker.connect(segmentFolder);
    var copiedVideo = worker.dispatch(StreamSession.defaultVariant());
    var encodedVideo = worker.dispatch(ENCODED_VARIANT);
    var stored = "ftyp moov of the 5.1 track".getBytes();
    var differing = "ftyp moov of the 5.1 track from another encoder".getBytes();
    worker.upload(rendition(worker, copiedVideo, 2).setSegmentName("init.mp4"), stored);

    var answer =
        worker.upload(rendition(worker, encodedVideo, 2).setSegmentName("init.mp4"), differing);

    assertThat(answer.status()).isEqualTo(Status.Code.FAILED_PRECONDITION);
    assertThat(worker.stored("audio/2/init.mp4")).isEqualTo(stored);
    assertThat(worker.isRunning(encodedVideo)).isFalse();
    assertThat(worker.isRunning(copiedVideo)).isTrue();
    assertThat(worker.stopsSentFor(encodedVideo)).isOne();
    assertThat(InitializationSegmentMismatchMetric.count(worker.meterRegistry())).isOne();
    assertThat(worker.events().getEventsOfType(AudioRenditionSegmentStoredEvent.class))
        .containsExactly(storedEvent(copiedVideo, 2, "init.mp4"));
  }

  @ParameterizedTest
  @CsvSource({"1, 2", "2, 1"})
  @DisplayName(
      "Should refuse a replacement attempt when its initialization segment differs for either"
          + " audio rendition of the same variant")
  void shouldRefuseAReplacementAttemptWhenItsInitDiffersForEitherRenditionOfTheSameVariant(
      int matchingStream, int differingStream) throws Exception {
    var worker = RenditionWorker.connect(segmentFolder);
    var first = worker.dispatch(StreamSession.defaultVariant());
    var stereo = "ftyp moov 2.0".getBytes();
    var surround = "ftyp moov 5.1".getBytes();
    worker.upload(rendition(worker, first, 1).setSegmentName("init.mp4"), stereo);
    worker.upload(rendition(worker, first, 2).setSegmentName("init.mp4"), surround);
    var replacement = worker.replaceAt(first, 10);
    var matchingBytes = matchingStream == 1 ? stereo : surround;
    var accepted =
        worker.upload(
            rendition(worker, replacement, matchingStream).setSegmentName("init.mp4"),
            matchingBytes);
    assertThat(accepted.acceptedLengthBytes()).isEqualTo(matchingBytes.length);
    assertThat(worker.isRunning(replacement)).isTrue();

    var answer =
        worker.upload(
            rendition(worker, replacement, differingStream).setSegmentName("init.mp4"),
            matchingBytes);

    assertThat(answer.status()).isEqualTo(Status.Code.FAILED_PRECONDITION);
    assertThat(worker.stored("audio/1/init.mp4")).isEqualTo(stereo);
    assertThat(worker.stored("audio/2/init.mp4")).isEqualTo(surround);
    assertThat(worker.isRunning(replacement)).isFalse();
    assertThat(worker.stopsSentFor(replacement)).isOne();
    assertThat(InitializationSegmentMismatchMetric.count(worker.meterRegistry())).isOne();
    assertThat(worker.events().getEventsOfType(AudioRenditionSegmentStoredEvent.class))
        .containsExactly(
            storedEvent(first, 1, "init.mp4"),
            storedEvent(first, 2, "init.mp4"),
            storedEvent(replacement, matchingStream, "init.mp4"));
  }

  // The worker reads a job's audio renditions by stream index, and every job of a stream session
  // names a track by the same number (#1025).
  @ParameterizedTest(name = "{0}")
  @MethodSource("streamsThatAreNotRenditionsOfTheJob")
  @DisplayName(
      "Should refuse an audio rendition's segment without storing it when its stream is not an"
          + " audio rendition of the job")
  void shouldRefuseARenditionsSegmentWithoutStoringItWhenItsStreamIsNotARenditionOfTheJob(
      String description, TranscodeDecision decision, int streamIndex) throws Exception {
    var worker = RenditionWorker.connect(segmentFolder);
    var job = worker.dispatch(StreamSession.defaultVariant(), decision);

    var answer =
        worker.upload(
            rendition(worker, job, streamIndex).setSegmentName("segment0.m4s"),
            "moof mdat".getBytes());

    assertThat(answer.status()).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(worker.storesNoSegment()).isTrue();
  }

  private static Stream<Arguments> streamsThatAreNotRenditionsOfTheJob() {
    return Stream.of(
        Arguments.of("a stream that the job's renditions do not list", renditionsDecision(), 3),
        Arguments.of(
            "a job whose audio is multiplexed",
            TranscodeDecision.newBuilder()
                .setMode(TranscodeMode.TRANSCODE_MODE_REMUX)
                .setVideo(copiedH264())
                .setAudio(copiedTrack("aac", 2).setStreamIndex(1))
                .build(),
            1));
  }

  @Test
  @DisplayName(
      "Should refuse an audio rendition's segment as invalid without storing it when it names no"
          + " stream or no fMP4 segment")
  void shouldRefuseARenditionsSegmentAsInvalidWithoutStoringItWhenItNamesNoStreamOrNoFmp4Segment()
      throws Exception {
    var worker = RenditionWorker.connect(segmentFolder);
    var job = worker.dispatch(StreamSession.defaultVariant());
    var withoutAStream =
        worker
            .metadata(job)
            .setAudioRenditionSegment(AudioRenditionSegment.getDefaultInstance())
            .setSegmentName("segment0.m4s");
    var notAnFmp4Segment = rendition(worker, job, 2).setSegmentName("segment0.ts");

    var answers =
        List.of(
            worker.upload(withoutAStream, "moof mdat".getBytes()),
            worker.upload(notAnFmp4Segment, "a transport stream".getBytes()));

    assertThat(answers).extracting(Answer::status).containsOnly(Status.Code.INVALID_ARGUMENT);
    assertThat(worker.storesNoSegment()).isTrue();
  }

  // A rendition's segment is no output of the variant, whose production and range follow its
  // own segments (#1025).
  @Test
  @DisplayName(
      "Should announce each stored audio rendition segment with its job attempt's start, and credit"
          + " none to the variant, when a job attempt uploads it")
  void shouldAnnounceEachStoredRenditionSegmentWithItsAttemptsStartWhenAJobAttemptUploadsIt()
      throws Exception {
    var worker = RenditionWorker.connect(segmentFolder);
    var job = worker.dispatchFrom(ENCODED_VARIANT, 4);

    worker.upload(rendition(worker, job, 2).setSegmentName("init.mp4"), "ftyp moov".getBytes());
    worker.upload(rendition(worker, job, 2).setSegmentName("segment4.m4s"), "moof".getBytes());

    var events = worker.events();
    assertThat(events.getEventsOfType(AudioRenditionSegmentStoredEvent.class))
        .containsExactly(storedEvent(job, 2, "init.mp4"), storedEvent(job, 2, "segment4.m4s"));
    assertThat(events.getEventsOfType(MediaSegmentPublishedEvent.class)).isEmpty();
    assertThat(events.getEventsOfType(MediaSegmentStoredEvent.class)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should leave the variant's production speed, stall clock and held requests alone when a job"
          + " attempt uploads an audio rendition's segment")
  void shouldLeaveTheVariantsProductionSpeedStallClockAndHeldRequestsAloneWhenARenditionUploads()
      throws Exception {
    var worker = RenditionWorker.connect(segmentFolder);
    var job = worker.dispatch(ENCODED_VARIANT);
    var wake = worker.heldRequests().nextWake(reg(worker.streamSessionId()), ENCODED_VARIANT);

    var answer =
        worker.upload(
            rendition(worker, job, 2)
                .setSegmentName("segment0.m4s")
                .setMediaDuration(protoSeconds(6))
                .setProductionTime(protoSeconds(2)),
            "moof mdat".getBytes());

    assertThat(answer.acceptedLengthBytes()).isEqualTo("moof mdat".length());
    assertThat(worker.productionSpeedCount()).isZero();
    assertThat(worker.events().getEventsOfType(JobAttemptProgressedEvent.class)).isEmpty();
    assertThat(wake.await(Duration.ZERO)).isFalse();
  }

  @Test
  @DisplayName(
      "Should wake the requests held on an audio rendition, and on no other rendition, when a job"
          + " attempt stores that rendition's segment")
  void shouldWakeTheRequestsHeldOnAnAudioRenditionWhenAJobAttemptStoresThatRenditionsSegment()
      throws Exception {
    var worker = RenditionWorker.connect(segmentFolder);
    var job = worker.dispatch(ENCODED_VARIANT);
    var surround = worker.heldRequests().nextAudioRenditionWake(reg(worker.streamSessionId()), 2);
    var stereo = worker.heldRequests().nextAudioRenditionWake(reg(worker.streamSessionId()), 1);

    var answer =
        worker.upload(
            rendition(worker, job, 2).setSegmentName("segment0.m4s"), "moof mdat".getBytes());

    assertThat(answer.acceptedLengthBytes()).isEqualTo("moof mdat".length());
    assertThat(surround.await(Duration.ZERO)).isTrue();
    assertThat(stereo.await(Duration.ZERO)).isFalse();
  }

  // The end of a stream session removes it before it stops the job attempts.
  @Test
  @DisplayName(
      "Should refuse an audio rendition's segment and tell nobody when its stream session ended"
          + " before its job attempt was stopped")
  void shouldRefuseARenditionsSegmentAndTellNobodyWhenItsStreamSessionEnded() throws Exception {
    var worker = RenditionWorker.connect(segmentFolder);
    var job = worker.dispatch(ENCODED_VARIANT);
    worker.streamSessions().remove(reg(worker.streamSessionId()));
    var wake = worker.heldRequests().nextAudioRenditionWake(reg(worker.streamSessionId()), 2);

    var answer =
        worker.upload(
            rendition(worker, job, 2).setSegmentName("segment0.m4s"), "moof mdat".getBytes());

    assertThat(answer.status()).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(worker.events().getEventsOfType(AudioRenditionSegmentStoredEvent.class)).isEmpty();
    assertThat(wake.await(Duration.ZERO)).isFalse();
  }

  private static SegmentUploadMetadata.Builder rendition(
      RenditionWorker worker, VariantJob job, int streamIndex) {
    return worker
        .metadata(job)
        .setAudioRenditionSegment(AudioRenditionSegment.newBuilder().setStreamIndex(streamIndex));
  }

  private static SegmentUploadMetadata.Builder variantSegment(
      RenditionWorker worker, VariantJob job) {
    return worker.metadata(job).setContentType(SegmentContentType.SEGMENT_CONTENT_TYPE_VIDEO_MP4);
  }

  private static AudioRenditionSegmentStoredEvent storedEvent(
      VariantJob job, int streamIndex, String segmentName) {
    return AudioRenditionSegmentStoredEvent.builder()
        .registration(reg(fromProto(job.getStreamSessionId())))
        .jobAttemptId(fromProto(job.getJobAttemptId()))
        .startSequenceNumber(job.getExecution().getStartSequenceNumber())
        .streamIndex(streamIndex)
        .segmentName(segmentName)
        .build();
  }

  // The video is copied, the stereo AAC track at stream 1 plays by default, and the AC-3 5.1 track
  // at stream 2 is a second rendition.
  private static TranscodeDecision renditionsDecision() {
    return TranscodeDecision.newBuilder()
        .setMode(TranscodeMode.TRANSCODE_MODE_REMUX)
        .setVideo(copiedH264())
        .setAudioRenditions(renditions())
        .build();
  }

  private static TranscodeDecision encodedVideoRenditionsDecision() {
    return TranscodeDecision.newBuilder()
        .setMode(TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE)
        .setVideo(
            VideoDecision.newBuilder()
                .setMode(VideoMode.VIDEO_MODE_ENCODE)
                .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264))
        .setAudioRenditions(renditions())
        .build();
  }

  private static AudioRenditions renditions() {
    return AudioRenditions.newBuilder()
        .setDefaultTrackStreamIndex(1)
        .putRenditionsByStreamIndex(
            1, AudioRendition.newBuilder().setDecision(copiedTrack("aac", 2)).build())
        .putRenditionsByStreamIndex(
            2, AudioRendition.newBuilder().setDecision(copiedTrack("ac3", 6)).build())
        .build();
  }

  private static VideoDecision.Builder copiedH264() {
    return VideoDecision.newBuilder()
        .setMode(VideoMode.VIDEO_MODE_COPY)
        .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264);
  }

  private static AudioDecision.Builder copiedTrack(String codec, int channels) {
    return AudioDecision.newBuilder()
        .setMode(AudioMode.AUDIO_MODE_COPY)
        .setCodec(codec)
        .setChannels(channels);
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.google.protobuf.Duration protoSeconds(long seconds) {
    return com.google.protobuf.Duration.newBuilder().setSeconds(seconds).build();
  }

  // A worker that lists audio renditions and encodes H.264 in software with one slot, connected
  // through the service to a segment store on disk. Its jobs share one stream session.
  @Builder
  private record RenditionWorker(
      UUID workerId,
      WorkerIdentity worker,
      UUID workerSessionId,
      UUID sourceNamespaceId,
      UUID streamSessionId,
      WorkerSessions sessions,
      WorkerSessionGrpcService service,
      LocalSegmentStore segmentStore,
      Path segmentFolder,
      CapturingEventPublisher events,
      SimpleMeterRegistry meterRegistry,
      HeldSegmentRequests heldRequests,
      FakeRuntimeStreamSessionRegistry streamSessions,
      StreamObserver<EstablishWorkerSessionRequest> session,
      List<EstablishWorkerSessionResponse> responses) {

    private static RenditionWorker connect(Path segmentFolder) throws Exception {
      var workerId = UUID.randomUUID();
      var sourceNamespaceId = UUID.randomUUID();
      var events = new CapturingEventPublisher();
      var meterRegistry = new SimpleMeterRegistry();
      var segmentStore = new LocalSegmentStore(segmentFolder);
      var streamSessionId = acceptedStreamSessionIn(segmentStore);
      var streamSessions = new FakeRuntimeStreamSessionRegistry();
      streamSessions.register(defaultSessionBuilder().registration(reg(streamSessionId)).build());
      var listener =
          InProcessListener.serving(
              InProcessListener.defaultSessions()
                  .stillRegistered(streamSessions::isRegistered)
                  .eventPublisher(events)
                  .meterRegistry(meterRegistry)
                  .segmentStore(segmentStore));
      var sessions = listener.sessions();
      var service = listener.service();
      var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
      var worker =
          WorkerIdentity.newBuilder()
              .setWorkerId(toProto(workerId))
              .setBootId(toProto(UUID.randomUUID()))
              .build();
      var session =
          Context.current()
              .withValue(WorkerIdentityServerInterceptor.AUTHENTICATED_WORKER_ID, workerId)
              .call(() -> service.establishWorkerSession(new Collecting<>(responses)));
      session.onNext(
          EstablishWorkerSessionRequest.newBuilder()
              .setRegistration(registration(worker, sourceNamespaceId))
              .build());
      return RenditionWorker.builder()
          .workerId(workerId)
          .worker(worker)
          .workerSessionId(
              fromProto(responses.getFirst().getSessionAccepted().getWorkerSessionId()))
          .sourceNamespaceId(sourceNamespaceId)
          .streamSessionId(streamSessionId)
          .sessions(sessions)
          .service(service)
          .segmentStore(segmentStore)
          .segmentFolder(segmentFolder)
          .events(events)
          .meterRegistry(meterRegistry)
          .heldRequests(sessions.heldSegmentRequests())
          .streamSessions(streamSessions)
          .session(session)
          .responses(responses)
          .build();
    }

    private static WorkerRegistration registration(WorkerIdentity worker, UUID sourceNamespaceId) {
      return WorkerRegistration.newBuilder()
          .setWorker(worker)
          .setCapabilities(
              WorkerCapabilities.newBuilder()
                  .addSourceNamespaceIds(toProto(sourceNamespaceId))
                  .addVideoEncoders(LIBX264)
                  .addAudioFeatures(AudioFeature.AUDIO_FEATURE_RENDITIONS))
          .setAvailableSlots(1)
          .build();
    }

    private VariantJob dispatch(String variantLabel) {
      return dispatchFrom(variantLabel, 0);
    }

    // The default variant copies the video, and every other variant encodes it with libx264.
    private VariantJob dispatchFrom(String variantLabel, int startSequenceNumber) {
      if (StreamSession.defaultVariant().equals(variantLabel)) {
        return dispatch(variantLabel, renditionsDecision(), startSequenceNumber);
      }

      var job = dispatch(variantLabel, encodedVideoRenditionsDecision(), startSequenceNumber);
      session.onNext(
          EstablishWorkerSessionRequest.newBuilder()
              .setJobAttemptStarted(
                  JobAttemptStarted.newBuilder()
                      .setJobAttemptId(job.getJobAttemptId())
                      .setEncoderBackend(LIBX264.getBackend()))
              .build());
      return job;
    }

    private VariantJob dispatch(String variantLabel, TranscodeDecision decision) {
      return dispatch(variantLabel, decision, 0);
    }

    private VariantJob dispatch(
        String variantLabel, TranscodeDecision decision, int startSequenceNumber) {
      var job =
          VariantJob.newBuilder()
              .setStreamSessionId(toProto(streamSessionId))
              .setJobId(toProto(UUID.randomUUID()))
              .setJobAttemptId(toProto(UUID.randomUUID()))
              .setSource(
                  MediaSourceRef.newBuilder()
                      .setSourceNamespaceId(toProto(sourceNamespaceId))
                      .setRelativeKey("movie.mkv"))
              .setVariant(VariantSpec.newBuilder().setVariantLabel(variantLabel))
              .setDecision(decision)
              .setExecution(
                  TranscodeExecution.newBuilder().setStartSequenceNumber(startSequenceNumber))
              .build();
      assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
      return job;
    }

    private VariantJob replaceAt(VariantJob first, int segment) {
      assertThat(
              sessions.stopVariant(
                  reg(streamSessionId),
                  first.getVariant().getVariantLabel(),
                  fromProto(first.getJobAttemptId())))
          .isTrue();
      session.onNext(
          EstablishWorkerSessionRequest.newBuilder()
              .setJobAttemptStopped(
                  JobAttemptStopped.newBuilder().setJobAttemptId(first.getJobAttemptId()))
              .build());
      var replacement =
          first.toBuilder()
              .setJobAttemptId(toProto(UUID.randomUUID()))
              .setExecution(first.getExecution().toBuilder().setStartSequenceNumber(segment))
              .build();
      assertThat(sessions.dispatch(registered(replacement), Optional.empty())).isPresent();
      return replacement;
    }

    private SegmentUploadMetadata.Builder metadata(VariantJob job) {
      return SegmentUploadMetadata.newBuilder()
          .setWorkerSessionId(toProto(workerSessionId))
          .setWorker(worker)
          .setStreamSessionId(job.getStreamSessionId())
          .setJobId(job.getJobId())
          .setJobAttemptId(job.getJobAttemptId())
          .setVariantLabel(job.getVariant().getVariantLabel());
    }

    private Answer upload(SegmentUploadMetadata.Builder metadata, byte[] data) throws Exception {
      var answer = new Answer();
      var upload =
          Context.current()
              .withValue(WorkerIdentityServerInterceptor.AUTHENTICATED_WORKER_ID, workerId)
              .call(() -> service.uploadSegment(answer));
      upload.onNext(
          UploadSegmentRequest.newBuilder()
              .setMetadata(metadata.setContentLengthBytes(data.length))
              .build());
      upload.onNext(UploadSegmentRequest.newBuilder().setData(ByteString.copyFrom(data)).build());
      upload.onCompleted();
      return answer;
    }

    private byte[] stored(String segmentName) {
      return StoredSegments.bytes(segmentStore, streamSessionId, segmentName);
    }

    // The store creates a stream session's folder with its first stored segment.
    private boolean storesNoSegment() {
      return StreamSessionFolders.in(segmentFolder).isEmpty();
    }

    private boolean isRunning(VariantJob job) {
      return sessions.isRunning(reg(streamSessionId), job.getVariant().getVariantLabel());
    }

    private long stopsSentFor(VariantJob job) {
      return responses.stream()
          .filter(EstablishWorkerSessionResponse::hasStopVariant)
          .filter(
              response -> response.getStopVariant().getJobAttemptId().equals(job.getJobAttemptId()))
          .count();
    }

    private long productionSpeedCount() {
      return meterRegistry
          .get("streamarr.streaming.production_speed")
          .tag("worker", workerId.toString())
          .summary()
          .count();
    }
  }

  // The server's answer to one upload: the accepted length, or the status that refused it.
  private static final class Answer implements StreamObserver<UploadSegmentResponse> {

    private UploadSegmentResponse response;
    private Status.Code status = Status.Code.OK;

    @Override
    public void onNext(UploadSegmentResponse value) {
      response = value;
    }

    @Override
    public void onError(Throwable throwable) {
      status = Status.fromThrowable(throwable).getCode();
    }

    @Override
    public void onCompleted() {
      // The response and its status are already recorded.
    }

    private long acceptedLengthBytes() {
      assertThat(status).as("the upload's status").isEqualTo(Status.Code.OK);
      return response.getAcceptedLengthBytes();
    }

    private Status.Code status() {
      return status;
    }
  }

  private record Collecting<T>(List<T> received) implements StreamObserver<T> {

    @Override
    public void onNext(T value) {
      received.add(value);
    }

    @Override
    public void onError(Throwable throwable) {
      throw new AssertionError("The worker session should stay open", throwable);
    }

    @Override
    public void onCompleted() {
      throw new AssertionError("The worker session should stay open");
    }
  }
}
