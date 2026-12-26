package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.UploadBudgetFixture.keepingAtMost;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.startedJobs;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.stoppedJobAttempts;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.store;
import static com.streamarr.server.services.streaming.remote.SteeredWakes.steering;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED;
import static com.streamarr.transcode.v1.PreemptionPolicy.PREEMPTION_POLICY_LEFT_VARIANT;
import static com.streamarr.transcode.v1.PreemptionPolicy.PREEMPTION_POLICY_NEVER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.exceptions.PlaybackSessionClosedException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection.TranscodeCapacityUnavailable;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.remote.StartedJobAttempts.Started;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** What starting playback answers while every worker that can run it is full (ADR 0089). */
@Tag("UnitTest")
@DisplayName("New Viewer On Full Workers Tests")
class NewViewerOnFullWorkersTest {

  private static final Duration LONGEST_WAIT = Duration.ofSeconds(16);

  private final FakeWorkerPlayback playback = new FakeWorkerPlayback();
  private final NewViewers viewers = new NewViewers(playback);

  @Test
  @DisplayName("Should start playback when a full worker makes room")
  void shouldStartPlaybackWhenAFullWorkerMakesRoom() throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    playback.watching480p();
    starts.next();

    try (var start = viewers.waitingStart()) {
      var asked = starts.next();
      assertThat(asked.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_LEFT_VARIANT);
      asked.reportStarted();

      var started = accepted(start.await(BOUND));
      assertThat(started.currentFormatAttempt().streamSessionId())
          .isEqualTo(asked.streamSessionId());
      assertThat(viewers.capacityRefusals()).isZero();
    }
  }

  @Test
  @DisplayName(
      "Should ask the full worker to make room for 360p when the upload budget leaves the"
          + " first-listed 480p out")
  void shouldAskTheFullWorkerToMakeRoomFor360pWhenTheUploadBudgetLeavesTheFirstListed480pOut()
      throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    playback.watching480p();
    starts.next();

    try (var start = NewViewers.inAuto(playback, keepingAtMost("360p")).waitingStart()) {
      var asked = starts.next();
      assertThat(asked.variantLabel()).isEqualTo("360p");
      assertThat(asked.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_LEFT_VARIANT);
      asked.reportStarted();

      accepted(start.await(BOUND));
    }
  }

  // The copy starts in place of the lower variant, so the player can request it first.
  @Test
  @DisplayName(
      "Should ask the full worker to make room for the copy when it has no place for the lower"
          + " variant that the upload budget keeps")
  void shouldAskTheFullWorkerToMakeRoomForTheCopyWhenItHasNoPlaceForTheKeptLowerVariant()
      throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    playback.watching480p();
    starts.next();
    NewViewers.ofACopyAboveLowerVariants(playback, keepingAtMost("480p")).startOnAFreePlace();
    var copy = starts.next();
    assertThat(copy.variantLabel()).isEqualTo(StreamSession.defaultVariant());

    try (var request = playback.startRequest(copy, "init.mp4")) {
      copy.refuseCopy();
      var asked = starts.next();

      assertThat(asked.variantLabel()).isEqualTo(StreamSession.defaultVariant());
      assertThat(asked.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_LEFT_VARIANT);
      asked.store("init.mp4");
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }
  }

  @Test
  @DisplayName("Should answer with the capacity error at once when every full worker refuses")
  void shouldAnswerWithTheCapacityErrorAtOnceWhenEveryFullWorkerRefuses() throws Exception {
    var starts =
        new StartedJobAttempts(
            playback.connectWorkerChoosingPauses(1), playback.connectWorkerChoosingPauses(1));
    playback.watching480p();
    playback.watching480p();
    starts.next();
    starts.next();

    try (var start = viewers.waitingStart()) {
      var first = starts.next();
      first.refuse();
      var second = starts.next();
      second.refuse();

      assertThat(rejectionOf(start.await(BOUND))).isInstanceOf(TranscodeCapacityUnavailable.class);
      assertThat(second.worker()).isNotSameAs(first.worker());
      assertThat(starts.notHandedOutIds()).isEmpty();
      assertThat(viewers.capacityRefusals()).isEqualTo(1);
      assertThat(playback.knows(second)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should answer with the capacity error 16 s after the first refusal when the worker does not"
          + " answer")
  void shouldAnswerWithTheCapacityErrorAfterTheLongestWaitWhenTheWorkerDoesNotAnswer()
      throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    playback.watching480p();
    starts.next();

    try (var start = viewers.waitingStart()) {
      var asked = starts.next();
      playback.clock().advance(LONGEST_WAIT);
      playback.wake(asked);

      assertThat(rejectionOf(start.await(BOUND))).isInstanceOf(TranscodeCapacityUnavailable.class);
      assertThat(viewers.capacityRefusals()).isEqualTo(1);
      asked.reportStarted();
      assertThat(starts.stopped()).containsExactly(asked.jobAttemptId());
      assertThat(playback.knows(asked)).isFalse();
      assertThat(asked.canStore("init.mp4")).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should answer with the capacity error 16 s after the first refusal when the start command"
          + " takes 10 s to send")
  void shouldAnswerWithTheCapacityErrorAfterTheLongestWaitWhenTheStartCommandTakesTenSeconds()
      throws Exception {
    var worker = playback.connectWorkerChoosingPauses(1);
    playback.watching480p();
    worker.onCommand(command -> {
      if (command.getStartVariant().getPreemptionPolicy() == PREEMPTION_POLICY_LEFT_VARIANT) {
        playback.clock().advance(Duration.ofSeconds(10));
      }
    });
    var refused = playback.clock().instant();
    var unanswered =
        steering(playback.wakes())
            .waiting((_, _, timeout) -> {
              playback.clock().advance(timeout);
              return false;
            })
            .build();

    try (var start = new NewViewers(playback, unanswered).start()) {
      assertThat(rejectionOf(start.await(BOUND))).isInstanceOf(TranscodeCapacityUnavailable.class);
      assertThat(Duration.between(refused, playback.clock().instant())).isEqualTo(LONGEST_WAIT);
    }
  }

  @Test
  @DisplayName("Should start playback when the worker confirms the start 1 ms before the deadline")
  void shouldStartPlaybackWhenTheWorkerConfirmsTheStartJustBeforeTheDeadline() throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    playback.watching480p();
    starts.next();
    var answeredAtTheLastMoment =
        steering(playback.wakes())
            .waiting((_, _, timeout) -> {
              playback.clock().advance(timeout.minusMillis(1));
              starts.next().reportStarted();
              playback.clock().advance(Duration.ofMillis(1));
              return false;
            })
            .build();

    try (var start = new NewViewers(playback, answeredAtTheLastMoment).start()) {
      accepted(start.await(BOUND));
      assertThat(starts.stopped()).isEmpty();
    }
  }

  // The report can wait for the session mutex while the start already looks for its answer.
  @Test
  @DisplayName(
      "Should start playback at the deadline when the server still handles the start that the worker"
          + " confirmed in time")
  void shouldStartPlaybackAtTheDeadlineWhenTheServerStillHandlesTheConfirmedStart()
      throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    playback.watching480p();
    starts.next();

    try (var start = viewers.waitingStart()) {
      var asked = starts.next();
      playback.clock().advance(LONGEST_WAIT.minusMillis(1));
      playback.beforeTheNextConfirmedStartIsHandled(() -> {
        playback.clock().advance(Duration.ofMillis(1));
        playback.wake(asked);
        start.await(BOUND);
      });

      asked.reportStarted();

      accepted(start.await(BOUND));
      assertThat(starts.stopped()).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "Should answer with the capacity error when the only worker fails the job attempt during the"
          + " wait")
  void shouldAnswerWithTheCapacityErrorWhenTheOnlyWorkerFailsTheJobAttemptDuringTheWait()
      throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    playback.watching480p();
    starts.next();

    try (var start = viewers.waitingStart()) {
      var asked = starts.next();
      asked.fail(JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);

      assertThat(rejectionOf(start.await(BOUND))).isInstanceOf(TranscodeCapacityUnavailable.class);
      assertThat(playback.knows(asked)).isFalse();
    }
  }

  // Another worker would repeat this failure, so more room cannot help.
  @Test
  @DisplayName(
      "Should leave the failure to the player's first request when no worker can produce the"
          + " output")
  void shouldLeaveTheFailureToThePlayersFirstRequestWhenNoWorkerCanProduceTheOutput()
      throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    playback.watching480p();
    starts.next();

    try (var start = viewers.waitingStart()) {
      var asked = starts.next();
      asked.fail(JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH);

      accepted(start.await(BOUND));
      try (var request = playback.startRequest(asked, "init.mp4")) {
        assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      }
    }
  }

  @Test
  @DisplayName("Should answer with the capacity error when the full worker disconnects")
  void shouldAnswerWithTheCapacityErrorWhenTheFullWorkerDisconnects() throws Exception {
    var worker = playback.connectWorkerChoosingPauses(1);
    playback.watching480p();

    try (var start = viewers.waitingStart()) {
      worker.disconnect();

      assertThat(rejectionOf(start.await(BOUND))).isInstanceOf(TranscodeCapacityUnavailable.class);
      assertThat(viewers.capacityRefusals()).isEqualTo(1);
    }
  }

  @Test
  @DisplayName(
      "Should answer with the capacity error when the full worker disconnects before the server"
          + " asks it")
  void shouldAnswerWithTheCapacityErrorWhenTheFullWorkerDisconnectsBeforeTheServerAsksIt()
      throws Exception {
    var worker = playback.connectWorkerChoosingPauses(1);
    playback.watching480p();
    var disconnecting = steering(playback.wakes()).beforeEachTake(worker::disconnect).build();

    try (var start = new NewViewers(playback, disconnecting).start()) {
      assertThat(rejectionOf(start.await(BOUND))).isInstanceOf(TranscodeCapacityUnavailable.class);
      assertThat(startedJobs(worker)).hasSize(1);
    }
  }

  @Test
  @DisplayName(
      "Should start playback without stopping a left variant when a place becomes free before the"
          + " server asks the full worker")
  void shouldStartPlaybackWithoutStoppingALeftVariantWhenAPlaceBecomesFreeBeforeTheServerAsks()
      throws Exception {
    var worker = playback.connectWorkerChoosingPauses(1);
    var starts = new StartedJobAttempts(worker);
    playback.watching480p();
    var other = starts.next();
    var freed =
        steering(playback.wakes())
            .beforeEachTake(() -> worker.reportStopped(other.jobAttemptId()))
            .build();

    try (var start = new NewViewers(playback, freed).start()) {
      accepted(start.await(BOUND));
      assertThat(starts.next().preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_NEVER);
    }
  }

  @Test
  @DisplayName(
      "Should ask the worker that was full when its place becomes free while the server looks for"
          + " full workers")
  void shouldAskTheWorkerThatWasFullWhenItsPlaceBecomesFreeWhileTheServerLooks() throws Exception {
    var worker = playback.connectWorkerChoosingPauses(1);
    var starts = new StartedJobAttempts(worker);
    playback.watching480p();
    var other = starts.next();
    var freed =
        steering(playback.wakes())
            .beforeEachTake(() ->
                playback
                    .transcodeExecutor()
                    .afterTheNextLookForWorkers(() -> worker.reportStopped(other.jobAttemptId())))
            .build();

    try (var start = new NewViewers(playback, freed).start()) {
      var asked = starts.next();
      assertThat(asked.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_LEFT_VARIANT);

      asked.reportStarted();
      accepted(start.await(BOUND));
    }
  }

  @Test
  @DisplayName("Should end the start when the viewer closes the playback session")
  void shouldEndTheStartWhenTheViewerClosesThePlaybackSession() {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    playback.watching480p();
    starts.next();

    try (var start = viewers.waitingStart()) {
      var asked = starts.next();
      viewers.closeTheLastStarted();

      assertThatThrownBy(() -> start.await(BOUND))
          .isInstanceOf(PlaybackSessionClosedException.class);
      assertThat(starts.stopped()).containsExactly(asked.jobAttemptId());
      assertThat(playback.knows(asked)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should ask no worker for room when the viewer closes the playback session before the server"
          + " asks the full worker")
  void shouldAskNoWorkerForRoomWhenTheViewerClosesThePlaybackSessionBeforeTheServerAsks() {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    playback.watching480p();
    starts.next();
    var closing = new AtomicReference<NewViewers>();
    var closed =
        steering(playback.wakes())
            .beforeEachTake(() -> closing.get().closeTheLastStarted())
            .build();
    closing.set(new NewViewers(playback, closed));

    try (var start = closing.get().start()) {
      assertThatThrownBy(() -> start.await(BOUND))
          .isInstanceOf(PlaybackSessionClosedException.class);
      assertThat(starts.notHandedOutIds()).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "Should deliver the second worker's first media segment when another viewer took the preferred"
          + " worker's last place")
  void shouldDeliverTheSecondWorkersFirstMediaSegmentWhenThePreferredWorkersPlaceWasTaken()
      throws Exception {
    var preferred = playback.connectHardwareWorkerChoosingPauses(1);
    var second = playback.connectWorkerChoosingPauses(1);
    var starts = new StartedJobAttempts(preferred, second);
    playback.transcodeExecutor().afterTheNextChoiceOfAnEncoder(playback::watching480p);
    viewers.startOnAFreePlace();
    starts.next();
    var started = starts.next();
    assertThat(started.worker()).isSameAs(second);

    store(second, started.command().getJob(), "segment0.m4s");

    try (var request = playback.startRequest(started, "segment0.m4s")) {
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }
  }

  @Test
  @DisplayName(
      "Should stop the job attempt that the preferred worker did not answer when another worker"
          + " starts the encode at the deadline")
  void shouldStopTheUnansweredJobAttemptWhenAnotherWorkerStartsTheEncodeAtTheDeadline()
      throws Exception {
    var preferred = playback.connectHardwareWorkerChoosingPauses(1);
    var second = playback.connectWorkerChoosingPauses(1);
    var starts = new StartedJobAttempts(preferred, second);
    playback.watching480p();
    playback.watching480p();
    starts.next();
    var other = starts.next();

    try (var start = viewers.waitingStart()) {
      var unanswered = starts.next();
      playback.clock().advance(LONGEST_WAIT);
      second.reportStopped(other.jobAttemptId());
      playback.wake(unanswered);

      accepted(start.await(BOUND));
      assertThat(unanswered.worker()).isSameAs(preferred);
      assertThat(starts.next().worker()).isSameAs(second);
      assertThat(starts.stopped()).containsExactly(unanswered.jobAttemptId());
    }
  }

  // The other viewer comes after the server chose the worker, and before it dispatches the start.
  @Test
  @DisplayName(
      "Should ask no other worker when the viewer closes the playback session after another viewer"
          + " took the chosen worker's last place")
  void shouldAskNoOtherWorkerWhenTheViewerClosesThePlaybackSessionAfterItsPlaceWasTaken()
      throws Exception {
    playback.connectWorkerWithoutSupport(1);
    var free = new AtomicReference<ReportingWorker>();
    var steered = playback.transcodeExecutor();
    steered.afterTheNextChoiceOfAnEncoder(() -> {
      playback.watching480p();
      steered.beforeTheNextLookForEncoders(() -> {
        viewers.closeTheLastStarted();
        free.set(playback.connectWorkerWithoutSupport(1));
      });
    });

    try (var start = viewers.start()) {
      assertThat(rejectionOf(start.await(BOUND))).isInstanceOf(TranscodeCapacityUnavailable.class);
      assertThat(startedJobs(free.get())).isEmpty();
    }
  }

  @Test
  @DisplayName("Should end the start when the server shuts down")
  void shouldEndTheStartWhenTheServerShutsDown() {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    playback.watching480p();
    starts.next();

    try (var start = viewers.waitingStart()) {
      var asked = starts.next();
      viewers.shutDown();

      assertThatThrownBy(() -> start.await(BOUND))
          .isInstanceOf(PlaybackSessionClosedException.class);
      assertThat(starts.stopped()).containsExactly(asked.jobAttemptId());
      assertThat(playback.knows(asked)).isFalse();
    }
  }

  // The server wakes every waiting call before it closes the playback sessions.
  @Test
  @DisplayName("Should end the start when the shutdown wakes it before the playback session closes")
  void shouldEndTheStartWhenTheShutdownWakesItBeforeThePlaybackSessionCloses() {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    playback.watching480p();
    starts.next();

    try (var start = viewers.waitingStart()) {
      var asked = starts.next();
      playback.wakeEveryCallForShutdown();

      assertThatThrownBy(() -> start.await(BOUND)).isInstanceOf(TranscodeException.class);
      assertThat(starts.stopped()).containsExactly(asked.jobAttemptId());
      assertThat(playback.knows(asked)).isFalse();
    }
  }

  @Test
  @DisplayName("Should stop the job attempt when the waiting start is interrupted")
  void shouldStopTheJobAttemptWhenTheWaitingStartIsInterrupted() {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    playback.watching480p();
    starts.next();

    try (var start = viewers.waitingStart()) {
      var asked = starts.next();
      start.interrupt();

      assertThatThrownBy(() -> start.await(BOUND)).isInstanceOf(TranscodeException.class);
      assertThat(starts.stopped()).containsExactly(asked.jobAttemptId());
      assertThat(playback.knows(asked)).isFalse();
    }
  }

  @Test
  @DisplayName("Should start playback when the worker answers just before the start begins to wait")
  void shouldStartPlaybackWhenTheWorkerAnswersJustBeforeTheStartBeginsToWait() throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    playback.watching480p();
    starts.next();
    Runnable answer = () -> starts.nextIfPresent().ifPresent(Started::reportStarted);
    var answeredEarly =
        steering(playback.wakes())
            .beforeEachTake(answer)
            .waiting((wake, _, timeout) -> {
              answer.run();
              return wake.await(timeout);
            })
            .build();

    try (var start = new NewViewers(playback, answeredEarly).start()) {
      assertThat(start.await(BOUND)).isInstanceOf(Outcome.Accepted.class);
    }
  }

  @Test
  @DisplayName(
      "Should keep the new stream session from going idle when the wait outlasts the session"
          + " timeout")
  void shouldKeepTheNewStreamSessionFromGoingIdleWhenTheWaitOutlastsTheSessionTimeout()
      throws Exception {
    var shortTimeout =
        new FakeWorkerPlayback(
            StreamingProperties.builder().sessionTimeout(Duration.ofSeconds(2)).build());
    shortTimeout.connectWorkerChoosingPauses(1);
    shortTimeout.watching480p();
    // The real clock gives a new stream session its first access, which must not be the latest one.
    shortTimeout.clock().advance(Duration.ofDays(36_500));
    var foundIdle = new ArrayList<Boolean>();
    var sweptAfterEachWait =
        steering(shortTimeout.wakes())
            .waiting((_, registration, timeout) -> {
              shortTimeout.clock().advance(timeout);
              foundIdle.add(shortTimeout.suspendIfIdle(registration));
              return false;
            })
            .build();

    try (var start = new NewViewers(shortTimeout, sweptAfterEachWait).start()) {
      assertThat(rejectionOf(start.await(BOUND))).isInstanceOf(TranscodeCapacityUnavailable.class);
      assertThat(foundIdle).isNotEmpty().containsOnly(false);
    }
  }

  @Test
  @DisplayName("Should deliver another viewer's media segment when a start waits for room")
  void shouldDeliverAnotherViewersMediaSegmentWhenAStartWaitsForRoom() throws Exception {
    var worker = playback.connectWorkerChoosingPauses(1);
    var other = playback.playing480p(worker);
    var otherJob = startedJobs(worker).getLast();

    try (var start = viewers.waitingStart();
        var request = playback.requesting(other, "480p/segment1.m4s")) {
      store(worker, otherJob, "segment1.m4s");

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(start.isDone()).isFalse();
    }
  }

  @Test
  @DisplayName("Should start playback without a wait when a worker reports a free place")
  void shouldStartPlaybackWithoutAWaitWhenAWorkerReportsAFreePlace() throws Exception {
    var starts =
        new StartedJobAttempts(
            playback.connectWorkerChoosingPauses(1), playback.connectWorkerChoosingPauses(1));
    playback.watching480p();
    starts.next();

    viewers.startOnAFreePlace();

    assertThat(starts.next().preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_NEVER);
  }

  @Test
  @DisplayName(
      "Should answer with the capacity error without a start when no full worker makes room")
  void shouldAnswerWithTheCapacityErrorWithoutAStartWhenNoFullWorkerMakesRoom() throws Exception {
    var worker = playback.connectWorkerWithoutSupport(1);
    playback.watching480p();

    try (var start = viewers.start()) {
      assertThat(rejectionOf(start.await(BOUND))).isInstanceOf(TranscodeCapacityUnavailable.class);
      assertThat(startedJobs(worker)).hasSize(1);
      assertThat(viewers.capacityRefusals()).isEqualTo(1);
    }
  }

  @Test
  @DisplayName(
      "Should answer with the capacity error and keep another viewer's left variant when the full"
          + " worker has no support")
  void shouldAnswerWithTheCapacityErrorAndKeepAnotherViewersLeftVariantWhenTheWorkerHasNoSupport()
      throws Exception {
    var worker = playback.connectWorkerWithoutSupport(2);
    var other = playback.playing480p(worker);

    try (var _ = playback.requesting(other, "1080p/segment1.m4s");
        var start = viewers.start()) {
      assertThat(rejectionOf(start.await(BOUND))).isInstanceOf(TranscodeCapacityUnavailable.class);

      assertThat(startedJobs(worker)).hasSize(2);
      assertThat(stoppedJobAttempts(worker)).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "Should answer with the capacity error 16 s after the first refusal and keep every other"
          + " viewer's variants when every worker is full")
  void shouldAnswerWithTheCapacityErrorAndKeepEveryOtherViewersVariantsWhenEveryWorkerIsFull()
      throws Exception {
    var withoutSupport = playback.connectWorkerWithoutSupport(2);
    var other = playback.playing480p(withoutSupport);
    try (var _ = playback.requesting(other, "1080p/segment1.m4s")) {
      var starts = new StartedJobAttempts(withoutSupport, playback.connectWorkerChoosingPauses(1));
      playback.watching480p();
      starts.next();

      try (var start = viewers.waitingStart()) {
        var asked = starts.next();
        playback.clock().advance(LONGEST_WAIT.minusMillis(1));
        playback.wake(asked);
        viewers.awaitNextWait();
        playback.clock().advance(Duration.ofMillis(1));
        playback.wake(asked);

        assertThat(rejectionOf(start.await(BOUND)))
            .isInstanceOf(TranscodeCapacityUnavailable.class);
        assertThat(starts.stopped()).containsExactly(asked.jobAttemptId());
      }
    }
  }

  @Test
  @DisplayName("Should ask only the worker with support when another full worker has none")
  void shouldAskOnlyTheWorkerWithSupportWhenAnotherFullWorkerHasNone() throws Exception {
    var withSupport = playback.connectWorkerChoosingPauses(1);
    var starts = new StartedJobAttempts(playback.connectWorkerWithoutSupport(1), withSupport);
    playback.watching480p();
    playback.watching480p();
    starts.next();
    starts.next();

    try (var start = viewers.waitingStart()) {
      var asked = starts.next();
      assertThat(asked.worker()).isSameAs(withSupport);
      asked.reportStarted();

      accepted(start.await(BOUND));
    }
  }

  @Test
  @DisplayName("Should ask a worker with another encoder when the preferred one makes no room")
  void shouldAskAWorkerWithAnotherEncoderWhenThePreferredOneMakesNoRoom() throws Exception {
    var hardware = playback.connectHardwareWorkerChoosingPauses(1);
    var software = playback.connectWorkerChoosingPauses(1);
    var starts = new StartedJobAttempts(hardware, software);
    viewers.startOnAFreePlace();
    playback.watching480p();
    starts.next();
    starts.next();

    try (var start = viewers.waitingStart()) {
      var preferred = starts.next();
      preferred.refuse();
      var other = starts.next();
      other.reportStarted();

      accepted(start.await(BOUND));
      assertThat(preferred.worker()).isSameAs(hardware);
      assertThat(other.worker()).isSameAs(software);
      assertThat(other.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_LEFT_VARIANT);
      assertThat(viewers.capacityRefusals()).isZero();
    }
  }

  @Test
  @DisplayName("Should keep the first deadline when the server asks a worker with another encoder")
  void shouldKeepTheFirstDeadlineWhenTheServerAsksAWorkerWithAnotherEncoder() throws Exception {
    var starts =
        new StartedJobAttempts(
            playback.connectHardwareWorkerChoosingPauses(1),
            playback.connectWorkerChoosingPauses(1));
    viewers.startOnAFreePlace();
    playback.watching480p();
    starts.next();
    starts.next();

    try (var start = viewers.waitingStart()) {
      var preferred = starts.next();
      playback.clock().advance(LONGEST_WAIT.minusSeconds(1));
      preferred.refuse();
      var other = starts.next();
      playback.clock().advance(Duration.ofSeconds(1));
      playback.wake(other);

      assertThat(rejectionOf(start.await(BOUND))).isInstanceOf(TranscodeCapacityUnavailable.class);
      assertThat(starts.stopped()).containsExactly(other.jobAttemptId());
      assertThat(viewers.capacityRefusals()).isEqualTo(1);
    }
  }
}
