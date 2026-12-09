package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.MediaSegmentUploadFixture.publishedByRunningJobAttempt;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.fakes.AdvanceableSystemClock;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.events.AudioRenditionSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.JobAttemptCompletedEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Passed-Over Audio Segment Tests")
class PassedOverAudioSegmentTest {

  private static final String VARIANT = "480p";
  private static final int DEFAULT_TRACK = 1;
  private static final int OTHER_TRACK = 2;

  private final List<UUID> sessionIds = new ArrayList<>();
  private final ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();
  private final FakeTranscodeExecutor transcodeExecutor = new FakeTranscodeExecutor();
  private final FakeSegmentStore segmentStore = new FakeSegmentStore();
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry =
      new FakeRuntimeStreamSessionRegistry();
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private ProducerLifecycleService lifecycle;
  private SegmentDeliveryCoordinator coordinator;
  private MediaSegmentPublicationListener publications;

  @BeforeEach
  void setUp() {
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(
                StreamingProperties.builder()
                    .maxConcurrentTranscodes(4)
                    .targetSegmentDuration(Duration.ofSeconds(6))
                    .producerStallThreshold(Duration.ofMinutes(10))
                    .build())
            .runtimeRegistry(runtimeRegistry)
            .clock(new AdvanceableSystemClock())
            .heldRequests(transcodeExecutor.heldSegmentRequests())
            .meterRegistry(meterRegistry)
            .build();
    lifecycle = rig.lifecycle();
    coordinator = rig.coordinator();
    publications = rig.mediaSegmentPublications();
  }

  // Destroying each session ends every request still held on it, so no request outlives its test.
  @AfterEach
  void tearDown() throws InterruptedException {
    sessionIds.forEach(
        sessionId -> {
          runtimeRegistry.removeById(sessionId);
          coordinator.forgetSession(sessionId);
        });
    requests.shutdownNow();
    assertThat(requests.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  @DisplayName(
      "Should answer each request for an audio rendition's segment that a job attempt passed over"
          + " as not found, and count each, when the attempt stored a later segment of the"
          + " rendition")
  void shouldAnswerEachRequestForAPassedOverAudioSegmentAndCountItWhenALaterSegmentIsStored()
      throws Exception {
    var sessionId = startedRenditionsSession();
    uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 5);

    var first = answer(audio(sessionId, OTHER_TRACK, 3));
    var second = answer(audio(sessionId, OTHER_TRACK, 3));

    assertThat(first).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(second).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(passedOverAnswers()).isEqualTo(2.0);
    assertThat(starts(sessionId)).containsExactly("480p@0");
  }

  @Test
  @DisplayName(
      "Should answer a request for an audio rendition's missing segment as passed over, and start"
          + " no job attempt, when the job attempt that ran from before it completed")
  void shouldAnswerAMissingAudioSegmentAsPassedOverWhenTheAttemptThatRanFromBeforeItCompleted()
      throws Exception {
    var sessionId = startedRenditionsSession();
    completeTheRunningAttempt(sessionId);

    var delivery = answer(audio(sessionId, OTHER_TRACK, 3));

    assertThat(delivery).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(passedOverAnswers()).isEqualTo(1.0);
    assertThat(starts(sessionId)).containsExactly("480p@0");
  }

  @Test
  @DisplayName(
      "Should answer a held audio rendition request as passed over when the job attempt stores a"
          + " later segment of the rendition")
  void shouldAnswerAHeldAudioRequestAsPassedOverWhenTheAttemptStoresALaterSegmentOfTheRendition()
      throws Exception {
    var sessionId = startedRenditionsSession();
    var delivery = heldAudio(sessionId, OTHER_TRACK, 3);

    uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 4);

    assertThat(answer(delivery)).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(passedOverAnswers()).isEqualTo(1.0);
  }

  @Test
  @DisplayName(
      "Should answer a held audio rendition request as passed over, and replace no job attempt,"
          + " when the job attempt it waits on completes")
  void shouldAnswerAHeldAudioRequestAsPassedOverAndReplaceNothingWhenItsAttemptCompletes()
      throws Exception {
    var sessionId = startedRenditionsSession();
    var delivery = heldAudio(sessionId, OTHER_TRACK, 3);

    completeTheRunningAttempt(sessionId);

    assertThat(answer(delivery)).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(starts(sessionId)).containsExactly("480p@0");
  }

