package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.startedJobs;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.store;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.remote.StartedJobAttempts.Started;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Job Attempt Stopped to Make Room Tests")
class StoppedToMakeRoomTest {

  private final FakeWorkerPlayback playback = new FakeWorkerPlayback();
  private final ReportingWorker worker = playback.connectDescribedWorker(2);
  private final StartedJobAttempts starts = new StartedJobAttempts(worker);

  @Test
  @DisplayName(
      "Should deliver the new variant when the worker stopped the left variant to make room")
  void shouldDeliverTheNewVariantWhenTheWorkerStoppedTheLeftVariantToMakeRoom() throws Exception {
    var session = playback.playing480p(worker);
    var left = startedJobs(worker).getLast();

    try (var switching = playback.requesting(session, "1080p/segment1.m4s")) {
      worker.reportStoppedToMakeRoom(left.getJobAttemptId());
      store(worker, startedJobs(worker).getLast(), "segment1.m4s");

      assertThat(switching.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(startedJobs(worker, "480p")).containsExactly(left);
    }
  }

  // The server's own stop of a left variant ends that request at once too.
  @Test
  @DisplayName(
      "Should end the left variant's held request without another start when the worker stopped the"
          + " variant to make room")
  void shouldEndTheLeftVariantsHeldRequestWithoutAnotherStartWhenTheVariantMadeRoom()
      throws Exception {
    var session = playback.playing480p(worker);
    var left = next("480p");
    try (var held = playback.requesting(session, "480p/segment1.m4s");
        var switching = playback.requesting(session, "1080p/segment1.m4s")) {
      var requested = next("1080p");

      worker.reportStoppedToMakeRoom(left.jobAttemptId());

      assertThat(held.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      requested.store("segment1.m4s");
      assertThat(switching.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(starts.notHandedOutIds()).isEmpty();
    }
  }

  // The report can come after the request's first look for it, and until its job attempt stops.
  @ParameterizedTest(name = "after look {0} for the stop")
  @ValueSource(ints = {1, 2})
  @DisplayName(
      "Should end the left variant's stalled request without another start when the worker makes"
          + " room while the request looks for a worker")
  void shouldEndTheStalledRequestWithoutAnotherStartWhenTheVariantMakesRoomDuringItsRecovery(
      int looks) throws Exception {
    var session = playback.playing480p(worker);
    var left = next("480p");
    try (var stalled = playback.requesting(session, "480p/segment1.m4s");
        var switching = playback.requesting(session, "1080p/segment1.m4s")) {
      var requested = next("1080p");
      requested.reportStarted();
      playback.clock().advance(Duration.ofSeconds(11));
      playback
          .transcodeExecutor()
          .afterLookingForAStopToMakeRoom(
              looks, () -> worker.reportStoppedToMakeRoom(left.jobAttemptId()));

      playback.wake(session, "480p");

      assertThat(stalled.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      requested.store("segment1.m4s");
      assertThat(switching.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(starts.notHandedOutIds()).isEmpty();
    }
  }

  @Test
  @DisplayName("Should forget the stop to make room when the player has switched")
  void shouldForgetTheStopToMakeRoomWhenThePlayerHasSwitched() throws Exception {
    var session = playback.playing480p(worker);
    var left = next("480p");
    try (var switching = playback.requesting(session, "1080p/segment1.m4s")) {
      worker.reportStoppedToMakeRoom(left.jobAttemptId());
      next("1080p").store("segment1.m4s");
      assertThat(switching.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }

    assertThat(playback.takeStopToMakeRoom(session, left)).isEmpty();
  }

  // One worker gives a variant one recovery: the job attempt that fails and one replacement.
  @Test
  @DisplayName(
      "Should keep every recovery of the left variant when the player returns to it after the"
          + " worker stopped it to make room")
  void shouldKeepEveryRecoveryWhenThePlayerReturnsToTheLeftVariantThatMadeRoom() throws Exception {
    var session = playback.playing480p(worker);
    var left = next("480p");
    try (var _ = playback.requesting(session, "1080p/segment1.m4s")) {
      next("1080p");
      worker.reportStoppedToMakeRoom(left.jobAttemptId());

      try (var returning = playback.requesting(session, "480p/segment1.m4s")) {
        next("480p").fail(JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
        next("480p").fail(JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);

        assertThat(returning.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
        assertThat(starts.notHandedOutIds()).isEmpty();
      }
    }
  }

  @Test
  @DisplayName(
      "Should start the variant again and deliver the late media segment when the worker made room"
          + " while the server stored that segment")
  void shouldStartAgainAndDeliverTheLateSegmentWhenTheWorkerMadeRoomWhileTheServerStoredIt()
      throws Exception {
    var session = playback.playing480p(worker);
    var left = next("480p");
    try (var upload = playback.startStoring(left, "segment1.m4s");
        var _ = playback.requesting(session, "1080p/segment1.m4s")) {
      next("1080p");
      worker.reportStoppedToMakeRoom(left.jobAttemptId());

      try (var returning = playback.requesting(session, "480p/segment1.m4s")) {
        next("480p");
        assertThat(upload.isDone()).as("the store has answered").isFalse();
        playback.finishStoring();

        assertThat(returning.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
        assertThat(upload.await(BOUND).isOk()).isTrue();
      }
    }

    assertThat(playback.takeStopToMakeRoom(session, left)).isEmpty();
  }

  // The worker chose the left variant before it learned that the player had returned to it.
  @Test
  @DisplayName(
      "Should start the variant again with every recovery when the worker stopped it to make room"
          + " after the player returned to it")
  void shouldStartAgainWithEveryRecoveryWhenTheVariantThatMadeRoomIsRequestedAgain()
      throws Exception {
    var session = playback.playing480p(worker);
    var left = next("480p");
    try (var _ = playback.requesting(session, "1080p/segment1.m4s");
        var returning = playback.requesting(session, "480p/segment1.m4s")) {
      next("1080p");

      worker.reportStoppedToMakeRoom(left.jobAttemptId());
      next("480p").fail(JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
      next("480p").fail(JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);

      assertThat(returning.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(starts.notHandedOutIds()).isEmpty();
    }
  }

  // The replacement attempt that made room is the one recovery that its worker gives, until its
  // stop
  // gives that recovery back.
  @Test
  @DisplayName(
      "Should start the variant again with every recovery when its replacement attempt made room"
          + " after the player returned to it")
  void shouldStartAgainWithEveryRecoveryWhenTheReplacementAttemptMadeRoomAfterTheReturn()
      throws Exception {
    var session = playback.playing480p(worker);
    var first = next("480p");
    try (var _ = playback.requesting(session, "480p/segment1.m4s")) {
      first.fail(JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
      var left = next("480p");
      try (var _ = playback.requesting(session, "1080p/segment1.m4s");
          var returning = playback.requesting(session, "480p/segment1.m4s")) {
        next("1080p");

        worker.reportStoppedToMakeRoom(left.jobAttemptId());
        next("480p").fail(JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
        next("480p").fail(JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);

        assertThat(returning.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
        assertThat(starts.notHandedOutIds()).isEmpty();
      }
    }
  }

  private Started next(String variantLabel) {
    var next = starts.next();
    assertThat(next.variantLabel()).isEqualTo(variantLabel);
    return next;
  }
}
