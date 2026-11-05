package com.streamarr.server.services.streaming.delivery;

import static com.streamarr.server.fixtures.MediaSegmentUploadFixture.publishedByRunningJobAttempt;
import static com.streamarr.server.fixtures.MediaSegmentUploadFixture.reportProgressBefore;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecision;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.config.StreamingConfig;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.ViewerPosition;
import com.streamarr.server.fakes.AdvanceableSystemClock;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.events.AudioRenditionSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantChangedEvent;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.services.streaming.streamsession.MediaSegmentPublicationListener;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.SegmentRequestWaits;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Audio Rendition Producer Demand Tests")
class AudioRenditionProducerDemandTest {

  private static final String FIRST_LISTED_VARIANT = "480p";
  private static final String SWITCHED_VARIANT = "1080p";
  private static final String COPY = StreamSession.defaultVariant();
  private static final int DEFAULT_TRACK = 1;
  private static final int OTHER_TRACK = 2;
  private static final Duration STALL_THRESHOLD = Duration.ofMinutes(10);
  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final ViewerPosition END_OF_SEGMENT_3 =
      new ViewerPosition(Duration.ofSeconds(24), true);

  private final List<UUID> sessionIds = new ArrayList<>();
  private final List<BoundedTask<SegmentDelivery>> requests = new ArrayList<>();
  private final SegmentRequestWaits requestWaits = new SegmentRequestWaits();
  private final FakeTranscodeExecutor transcodeExecutor = new FakeTranscodeExecutor();
  private final FakeSegmentStore segmentStore = new FakeSegmentStore();
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry =
      new FakeRuntimeStreamSessionRegistry();
  private final AudioRenditionWakeListener renditionWakes =
      new StreamingConfig().audioRenditionWakeListener(transcodeExecutor.heldSegmentRequests());
  private ProducerLifecycleService lifecycle;
  private MediaSegmentPublicationListener publications;
  private SegmentDeliveryCoordinator coordinator;
  private PassedOverAudioSegments passedOverAudioSegments;

  @BeforeEach
  void setUp() {
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(
                StreamingProperties.builder()
                    .targetSegmentDuration(Duration.ofSeconds(6))
                    .producerStallThreshold(STALL_THRESHOLD)
                    .build())
            .runtimeRegistry(runtimeRegistry)
            .clock(new AdvanceableSystemClock())
            .nanoClock(requestWaits::nanoTime)
            .heldRequests(transcodeExecutor.heldSegmentRequests())
            .eventPublisher(this::publish)
            .build();
    lifecycle = rig.lifecycle();
    publications = rig.mediaSegmentPublications();
    coordinator = rig.coordinator();
    passedOverAudioSegments = rig.passedOverAudioSegments();
  }

  // As Spring does, hands the requested variant's change to the listener that wakes audio requests.
  private void publish(Object event) {
    if (event instanceof RequestedVariantChangedEvent changed) {
      renditionWakes.onRequestedVariantChanged(changed);
    }
  }

  // Ending each session ends every request still held on it, so no request outlives its test.
  @AfterEach
  void tearDown() {
    sessionIds.forEach(sessionId -> {
      runtimeRegistry.remove(reg(sessionId));
      coordinator.wakeHeldRequests(reg(sessionId));
    });
    requests.forEach(BoundedTask::close);
  }

  @Test
  @DisplayName(
      "Should ask no full worker for room when an audio rendition's request finds the requested"
          + " variant's job attempt dead")
  void shouldAskNoFullWorkerForRoomWhenAnAudioRequestFindsTheVariantsJobAttemptDead()
      throws Exception {
    transcodeExecutor.makeRoomOn(ExecutionTargetId.LOCAL);
    transcodeExecutor.limitJobSlots(1);
    var recovering = startedRenditionsLadderSession();
    deliveredVideo(recovering, FIRST_LISTED_VARIANT, 0);
    transcodeExecutor.markDead(recovering, FIRST_LISTED_VARIANT);
    started(defaultLadderSessionBuilder().build());
    assertThat(transcodeExecutor.availableSlots()).isZero();

    assertThat(inFlight(audio(recovering, "segment1.m4s")).await(BOUND))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(starts(recovering)).containsExactly("480p@0");
    assertThat(transcodeExecutor.jobSlotRefusals()).isPositive();
  }

