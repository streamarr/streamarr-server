package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.waiting;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.remote.StartedJobAttempts.Started;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.DescribeJobAttemptCommand;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptDescription;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Job Attempt Stopped to Make Room Tests")
class StoppedToMakeRoomTest {

  private static final Duration PAST_EVERY_STALL_LIMIT = Duration.ofSeconds(23);

  private final FakeWorkerPlayback playback = new FakeWorkerPlayback();
  private final ReportingWorker worker = playback.connectDescribedWorker(2);
  private final StartedJobAttempts starts = new StartedJobAttempts(worker);

  @Test
  @DisplayName(
      "Should deliver the new variant when the worker stopped the left variant to make room")
  void shouldDeliverTheNewVariantWhenTheWorkerStoppedTheLeftVariantToMakeRoom() throws Exception {
    var session = playback.playing480p(worker);
    var left = next("480p");

    try (var switching = playback.requesting(session, "1080p/segment1.m4s")) {
      var requested = nextConfirmed("1080p");
      stopToMakeRoom(left);
      requested.store("segment1.m4s");

      assertThat(switching.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(starts.notHandedOutIds()).isEmpty();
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
      var requested = nextConfirmed("1080p");

      stopToMakeRoom(left);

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
      var requested = nextConfirmed("1080p");
      playback.clock().advance(Duration.ofSeconds(11));
      playback
          .transcodeExecutor()
          .afterLookingForAStopToMakeRoom(looks, () -> stopToMakeRoom(left));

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
      var requested = nextConfirmed("1080p");
      stopToMakeRoom(left);
      requested.store("segment1.m4s");
      assertThat(switching.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }

    assertThat(playback.takeStopToMakeRoom(session, left)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep every recovery of the left variant when the player returns to it after the"
          + " worker stopped it to make room")
  void shouldKeepEveryRecoveryWhenThePlayerReturnsToTheLeftVariantThatMadeRoom() throws Exception {
    var session = playback.playing480p(worker);
    var left = next("480p");
    switchTo1080p(session);
    stopToMakeRoom(left);

    try (var returning = playback.requesting(session, "480p/segment1.m4s")) {
      assertThatEveryRecoveryIsLeft(returning);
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
      nextConfirmed("1080p");
      stopToMakeRoom(left);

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
    switchTo1080p(session);
    try (var returning = playback.requesting(session, "480p/segment1.m4s")) {
      stopToMakeRoom(left);

      assertThatEveryRecoveryIsLeft(returning);
    }
  }

  // The replacement attempt is the one recovery that its worker gives. Its stop gives it back.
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
      switchTo1080p(session);
      try (var returning = playback.requesting(session, "480p/segment1.m4s")) {
        stopToMakeRoom(left);

        assertThatEveryRecoveryIsLeft(returning);
      }
    }
  }

  @Test
  @DisplayName(
      "Should start the variant again with every recovery when its stalled job attempt made room"
          + " while the request of a player that returned looks for a worker")
  void shouldStartAgainWithEveryRecoveryWhenTheStalledVariantMakesRoomDuringItsRecovery()
      throws Exception {
    var session = playback.playing480p(worker);
    var left = next("480p");
    switchTo1080p(session);
    try (var returning = playback.requesting(session, "480p/segment1.m4s")) {
      playback.clock().advance(PAST_EVERY_STALL_LIMIT);
      playback.transcodeExecutor().afterLookingForAStopToMakeRoom(1, () -> stopToMakeRoom(left));

      playback.wake(session, "480p");

      assertThatEveryRecoveryIsLeft(returning);
    }
  }

  @Test
  @DisplayName(
      "Should start the variant again with every recovery when its last job attempt made room while"
          + " the request of a player that returned looks for a worker")
  void shouldStartAgainWithEveryRecoveryWhenTheLastJobAttemptMakesRoomDuringItsRecovery()
      throws Exception {
    var session = playback.playing480p(worker);
    var left = lastJobAttemptOf480p(session);
    switchTo1080p(session);
    try (var returning = playback.requesting(session, "480p/segment1.m4s")) {
      playback.clock().advance(PAST_EVERY_STALL_LIMIT);
      playback.transcodeExecutor().afterLookingForAStopToMakeRoom(1, () -> stopToMakeRoom(left));

      playback.wake(session, "480p");

      assertThatEveryRecoveryIsLeft(returning);
    }
  }

  @Test
  @DisplayName(
      "Should start the left variant with every recovery when the player returns after its last job"
          + " attempt made room while its stalled request looked for a worker")
  void shouldStartWithEveryRecoveryWhenThePlayerReturnsAfterTheLastJobAttemptMadeRoom()
      throws Exception {
    var session = playback.playing480p(worker);
    var left = lastJobAttemptOf480p(session);
    try (var stalled = playback.requesting(session, "480p/segment1.m4s")) {
      switchTo1080p(session);
      playback.clock().advance(PAST_EVERY_STALL_LIMIT);
      playback.transcodeExecutor().afterLookingForAStopToMakeRoom(2, () -> stopToMakeRoom(left));

      playback.wake(session, "480p");

      assertThat(stalled.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    }

    try (var returning = playback.requesting(session, "480p/segment1.m4s")) {
      assertThatEveryRecoveryIsLeft(returning);
    }
  }

  /** The replacement attempt that uses up the recovery which the only worker gives 480p. */
  private Started lastJobAttemptOf480p(StreamSession session) {
    var first = next("480p");
    try (var request = playback.requesting(session, "480p/segment1.m4s")) {
      first.fail(JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
      var last = nextConfirmed("480p");
      waiting(request);
      return last;
    }
  }

  /** Returns once 1080p runs. The player gives up its request, as one that switches again does. */
  private void switchTo1080p(StreamSession session) {
    try (var _ = playback.requesting(session, "1080p/segment1.m4s")) {
      nextConfirmed("1080p");
    }
  }

  // One worker gives a variant one recovery: the job attempt that fails and one replacement.
  private void assertThatEveryRecoveryIsLeft(BoundedTask<SegmentDelivery> request)
      throws Exception {
    next("480p").fail(JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
    next("480p").fail(JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);

    assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(starts.notHandedOutIds()).isEmpty();
  }

  // A worker stops another viewer's left variant only once the server says that the requested
  // variant runs. The player can have returned to the left variant since.
  private void stopToMakeRoom(Started left) {
    assertThat(worker.commands())
        .filteredOn(EstablishWorkerSessionResponse::hasDescribeJobAttempt)
        .extracting(EstablishWorkerSessionResponse::getDescribeJobAttempt)
        .filteredOn(described -> described.getJobAttemptId().equals(left.jobAttemptId()))
        .extracting(DescribeJobAttemptCommand::getDescription)
        .as("the worker may stop the left variant")
        .anyMatch(JobAttemptDescription::getRequestedVariantRuns);
    worker.reportStoppedToMakeRoom(left.jobAttemptId());
  }

  private Started nextConfirmed(String variantLabel) {
    var next = next(variantLabel);
    next.reportStarted();
    return next;
  }

  private Started next(String variantLabel) {
    var next = starts.next();
    assertThat(next.variantLabel()).isEqualTo(variantLabel);
    return next;
  }
}
