package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.reportFailed;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.startedJobs;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.store;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.transcode.v1.VariantJob;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Job Attempt Stopped to Make Room Tests")
class StoppedToMakeRoomTest {

  private final FakeWorkerPlayback playback = new FakeWorkerPlayback();
  private final ReportingWorker worker = playback.connectDescribedWorker(2);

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

  // One worker gives a variant one recovery: the job attempt that fails and one replacement.
  @Test
  @DisplayName(
      "Should keep every recovery of the left variant when the player returns to it after the"
          + " worker stopped it to make room")
  void shouldKeepEveryRecoveryWhenThePlayerReturnsToTheLeftVariantThatMadeRoom() throws Exception {
    var session = playback.playing480p(worker);
    var left = startedJobs(worker).getLast();
    try (var _ = playback.requesting(session, "1080p/segment1.m4s")) {
      worker.reportStoppedToMakeRoom(left.getJobAttemptId());

      try (var returning = playback.requesting(session, "480p/segment1.m4s")) {
        failOnceStarted(2);
        failOnceStarted(3);

        assertThat(returning.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
        assertThat(startedJobs(worker, "480p")).hasSize(3);
      }
    }
  }

  // The worker chose the left variant before it learned that the player had returned to it.
  @Test
  @DisplayName(
      "Should start the variant again with every recovery when the worker stopped it to make room"
          + " after the player returned to it")
  void shouldStartAgainWithEveryRecoveryWhenTheVariantThatMadeRoomIsRequestedAgain()
      throws Exception {
    var session = playback.playing480p(worker);
    try (var _ = playback.requesting(session, "1080p/segment1.m4s");
        var returning = playback.requesting(session, "480p/segment1.m4s")) {
      failOnceStarted(1);
      var replacement = onceStarted(2);

      worker.reportStoppedToMakeRoom(replacement.getJobAttemptId());
      failOnceStarted(3);
      failOnceStarted(4);

      assertThat(returning.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(startedJobs(worker, "480p")).hasSize(4);
    }
  }

  private void failOnceStarted(int start) {
    reportFailed(worker, onceStarted(start), JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
  }

  /** The job attempt of 480p with this number, counted from one. */
  private VariantJob onceStarted(int start) {
    await().atMost(BOUND).until(() -> startedJobs(worker, "480p").size() >= start);
    return startedJobs(worker, "480p").get(start - 1);
  }
}