  @Test
  @DisplayName(
      "Should hold and then serve an audio rendition's segment when the job attempt stored a later"
          + " segment of another rendition only")
  void shouldHoldAndServeAnAudioSegmentWhenTheAttemptStoredALaterSegmentOfAnotherRenditionOnly()
      throws Exception {
    var sessionId = startedRenditionsSession();
    uploadFromTheRunningAttempt(sessionId, DEFAULT_TRACK, 5);
    var delivery = heldAudio(sessionId, OTHER_TRACK, 3);

    uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 3);

    assertThat(StoredSegments.bytes(answer(delivery))).isEqualTo("track 2 segment3.m4s".getBytes());
    assertThat(passedOverAnswers()).isZero();
  }

  @Test
  @DisplayName(
      "Should hold and then serve an audio rendition's segment when the job attempt that stored a"
          + " later segment of the rendition runs no variant of the stream session")
  void shouldHoldAndServeAnAudioSegmentWhenTheAttemptThatStoredALaterSegmentRunsNoVariant()
      throws Exception {
    var sessionId = startedRenditionsSession();
    storeRendition(sessionId, OTHER_TRACK, 5);
    publications.onAudioRenditionSegmentStored(storedBy(UUID.randomUUID(), sessionId, 5));
    var delivery = heldAudio(sessionId, OTHER_TRACK, 3);

    uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 3);

    assertThat(StoredSegments.bytes(answer(delivery))).isEqualTo("track 2 segment3.m4s".getBytes());
    assertThat(passedOverAnswers()).isZero();
  }

  @Test
  @DisplayName(
      "Should hold and then serve an audio rendition's segment when the job attempt stored only the"
          + " rendition's initialization segment")
  void shouldHoldAndServeAnAudioSegmentWhenTheAttemptStoredOnlyTheInitializationSegment()
      throws Exception {
    var sessionId = startedRenditionsSession();
    publications.onAudioRenditionSegmentStored(
        AudioRenditionSegmentStoredEvent.builder()
            .streamSessionId(sessionId)
            .jobAttemptId(runningAttempt(sessionId))
            .streamIndex(OTHER_TRACK)
            .segmentName("init.mp4")
            .build());
    var delivery = heldAudio(sessionId, OTHER_TRACK, 3);

    uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 3);

    assertThat(StoredSegments.bytes(answer(delivery))).isEqualTo("track 2 segment3.m4s".getBytes());
    assertThat(passedOverAnswers()).isZero();
  }

  // An upload still in flight when its stream session is destroyed announces its segment late.
  @Test
  @DisplayName(
      "Should ignore the announcement of a stored audio rendition segment when its stream session"
          + " is gone")
  void shouldIgnoreAStoredAudioSegmentsAnnouncementWhenItsStreamSessionIsGone() {
    var sessionId = startedRenditionsSession();
    var attemptId = runningAttempt(sessionId);
    runtimeRegistry.removeById(sessionId);
    coordinator.forgetSession(sessionId);

    assertThatCode(
            () -> publications.onAudioRenditionSegmentStored(storedBy(attemptId, sessionId, 5)))
        .doesNotThrowAnyException();
  }

  @Test
  @DisplayName(
      "Should relocate the variant to an audio rendition's segment when only a job attempt that"
          + " started after the segment stored a later segment of the rendition")
  void shouldRelocateTheVariantToAnAudioSegmentWhenOnlyAnAttemptStartedAfterItStoredALaterOne()
      throws Exception {
    var sessionId = startedRenditionsSession();
    seekTo(sessionId, 100);
    uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 101);

    var delivery = relocatingAudio(sessionId, 99);
    uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 99);

    assertThat(StoredSegments.bytes(answer(delivery)))
        .isEqualTo("track 2 segment99.m4s".getBytes());
    assertThat(starts(sessionId)).containsExactly("480p@0", "480p@100", "480p@99");
    assertThat(passedOverAnswers()).isZero();
  }

  @Test
  @DisplayName(
      "Should answer a request for an audio rendition's segment as passed over when the job"
          + " attempt that started at that segment stored a later segment of the rendition")
  void shouldAnswerAnAudioSegmentAsPassedOverWhenTheAttemptStartedAtItStoredALaterSegment()
      throws Exception {
    var sessionId = startedRenditionsSession();
    seekTo(sessionId, 100);
    uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 101);

    var delivery = answer(audio(sessionId, OTHER_TRACK, 100));

    assertThat(delivery).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(starts(sessionId)).containsExactly("480p@0", "480p@100");
  }

  @Test
  @DisplayName(
      "Should answer a request for an audio rendition's segment as passed over, and relocate"
          + " nothing, when a job attempt that a seek has since replaced stored a later segment")
  void shouldAnswerAnAudioSegmentAsPassedOverWhenAnAttemptASeekReplacedStoredALaterSegment()
      throws Exception {
    var sessionId = startedRenditionsSession();
    uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 5);
    seekTo(sessionId, 100);

    var delivery = answer(audio(sessionId, OTHER_TRACK, 3));

    assertThat(delivery).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(starts(sessionId)).containsExactly("480p@0", "480p@100");
  }

  @Test
  @DisplayName(
      "Should replace the job attempt at a missing video segment, and count nothing, when the job"
          + " attempt that ran from before it completed")
  void shouldReplaceTheAttemptAtAMissingVideoSegmentWhenTheAttemptThatRanFromBeforeItCompleted()
      throws Exception {
    var sessionId = startedRenditionsSession();
    completeTheRunningAttempt(sessionId);

    var delivery = startingVideo(sessionId, 4);
    uploadVideo(sessionId, 4);

    assertThat(answer(delivery)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(starts(sessionId)).containsExactly("480p@0", "480p@4");
    assertThat(passedOverAnswers()).isZero();
  }

  // A ladder session whose audio tracks 1 and 2 are audio renditions, and whose first-listed
  // variant, 480p, runs from segment 0.
  private UUID startedRenditionsSession() {
    var session =
        defaultLadderSessionBuilder()
            .transcodeDecision(
                fullTranscodeDecision("h264").toBuilder().audioDelivery(renditions()).build())
            .build();
    runtimeRegistry.save(session);
    sessionIds.add(session.getSessionId());
    lifecycle.startFirstListedVariant(session);
    return session.getSessionId();
  }

  private static SessionAudioDelivery renditions() {
    return SessionAudioDelivery.Renditions.builder()
        .defaultTrackStreamIndex(DEFAULT_TRACK)
        .renditions(
            List.of(
                new AudioRendition(DEFAULT_TRACK, AudioDecision.stereoAac()),
                new AudioRendition(OTHER_TRACK, AudioDecision.stereoAac())))
        .replacementAudioTrackStreamIndexes(List.of())
        .build();
  }

  private void seekTo(UUID sessionId, int segmentIndex) throws Exception {
    var seek = startingVideo(sessionId, segmentIndex);
    uploadVideo(sessionId, segmentIndex);
    assertThat(answer(seek)).isInstanceOf(SegmentDelivery.Ready.class);
  }

  private CompletableFuture<SegmentDelivery> audio(
      UUID sessionId, int streamIndex, int segmentIndex) {
    return CompletableFuture.supplyAsync(
        () ->
            coordinator.deliverAudioRendition(
                sessionId, streamIndex, SegmentNames.mediaSegmentName(segmentIndex)),
        requests);
  }

  private CompletableFuture<SegmentDelivery> heldAudio(
      UUID sessionId, int streamIndex, int segmentIndex) {
    var looks = transcodeExecutor.livenessChecks();
    var delivery = audio(sessionId, streamIndex, segmentIndex);
    transcodeExecutor.awaitLivenessCheckCount(looks + 1);
    return delivery;
  }

  private CompletableFuture<SegmentDelivery> relocatingAudio(UUID sessionId, int segmentIndex) {
    var starts = transcodeExecutor.getStartedRequests().size();
    var delivery = audio(sessionId, OTHER_TRACK, segmentIndex);
    transcodeExecutor.awaitStartedRequestCount(starts + 1);
    return delivery;
  }

  private CompletableFuture<SegmentDelivery> startingVideo(UUID sessionId, int segmentIndex) {
    var starts = transcodeExecutor.getStartedRequests().size();
    var delivery =
        CompletableFuture.supplyAsync(
            () -> coordinator.deliver(sessionId, VARIANT, videoName(segmentIndex)), requests);
    transcodeExecutor.awaitStartedRequestCount(starts + 1);
    return delivery;
  }

  private void uploadVideo(UUID sessionId, int segmentIndex) {
    var segmentName = videoName(segmentIndex);
    segmentStore.addSegment(sessionId, segmentName, new byte[] {1});
    runtimeRegistry
        .findById(sessionId)
        .flatMap(session -> publishedByRunningJobAttempt(session, segmentName, transcodeExecutor))
        .ifPresent(publications::onMediaSegmentPublished);
    transcodeExecutor.heldSegmentRequests().wakeVariant(sessionId, VARIANT);
  }

  // As a worker's upload does: the store, then the announcement, then the rendition's wake.
  private void uploadFromTheRunningAttempt(UUID sessionId, int streamIndex, int segmentIndex) {
    storeRendition(sessionId, streamIndex, segmentIndex);
    publications.onAudioRenditionSegmentStored(
        AudioRenditionSegmentStoredEvent.builder()
            .streamSessionId(sessionId)
            .jobAttemptId(runningAttempt(sessionId))
            .streamIndex(streamIndex)
            .segmentName(SegmentNames.mediaSegmentName(segmentIndex))
            .build());
    transcodeExecutor.heldSegmentRequests().wakeAudioRendition(sessionId, streamIndex);
  }

  private static AudioRenditionSegmentStoredEvent storedBy(
      UUID jobAttemptId, UUID sessionId, int segmentIndex) {
    return AudioRenditionSegmentStoredEvent.builder()
        .streamSessionId(sessionId)
        .jobAttemptId(jobAttemptId)
        .streamIndex(OTHER_TRACK)
        .segmentName(SegmentNames.mediaSegmentName(segmentIndex))
        .build();
  }

  private void storeRendition(UUID sessionId, int streamIndex, int segmentIndex) {
    var segmentName = SegmentNames.mediaSegmentName(segmentIndex);
    segmentStore.addSegment(
        sessionId,
        SegmentNames.storedAudioRenditionSegmentName(streamIndex, segmentName),
        "track %d %s".formatted(streamIndex, segmentName).getBytes());
  }

  // As a worker's report does: the completion is announced before the job attempt ends.
  private void completeTheRunningAttempt(UUID sessionId) {
    new ShortCopyListener(lifecycle, new CapturingEventPublisher())
        .onJobAttemptCompleted(
            JobAttemptCompletedEvent.builder()
                .streamSessionId(sessionId)
                .jobAttemptId(runningAttempt(sessionId))
                .variantLabel(VARIANT)
                .build());
    transcodeExecutor.markDead(sessionId, VARIANT);
  }

  private UUID runningAttempt(UUID sessionId) {
    return runtimeRegistry
        .findById(sessionId)
        .flatMap(session -> session.getVariantHandle(VARIANT))
        .map(TranscodeHandle::attemptId)
        .orElseThrow();
  }

  private static String videoName(int segmentIndex) {
    return SegmentNames.storedSegmentName(VARIANT, SegmentNames.mediaSegmentName(segmentIndex));
  }

  private double passedOverAnswers() {
    return meterRegistry
        .get("streamarr.streaming.segment_requests_answered_without_segment")
        .tag("cause", "passed_over")
        .counter()
        .count();
  }

  private List<String> starts(UUID sessionId) {
    return transcodeExecutor.getStartedRequests().stream()
        .filter(request -> request.sessionId().equals(sessionId))
        .map(PassedOverAudioSegmentTest::variantAndStart)
        .toList();
  }

  private static String variantAndStart(TranscodeRequest request) {
    return request.variantLabel() + "@" + request.startSequenceNumber();
  }

  private static SegmentDelivery answer(CompletableFuture<SegmentDelivery> delivery)
      throws Exception {
    return delivery.get(5, TimeUnit.SECONDS);
  }
}
