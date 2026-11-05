package com.streamarr.server.services.streaming.delivery;

import static com.streamarr.server.fixtures.MediaSegmentUploadFixture.publishedByRunningJobAttempt;
import static com.streamarr.server.fixtures.MediaSegmentUploadFixture.reportProgressBefore;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.StreamSessionFixture.copyLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecision;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.config.StreamingConfig;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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

  private final List<UUID> sessionIds = new ArrayList<>();
  private final List<BoundedTask<SegmentDelivery>> requests = new ArrayList<>();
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
      "Should leave another stream session's left variant running when an audio rendition's"
          + " request finds no free worker job slot to replace the requested variant's dead job"
          + " attempt")
  void shouldLeaveAnotherStreamSessionsLeftVariantRunningWhenAnAudioRequestFindsNoFreeJobSlot() {
    transcodeExecutor.limitJobSlots(3);
    var switching = switchingSession(defaultLadderSessionBuilder().build());
    var recovering = startedRenditionsLadderSession();
    deliveredVideo(recovering, FIRST_LISTED_VARIANT, 0);
    transcodeExecutor.markDead(recovering, FIRST_LISTED_VARIANT);
    started(defaultLadderSessionBuilder().build());
    assertThat(transcodeExecutor.availableSlots()).isZero();

    awaitSettled(audio(recovering, "segment1.m4s"));

    assertThat(transcodeExecutor.getStoppedVariants())
        .doesNotContain(variantKey(switching, FIRST_LISTED_VARIANT));
    assertThat(starts(recovering)).containsExactly("480p@0");
    assertThat(transcodeExecutor.jobSlotRefusals()).isPositive();
  }

  @Test
  @DisplayName(
      "Should leave another stream session's left copy running when an audio rendition's"
          + " initialization segment request finds a copy that a worker refused before the player"
          + " requests any video media segment")
  void
      shouldLeaveAnotherStreamSessionsLeftCopyRunningWhenAnAudioInitRequestPrecedesAnyVideoRequest() {
    transcodeExecutor.limitCopies(ExecutionTargetId.LOCAL, 1);
    var switching = switchingSession(copyLadderSessionBuilder().build());
    var refused = startedRenditionsCopySession();
    assertThat(transcodeExecutor.refusedCopyStart(reg(refused), attemptOf(refused, COPY)))
        .contains(ExecutionTargetId.LOCAL);

    awaitSettled(audio(refused, "init.mp4"));

    assertThat(transcodeExecutor.getStoppedVariants()).doesNotContain(variantKey(switching, COPY));
    assertThat(starts(refused)).isEmpty();
  }

  // The worker's copy places are all taken when the audio request replaces the dead copy, so the
  // worker refuses the replacement, and the request looks at the refused copy again.
  @Test
  @DisplayName(
      "Should leave another stream session's left copy running when a worker refuses the copy that"
          + " an audio rendition's request starts in place of the requested variant's dead job"
          + " attempt")
  void shouldLeaveAnotherStreamSessionsLeftCopyRunningWhenAWorkerRefusesAnAudioRequestsCopy() {
    transcodeExecutor.limitCopies(ExecutionTargetId.LOCAL, 2);
    var switching = switchingSession(copyLadderSessionBuilder().build());
    var recovering = startedRenditionsCopySession();
    deliveredVideo(recovering, COPY, 0);
    transcodeExecutor.markDead(recovering, COPY);
    started(defaultSessionBuilder().build());

    awaitSettled(audio(recovering, "segment1.m4s"));

    assertThat(transcodeExecutor.getStoppedVariants()).doesNotContain(variantKey(switching, COPY));
    assertThat(starts(recovering)).containsExactly(COPY + "@0");
  }

  // Segments 1 to 11 lead the viewer, at segment 0, by 66 s: past the 60 s high-water mark.
  @Test
  @DisplayName(
      "Should release the hold-back of the requested variant's job attempt when an audio"
          + " rendition's request waits for a segment that the job attempt will write")
  void shouldReleaseTheHoldBackOfTheRequestedVariantsJobAttemptWhenAnAudioRequestWaitsOnIt() {
    var sessionId = startedRenditionsLadderSession();
    var attemptId = attemptOf(sessionId, FIRST_LISTED_VARIANT);
    deliveredVideo(sessionId, FIRST_LISTED_VARIANT, 0);
    uploadVideoThrough(sessionId, 11);
    assertThat(lastHoldBack()).containsKey(attemptId);

    waiting(audio(sessionId, "segment12.m4s"));

    assertThat(lastHoldBack()).doesNotContainKey(attemptId);
  }

  // Segments 2 to 12 lead the viewer, at 1080p's segment 1, by 66 s.
  @Test
  @DisplayName(
      "Should release the hold-back of the variant that the player switched to when an audio"
          + " rendition's request looks while the player switches and the switch leaves the earlier"
          + " variant running")
  void shouldReleaseTheSwitchedToVariantsHoldBackWhenAnAudioRequestLooksWhileThePlayerSwitches() {
    var sessionId = startedRenditionsLadderSession();
    deliveredVideo(sessionId, FIRST_LISTED_VARIANT, 0);
    startedByItsInitializationSegment(sessionId, SWITCHED_VARIANT);
    uploadVideoThrough(sessionId, SWITCHED_VARIANT, 12);
    assertThat(starts(sessionId)).containsExactly("480p@0", "1080p@1");
    segmentStore.holdReads(Set.of("audio/2/segment13.m4s"));
    var audio = inFlight(audio(sessionId, "segment13.m4s"));
    segmentStore.awaitHeldReaders(1);
    transcodeExecutor.failOnStopVariant(sessionId);
    var switchedAttempt = attemptOf(sessionId, SWITCHED_VARIANT);
    deliveredStoredVideo(sessionId, SWITCHED_VARIANT, 1);
    assertThat(transcodeExecutor.isRunning(reg(sessionId), FIRST_LISTED_VARIANT)).isTrue();
    assertThat(lastHoldBack()).containsKey(switchedAttempt);

    segmentStore.releaseReads(1);
    await()
        .pollInterval(Duration.ofMillis(1))
        .atMost(BOUND)
        .until(audio::isAwaitingALatchWithDeadline);

    assertThat(lastHoldBack()).doesNotContainKey(switchedAttempt);
  }

  // 480p's own video through 9 keeps the audio request waiting on 480p without relocating it. The
  // switch cannot stop 480p, so only the change of the requested variant can wake the request.
  @Test
  @DisplayName(
      "Should release the hold-back of the variant that the player switches to while an audio"
          + " rendition's request waits on the earlier variant, when the switch leaves the earlier"
          + " variant running")
  void shouldReleaseTheSwitchedToVariantsHoldBackWhenThePlayerSwitchesWhileAnAudioRequestWaits() {
    var sessionId = startedRenditionsLadderSession();
    deliveredVideo(sessionId, FIRST_LISTED_VARIANT, 0);
    startedByItsInitializationSegment(sessionId, SWITCHED_VARIANT);
    uploadVideoThrough(sessionId, 9);
    uploadVideoThrough(sessionId, SWITCHED_VARIANT, 12);
    var audio = waiting(audio(sessionId, "segment13.m4s"));
    transcodeExecutor.failOnStopVariant(sessionId);
    var switchedAttempt = attemptOf(sessionId, SWITCHED_VARIANT);

    deliveredStoredVideo(sessionId, SWITCHED_VARIANT, 1);

    await()
        .pollInterval(Duration.ofMillis(1))
        .atMost(BOUND)
        .until(() -> !lastHoldBack().containsKey(switchedAttempt));
    assertThat(audio.isDone()).isFalse();
    assertThat(transcodeExecutor.isRunning(reg(sessionId), FIRST_LISTED_VARIANT)).isTrue();
    assertThat(starts(sessionId)).containsExactly("480p@0", "1080p@1");
  }

  // An initialization segment's request starts its variant on demand; the player still requests
  // the variant whose media segments it fetched last.
  private void startedByItsInitializationSegment(UUID sessionId, String variantLabel) {
    var initialization = SegmentNames.storedSegmentName(variantLabel, "init.mp4");
    segmentStore.addSegment(reg(sessionId), initialization, new byte[] {1});

    assertThat(coordinator.deliver(reg(sessionId), variantLabel, initialization))
        .isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should name no job attempt that an audio rendition's request waits on when another stream"
          + " session's seek makes their worker yield")
  void
      shouldNameNoJobAttemptThatAnAudioRequestWaitsOnWhenAnotherStreamSessionsSeekYieldsTheWorker() {
    var waitedOn = leadingSession();
    var leading = leadingSession();
    waiting(audio(waitedOn, "segment10.m4s"));
    var seeking = started(defaultLadderSessionBuilder().build());

    waiting(video(seeking, 100));

    assertThat(starts(seeking)).containsExactly("480p@0", "480p@100");
    assertThat(transcodeExecutor.yields().getLast().jobAttemptIds())
        .containsExactly(attemptOf(leading, FIRST_LISTED_VARIANT));
  }

  @Test
  @DisplayName(
      "Should resume the job attempts that a seek paused when the audio rendition's request that"
          + " started the seek is answered as passed over")
  void shouldResumeWhatASeekPausedWhenTheAudioRequestThatStartedItIsPassedOver() throws Exception {
    var leading = leadingSession();
    var seeking = startedRenditionsLadderSession();
    var request = waiting(audio(seeking, "segment100.m4s"));
    assertThat(starts(seeking)).containsExactly("480p@0", "480p@100");
    assertThat(lastYield()).containsExactly(attemptOf(leading, FIRST_LISTED_VARIANT));

    uploadAudio(seeking, FIRST_LISTED_VARIANT, 101);

    assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(lastYield()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should end a seek too early, which is a known limit, when the audio rendition's request that"
          + " started it is answered as passed over before the video segment exists")
  void shouldEndASeekTooEarlyAsAKnownLimitWhenItsAudioRequestIsPassedOverBeforeTheVideoExists()
      throws Exception {
    var leading = leadingSession();
    var seeking = startedRenditionsLadderSession();
    var seek = waiting(audio(seeking, "segment100.m4s"));
    var picture = waiting(video(seeking, 100));
    assertThat(lastYield()).containsExactly(attemptOf(leading, FIRST_LISTED_VARIANT));

    uploadAudio(seeking, FIRST_LISTED_VARIANT, 101);

    assertThat(seek.await(BOUND)).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(lastYield()).isEmpty();
    assertThat(picture.isDone()).isFalse();
  }

  @Test
  @DisplayName(
      "Should keep the seek that a video request started pending when an audio rendition's request"
          + " for the same position is answered as passed over")
  void shouldKeepAVideoRequestsSeekPendingWhenAnAudioRequestForTheSamePositionIsPassedOver()
      throws Exception {
    var leading = leadingSession();
    var seeking = startedRenditionsLadderSession();
    uploadAudio(seeking, FIRST_LISTED_VARIANT, 101);
    requestEarlierVideoWhileSwitching(seeking);
    assertThat(lastYield()).containsExactly(attemptOf(leading, FIRST_LISTED_VARIANT));

    assertThat(inFlight(audio(seeking, "segment100.m4s")).await(BOUND))
        .isInstanceOf(SegmentDelivery.PassedOver.class);

    assertThat(lastYield()).containsExactly(attemptOf(leading, FIRST_LISTED_VARIANT));
  }

  @Test
  @DisplayName(
      "Should keep the seek that a video request started pending until its video segment is"
          + " delivered when a stored audio segment for the same position is delivered first")
  void shouldKeepAVideoRequestsSeekPendingUntilItsVideoIsDeliveredWhenStoredAudioIsDeliveredFirst()
      throws Exception {
    var leading = leadingSession();
    var seeking = startedRenditionsLadderSession();
    uploadAudio(seeking, FIRST_LISTED_VARIANT, 100);
    var seek = requestEarlierVideoWhileSwitching(seeking);

    assertDelivers(inFlight(audio(seeking, "segment100.m4s")));

    assertThat(lastYield()).containsExactly(attemptOf(leading, FIRST_LISTED_VARIANT));
    uploadVideo(seeking, SWITCHED_VARIANT, 100);
    assertDelivers(seek);
    assertThat(lastYield()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep the seek that an audio rendition's request started pending until its audio"
          + " segment is delivered when the video segment for the same position is delivered first")
  void shouldKeepAnAudioRequestsSeekPendingUntilItsAudioIsDeliveredWhenTheVideoIsDeliveredFirst()
      throws Exception {
    var leading = leadingSession();
    var seeking = startedRenditionsLadderSession();
    var seek = waiting(audio(seeking, "segment100.m4s"));

    deliveredVideo(seeking, FIRST_LISTED_VARIANT, 100);

    assertThat(lastYield()).containsExactly(attemptOf(leading, FIRST_LISTED_VARIANT));
    uploadAudio(seeking, FIRST_LISTED_VARIANT, 100);
    assertDelivers(seek);
    assertThat(lastYield()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep a seek pending until its video segment is delivered when another request for the"
          + " same segment is interrupted")
  void shouldKeepASeekPendingUntilItsVideoIsDeliveredWhenAnotherRequestForItIsInterrupted()
      throws Exception {
    var leading = leadingSession();
    var seeking = startedRenditionsLadderSession();
    var seek = waiting(video(seeking, 100));
    var other = waiting(video(seeking, 100));

    other.interrupt();

    assertThat(other.await(BOUND)).isInstanceOf(SegmentDelivery.Cancelled.class);
    assertThat(lastYield()).containsExactly(attemptOf(leading, FIRST_LISTED_VARIANT));
    uploadVideo(seeking, FIRST_LISTED_VARIANT, 100);
    assertDelivers(seek);
    assertThat(lastYield()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep a seek back pending until its video segment is delivered when a stored later"
          + " segment is requested again")
  void shouldKeepASeekBackPendingUntilItsVideoIsDeliveredWhenAStoredLaterSegmentIsRequestedAgain()
      throws Exception {
    var leading = leadingSession();
    var seeking = startedRenditionsLadderSession();
    var played = waiting(video(seeking, 150));
    uploadVideo(seeking, FIRST_LISTED_VARIANT, 150);
    assertDelivers(played);
    var seek = waiting(video(seeking, 100));
    assertThat(starts(seeking)).containsExactly("480p@0", "480p@150", "480p@100");

    deliveredStoredVideo(seeking, FIRST_LISTED_VARIANT, 150);

    assertThat(lastYield()).containsExactly(attemptOf(leading, FIRST_LISTED_VARIANT));
    uploadVideo(seeking, FIRST_LISTED_VARIANT, 100);
    assertDelivers(seek);
    assertThat(lastYield()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep a seek back pending when an earlier audio rendition's request for a later"
          + " segment is answered as passed over")
  void shouldKeepASeekBackPendingWhenAnEarlierAudioRequestForALaterSegmentIsPassedOver()
      throws Exception {
    var leading = leadingSession();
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
    assertThat(lastYield()).containsExactly(attemptOf(leading, FIRST_LISTED_VARIANT));

    segmentStore.releaseReads(1);

    assertThat(earlier.await(BOUND)).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(lastYield()).containsExactly(attemptOf(leading, FIRST_LISTED_VARIANT));
  }

  @Test
  @DisplayName(
      "Should keep the seek of an audio rendition's request pending when the previous track's"
          + " request for the same position is answered as passed over")
  void shouldKeepAnAudioRequestsSeekPendingWhenThePreviousTracksRequestIsPassedOver()
      throws Exception {
    var leading = leadingSession();
    var seeking = startedRenditionsLadderSession();
    segmentStore.holdReads(Set.of("audio/2/segment100.m4s"));
    var previousTrack = inFlight(audio(seeking, OTHER_TRACK, "segment100.m4s"));
    segmentStore.awaitHeldReaders(1);
    waiting(audio(seeking, DEFAULT_TRACK, "segment100.m4s"));
    assertThat(lastYield()).containsExactly(attemptOf(leading, FIRST_LISTED_VARIANT));
    uploadAudio(seeking, FIRST_LISTED_VARIANT, 101);

    segmentStore.releaseReads(1);

    assertThat(previousTrack.await(BOUND)).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(lastYield()).containsExactly(attemptOf(leading, FIRST_LISTED_VARIANT));
  }

  @Test
  @DisplayName(
      "Should resume the job attempts that a seek paused when the audio rendition's request that"
          + " started the seek is answered between a switch to another variant and the switch back")
  void shouldResumeWhatASeekPausedWhenItsAudioRequestIsAnsweredBetweenASwitchAndTheSwitchBack()
      throws Exception {
    var leading = leadingSession();
    var seeking = startedRenditionsLadderSession();
    deliveredVideo(seeking, FIRST_LISTED_VARIANT, 0);
    var seek = waiting(audio(seeking, "segment100.m4s"));
    assertThat(lastYield()).containsExactly(attemptOf(leading, FIRST_LISTED_VARIANT));
    waiting(video(seeking, SWITCHED_VARIANT, 100));
    awaitNoRequestWaitsOn(seeking, FIRST_LISTED_VARIANT);
    uploadAudio(seeking, FIRST_LISTED_VARIANT, 101);
    assertThat(seek.await(BOUND)).isInstanceOf(SegmentDelivery.PassedOver.class);

    deliveredStoredVideo(seeking, FIRST_LISTED_VARIANT, 0);

    assertThat(transcodeExecutor.isRunning(reg(seeking), FIRST_LISTED_VARIANT)).isTrue();
    assertThat(lastYield()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should pause no job attempt for a video request that no worker could serve when a later"
          + " request starts the variant again")
  void shouldPauseNothingForAVideoRequestThatNoWorkerCouldServeWhenALaterOneStartsTheVariantAgain()
      throws Exception {
    leadingSession();
    var seeking = started(defaultLadderSessionBuilder().build());
    deliveredVideo(seeking, FIRST_LISTED_VARIANT, 0);
    transcodeExecutor.setExecutionTargets(List.of());
    transcodeExecutor.limitJobSlots(1);
    transcodeExecutor.markDead(seeking, FIRST_LISTED_VARIANT);
    assertThat(inFlight(video(seeking, 1)).await(BOUND))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(inFlight(video(seeking, 100)).await(BOUND))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    transcodeExecutor.limitJobSlots(2);
    transcodeExecutor.setExecutionTargets(List.of(ExecutionTargetId.LOCAL));

    waiting(video(seeking, 1));

    assertThat(starts(seeking)).containsExactly("480p@0", "480p@1");
    assertThat(transcodeExecutor.yields()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should resume the job attempts that a seek paused when the video request that started the"
          + " seek is interrupted and a retry still waits for the segment")
  void shouldResumeWhatASeekPausedWhenTheRequestThatStartedItIsInterruptedAndARetryStillWaits()
      throws Exception {
    var leading = leadingSession();
    var seeking = startedRenditionsLadderSession();
    var seek = waiting(video(seeking, 100));
    var retry = waiting(video(seeking, 100));
    assertThat(starts(seeking)).containsExactly("480p@0", "480p@100");
    assertThat(lastYield()).containsExactly(attemptOf(leading, FIRST_LISTED_VARIANT));

    seek.interrupt();

    assertThat(seek.await(BOUND)).isInstanceOf(SegmentDelivery.Cancelled.class);
    assertThat(lastYield()).isEmpty();
    assertThat(retry.isDone()).isFalse();
  }

  @Test
  @DisplayName(
      "Should resume the job attempts that a seek paused when the video request that started the"
          + " seek fails unexpectedly")
  void shouldResumeWhatASeekPausedWhenTheVideoRequestThatStartedItFailsUnexpectedly() {
    var leading = leadingSession();
    var seeking = startedRenditionsLadderSession();
    var seek = waiting(video(seeking, 100));
    assertThat(lastYield()).containsExactly(attemptOf(leading, FIRST_LISTED_VARIANT));
    transcodeExecutor.beforeNextTerminalFailureRead(() -> {
      throw new IllegalStateException("Simulated recovery failure");
    });

    transcodeExecutor.heldSegmentRequests().wakeVariant(reg(seeking), FIRST_LISTED_VARIANT);

    assertThatThrownBy(() -> seek.await(BOUND)).isInstanceOf(IllegalStateException.class);
    assertThat(lastYield()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should close a stored segment that it does not deliver when the end of the seek fails")
  void shouldCloseAStoredSegmentThatItDoesNotDeliverWhenTheEndOfTheSeekFails() {
    leadingSession();
    var seeking = startedRenditionsLadderSession();
    var seek = waiting(video(seeking, 100));
    var yieldFailure = new IllegalStateException("Simulated yield failure");
    transcodeExecutor.failNextYield(yieldFailure);

    uploadVideo(seeking, FIRST_LISTED_VARIANT, 100);

    assertThatThrownBy(() -> seek.await(BOUND)).isSameAs(yieldFailure);
    assertThat(segmentStore.openSegmentCount()).isZero();
  }

  @Test
  @DisplayName("Should report why a delivery failed when the end of the seek fails too")
  void shouldReportWhyADeliveryFailedWhenTheEndOfTheSeekFailsToo() {
    leadingSession();
    var seeking = startedRenditionsLadderSession();
    var seek = waiting(video(seeking, 100));
    var recoveryFailure = new IllegalStateException("Simulated recovery failure");
    transcodeExecutor.beforeNextTerminalFailureRead(() -> {
      throw recoveryFailure;
    });
    var yieldFailure = new IllegalStateException("Simulated yield failure");
    transcodeExecutor.failNextYield(yieldFailure);

    transcodeExecutor.heldSegmentRequests().wakeVariant(reg(seeking), FIRST_LISTED_VARIANT);

    assertThatThrownBy(() -> seek.await(BOUND))
        .isSameAs(recoveryFailure)
        .hasSuppressedException(yieldFailure);
  }

  private BoundedTask<SegmentDelivery> requestEarlierVideoWhileSwitching(UUID sessionId) {
    waiting(video(sessionId, SWITCHED_VARIANT, 150));
    var seek = waiting(video(sessionId, SWITCHED_VARIANT, 100));
    assertThat(starts(sessionId)).containsExactly("480p@0", "1080p@150", "1080p@100");
    return seek;
  }

  // Segments 1 to 9 lead the viewer, at segment 0, by 54 s: enough to yield to a seek, short of
  // the high-water mark that holds a job attempt back.
  private UUID leadingSession() {
    var sessionId = startedRenditionsLadderSession();
    deliveredVideo(sessionId, FIRST_LISTED_VARIANT, 0);
    uploadVideoThrough(sessionId, 9);
    return sessionId;
  }

  // The player left the first-listed variant, which keeps running beside the switched variant.
  private UUID switchingSession(StreamSession session) {
    var sessionId = started(session);
    for (var index = 0; index < 3; index++) {
      deliveredVideo(sessionId, firstListedVariant(session), index);
    }

    waiting(() ->
        coordinator.deliver(reg(sessionId), SWITCHED_VARIANT, videoName(SWITCHED_VARIANT, 3)));
    return sessionId;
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
    var task = BoundedTask.start(request);
    requests.add(task);
    return task;
  }

  // The request tells the pauser that it waits before it awaits its next wake.
  private BoundedTask<SegmentDelivery> waiting(Callable<SegmentDelivery> request) {
    var task = inFlight(request);
    await()
        .pollInterval(Duration.ofMillis(1))
        .atMost(BOUND)
        .until(task::isAwaitingALatchWithDeadline);
    return task;
  }

  // An audio request that waits moves to the variant that the player requests now.
  private void awaitNoRequestWaitsOn(UUID sessionId, String variantLabel) {
    await()
        .pollInterval(Duration.ofMillis(1))
        .atMost(BOUND)
        .until(() ->
            !transcodeExecutor.heldSegmentRequests().holdsRequestsOn(reg(sessionId), variantLabel));
  }

  private static void assertDelivers(BoundedTask<SegmentDelivery> request) throws Exception {
    assertThat(StoredSegments.bytes(request.await(BOUND))).containsExactly(1);
  }

  // Recovery stops a left variant for a request before the request ends or awaits its next wake.
  private void awaitSettled(Callable<SegmentDelivery> request) {
    var task = inFlight(request);
    await()
        .pollInterval(Duration.ofMillis(1))
        .atMost(BOUND)
        .until(() -> task.isDone() || task.isAwaitingALatchWithDeadline());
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

  private void uploadVideoThrough(UUID sessionId, int lastSegmentIndex) {
    uploadVideoThrough(sessionId, FIRST_LISTED_VARIANT, lastSegmentIndex);
  }

  private void uploadVideoThrough(UUID sessionId, String variantLabel, int lastSegmentIndex) {
    for (var index = 1; index <= lastSegmentIndex; index++) {
      uploadVideo(sessionId, variantLabel, index);
    }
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

  private Set<UUID> lastYield() {
    return transcodeExecutor.yields().getLast().jobAttemptIds();
  }

  private Map<UUID, Duration> lastHoldBack() {
    var holdBacks = transcodeExecutor.holdBacks();
    if (holdBacks.isEmpty()) {
      return Map.of();
    }

    return holdBacks.getLast().releaseAfterByJobAttempt();
  }

  private static String variantKey(UUID sessionId, String variantLabel) {
    return sessionId + "/" + variantLabel;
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
