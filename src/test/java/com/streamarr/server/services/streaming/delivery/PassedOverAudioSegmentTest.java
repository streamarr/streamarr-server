package com.streamarr.server.services.streaming.delivery;

import static com.streamarr.server.fixtures.MediaSegmentUploadFixture.publishedByRunningJobAttempt;
import static com.streamarr.server.fixtures.MediaSegmentUploadFixture.reportProgressBefore;
import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecisionBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.SourceEndedEarly;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.fakes.AdvanceableSystemClock;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.JobAttemptCompletionFixture;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.StreamingRigFixture.StreamingRig;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.events.AudioRenditionSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.JobAttemptCompletedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Passed-Over Audio Segment Tests")
class PassedOverAudioSegmentTest {

  private static final String VARIANT = "480p";
  private static final String COPY = StreamSession.defaultVariant();
  private static final int DEFAULT_TRACK = 1;
  private static final int OTHER_TRACK = 2;

  private final List<UUID> sessionIds = new ArrayList<>();
  private final ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();
  private final FakeTranscodeExecutor transcodeExecutor = new FakeTranscodeExecutor();
  private final FakeSegmentStore segmentStore = new FakeSegmentStore();
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry =
      new FakeRuntimeStreamSessionRegistry();
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private StreamingRig rig;
  private SegmentDeliveryCoordinator coordinator;
  private PassedOverAudioSegments passedOverAudioSegments;

  @BeforeEach
  void setUp() {
    rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(
                StreamingProperties.builder()
                    .targetSegmentDuration(Duration.ofSeconds(6))
                    .producerStallThreshold(Duration.ofMinutes(10))
                    .build())
            .runtimeRegistry(runtimeRegistry)
            .clock(new AdvanceableSystemClock())
            .heldRequests(transcodeExecutor.heldSegmentRequests())
            .eventPublisher(events)
            .meterRegistry(meterRegistry)
            .build();
    coordinator = rig.coordinator();
    passedOverAudioSegments = rig.passedOverAudioSegments();
  }

  // Ending each session ends every request still held on it, so no request outlives its test.
  @AfterEach
  void tearDown() throws InterruptedException {
    sessionIds.forEach(this::end);
    requests.shutdownNow();
    assertThat(requests.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  @DisplayName(
      "Should answer each request for an audio rendition's segment as passed over, and count each,"
          + " when the job attempt stored a later segment of the rendition")
  void shouldAnswerEachRequestForAPassedOverAudioSegmentAndCountItWhenALaterSegmentIsStored()
      throws Exception {
    var sessionId = startedRenditionsSession().getStreamSessionId();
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
    var sessionId = startedRenditionsSession().getStreamSessionId();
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
    var sessionId = startedRenditionsSession().getStreamSessionId();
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
    var sessionId = startedRenditionsSession().getStreamSessionId();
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
    var sessionId = startedRenditionsSession().getStreamSessionId();
    uploadFromTheRunningAttempt(sessionId, DEFAULT_TRACK, 5);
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
    var sessionId = startedRenditionsSession().getStreamSessionId();
    passedOverAudioSegments.onAudioRenditionSegmentStored(
        storedBy(runningAttempt(sessionId), sessionId, "init.mp4"));
    var delivery = heldAudio(sessionId, OTHER_TRACK, 3);

    uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 3);

    assertThat(StoredSegments.bytes(answer(delivery))).isEqualTo("track 2 segment3.m4s".getBytes());
    assertThat(passedOverAnswers()).isZero();
  }

  @Test
  @DisplayName(
      "Should serve an audio rendition's stored segment when the job attempt that stored it also"
          + " stored a later segment of the rendition")
  void shouldServeAStoredAudioSegmentWhenTheAttemptAlsoStoredALaterSegmentOfTheRendition()
      throws Exception {
    var sessionId = startedRenditionsSession().getStreamSessionId();
    uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 5);
    storeRendition(sessionId, OTHER_TRACK, 3);

    var delivery = answer(audio(sessionId, OTHER_TRACK, 3));

    assertThat(StoredSegments.bytes(delivery)).isEqualTo("track 2 segment3.m4s".getBytes());
    assertThat(passedOverAnswers()).isZero();
  }

