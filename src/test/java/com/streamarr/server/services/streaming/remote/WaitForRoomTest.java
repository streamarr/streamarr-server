package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.waiting;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.remote.StartedJobAttempts.Started;
import com.streamarr.server.support.BoundedTask;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Workers without support, which can be full with the encodes of another server instance. */
@Tag("UnitTest")
@DisplayName("Wait for Room Tests")
class WaitForRoomTest {

  // The stall threshold plus one target segment duration.
  private static final Duration LONGEST_WAIT = Duration.ofSeconds(16);

  private final FakeWorkerPlayback playback = new FakeWorkerPlayback();
  private final StartedJobAttempts starts =
      new StartedJobAttempts(
          playback.connectWorkerUsingPauseLists(1),
          playback.connectWorkerUsingPauseLists(1),
          playback.connectWorkerUsingPauseLists(1));

  @Test
  @DisplayName(
      "Should end the request 16 s after the first refusal when a later start gets no answer")
  void shouldEndTheRequestAfterTheLongestWaitWhenALaterStartGetsNoAnswer() throws Exception {
    var session = playback.watching480p();
    try (var request = playback.requesting(session, "480p/segment0.m4s")) {
      starts.next().refuse();
      var second = starts.next();
      playback.clock().advance(LONGEST_WAIT.minusSeconds(1));
      second.refuse();
      var unanswered = starts.next();

      playback.clock().advance(Duration.ofSeconds(1));
      playback.wake(session);

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(starts.stopped()).containsExactly(unanswered.jobAttemptId());
    }
  }

  @Test
  @DisplayName(
      "Should wait for the first segment beyond 16 s when a worker started the job attempt in"
          + " time")
  void shouldWaitForTheFirstSegmentWhenAWorkerStartedTheJobAttemptInTime() throws Exception {
    var session = playback.watching480p();
    try (var request = playback.requesting(session, "480p/segment0.m4s")) {
      starts.next().refuse();
      var second = starts.next();
      playback.clock().advance(LONGEST_WAIT.minusSeconds(1));
      second.refuse();
      var started = starts.next();
      started.reportStarted();

      playback.clock().advance(Duration.ofSeconds(1));
      playback.lookAgain(session, request);
      started.store("segment0.m4s");

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }
  }

  // The report can wait for the session mutex while a request already looks at the variant.
  @Test
  @DisplayName(
      "Should wait for the first segment beyond 16 s when the server still handles the start that a"
          + " worker confirmed in time")
  void shouldWaitForTheFirstSegmentWhenTheServerStillHandlesTheConfirmedStart() throws Exception {
    var session = playback.watching480p();
    try (var request = playback.requesting(session, "480p/segment0.m4s")) {
      starts.next().refuse();
      var second = starts.next();
      playback.clock().advance(LONGEST_WAIT.minusSeconds(1));
      second.refuse();
      var confirmed = starts.next();
      // The server notes the time of the start after it has sent the command.
      waiting(request);
      playback.clock().advance(Duration.ofMillis(999));
      playback.beforeTheNextConfirmedStartIsHandled(() -> {
        playback.clock().advance(Duration.ofMillis(1));
        playback.lookAgain(session, request);
      });

      confirmed.store("segment0.m4s");

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(starts.stopped()).isEmpty();
    }
  }

