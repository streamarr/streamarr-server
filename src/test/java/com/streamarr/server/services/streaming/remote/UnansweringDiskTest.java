package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.startedJobs;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.store;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.storeThrough;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.VariantJob;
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
  private StreamSession stuckViewer;
  private VariantJob stuckJob;
  private StreamSession otherViewer;
  private VariantJob otherJob;

  @BeforeEach
  void startBothViewers() throws Exception {
    stuckViewer = playback.playing480p(worker);
    stuckJob = startedJobs(worker).getLast();
    storeThrough(worker, stuckJob, 3);
    otherViewer = playback.playing480p(worker);
    otherJob = startedJobs(worker).getLast();
    playback.disk().stopAnsweringFor(stuckViewer.getStreamSessionId());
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
    try (var upload = BoundedTask.start(() -> store(worker, stuckJob, "segment4.m4s"));
        var request = playback.startRequest(otherViewer, "480p/segment1.m4s")) {
      await()
          .atMost(BOUND)
          .until(() -> upload.isDone() || playback.disk().firstWaitingCheck().isDone());

      store(worker, otherJob, "segment1.m4s");

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }
  }

  @Test
  @DisplayName(
      "Should take another viewer's upload when a segment request waits for a disk that does not"
          + " answer")
  void shouldTakeAnotherViewersUploadWhenASegmentRequestWaitsForADiskThatDoesNotAnswer()
      throws Exception {
    try (var stuckRequest = playback.startRequest(stuckViewer, "480p/segment9.m4s")) {
      assertThat(playback.disk().firstWaitingCheck()).succeedsWithin(BOUND);

      BoundedTask.runWithin(BOUND, () -> store(worker, otherJob, "segment1.m4s"));

      assertThat(stuckRequest.isDone()).isFalse();
    }

    playback.fetch(otherViewer, "480p/segment1.m4s");
  }
}
