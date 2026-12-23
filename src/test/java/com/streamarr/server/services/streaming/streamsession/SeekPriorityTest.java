package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.SeekPriorityFixture.seekPriorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.mintHandle;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Seek Priority Tests")
class SeekPriorityTest {

  private static final Duration BOUND = Duration.ofSeconds(2);

  private final MockClock time = new MockClock();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry(SimpleConfig.DEFAULT, time);
  private final SendingExecutor transcodeExecutor = new SendingExecutor();
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry =
      new FakeRuntimeStreamSessionRegistry();
  private final SeekPriority seekPriority =
      seekPriorityBuilder()
          .transcodeExecutor(transcodeExecutor)
          .runtimeRegistry(runtimeRegistry)
          .properties(StreamingProperties.builder().build())
          .meterRegistry(meters)
          .build();

  @Test
  @DisplayName(
      "Should take another stream session's media segment request when a variant change waits to"
          + " learn which worker runs a seek's job attempt")
  void shouldTakeAnotherStreamSessionsRequestWhenAVariantChangeWaitsToLearnWhichWorkerRunsASeek()
      throws Exception {
    var seeking = defaultSessionBuilder().build();
    seeking.setHandle(mintHandle(1L, TranscodeStatus.ACTIVE));
    runtimeRegistry.save(seeking);
    var other = defaultSessionBuilder().build();
    runtimeRegistry.save(other);
    seekPriority.seekStarted(
        SegmentRequest.builder()
            .registration(seeking.getRegistration())
            .variantLabel(StreamSession.defaultVariant())
            .segmentName("segment100.m4s")
            .build());
    var lookupWaits = new CountDownLatch(1);
    var lookupMayAnswer = new CountDownLatch(1);
    transcodeExecutor.runBeforeNextRunningExecutionTargetRead(() -> {
      lookupWaits.countDown();
      try {
        lookupMayAnswer.await();
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    });

    try (var change =
        BoundedTask.start(
            () -> seekPriority.variantChanged(seeking, StreamSession.defaultVariant()))) {
      assertThat(lookupWaits.await(BOUND.toMillis(), TimeUnit.MILLISECONDS)).isTrue();

      try (var request =
          BoundedTask.start(() -> seekPriority.mediaSegmentRequested(other.getRegistration(), 3))) {

        assertThatCode(() -> request.await(BOUND)).doesNotThrowAnyException();
        lookupMayAnswer.countDown();
        assertThatCode(() -> change.await(BOUND)).doesNotThrowAnyException();
      }
    } finally {
      lookupMayAnswer.countDown();
    }
  }

  // The job attempt starts at segment 10 and stores it. Segment 9 is a segment of an earlier job
  // attempt.
  @Test
  @DisplayName(
      "Should say that the running job attempt stored no media segment before its first one when"
          + " an earlier job attempt stored that segment")
  void
      shouldSayThatTheRunningJobAttemptStoredNoMediaSegmentBeforeItsFirstOneWhenAnEarlierJobAttemptStoredThatSegment() {
    var session = defaultSessionBuilder().build();
    var handle = TranscodeHandle.remoteDispatch(UUID.randomUUID(), TranscodeStatus.ACTIVE, 10);
    session.setHandle(handle);
    runtimeRegistry.save(session);
    publishFromAnotherAttempt(session, 9, 9);
    seekPriority.jobAttemptStarted(session, StreamSession.defaultVariant(), handle);
    publish(session, 10, 10);

    var storedSegmentBeforeItsFirst =
        seekPriority.runningJobAttemptHasStored(session, StreamSession.defaultVariant(), 9);
    var storedItsFirstSegment =
        seekPriority.runningJobAttemptHasStored(session, StreamSession.defaultVariant(), 10);

    assertThat(storedSegmentBeforeItsFirst).isFalse();
    assertThat(storedItsFirstSegment).isTrue();
  }

  // A job attempt replaces another in two steps: seek priority learns of it, then the stream
  // session names it. Between the steps the session still names the job attempt at segment 0,
  // which has stored nothing. Segment 10 is a segment of an earlier job attempt.
  @Test
  @DisplayName(
      "Should say that the running job attempt stored no media segment when seek priority knows"
          + " only the job attempt that replaces it")
  void
      shouldSayThatTheRunningJobAttemptStoredNoMediaSegmentWhenSeekPriorityKnowsOnlyTheJobAttemptThatReplacesIt() {
    var session = defaultSessionBuilder().build();
    session.setHandle(TranscodeHandle.remoteDispatch(UUID.randomUUID(), TranscodeStatus.ACTIVE, 0));
    runtimeRegistry.save(session);
    publishFromAnotherAttempt(session, 10, 10);
    var replacement = TranscodeHandle.remoteDispatch(UUID.randomUUID(), TranscodeStatus.ACTIVE, 20);
    seekPriority.jobAttemptStarted(session, StreamSession.defaultVariant(), replacement);

    var storedSegment =
        seekPriority.runningJobAttemptHasStored(session, StreamSession.defaultVariant(), 10);

    assertThat(storedSegment).isFalse();
  }

  @Test
  @DisplayName(
      "Should refuse to say what a running job attempt stored when the stream session or the"
          + " variant is missing")
  void shouldRefuseToSayWhatARunningJobAttemptStoredWhenTheStreamSessionOrTheVariantIsMissing() {
    var session = defaultSessionBuilder().build();
    var variantLabel = StreamSession.defaultVariant();

    assertThatNullPointerException()
        .isThrownBy(() -> seekPriority.runningJobAttemptHasStored(null, variantLabel, 0))
        .withMessageContaining("session");
    assertThatNullPointerException()
        .isThrownBy(() -> seekPriority.runningJobAttemptHasStored(session, null, 0))
        .withMessageContaining("variantLabel");
  }

  @Test
  @DisplayName(
      "Should name a job attempt whose first uploads arrive before its start is noted when a seek"
          + " needs its CPU")
  void shouldNameAJobAttemptWhoseFirstUploadsArriveBeforeItsStartIsNotedWhenASeekNeedsItsCpu() {
    var steady = playingFrom(20);
    var attemptId = steady.getHandle().orElseThrow().attemptId();
    seekPriority.mediaSegmentRequested(steady.getRegistration(), 20);
    publish(steady, 20, 21);
    seekPriority.jobAttemptStarted(
        steady, StreamSession.defaultVariant(), steady.getHandle().orElseThrow());
    publish(steady, 22, 30);

    seek();

    assertThat(transcodeExecutor.yields().getLast().jobAttemptIds()).containsExactly(attemptId);
  }

  // The job attempt starts at segment 20 and makes segment 31 a second time, so its own media ends
  // there, however far its uploads go.
  @Test
  @DisplayName(
      "Should never name a job attempt that has passed media stored before it started when an"
          + " earlier job attempt's upload arrives beyond its output")
  void shouldNeverNameAJobAttemptThatHasPassedEarlierMediaWhenAnEarlierAttemptsUploadArrives() {
    var steady = playingAheadOfItsViewer();
    var passing = playingFrom(20);
    publishFromAnotherAttempt(passing, 31, 31);
    seekPriority.jobAttemptStarted(
        passing, StreamSession.defaultVariant(), passing.getHandle().orElseThrow());
    seekPriority.mediaSegmentRequested(passing.getRegistration(), 20);
    publish(passing, 20, 36);
    publishFromAnotherAttempt(passing, 60, 60);

    seek();

    assertThat(transcodeExecutor.yields().getLast().jobAttemptIds())
        .containsExactly(steady.getHandle().orElseThrow().attemptId());
  }

  // The player was at 300 s, segment 50, and seeks back to segment 10.
  @Test
  @DisplayName(
      "Should name the job attempt of a player that seeks back when its last timeline report is from"
          + " before that seek")
  void shouldNameTheJobAttemptOfAPlayerThatSeeksBackWhenItsLastReportIsFromBeforeThatSeek() {
    var steady = playingFrom(50);
    seekPriority.mediaSegmentRequested(steady.getRegistration(), 50);
    steady.updatePlaybackState(300, PlaybackState.PAUSED);
    var seekBack = requestOf(steady, "segment10.m4s");
    seekPriority.mediaSegmentRequested(steady.getRegistration(), 10);
    seekPriority.seekStarted(seekBack);
    steady.setHandle(startedFrom(steady, 10));
    seekPriority.jobAttemptStarted(
        steady, StreamSession.defaultVariant(), steady.getHandle().orElseThrow());
    publish(steady, 10, 19);
    seekPriority.segmentRequestEnded(seekBack);

    seek();

    assertThat(transcodeExecutor.yields().getLast().jobAttemptIds())
        .containsExactly(steady.getHandle().orElseThrow().attemptId());
  }

  @Test
  @DisplayName(
      "Should resume the job attempts of other players when the stream session whose seek paused"
          + " them ends")
  void shouldResumeTheJobAttemptsOfOtherPlayersWhenTheStreamSessionWhoseSeekPausedThemEnds() {
    var steady = playingAheadOfItsViewer();
    var seeking = seek();

    seekPriority.forgetSession(seeking.getRegistration());

    assertThat(transcodeExecutor.yields())
        .extracting(FakeTranscodeExecutor.Yield::jobAttemptIds)
        .containsExactly(Set.of(steady.getHandle().orElseThrow().attemptId()), Set.of());
  }

  @Test
  @DisplayName(
      "Should record how long the server took to send a yield to a seek when a seek pauses a job"
          + " attempt")
  void shouldRecordHowLongTheServerTookToSendAYieldToASeekWhenASeekPausesAJobAttempt() {
    playingAheadOfItsViewer();
    transcodeExecutor.duringEachYield = () -> time.add(Duration.ofSeconds(2));

    seek();

    assertThat(yieldSends().count()).isOne();
    assertThat(yieldSends().totalTime(TimeUnit.SECONDS)).isEqualTo(2);
  }

  @Test
  @DisplayName("Should record how long the server tried to send a yield to a seek when it fails")
  void shouldRecordHowLongTheServerTriedToSendAYieldToASeekWhenItFails() {
    playingAheadOfItsViewer();
    transcodeExecutor.duringEachYield = () -> time.add(Duration.ofSeconds(2));
    var failure = new IllegalStateException("The worker session closed");
    transcodeExecutor.failNextYield(failure);

    assertThatThrownBy(this::seek).isSameAs(failure);

    assertThat(yieldSends().count()).isOne();
    assertThat(yieldSends().totalTime(TimeUnit.SECONDS)).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "Should record how long a request waited for the pause lock when another thread sends a yield"
          + " under it")
  void shouldRecordHowLongARequestWaitedForThePauseLockWhenAnotherThreadSendsAYieldUnderIt()
      throws Exception {
    var steady = playingAheadOfItsViewer();
    var sending = new CountDownLatch(1);
    var sent = new CountDownLatch(1);
    transcodeExecutor.duringEachYield =
        () -> {
          // The seek holds the lock a second longer than the request waits for it.
          time.add(Duration.ofSeconds(1));
          sending.countDown();
          awaitUnlessInterrupted(sent);
        };

    try (var seek = BoundedTask.start(this::seek)) {
      assertThat(sending.await(BOUND.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
      try (var request =
          BoundedTask.start(
              () -> seekPriority.mediaSegmentRequested(steady.getRegistration(), 1))) {
        await().atMost(BOUND).until(request::isBlockedOnAMonitor);
        time.add(Duration.ofSeconds(3));
        sent.countDown();
        request.await(BOUND);
        seek.await(BOUND);
      }
    } finally {
      sent.countDown();
    }

    assertThat(
            meters.get("streamarr.streaming.pause_lock_wait").timer().totalTime(TimeUnit.SECONDS))
        .isEqualTo(3);
  }

  // A restart can play before the work for its earlier start has ended.
  @Test
  @DisplayName(
      "Should keep a restarted stream session's seek pending when its earlier start is forgotten"
          + " after the restart")
  void
      shouldKeepARestartedStreamSessionsSeekPendingWhenItsEarlierStartIsForgottenAfterTheRestart() {
    var steady = playingAheadOfItsViewer();
    var ended = playingFrom(0);
    var restarted = restartedFrom(ended, 100);
    startSeekOf(restarted);

    seekPriority.forgetSession(ended.getRegistration());

    assertThat(yieldedJobAttempts()).containsExactly(Set.of(attemptOf(steady)));
  }

  @Test
  @DisplayName(
      "Should keep a restarted stream session's seek pending when a job attempt from before the"
          + " restart ends")
  void shouldKeepARestartedStreamSessionsSeekPendingWhenAJobAttemptFromBeforeTheRestartEnds() {
    var steady = playingAheadOfItsViewer();
    var ended = playingFrom(0);
    var restarted = restartedFrom(ended, 100);
    startSeekOf(restarted);

    seekPriority.variantChanged(ended, StreamSession.defaultVariant());

    assertThat(yieldedJobAttempts()).containsExactly(Set.of(attemptOf(steady)));
  }

  @Test
  @DisplayName(
      "Should name a restarted stream session's job attempt for a seek when a request from before"
          + " the restart is noted after it")
  void
      shouldNameARestartedStreamSessionsJobAttemptForASeekWhenARequestFromBeforeTheRestartIsNotedAfterIt() {
    var ended = playingFrom(0);
    var restarted = restartedFrom(ended, 0);
    storeAheadOfItsViewer(restarted, 9);

    seekPriority.mediaSegmentRequested(ended.getRegistration(), 9);
    seek();

    assertThat(yieldedJobAttempts()).containsExactly(Set.of(attemptOf(restarted)));
  }

  // Segments 1 to 11 hold 66 s, and a job attempt is held back above 60 s.
  @Test
  @DisplayName(
      "Should keep a restarted stream session's job attempt held back when its earlier start is"
          + " forgotten after the restart")
  void
      shouldKeepARestartedStreamSessionsJobAttemptHeldBackWhenItsEarlierStartIsForgottenAfterTheRestart() {
    var ended = playingFrom(0);
    var restarted = restartedFrom(ended, 0);
    storeAheadOfItsViewer(restarted, 11);

    seekPriority.forgetSession(ended.getRegistration());

    assertThat(transcodeExecutor.holdBacks())
        .extracting(held -> held.releaseAfterByJobAttempt().keySet())
        .containsExactly(Set.of(attemptOf(restarted)));
  }

  private List<Set<UUID>> yieldedJobAttempts() {
    return transcodeExecutor.yields().stream()
        .map(FakeTranscodeExecutor.Yield::jobAttemptIds)
        .toList();
  }

  private static UUID attemptOf(StreamSession session) {
    return session.getHandle().orElseThrow().attemptId();
  }

  private Timer yieldSends() {
    return meters
        .get("streamarr.streaming.pause_command_send")
        .tag("command", "yield_to_seek")
        .timer();
  }

  private static void awaitUnlessInterrupted(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  // Its own stored media outlasts what a pause needs, and its viewer is at segment 0.
  private StreamSession playingAheadOfItsViewer() {
    var session = playingFrom(0);
    storeAheadOfItsViewer(session, 9);
    return session;
  }

  private void storeAheadOfItsViewer(StreamSession session, int lastSegment) {
    var handle = session.getHandle().orElseThrow();
    seekPriority.jobAttemptStarted(session, StreamSession.defaultVariant(), handle);
    seekPriority.mediaSegmentRequested(session.getRegistration(), 0);
    publish(session, 0, lastSegment);
  }

  private StreamSession seek() {
    var seeking = playingFrom(100);
    startSeekOf(seeking);
    return seeking;
  }

  private void startSeekOf(StreamSession seeking) {
    seekPriority.seekStarted(requestOf(seeking, "segment100.m4s"));
    seekPriority.variantChanged(seeking, StreamSession.defaultVariant());
  }

  private static SegmentRequest requestOf(StreamSession session, String segmentName) {
    return SegmentRequest.builder()
        .registration(session.getRegistration())
        .variantLabel(StreamSession.defaultVariant())
        .segmentName(segmentName)
        .build();
  }

  private StreamSession playingFrom(int startSequenceNumber) {
    return playingFrom(defaultSessionBuilder().build(), startSequenceNumber);
  }

  private StreamSession restartedFrom(StreamSession ended, int startSequenceNumber) {
    runtimeRegistry.remove(ended.getRegistration());
    transcodeExecutor.destroySession(ended.getRegistration());
    return playingFrom(
        defaultSessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(ended.getSessionId()))
            .build(),
        startSequenceNumber);
  }

  private StreamSession playingFrom(StreamSession session, int startSequenceNumber) {
    session.setHandle(startedFrom(session, startSequenceNumber));
    runtimeRegistry.save(session);
    return session;
  }

  private TranscodeHandle startedFrom(StreamSession session, int startSequenceNumber) {
    return transcodeExecutor.start(
        TranscodeRequest.builder()
            .registration(session.getRegistration())
            .sourcePath(session.getSourcePath())
            .transcodeDecision(session.getTranscodeDecision())
            .startSequenceNumber(startSequenceNumber)
            .build());
  }

  private void publish(StreamSession session, int firstSegment, int lastSegment) {
    var attemptId = session.getHandle().orElseThrow().attemptId();
    publish(uploadBuilder(session).jobAttemptId(attemptId), firstSegment, lastSegment);
  }

  private void publishFromAnotherAttempt(StreamSession session, int firstSegment, int lastSegment) {
    publish(uploadBuilder(session), firstSegment, lastSegment);
  }

  private void publish(
      MediaSegmentPublishedEvent.MediaSegmentPublishedEventBuilder upload,
      int firstSegment,
      int lastSegment) {
    for (var index = firstSegment; index <= lastSegment; index++) {
      seekPriority.mediaSegmentPublished(upload.segmentIndex(index).build());
    }
  }

  // An upload of a job attempt that the stream session no longer names.
  private static MediaSegmentPublishedEvent.MediaSegmentPublishedEventBuilder uploadBuilder(
      StreamSession session) {
    return MediaSegmentPublishedEvent.builder()
        .registration(session.getRegistration())
        .jobAttemptId(UUID.randomUUID())
        .variantLabel(StreamSession.defaultVariant())
        .executionTarget(ExecutionTargetId.LOCAL);
  }

  private static final class SendingExecutor extends FakeTranscodeExecutor {

    private volatile Runnable duringEachYield = () -> {};

    @Override
    public void yieldToSeek(ExecutionTargetId target, Set<UUID> jobAttemptIds, Duration limit) {
      duringEachYield.run();
      super.yieldToSeek(target, jobAttemptIds, limit);
    }
  }
}