  // The stored segment is no output of the start that waits, so it does not show that it has room.
  @Test
  @DisplayName(
      "Should end the request 16 s after the first refusal when a media segment of an earlier job"
          + " attempt is stored during the wait")
  void shouldEndTheRequestAfterTheLongestWaitWhenAnEarlierJobAttemptsSegmentIsStoredLate()
      throws Exception {
    var session = playback.watching480p();
    var earlier = starts.next();
    try (var upload = playback.startStoring(earlier, "segment0.m4s");
        var answered = playback.requesting(session, "480p/segment0.m4s")) {
      earlier.fail(JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
      starts.next().refuse();
      var unanswered = starts.next();
      try (var request = playback.requesting(session, "480p/segment1.m4s")) {
        playback.clock().advance(Duration.ofSeconds(1));
        playback.finishStoring();
        assertThat(upload.await(BOUND).isOk()).isTrue();
        assertThat(answered.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);

        playback.clock().advance(LONGEST_WAIT.minusSeconds(1));
        playback.wake(session);

        assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
        assertThat(starts.stopped()).containsExactly(unanswered.jobAttemptId());
      }
    }
  }

  // The job attempt has started and ended again before the request looks at its variant.
  @Test
  @DisplayName(
      "Should wait for a replacement attempt beyond 16 s when a worker had confirmed the start that"
          + " failed")
  void shouldWaitForAReplacementAttemptWhenAWorkerHadConfirmedTheStartThatFailed()
      throws Exception {
    var session = playback.watching480p();
    try (var request = playback.requesting(session, "480p/segment0.m4s")) {
      starts.next().refuse();
      var confirmed = starts.next();
      playback.clock().advance(LONGEST_WAIT.minusSeconds(2));
      confirmed.reportStarted();
      playback.clock().advance(Duration.ofSeconds(1));
      confirmed.fail(JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
      var replacement = starts.next();

      playback.clock().advance(Duration.ofSeconds(1));
      playback.lookAgain(session, request);
      replacement.store("segment0.m4s");

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }
  }

  // A seek replaces the job attempt while its worker's report waits for the session mutex.
  @Test
  @DisplayName(
      "Should end the request 16 s after the first refusal when the start of a replaced job attempt"
          + " is confirmed during the wait")
  void shouldEndTheRequestAfterTheLongestWaitWhenTheStartOfAReplacedJobAttemptIsConfirmed()
      throws Exception {
    var session = playback.watching480p();
    var replaced = starts.next();
    var seeks = new ArrayList<BoundedTask<SegmentDelivery>>();
    var third = new AtomicReference<Started>();
    playback.beforeTheNextConfirmedStartIsHandled(() -> {
      seeks.add(playback.requesting(session, "480p/segment100.m4s"));
      starts.next().refuse();
      third.set(starts.next());
    });

    replaced.reportStarted();

    try (var seek = seeks.getFirst()) {
      playback.clock().advance(LONGEST_WAIT.minusSeconds(1));
      third.get().refuse();
      var unanswered = starts.next();
      playback.clock().advance(Duration.ofSeconds(1));
      playback.wake(session);

      assertThat(seek.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(starts.stopped())
          .containsExactlyInAnyOrder(replaced.jobAttemptId(), unanswered.jobAttemptId());
    }
  }

  @Test
  @DisplayName("Should end every request that waited when the wait for room has passed")
  void shouldEndEveryRequestThatWaitedWhenTheWaitForRoomHasPassed() throws Exception {
    var session = playback.watching480p();
    try (var first = playback.requesting(session, "480p/init.mp4");
        var second = playback.requesting(session, "480p/segment0.m4s")) {
      starts.next().refuse();
      starts.next();

      playback.clock().advance(LONGEST_WAIT);
      playback.wake(session);

      assertThat(first.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(second.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(starts.notHandedOutIds()).isEmpty();
    }
  }

  @Test
  @DisplayName("Should start again for a later request when the wait of an earlier one has passed")
  void shouldStartAgainForALaterRequestWhenTheWaitOfAnEarlierOneHasPassed() throws Exception {
    var session = playback.watching480p();
    try (var earlier = playback.requesting(session, "480p/segment0.m4s")) {
      starts.next().refuse();
      starts.next();
      playback.clock().advance(LONGEST_WAIT);
      playback.wake(session);
      earlier.await(BOUND);
    }

    try (var later = playback.requesting(session, "480p/segment0.m4s")) {
      starts.next().store("segment0.m4s");

      assertThat(later.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }
  }
}
