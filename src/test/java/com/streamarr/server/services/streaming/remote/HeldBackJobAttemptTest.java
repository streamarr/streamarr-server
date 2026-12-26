package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.startedJobs;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.stoppedJobAttempts;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.store;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.storeThrough;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Held Back Job Attempt Tests")
class HeldBackJobAttemptTest {

  @Test
  @DisplayName(
      "Should keep the job attempt when its player needs the next segment long after the worker"
          + " held it back")
  void shouldKeepTheJobAttemptWhenItsPlayerNeedsTheNextSegmentLongAfterTheWorkerHeldItBack()
      throws Exception {
    var playback = new FakeWorkerPlayback();
    var worker = playback.connectWorkerChoosingPauses(2);
    var viewer = playback.playing480p(worker);
    var job = startedJobs(worker).getLast();
    storeThrough(worker, job, 11);

    // The worker held the job attempt back, so nothing was stored for longer than a stall takes.
    playback.clock().advance(Duration.ofSeconds(48));
    try (var request = playback.requesting(viewer, "480p/segment12.m4s")) {
      store(worker, job, "segment12.m4s");

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }

    assertThat(startedJobs(worker)).containsExactly(job);
    assertThat(stoppedJobAttempts(worker)).isEmpty();
  }
}
