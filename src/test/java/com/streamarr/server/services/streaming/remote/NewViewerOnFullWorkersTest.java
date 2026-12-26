package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.startedJobs;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.stoppedJobAttempts;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.store;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.exceptions.PlaybackSessionClosedException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection.TranscodeCapacityUnavailable;
import com.streamarr.server.services.streaming.VariantWakes;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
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
    var starts = new StartedJobAttempts(playback.connectDescribedWorker(1));
    playback.watching480p();
    starts.next();

    try (var start = viewers.waitingStart()) {
      var asked = starts.next();
      assertThat(asked.mayStopALeftVariant()).isTrue();
      asked.reportStarted();

      var started = accepted(start.await(BOUND));
      assertThat(started.currentFormatAttempt().streamSessionId())
          .isEqualTo(asked.streamSessionId());
      assertThat(viewers.capacityRefusals()).isZero();
    }
  }

  @Test
  @DisplayName("Should answer with the capacity error at once when every full worker refuses")
  void shouldAnswerWithTheCapacityErrorAtOnceWhenEveryFullWorkerRefuses() throws Exception {
    var starts =
        new StartedJobAttempts(
            playback.connectDescribedWorker(1), playback.connectDescribedWorker(1));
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
    var starts = new StartedJobAttempts(playback.connectDescribedWorker(1));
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
      "Should answer with the capacity error when the only worker fails the job attempt during the"
          + " wait")
  void shouldAnswerWithTheCapacityErrorWhenTheOnlyWorkerFailsTheJobAttemptDuringTheWait()
      throws Exception {
    var starts = new StartedJobAttempts(playback.connectDescribedWorker(1));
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
    var starts = new StartedJobAttempts(playback.connectDescribedWorker(1));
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
    var worker = playback.connectDescribedWorker(1);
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
    var worker = playback.connectDescribedWorker(1);
    playback.watching480p();
    VariantWakes disconnecting =
        (registration, variantLabel) -> {
          worker.disconnect();
          return playback.wakes().nextWake(registration, variantLabel);
        };

    try (var start = new NewViewers(playback, disconnecting).start()) {
      assertThat(rejectionOf(start.await(BOUND))).isInstanceOf(TranscodeCapacityUnavailable.class);
      assertThat(startedJobs(worker)).hasSize(1);
    }
  }

  @Test
  @DisplayName("Should end the start when the viewer closes the playback session")
  void shouldEndTheStartWhenTheViewerClosesThePlaybackSession() {
    var starts = new StartedJobAttempts(playback.connectDescribedWorker(1));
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
  @DisplayName("Should end the start when the server shuts down")
  void shouldEndTheStartWhenTheServerShutsDown() {
    var starts = new StartedJobAttempts(playback.connectDescribedWorker(1));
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

  @Test
  @DisplayName("Should stop the job attempt when the waiting start is interrupted")
  void shouldStopTheJobAttemptWhenTheWaitingStartIsInterrupted() {
    var starts = new StartedJobAttempts(playback.connectDescribedWorker(1));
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
    var starts = new StartedJobAttempts(playback.connectDescribedWorker(1));
    playback.watching480p();
    starts.next();
    var answeredEarly =
        new NewViewers(playback, new AnswerBeforeEachStep(playback.wakes(), starts));

    try (var start = answeredEarly.start()) {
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
    shortTimeout.connectDescribedWorker(1);
    shortTimeout.watching480p();
    // The real clock gives a new stream session its first access, which must not be the latest one.
    shortTimeout.clock().advance(Duration.ofDays(36_500));
    var sweeps = new SweepAfterEachWait(shortTimeout, new ArrayList<>());

    try (var start = new NewViewers(shortTimeout, sweeps).start()) {
      assertThat(rejectionOf(start.await(BOUND))).isInstanceOf(TranscodeCapacityUnavailable.class);
      assertThat(sweeps.foundIdle()).isNotEmpty().containsOnly(false);
    }
  }

  @Test
  @DisplayName("Should deliver another viewer's media segment when a start waits for room")
  void shouldDeliverAnotherViewersMediaSegmentWhenAStartWaitsForRoom() throws Exception {
    var worker = playback.connectDescribedWorker(1);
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
            playback.connectDescribedWorker(1), playback.connectDescribedWorker(1));
    playback.watching480p();
    starts.next();

    viewers.startOnAFreePlace();

    assertThat(starts.next().mayStopALeftVariant()).isFalse();
  }

  @Test
  @DisplayName(
      "Should answer with the capacity error without a start when no full worker makes room")
  void shouldAnswerWithTheCapacityErrorWithoutAStartWhenNoFullWorkerMakesRoom() throws Exception {
    var worker = playback.connectUndescribedWorker(1);
    playback.watching480p();

    try (var start = viewers.start()) {
      assertThat(rejectionOf(start.await(BOUND))).isInstanceOf(TranscodeCapacityUnavailable.class);
      assertThat(startedJobs(worker)).hasSize(1);
      assertThat(viewers.capacityRefusals()).isEqualTo(1);
    }
  }

  @Test
  @DisplayName("Should stop another viewer's left variant when the full worker has no support")
  void shouldStopAnotherViewersLeftVariantWhenTheFullWorkerHasNoSupport() throws Exception {
    var worker = playback.connectUndescribedWorker(2);
    var other = playback.playing480p(worker);
    var left = startedJobs(worker).getLast();

    try (var _ = playback.requesting(other, "1080p/segment1.m4s");
        var start = viewers.start()) {
      accepted(start.await(BOUND));

      assertThat(stoppedJobAttempts(worker)).containsExactly(left.getJobAttemptId());
    }
  }

  @Test
  @DisplayName("Should ask only the worker with support when another full worker has none")
  void shouldAskOnlyTheWorkerWithSupportWhenAnotherFullWorkerHasNone() throws Exception {
    var withSupport = playback.connectDescribedWorker(1);
    var starts = new StartedJobAttempts(playback.connectUndescribedWorker(1), withSupport);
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
    var hardware = playback.connectDescribedHardwareWorker(1);
    var software = playback.connectDescribedWorker(1);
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
      assertThat(other.mayStopALeftVariant()).isTrue();
      assertThat(viewers.capacityRefusals()).isZero();
    }
  }

  @Test
  @DisplayName("Should keep the first deadline when the server asks a worker with another encoder")
  void shouldKeepTheFirstDeadlineWhenTheServerAsksAWorkerWithAnotherEncoder() throws Exception {
    var starts =
        new StartedJobAttempts(
            playback.connectDescribedHardwareWorker(1), playback.connectDescribedWorker(1));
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

  /** The worker answers a start command before the start takes a wake, or else before it waits. */
  private record AnswerBeforeEachStep(VariantWakes wakes, StartedJobAttempts starts)
      implements VariantWakes {

    @Override
    public Wake nextWake(StreamSessionRegistration registration, String variantLabel) {
      answer();
      var wake = wakes.nextWake(registration, variantLabel);
      return new Wake() {
        @Override
        public boolean await(Duration timeout) throws InterruptedException {
          answer();
          return wake.await(timeout);
        }

        @Override
        public void close() {
          wake.close();
        }
      };
    }

    private void answer() {
      starts.nextIfPresent().ifPresent(StartedJobAttempts.Started::reportStarted);
    }
  }

  /** Each wait passes on the test's clock, without a wake, and the regular sweep follows it. */
  private record SweepAfterEachWait(FakeWorkerPlayback playback, List<Boolean> foundIdle)
      implements VariantWakes {

    @Override
    public Wake nextWake(StreamSessionRegistration registration, String variantLabel) {
      return new Wake() {
        @Override
        public boolean await(Duration timeout) {
          playback.clock().advance(timeout);
          foundIdle.add(playback.suspendIfIdle(registration));
          return false;
        }

        @Override
        public void close() {
          // It holds nothing.
        }
      };
    }
  }
}
