package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.storeThrough;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.remote.StartedJobAttempts.Started;
import com.streamarr.server.support.BoundedTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Two viewers on one server. The disk with the first viewer's segments stops answering. */
@Tag("UnitTest")
@DisplayName("Unanswering Disk Tests")
class UnansweringDiskTest {

  private final FakeWorkerPlayback playback = new FakeWorkerPlayback();
  private final ReportingWorker worker = playback.connectWorkerWithoutSupport(2);
  private final StartedJobAttempts starts = new StartedJobAttempts(worker);
  private StreamSession stuckViewer;
  private Started stuckJob;
  private StreamSession otherViewer;
  private Started otherJob;

  @BeforeEach
  void startBothViewers() throws Exception {
    stuckViewer = playback.playing480p(worker);
    stuckJob = starts.next();
    storeThrough(worker, stuckJob.command().getJob(), 3);
    otherViewer = playback.playing480p(worker);
    otherJob = starts.next();
  }

  @AfterEach
  void answerAgain() {
    playback.disk().answerEveryCheck();
  }

  @Test
  @DisplayName(
      "Should deliver another viewer's segment when an upload arrives for a stream session whose"
          + " disk does not answer")
  void
      shouldDeliverAnotherViewersSegmentWhenAnUploadArrivesForAStreamSessionWhoseDiskDoesNotAnswer()
          throws Exception {
    try (var upload = playback.startStoring(stuckJob, "segment4.m4s");
        var request = playback.requesting(otherViewer, "480p/segment1.m4s")) {
      otherJob.store("segment1.m4s");
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);

      playback.finishStoring();
      assertThat(upload.await(BOUND).isOk()).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should take another viewer's upload when a segment request waits for a disk that does not"
          + " answer")
  void shouldTakeAnotherViewersUploadWhenASegmentRequestWaitsForADiskThatDoesNotAnswer()
      throws Exception {
    playback.disk().stopAnsweringFor(stuckViewer.getStreamSessionId());
    try (var stuckRequest = playback.startRequest(stuckViewer, "480p/segment9.m4s")) {
      assertThat(playback.disk().firstWaitingCheck()).succeedsWithin(BOUND);

      BoundedTask.runWithin(BOUND, () -> otherJob.store("segment1.m4s"));

      assertThat(stuckRequest.isDone()).isFalse();
    }

    playback.fetch(otherViewer, "480p/segment1.m4s");
  }
}