  @Test
  @DisplayName(
      "Should ask no worker for room for a refused copy when an audio rendition's initialization"
          + " segment is requested before any video media segment")
  void shouldAskNoWorkerForRoomForARefusedCopyWhenAnAudioInitRequestPrecedesAnyVideoRequest()
      throws Exception {
    transcodeExecutor.makeRoomOn(ExecutionTargetId.LOCAL);
    transcodeExecutor.limitCopies(ExecutionTargetId.LOCAL, 0);
    var refused = startedRenditionsCopySession();

    assertThat(inFlight(audio(refused, "init.mp4")).await(BOUND))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(starts(refused)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should ask no worker for room for a refused copy when an audio rendition's request had"
          + " started it in place of the requested variant's dead job attempt")
  void shouldAskNoWorkerForRoomWhenAWorkerRefusesTheCopyThatAnAudioRequestStarted()
      throws Exception {
    transcodeExecutor.makeRoomOn(ExecutionTargetId.LOCAL);
    transcodeExecutor.limitCopies(ExecutionTargetId.LOCAL, 1);
    var recovering = startedRenditionsCopySession();
    deliveredVideo(recovering, COPY, 0);
    transcodeExecutor.markDead(recovering, COPY);
    started(defaultSessionBuilder().build());

    assertThat(inFlight(audio(recovering, "segment1.m4s")).await(BOUND))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(starts(recovering)).containsExactly(COPY + "@0");
  }

  @Test
  @DisplayName(
      "Should give the position of the requested audio to the new variant's job attempt when the"
          + " player switches while the audio rendition's request waits")
  void shouldGiveTheAudioPositionToTheNewVariantWhenThePlayerSwitchesWhileTheAudioRequestWaits() {
    var switching = startedRenditionsLadderSession();
    deliveredVideo(switching, FIRST_LISTED_VARIANT, 0);
    waiting(audio(switching, "segment3.m4s"));

    waiting(video(switching, SWITCHED_VARIANT, 1));

    assertThat(viewerPosition(switching, SWITCHED_VARIANT)).contains(END_OF_SEGMENT_3);
  }

  @Test
  @DisplayName(
      "Should give the position of the requested audio to the new variant's job attempt when the"
          + " player switches before the audio rendition's request looks for its segment")
  void shouldGiveTheAudioPositionToTheNewVariantWhenThePlayerSwitchesBeforeTheAudioRequestLooks() {
    var switching = startedRenditionsLadderSession();
    deliveredVideo(switching, FIRST_LISTED_VARIANT, 0);
    segmentStore.holdReads(Set.of("audio/2/segment3.m4s"));
    var audio = inFlight(audio(switching, "segment3.m4s"));
    segmentStore.awaitHeldReaders(1);
    waiting(video(switching, SWITCHED_VARIANT, 1));

    segmentStore.releaseReads(1);
    requestWaits.awaitWaiting(audio);

    assertThat(viewerPosition(switching, SWITCHED_VARIANT)).contains(END_OF_SEGMENT_3);
  }

  @Test
  @DisplayName(
      "Should say that a seek no longer waits when the audio rendition's request that started it is"
          + " answered as passed over")
  void shouldSayThatASeekNoLongerWaitsWhenTheAudioRequestThatStartedItIsPassedOver()
      throws Exception {
    var seeking = startedRenditionsLadderSession();
    var request = waiting(audio(seeking, "segment100.m4s"));
    assertThat(starts(seeking)).containsExactly("480p@0", "480p@100");
    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isTrue();

    uploadAudio(seeking, FIRST_LISTED_VARIANT, 101);

    assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isFalse();
  }

  @Test
  @DisplayName(
      "Should say too early that a seek no longer waits, which is a known limit, when the audio"
          + " rendition's request that started it is answered as passed over before the video segment"
          + " exists")
  void shouldSayTooEarlyThatASeekNoLongerWaitsWhenItsAudioRequestIsPassedOverBeforeTheVideoExists()
      throws Exception {
    var seeking = startedRenditionsLadderSession();
    var seek = waiting(audio(seeking, "segment100.m4s"));
    var picture = waiting(video(seeking, 100));
    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isTrue();

    uploadAudio(seeking, FIRST_LISTED_VARIANT, 101);

    assertThat(seek.await(BOUND)).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isFalse();
    assertThat(picture.isDone()).isFalse();
  }

  @Test
  @DisplayName(
      "Should say that a video request's seek still waits when an audio rendition's request for the"
          + " same position is answered as passed over")
  void shouldSayThatAVideoRequestsSeekStillWaitsWhenAnAudioRequestForTheSamePositionIsPassedOver()
      throws Exception {
    var seeking = startedRenditionsLadderSession();
    uploadAudio(seeking, FIRST_LISTED_VARIANT, 101);
    requestEarlierVideoWhileSwitching(seeking);
    assertThat(seekWaits(seeking, SWITCHED_VARIANT)).isTrue();

    assertThat(inFlight(audio(seeking, "segment100.m4s")).await(BOUND))
        .isInstanceOf(SegmentDelivery.PassedOver.class);

    assertThat(seekWaits(seeking, SWITCHED_VARIANT)).isTrue();
  }

  @Test
  @DisplayName(
      "Should say that a video request's seek waits until its video segment is delivered when a"
          + " stored audio segment for the same position is delivered first")
  void shouldSayThatAVideoRequestsSeekWaitsForItsVideoWhenStoredAudioIsDeliveredFirst()
      throws Exception {
    var seeking = startedRenditionsLadderSession();
    uploadAudio(seeking, FIRST_LISTED_VARIANT, 100);
    var seek = requestEarlierVideoWhileSwitching(seeking);

    assertDelivers(inFlight(audio(seeking, "segment100.m4s")));

    assertThat(seekWaits(seeking, SWITCHED_VARIANT)).isTrue();
    uploadVideo(seeking, SWITCHED_VARIANT, 100);
    assertDelivers(seek);
    assertThat(seekWaits(seeking, SWITCHED_VARIANT)).isFalse();
  }

  @Test
  @DisplayName(
      "Should say that an audio rendition's seek waits until its audio segment is delivered when the"
          + " video segment for the same position is delivered first")
  void shouldSayThatAnAudioRequestsSeekWaitsForItsAudioWhenTheVideoIsDeliveredFirst()
      throws Exception {
    var seeking = startedRenditionsLadderSession();
    var seek = waiting(audio(seeking, "segment100.m4s"));

    deliveredVideo(seeking, FIRST_LISTED_VARIANT, 100);

    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isTrue();
    uploadAudio(seeking, FIRST_LISTED_VARIANT, 100);
    assertDelivers(seek);
    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isFalse();
  }

  @Test
  @DisplayName(
      "Should say that a seek waits until its video segment is delivered when another request for the"
          + " same segment is interrupted")
  void shouldSayThatASeekWaitsForItsVideoWhenAnotherRequestForItIsInterrupted() throws Exception {
    var seeking = startedRenditionsLadderSession();
    var seek = waiting(video(seeking, 100));
    var other = waiting(video(seeking, 100));

    other.interrupt();

    assertThat(other.await(BOUND)).isInstanceOf(SegmentDelivery.Cancelled.class);
    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isTrue();
    uploadVideo(seeking, FIRST_LISTED_VARIANT, 100);
    assertDelivers(seek);
    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isFalse();
  }

  @Test
  @DisplayName(
      "Should say that a seek back waits until its video segment is delivered when a stored later"
          + " segment is requested again")
  void shouldSayThatASeekBackWaitsForItsVideoWhenAStoredLaterSegmentIsRequestedAgain()
      throws Exception {
    var seeking = startedRenditionsLadderSession();
    var played = waiting(video(seeking, 150));
    uploadVideo(seeking, FIRST_LISTED_VARIANT, 150);
    assertDelivers(played);
    var seek = waiting(video(seeking, 100));
    assertThat(starts(seeking)).containsExactly("480p@0", "480p@150", "480p@100");

    deliveredStoredVideo(seeking, FIRST_LISTED_VARIANT, 150);

    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isTrue();
    uploadVideo(seeking, FIRST_LISTED_VARIANT, 100);
    assertDelivers(seek);
    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isFalse();
  }

  @Test
  @DisplayName(
      "Should say that a seek back still waits when an earlier audio rendition's request for a later"
          + " segment is answered as passed over")
  void shouldSayThatASeekBackStillWaitsWhenAnEarlierAudioRequestForALaterSegmentIsPassedOver()
      throws Exception {
    var seeking = startedRenditionsLadderSession();
    var played = waiting(video(seeking, 150));
    uploadVideo(seeking, FIRST_LISTED_VARIANT, 150);
    assertDelivers(played);
    segmentStore.holdReads(Set.of("audio/2/segment151.m4s"));
    var earlier = inFlight(audio(seeking, "segment151.m4s"));
    segmentStore.awaitHeldReaders(1);
    uploadAudio(seeking, FIRST_LISTED_VARIANT, 152);
    waiting(audio(seeking, "segment100.m4s"));
    assertThat(starts(seeking)).containsExactly("480p@0", "480p@150", "480p@100");
    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isTrue();

    segmentStore.releaseReads(1);

    assertThat(earlier.await(BOUND)).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isTrue();
  }

  @Test
  @DisplayName(
      "Should say that an audio rendition's seek still waits when the previous track's request for"
          + " the same position is answered as passed over")
  void shouldSayThatAnAudioRequestsSeekStillWaitsWhenThePreviousTracksRequestIsPassedOver()
      throws Exception {
    var seeking = startedRenditionsLadderSession();
    segmentStore.holdReads(Set.of("audio/2/segment100.m4s"));
    var previousTrack = inFlight(audio(seeking, OTHER_TRACK, "segment100.m4s"));
    segmentStore.awaitHeldReaders(1);
    waiting(audio(seeking, DEFAULT_TRACK, "segment100.m4s"));
    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isTrue();
    uploadAudio(seeking, FIRST_LISTED_VARIANT, 101);

    segmentStore.releaseReads(1);

    assertThat(previousTrack.await(BOUND)).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isTrue();
  }

  @Test
  @DisplayName(
      "Should say that a seek no longer waits when the audio rendition's request that started it is"
          + " answered between a switch to another variant and the switch back")
  void shouldSayThatASeekNoLongerWaitsWhenItsAudioRequestIsAnsweredBetweenASwitchAndTheSwitchBack()
      throws Exception {
    var seeking = startedRenditionsLadderSession();
    deliveredVideo(seeking, FIRST_LISTED_VARIANT, 0);
    var seek = waiting(audio(seeking, "segment100.m4s"));
    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isTrue();
    waiting(video(seeking, SWITCHED_VARIANT, 100));
    uploadAudio(seeking, FIRST_LISTED_VARIANT, 101);
    assertThat(seek.await(BOUND)).isInstanceOf(SegmentDelivery.PassedOver.class);

    deliveredStoredVideo(seeking, FIRST_LISTED_VARIANT, 0);

    assertThat(transcodeExecutor.isRunning(reg(seeking), FIRST_LISTED_VARIANT)).isTrue();
    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isFalse();
  }

  @Test
  @DisplayName(
      "Should say that no seek waits when a request starts the variant again after no worker could"
          + " serve an earlier seek")
  void shouldSayThatNoSeekWaitsWhenTheVariantStartsAgainAfterNoWorkerCouldServeAnEarlierSeek()
      throws Exception {
    var seeking = started(defaultLadderSessionBuilder().build());
    deliveredVideo(seeking, FIRST_LISTED_VARIANT, 0);
    transcodeExecutor.setExecutionTargets(List.of());
    transcodeExecutor.limitJobSlots(0);
    transcodeExecutor.markDead(seeking, FIRST_LISTED_VARIANT);
    assertThat(inFlight(video(seeking, 1)).await(BOUND))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(inFlight(video(seeking, 100)).await(BOUND))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    transcodeExecutor.limitJobSlots(1);
    transcodeExecutor.setExecutionTargets(List.of(ExecutionTargetId.LOCAL));

    waiting(video(seeking, 1));

    assertThat(starts(seeking)).containsExactly("480p@0", "480p@1");
    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isFalse();
  }

  @Test
  @DisplayName(
      "Should say that a seek no longer waits when the video request that started it is interrupted"
          + " and a retry still waits for the segment")
  void shouldSayThatASeekNoLongerWaitsWhenItsRequestIsInterruptedAndARetryStillWaits()
      throws Exception {
    var seeking = startedRenditionsLadderSession();
    var seek = waiting(video(seeking, 100));
    var retry = waiting(video(seeking, 100));
    assertThat(starts(seeking)).containsExactly("480p@0", "480p@100");
    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isTrue();

    seek.interrupt();

    assertThat(seek.await(BOUND)).isInstanceOf(SegmentDelivery.Cancelled.class);
    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isFalse();
    assertThat(retry.isDone()).isFalse();
  }

  @Test
  @DisplayName(
      "Should say that a seek no longer waits when the video request that started it fails"
          + " unexpectedly")
  void shouldSayThatASeekNoLongerWaitsWhenTheVideoRequestThatStartedItFailsUnexpectedly() {
    var seeking = startedRenditionsLadderSession();
    var seek = waiting(video(seeking, 100));
    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isTrue();
    transcodeExecutor.beforeNextTerminalFailureRead(() -> {
      throw new IllegalStateException("Simulated recovery failure");
    });

    transcodeExecutor.heldSegmentRequests().wakeVariant(reg(seeking), FIRST_LISTED_VARIANT);

    assertThatThrownBy(() -> seek.await(BOUND)).isInstanceOf(IllegalStateException.class);
    assertThat(seekWaits(seeking, FIRST_LISTED_VARIANT)).isFalse();
  }

  @Test
  @DisplayName(
      "Should close a stored segment that it does not deliver when the viewer status that ends the"
          + " seek fails")
  void shouldCloseAStoredSegmentThatItDoesNotDeliverWhenTheViewerStatusThatEndsTheSeekFails() {
    var seeking = startedRenditionsLadderSession();
    var seek = waiting(video(seeking, 100));
    var statusFailure = new IllegalStateException("Simulated viewer status failure");
    transcodeExecutor.failNextViewerStatus(statusFailure);

    uploadVideo(seeking, FIRST_LISTED_VARIANT, 100);

    assertThatThrownBy(() -> seek.await(BOUND)).isSameAs(statusFailure);
    assertThat(segmentStore.openSegmentCount()).isZero();
  }

  @Test
  @DisplayName(
      "Should report why a delivery failed when the viewer status that ends the seek fails too")
  void shouldReportWhyADeliveryFailedWhenTheViewerStatusThatEndsTheSeekFailsToo() {
    var seeking = startedRenditionsLadderSession();
    var seek = waiting(video(seeking, 100));
    var recoveryFailure = new IllegalStateException("Simulated recovery failure");
    transcodeExecutor.beforeNextTerminalFailureRead(() -> {
      throw recoveryFailure;
    });
    var statusFailure = new IllegalStateException("Simulated viewer status failure");
    transcodeExecutor.failNextViewerStatus(statusFailure);

    transcodeExecutor.heldSegmentRequests().wakeVariant(reg(seeking), FIRST_LISTED_VARIANT);

    assertThatThrownBy(() -> seek.await(BOUND))
        .isSameAs(recoveryFailure)
        .hasSuppressedException(statusFailure);
  }

  private BoundedTask<SegmentDelivery> requestEarlierVideoWhileSwitching(UUID sessionId) {
    waiting(video(sessionId, SWITCHED_VARIANT, 150));
    var seek = waiting(video(sessionId, SWITCHED_VARIANT, 100));
    assertThat(starts(sessionId)).containsExactly("480p@0", "1080p@150", "1080p@100");
    return seek;
  }

  private UUID startedRenditionsLadderSession() {
    return started(
        defaultLadderSessionBuilder()
            .transcodeDecision(withRenditions(fullTranscodeDecision("h264")))
            .build());
  }

  private UUID startedRenditionsCopySession() {
    return started(
        defaultSessionBuilder().transcodeDecision(withRenditions(remuxDecision())).build());
  }

  private UUID started(StreamSession session) {
    runtimeRegistry.register(session);
    sessionIds.add(session.getStreamSessionId());
    lifecycle.startListedVariant(session, firstListedVariant(session));
    return session.getStreamSessionId();
  }

  private static TranscodeDecision withRenditions(TranscodeDecision decision) {
    return decision.toBuilder()
        .audioDelivery(
            SessionAudioDelivery.Renditions.builder()
                .defaultTrackStreamIndex(DEFAULT_TRACK)
                .renditions(
                    List.of(
                        new AudioRendition(DEFAULT_TRACK, AudioDecision.stereoAac()),
                        new AudioRendition(OTHER_TRACK, AudioDecision.stereoAac())))
                .replacementAudioTrackStreamIndexes(List.of())
                .build())
        .build();
  }

  private Callable<SegmentDelivery> audio(UUID sessionId, String segmentName) {
    return audio(sessionId, OTHER_TRACK, segmentName);
  }

  private Callable<SegmentDelivery> audio(UUID sessionId, int track, String segmentName) {
    return () -> coordinator.deliverAudioRendition(reg(sessionId), track, segmentName);
  }

  private Callable<SegmentDelivery> video(UUID sessionId, int segmentIndex) {
    return video(sessionId, FIRST_LISTED_VARIANT, segmentIndex);
  }

  private Callable<SegmentDelivery> video(UUID sessionId, String variantLabel, int segmentIndex) {
    return () ->
        coordinator.deliver(reg(sessionId), variantLabel, videoName(variantLabel, segmentIndex));
  }

  private BoundedTask<SegmentDelivery> inFlight(Callable<SegmentDelivery> request) {
    var task = requestWaits.start(request);
    requests.add(task);
    return task;
  }

  private BoundedTask<SegmentDelivery> waiting(Callable<SegmentDelivery> request) {
    return requestWaits.awaitWaiting(inFlight(request));
  }

  private static void assertDelivers(BoundedTask<SegmentDelivery> request) throws Exception {
    assertThat(StoredSegments.bytes(request.await(BOUND))).containsExactly(1);
  }

  private void deliveredVideo(UUID sessionId, String variantLabel, int segmentIndex) {
    uploadVideo(sessionId, variantLabel, segmentIndex);
    deliveredStoredVideo(sessionId, variantLabel, segmentIndex);
  }

  private void deliveredStoredVideo(UUID sessionId, String variantLabel, int segmentIndex) {
    var delivery =
        coordinator.deliver(reg(sessionId), variantLabel, videoName(variantLabel, segmentIndex));

    assertThat(StoredSegments.bytes(delivery)).containsExactly(1);
  }

  private void uploadVideo(UUID sessionId, String variantLabel, int segmentIndex) {
    var segmentName = videoName(variantLabel, segmentIndex);
    var publication =
        runtimeRegistry
            .findById(sessionId)
            .flatMap(
                session -> publishedByRunningJobAttempt(session, segmentName, transcodeExecutor));
    publication.ifPresent(upload -> reportProgressBefore(upload, lifecycle));
    segmentStore.addSegment(reg(sessionId), segmentName, new byte[] {1});
    publication.ifPresent(publications::onMediaSegmentPublished);
    transcodeExecutor.heldSegmentRequests().wakeVariant(reg(sessionId), variantLabel);
  }

  private void uploadAudio(UUID sessionId, String variantLabel, int segmentIndex) {
    var attempt =
        runtimeRegistry
            .findById(sessionId)
            .flatMap(session -> session.getVariantHandle(variantLabel))
            .orElseThrow();
    var segmentName = SegmentNames.mediaSegmentName(segmentIndex);
    segmentStore.addSegment(
        reg(sessionId),
        SegmentNames.storedAudioRenditionSegmentName(OTHER_TRACK, segmentName),
        new byte[] {1});
    passedOverAudioSegments.onAudioRenditionSegmentStored(
        AudioRenditionSegmentStoredEvent.builder()
            .registration(reg(sessionId))
            .jobAttemptId(attempt.attemptId())
            .startSequenceNumber(attempt.startSequenceNumber())
            .streamIndex(OTHER_TRACK)
            .segmentName(segmentName)
            .build());
    transcodeExecutor.heldSegmentRequests().wakeAudioRendition(reg(sessionId), OTHER_TRACK);
  }

  private static String videoName(String variantLabel, int segmentIndex) {
    return SegmentNames.storedSegmentName(
        variantLabel, SegmentNames.mediaSegmentName(segmentIndex));
  }

  private UUID attemptOf(UUID sessionId, String variantLabel) {
    return runtimeRegistry
        .findById(sessionId)
        .flatMap(session -> session.getVariantHandle(variantLabel))
        .map(TranscodeHandle::attemptId)
        .orElseThrow();
  }

  private boolean seekWaits(UUID sessionId, String variantLabel) {
    return transcodeExecutor.viewerStatus(attemptOf(sessionId, variantLabel)).seekWaits();
  }

  private Optional<ViewerPosition> viewerPosition(UUID sessionId, String variantLabel) {
    return transcodeExecutor.viewerStatus(attemptOf(sessionId, variantLabel)).viewerPosition();
  }

  private List<String> starts(UUID sessionId) {
    return transcodeExecutor.getStartedRequests().stream()
        .filter(request -> request.registration().streamSessionId().equals(sessionId))
        .map(AudioRenditionProducerDemandTest::variantAndStart)
        .toList();
  }

  private static String variantAndStart(TranscodeRequest request) {
    return request.variantLabel() + "@" + request.startSequenceNumber();
  }
}