  @Test
  @DisplayName(
      "Should relocate the variant to an audio rendition's segment when only a job attempt that"
          + " started after the segment stored a later segment of the rendition")
  void shouldRelocateTheVariantToAnAudioSegmentWhenOnlyAnAttemptStartedAfterItStoredALaterOne()
      throws Exception {
    var sessionId = startedRenditionsSession().getStreamSessionId();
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
      "Should relocate the variant to an audio rendition's segment when only a job attempt that"
          + " started after the segment completed")
  void shouldRelocateTheVariantToAnAudioSegmentWhenOnlyAnAttemptStartedAfterItCompleted()
      throws Exception {
    var sessionId = startedRenditionsSession().getStreamSessionId();
    seekTo(sessionId, 100);
    completeTheRunningAttempt(sessionId);

    var delivery = relocatingAudio(sessionId, 99);
    uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 99);

    assertThat(StoredSegments.bytes(answer(delivery)))
        .isEqualTo("track 2 segment99.m4s".getBytes());
    assertThat(starts(sessionId)).containsExactly("480p@0", "480p@100", "480p@99");
    assertThat(passedOverAnswers()).isZero();
  }

  @Test
  @DisplayName(
      "Should replace the job attempt at an audio rendition's missing segment when the job attempt"
          + " that ran from before it ended without completing or storing a later segment")
  void shouldReplaceTheAttemptAtAMissingAudioSegmentWhenTheAttemptEndedWithoutPassingItOver()
      throws Exception {
    var sessionId = startedRenditionsSession().getStreamSessionId();
    for (var segmentIndex = 0; segmentIndex <= 2; segmentIndex++) {
      uploadFromTheRunningAttempt(sessionId, DEFAULT_TRACK, segmentIndex);
      uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, segmentIndex);
    }

    transcodeExecutor.markDead(sessionId, VARIANT);

    var delivery = relocatingAudio(sessionId, 3);
    uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 3);

    assertThat(StoredSegments.bytes(answer(delivery))).isEqualTo("track 2 segment3.m4s".getBytes());
    assertThat(starts(sessionId)).containsExactly("480p@0", "480p@3");
    assertThat(passedOverAnswers()).isZero();
  }

  @Test
  @DisplayName(
      "Should answer a request for an audio rendition's segment as passed over when the job"
          + " attempt that started at that segment stored a later segment of the rendition")
  void shouldAnswerAnAudioSegmentAsPassedOverWhenTheAttemptStartedAtItStoredALaterSegment()
      throws Exception {
    var sessionId = startedRenditionsSession().getStreamSessionId();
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
    var sessionId = startedRenditionsSession().getStreamSessionId();
    uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 5);
    seekTo(sessionId, 100);

    var delivery = answer(audio(sessionId, OTHER_TRACK, 3));

    assertThat(delivery).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(starts(sessionId)).containsExactly("480p@0", "480p@100");
  }

  // The store accepted the upload while its job attempt ran, and a seek replaced the attempt
  // before the store's announcement reached the server's listeners.
  @Test
  @DisplayName(
      "Should answer a request for an audio rendition's segment as passed over when a later"
          + " segment's announcement arrives after a seek replaced the job attempt that stored it")
  void shouldAnswerAnAudioSegmentAsPassedOverWhenALaterSegmentIsAnnouncedAfterASeekReplacedIt()
      throws Exception {
    var sessionId = startedRenditionsSession().getStreamSessionId();
    var replaced = runningAttempt(sessionId);
    seekTo(sessionId, 100);
    storeRendition(sessionId, OTHER_TRACK, 5);

    passedOverAudioSegments.onAudioRenditionSegmentStored(
        storedBy(replaced, sessionId, SegmentNames.mediaSegmentName(5)));

    assertThat(answer(audio(sessionId, OTHER_TRACK, 3)))
        .isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(starts(sessionId)).containsExactly("480p@0", "480p@100");
  }

  @Test
  @DisplayName(
      "Should answer a request for an audio rendition's segment as passed over when the completion"
          + " of the job attempt that ran from before it arrives after a seek replaced the attempt")
  void shouldAnswerAnAudioSegmentAsPassedOverWhenACompletionArrivesAfterASeekReplacedTheAttempt()
      throws Exception {
    var sessionId = startedRenditionsSession().getStreamSessionId();
    var replaced = runningAttempt(sessionId);
    seekTo(sessionId, 100);

    passedOverAudioSegments.onJobAttemptCompleted(completionOf(replaced, sessionId));

    assertThat(answer(audio(sessionId, OTHER_TRACK, 3)))
        .isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(starts(sessionId)).containsExactly("480p@0", "480p@100");
  }

  @Test
  @DisplayName(
      "Should hold and then serve an audio rendition's initialization segment when the job attempt"
          + " that runs the variant completed")
  void shouldHoldAndServeAnAudioInitializationSegmentWhenTheAttemptThatRunsTheVariantCompleted()
      throws Exception {
    var sessionId = startedRenditionsSession().getStreamSessionId();
    passedOverAudioSegments.onJobAttemptCompleted(
        completionOf(runningAttempt(sessionId), sessionId));
    var delivery = heldAudioNamed(sessionId, "init.mp4");

    storeAndWake(sessionId, "init.mp4");

    assertThat(StoredSegments.bytes(answer(delivery))).isEqualTo("track 2 init.mp4".getBytes());
    assertThat(passedOverAnswers()).isZero();
  }

  @Test
  @DisplayName(
      "Should answer a request for an audio rendition's segment as passed over when the job"
          + " attempt stored a later segment of the rendition and then failed terminally")
  void shouldAnswerAnAudioSegmentAsPassedOverWhenTheAttemptStoredALaterOneAndFailedTerminally()
      throws Exception {
    var sessionId = startedRenditionsSession().getStreamSessionId();
    uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 5);
    transcodeExecutor.failTerminally(reg(sessionId), TranscodeFailure.OUTPUT_MISMATCH);

    var delivery = answer(audio(sessionId, OTHER_TRACK, 3));

    assertThat(delivery).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(passedOverAnswers()).isEqualTo(1.0);
  }

  @Test
  @DisplayName(
      "Should answer a request for an audio rendition's segment as passed over, and continue in no"
          + " software encoder, when the job attempt stored a later segment before its hardware"
          + " encoder failed")
  void shouldAnswerAnAudioSegmentAsPassedOverWhenTheAttemptStoredALaterOneBeforeItsEncoderFailed()
      throws Exception {
    var sessionId = startedRenditionsSession().getStreamSessionId();
    uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 5);
    transcodeExecutor.failHardwareEncoder(reg(sessionId), VARIANT);

    var delivery = answer(audio(sessionId, OTHER_TRACK, 3));

    assertThat(delivery).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(events.getEventsOfType(RequestedVariantHardwareEncoderFailedEvent.class)).isEmpty();
    assertThat(passedOverAnswers()).isEqualTo(1.0);
  }

  @Test
  @DisplayName(
      "Should serve an audio rendition's segment, counting nothing, when it and a later segment of"
          + " the rendition are stored right after the request looked for it")
  void shouldServeAnAudioSegmentWhenItAndALaterOneAreStoredRightAfterTheRequestLooked()
      throws Exception {
    var sessionId = startedRenditionsSession().getStreamSessionId();
    segmentStore.afterNextMiss(() -> {
      uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 3);
      uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 4);
    });

    var delivery = answer(audio(sessionId, OTHER_TRACK, 3));

    assertThat(StoredSegments.bytes(delivery)).isEqualTo("track 2 segment3.m4s".getBytes());
    assertThat(passedOverAnswers()).isZero();
  }

  @Test
  @DisplayName(
      "Should answer a request for an audio rendition's segment as passed over when the job"
          + " attempt stores a later segment and fails terminally while recovery examines it")
  void shouldAnswerAnAudioSegmentAsPassedOverWhenALaterOneAndATerminalFailureLandDuringRecovery()
      throws Exception {
    var sessionId = startedRenditionsSession().getStreamSessionId();
    transcodeExecutor.beforeNextTerminalFailureRead(() -> {
      uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 5);
      transcodeExecutor.failTerminally(reg(sessionId), TranscodeFailure.OUTPUT_MISMATCH);
    });

    var delivery = answer(audio(sessionId, OTHER_TRACK, 3));

    assertThat(delivery).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(passedOverAnswers()).isEqualTo(1.0);
  }

  @Test
  @DisplayName(
      "Should answer a request for an audio rendition's segment as passed over, and continue in no"
          + " software encoder, when the job attempt stores a later segment and its hardware"
          + " encoder fails while recovery examines it")
  void shouldAnswerAnAudioSegmentAsPassedOverWhenALaterOneAndAnEncoderFailureLandDuringRecovery()
      throws Exception {
    var sessionId = startedRenditionsSession().getStreamSessionId();
    transcodeExecutor.beforeNextTerminalFailureRead(() -> {
      uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 5);
      transcodeExecutor.failHardwareEncoder(reg(sessionId), VARIANT);
    });

    var delivery = answer(audio(sessionId, OTHER_TRACK, 3));

    assertThat(delivery).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(events.getEventsOfType(RequestedVariantHardwareEncoderFailedEvent.class)).isEmpty();
    assertThat(passedOverAnswers()).isEqualTo(1.0);
  }

  // ADR 0052: a copy that ran short stored its last media segment there, and a rendition's
  // segment up to it that the copy did not store has no producer.
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  @DisplayName(
      "Should answer held and arriving requests for an audio rendition's missing segments up to a"
          + " short copy's end as passed over when the copy completes")
  void shouldAnswerMissingAudioSegmentsUpToAShortCopysEndAsPassedOverWhenTheCopyCompletes(
      boolean everySourceStreamEnded) throws Exception {
    var sessionId = startedCopiedRenditionsSession().getStreamSessionId();
    storeCopiedVideo(sessionId, 4);
    var held = heldAudio(sessionId, OTHER_TRACK, 2);

    completeTheCopy(sessionId, shortCopyReport(everySourceStreamEnded));

    var arriving = answer(audio(sessionId, OTHER_TRACK, 3));
    assertThat(registered(sessionId).getShortCopy())
        .map(ShortCopy::everySourceStreamEnded)
        .contains(everySourceStreamEnded);
    assertThat(answer(held)).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(arriving).isInstanceOf(SegmentDelivery.PassedOver.class);
    assertThat(passedOverAnswers()).isEqualTo(2.0);
  }

  // ADR 0052: no job attempt makes a segment past a short copy's normal end.
  @Test
  @DisplayName(
      "Should hold a request for an audio rendition's segment, counting nothing, until the stream"
          + " session ends when the segment lies past a short copy's normal end")
  void shouldHoldAnAudioSegmentUncountedUntilTheSessionEndsWhenItIsPastAShortCopysNormalEnd()
      throws Exception {
    var sessionId = startedCopiedRenditionsSession().getStreamSessionId();
    storeCopiedVideo(sessionId, 4);
    completeTheCopy(sessionId, shortCopyReport(true));

    try (var pastTheEnd =
        BoundedTask.start(() ->
            coordinator.deliverAudioRendition(
                reg(sessionId), OTHER_TRACK, SegmentNames.mediaSegmentName(5)))) {
      awaitWaitWithoutDeadline(pastTheEnd);

      assertThat(registered(sessionId).getNormalEnd()).isPresent();
      assertThat(passedOverAnswers()).isZero();
      end(sessionId);
      assertThat(pastTheEnd.await(Duration.ofSeconds(2)))
          .isEqualTo(new SegmentDelivery.SessionEnded());
    }
  }

  // ADR 0052: the playback session falls back to an encode, and a 503 sends the client to it.
  @Test
  @DisplayName(
      "Should answer a request for an audio rendition's segment past a failed copy's end as"
          + " unrecoverable, counting nothing, when a source stream outlasts the copy")
  void shouldAnswerAnAudioSegmentPastAFailedCopysEndAsUnrecoverableWhenAStreamOutlastsTheCopy()
      throws Exception {
    var sessionId = startedCopiedRenditionsSession().getStreamSessionId();
    storeCopiedVideo(sessionId, 4);
    completeTheCopy(sessionId, shortCopyReport(false));

    var delivery = answer(audio(sessionId, OTHER_TRACK, 5));

    assertThat(delivery).isEqualTo(new SegmentDelivery.Unrecoverable());
    assertThat(passedOverAnswers()).isZero();
  }

  // Registering an ended stream session again shows that no evidence of its job attempts
  // outlived it.
  @Test
  @DisplayName(
      "Should hold and then serve an audio rendition's segment when the stream session ended after"
          + " its job attempt stored a later segment and is registered again")
  void shouldHoldAndServeAnAudioSegmentWhenTheStreamSessionEndedAfterALaterSegmentWasStored()
      throws Exception {
    var sessionId = startedRenditionsSession().getStreamSessionId();
    var registered = registered(sessionId);
    uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 5);
    end(sessionId);
    runtimeRegistry.register(registered);

    var delivery = heldAudio(sessionId, OTHER_TRACK, 3);
    uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 3);

    assertThat(StoredSegments.bytes(answer(delivery))).isEqualTo("track 2 segment3.m4s".getBytes());
    assertThat(passedOverAnswers()).isZero();
  }

  // An upload or a completion still in flight when its stream session ends is announced late.
  @Test
  @DisplayName(
      "Should hold and then serve an audio rendition's segment when a later segment and the"
          + " completion of its job attempt are announced after the stream session ended")
  void shouldHoldAndServeAnAudioSegmentWhenTheAttemptsEvidenceIsAnnouncedAfterTheSessionIsGone()
      throws Exception {
    var sessionId = startedRenditionsSession().getStreamSessionId();
    var registered = registered(sessionId);
    var attempt = runningAttempt(sessionId);
    end(sessionId);
    storeRendition(sessionId, OTHER_TRACK, 5);

    passedOverAudioSegments.onAudioRenditionSegmentStored(
        storedBy(attempt, sessionId, SegmentNames.mediaSegmentName(5)));
    passedOverAudioSegments.onJobAttemptCompleted(completionOf(attempt, sessionId));
    runtimeRegistry.register(registered);

    var delivery = heldAudio(sessionId, OTHER_TRACK, 3);
    uploadFromTheRunningAttempt(sessionId, OTHER_TRACK, 3);
    assertThat(StoredSegments.bytes(answer(delivery))).isEqualTo("track 2 segment3.m4s".getBytes());
    assertThat(passedOverAnswers()).isZero();
  }

  @Test
  @DisplayName(
      "Should hold and then serve the restarted stream session's audio segment when a job attempt"
          + " from before the restart announces a later segment and its completion")
  void shouldHoldAndServeTheRestartsAudioSegmentWhenAnEarlierStartsAttemptAnnouncesItsEvidence()
      throws Exception {
    var ended = startedRenditionsSession();
    var sessionId = ended.getStreamSessionId();
    var attempt = runningAttempt(sessionId);
    end(sessionId);
    var restarted =
        started(
            defaultLadderSessionBuilder()
                .registration(StreamSessionRegistration.forStartOf(sessionId))
                .transcodeDecision(ended.getTranscodeDecision())
                .build());

    passedOverAudioSegments.onAudioRenditionSegmentStored(
        storedBy(attempt, sessionId, SegmentNames.mediaSegmentName(5)));
    passedOverAudioSegments.onJobAttemptCompleted(completionOf(attempt, sessionId));

    var looks = transcodeExecutor.livenessChecks();
    try (var delivery =
        BoundedTask.start(() ->
            coordinator.deliverAudioRendition(
                restarted.getRegistration(), OTHER_TRACK, SegmentNames.mediaSegmentName(3)))) {
      transcodeExecutor.awaitLivenessCheckCount(looks + 1);
      storeRendition(restarted.getRegistration(), OTHER_TRACK, 3);
      transcodeExecutor
          .heldSegmentRequests()
          .wakeAudioRendition(restarted.getRegistration(), OTHER_TRACK);

      assertThat(StoredSegments.bytes(delivery.await(Duration.ofSeconds(5))))
          .isEqualTo("track 2 segment3.m4s".getBytes());
    }

    assertThat(passedOverAnswers()).isZero();
  }

  @Test
  @DisplayName(
      "Should replace the job attempt at a missing video segment, and count nothing, when the job"
          + " attempt that ran from before it completed")
  void shouldReplaceTheAttemptAtAMissingVideoSegmentWhenTheAttemptThatRanFromBeforeItCompleted()
      throws Exception {
    var sessionId = startedRenditionsSession().getStreamSessionId();
    completeTheRunningAttempt(sessionId);

    var delivery = startingVideo(sessionId, 4);
    uploadVideo(sessionId, 4);

    assertThat(answer(delivery)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(starts(sessionId)).containsExactly("480p@0", "480p@4");
    assertThat(passedOverAnswers()).isZero();
  }

  // A ladder session whose audio tracks 1 and 2 are audio renditions, and whose first-listed
  // variant, 480p, runs from segment 0.
  private StreamSession startedRenditionsSession() {
    return started(
        defaultLadderSessionBuilder()
            .transcodeDecision(
                fullTranscodeDecision("h264").toBuilder().audioDelivery(renditions()).build())
            .build());
  }

  // A session that copies the video from segment 0 and delivers audio tracks 1 and 2 as audio
  // renditions. The probe states no stream's end, so only the copy's report settles its end.
  private StreamSession startedCopiedRenditionsSession() {
    var probe =
        defaultProbeBuilder()
            .streams(
                List.of(
                    audioStreamBuilder("aac")
                        .index(DEFAULT_TRACK)
                        .endTime(Optional.empty())
                        .build(),
                    audioStreamBuilder("ac3").index(OTHER_TRACK).endTime(Optional.empty()).build()))
            .build();
    return started(
        defaultSessionBuilder()
            .mediaProbe(probe)
            .transcodeDecision(remuxDecisionBuilder().audioDelivery(renditions()).build())
            .build());
  }

  private StreamSession started(StreamSession session) {
    runtimeRegistry.register(session);
    sessionIds.add(session.getStreamSessionId());
    rig.lifecycle().startListedVariant(session, firstListedVariant(session));
    return session;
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

  // The copy's last media segment holding a source sample is segment 3; the copy fails when audio
  // track 2 has samples after it.
  private static SourceEndedEarly shortCopyReport(boolean everySourceStreamEnded) {
    return new SourceEndedEarly(3, everySourceStreamEnded ? List.of() : List.of(OTHER_TRACK));
  }

  private void storeCopiedVideo(UUID sessionId, int count) {
    for (var index = 0; index < count; index++) {
      segmentStore.addSegment(reg(sessionId), SegmentNames.mediaSegmentName(index), new byte[] {1});
    }
  }

  private void completeTheCopy(UUID sessionId, SourceEndedEarly report) {
    JobAttemptCompletionFixture.runningAttemptCompletion()
        .rig(rig)
        .runtimeRegistry(runtimeRegistry)
        .transcodeExecutor(transcodeExecutor)
        .sessionId(sessionId)
        .variantLabel(COPY)
        .sourceEndedEarly(report)
        .complete();
  }

  private void completeTheRunningAttempt(UUID sessionId) {
    JobAttemptCompletionFixture.runningAttemptCompletion()
        .rig(rig)
        .runtimeRegistry(runtimeRegistry)
        .transcodeExecutor(transcodeExecutor)
        .sessionId(sessionId)
        .variantLabel(VARIANT)
        .complete();
  }

  // Ends as the streaming service ends a session: the registry forgets it first.
  private void end(UUID sessionId) {
    runtimeRegistry
        .findById(sessionId)
        .map(StreamSession::getRegistration)
        .flatMap(runtimeRegistry::remove)
        .map(StreamSession::getRegistration)
        .ifPresent(registration -> {
          coordinator.wakeHeldRequests(registration);
          coordinator.forgetSession(registration);
        });
  }

  private void seekTo(UUID sessionId, int segmentIndex) throws Exception {
    var seek = startingVideo(sessionId, segmentIndex);
    uploadVideo(sessionId, segmentIndex);
    assertThat(answer(seek)).isInstanceOf(SegmentDelivery.Ready.class);
  }

  private CompletableFuture<SegmentDelivery> audio(
      UUID sessionId, int streamIndex, int segmentIndex) {
    return audioNamed(sessionId, streamIndex, SegmentNames.mediaSegmentName(segmentIndex));
  }

  private CompletableFuture<SegmentDelivery> audioNamed(
      UUID sessionId, int streamIndex, String segmentName) {
    return CompletableFuture.supplyAsync(
        () -> coordinator.deliverAudioRendition(reg(sessionId), streamIndex, segmentName),
        requests);
  }

  private CompletableFuture<SegmentDelivery> heldAudio(
      UUID sessionId, int streamIndex, int segmentIndex) {
    return heldAudioNamed(sessionId, streamIndex, SegmentNames.mediaSegmentName(segmentIndex));
  }

  private CompletableFuture<SegmentDelivery> heldAudioNamed(UUID sessionId, String segmentName) {
    return heldAudioNamed(sessionId, OTHER_TRACK, segmentName);
  }

  private CompletableFuture<SegmentDelivery> heldAudioNamed(
      UUID sessionId, int streamIndex, String segmentName) {
    var looks = transcodeExecutor.livenessChecks();
    var delivery = audioNamed(sessionId, streamIndex, segmentName);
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
            () -> coordinator.deliver(reg(sessionId), VARIANT, videoName(segmentIndex)), requests);
    transcodeExecutor.awaitStartedRequestCount(starts + 1);
    return delivery;
  }

  private static void awaitWaitWithoutDeadline(BoundedTask<SegmentDelivery> delivery) {
    await()
        .pollInterval(Duration.ofMillis(1))
        .atMost(Duration.ofSeconds(5))
        .until(delivery::isAwaitingALatchWithoutDeadline);
  }

  private void uploadVideo(UUID sessionId, int segmentIndex) {
    var segmentName = videoName(segmentIndex);
    var publication =
        runtimeRegistry
            .findById(sessionId)
            .flatMap(
                session -> publishedByRunningJobAttempt(session, segmentName, transcodeExecutor));
    publication.ifPresent(upload -> reportProgressBefore(upload, rig.lifecycle()));
    segmentStore.addSegment(reg(sessionId), segmentName, new byte[] {1});
    publication.ifPresent(rig.mediaSegmentPublications()::onMediaSegmentPublished);
    transcodeExecutor.heldSegmentRequests().wakeVariant(reg(sessionId), VARIANT);
  }

  // As a worker's upload does: the store, then the announcement, then the rendition's wake.
  private void uploadFromTheRunningAttempt(UUID sessionId, int streamIndex, int segmentIndex) {
    storeRendition(sessionId, streamIndex, segmentIndex);
    var attempt = runningAttempt(sessionId);
    passedOverAudioSegments.onAudioRenditionSegmentStored(
        AudioRenditionSegmentStoredEvent.builder()
            .registration(reg(sessionId))
            .jobAttemptId(attempt.attemptId())
            .startSequenceNumber(attempt.startSequenceNumber())
            .streamIndex(streamIndex)
            .segmentName(SegmentNames.mediaSegmentName(segmentIndex))
            .build());
    transcodeExecutor.heldSegmentRequests().wakeAudioRendition(reg(sessionId), streamIndex);
  }

  private void storeAndWake(UUID sessionId, String segmentName) {
    segmentStore.addSegment(
        reg(sessionId),
        SegmentNames.storedAudioRenditionSegmentName(OTHER_TRACK, segmentName),
        "track %d %s".formatted(OTHER_TRACK, segmentName).getBytes());
    transcodeExecutor.heldSegmentRequests().wakeAudioRendition(reg(sessionId), OTHER_TRACK);
  }

  private void storeRendition(UUID sessionId, int streamIndex, int segmentIndex) {
    storeRendition(reg(sessionId), streamIndex, segmentIndex);
  }

  private void storeRendition(
      StreamSessionRegistration registration, int streamIndex, int segmentIndex) {
    var segmentName = SegmentNames.mediaSegmentName(segmentIndex);
    segmentStore.addSegment(
        registration,
        SegmentNames.storedAudioRenditionSegmentName(streamIndex, segmentName),
        "track %d %s".formatted(streamIndex, segmentName).getBytes());
  }

  // The announcement of track 2's segment, stored by the job attempt.
  private static AudioRenditionSegmentStoredEvent storedBy(
      TranscodeHandle attempt, UUID sessionId, String segmentName) {
    return AudioRenditionSegmentStoredEvent.builder()
        .registration(reg(sessionId))
        .jobAttemptId(attempt.attemptId())
        .startSequenceNumber(attempt.startSequenceNumber())
        .streamIndex(OTHER_TRACK)
        .segmentName(segmentName)
        .build();
  }

  // The 480p job attempt's completion at the advertised media end, which reports no early end.
  private static JobAttemptCompletedEvent completionOf(TranscodeHandle attempt, UUID sessionId) {
    return JobAttemptCompletedEvent.builder()
        .registration(reg(sessionId))
        .jobAttemptId(attempt.attemptId())
        .variantLabel(VARIANT)
        .startSequenceNumber(attempt.startSequenceNumber())
        .build();
  }

  private TranscodeHandle runningAttempt(UUID sessionId) {
    return registered(sessionId).getVariantHandle(VARIANT).orElseThrow();
  }

  private StreamSession registered(UUID sessionId) {
    return runtimeRegistry.findById(sessionId).orElseThrow();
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
        .filter(request -> request.registration().streamSessionId().equals(sessionId))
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
