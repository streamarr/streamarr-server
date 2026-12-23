package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.SeekPriorityFixture.seekPriorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.mintHandle;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSession;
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
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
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
            .sessionId(seeking.getSessionId())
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
          BoundedTask.start(() -> seekPriority.mediaSegmentRequested(other.getSessionId(), 3))) {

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
    var sessionId = session.getSessionId();
    var handle = TranscodeHandle.remoteDispatch(UUID.randomUUID(), TranscodeStatus.ACTIVE, 10);
    session.setHandle(handle);
    runtimeRegistry.save(session);
    publish(sessionId, UUID.randomUUID(), 9, 9);
    seekPriority.jobAttemptStarted(session, StreamSession.defaultVariant(), handle);
    publish(sessionId, handle.attemptId(), 10, 10);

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
    var sessionId = session.getSessionId();
    session.setHandle(TranscodeHandle.remoteDispatch(UUID.randomUUID(), TranscodeStatus.ACTIVE, 0));
    runtimeRegistry.save(session);
    publish(sessionId, UUID.randomUUID(), 10, 10);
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
    seekPriority.mediaSegmentRequested(steady.getSessionId(), 20);
    publish(steady.getSessionId(), attemptId, 20, 21);
    seekPriority.jobAttemptStarted(
        steady, StreamSession.defaultVariant(), steady.getHandle().orElseThrow());
    publish(steady.getSessionId(), attemptId, 22, 30);

    seek();

    assertThat(transcodeExecutor.yields().getLast().jobAttemptIds()).containsExactly(attemptId);
  }

  @Test
  @DisplayName(
      "Should record how long the server took to send a yield to a seek when a seek pauses a job"
          + " attempt")
  void shouldRecordHowLongTheServerTookToSendAYieldToASeekWhenASeekPausesAJobAttempt() {
    playingAheadOfItsViewer();
    transcodeExecutor.duringEachYield = () -> time.add(Duration.ofSeconds(2));

    seek();

    var sends =
        meters
            .get("streamarr.streaming.pause_command_send")
            .tag("command", "yield_to_seek")
            .timer();
    assertThat(sends.count()).isOne();
    assertThat(sends.totalTime(TimeUnit.SECONDS)).isEqualTo(2);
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
          sending.countDown();
          awaitUninterruptibly(sent);
        };

    try (var seek = BoundedTask.start(this::seek)) {
      assertThat(sending.await(BOUND.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
      try (var request =
          BoundedTask.start(() -> seekPriority.mediaSegmentRequested(steady.getSessionId(), 1))) {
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

  private static void awaitUninterruptibly(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  // Its own stored media outlasts what a pause needs, and its viewer is at segment 0.
  private StreamSession playingAheadOfItsViewer() {
    var session = playingFrom(0);
    var handle = session.getHandle().orElseThrow();
    seekPriority.jobAttemptStarted(session, StreamSession.defaultVariant(), handle);
    seekPriority.mediaSegmentRequested(session.getSessionId(), 0);
    publish(session.getSessionId(), handle.attemptId(), 0, 9);
    return session;
  }

  private void seek() {
    var seeking = playingFrom(100);
    seekPriority.seekStarted(
        SegmentRequest.builder()
            .sessionId(seeking.getSessionId())
            .variantLabel(StreamSession.defaultVariant())
            .segmentName("segment100.m4s")
            .build());
    seekPriority.variantChanged(seeking, StreamSession.defaultVariant());
  }

  private StreamSession playingFrom(int startSequenceNumber) {
    var session = defaultSessionBuilder().build();
    session.setHandle(
        transcodeExecutor.start(
            TranscodeRequest.builder()
                .registration(session.getRegistration())
                .sourcePath(session.getSourcePath())
                .transcodeDecision(session.getTranscodeDecision())
                .startSequenceNumber(startSequenceNumber)
                .build()));
    runtimeRegistry.save(session);
    return session;
  }

  private void publish(UUID sessionId, UUID attemptId, int firstSegment, int lastSegment) {
    for (var index = firstSegment; index <= lastSegment; index++) {
      seekPriority.mediaSegmentPublished(
          MediaSegmentPublishedEvent.builder()
              .registration(reg(sessionId))
              .jobAttemptId(attemptId)
              .variantLabel(StreamSession.defaultVariant())
              .segmentIndex(index)
              .executionTarget(ExecutionTargetId.LOCAL)
              .build());
    }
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
