package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.startedJobs;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.storeThrough;
import static com.streamarr.transcode.v1.EstablishWorkerSessionResponse.CommandCase.SESSION_ACCEPTED;
import static com.streamarr.transcode.v1.EstablishWorkerSessionResponse.CommandCase.START_VARIANT;
import static com.streamarr.transcode.v1.EstablishWorkerSessionResponse.CommandCase.STOP_VARIANT;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse.CommandCase;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Playback on a worker that neither chooses pauses nor makes room (ADR 0137). */
@Tag("UnitTest")
@DisplayName("Worker Without Support Tests")
class WorkerWithoutSupportTest {

  private final FakeWorkerPlayback playback = new FakeWorkerPlayback();

  @Test
  @DisplayName(
      "Should send only starts and stops when a viewer seeks while another job attempt has enough"
          + " lead")
  void shouldSendOnlyStartsAndStopsWhenAViewerSeeksWhileAnotherJobAttemptHasEnoughLead()
      throws Exception {
    var worker = playback.connectWorkerWithoutSupport(2);
    var seeking = playback.playing480p(worker);
    playback.playing480p(worker);
    storeThrough(worker, startedJobs(worker).getLast(), 4);

    try (var _ = playback.requesting(seeking, "480p/segment300.m4s")) {
      assertThat(commandsTo(worker)).isSubsetOf(SESSION_ACCEPTED, START_VARIANT, STOP_VARIANT);
    }
  }

  @Test
  @DisplayName("Should send only the start when a job attempt runs far ahead of its viewer")
  void shouldSendOnlyTheStartWhenAJobAttemptRunsFarAheadOfItsViewer() throws Exception {
    var worker = playback.connectWorkerWithoutSupport(1);
    playback.playing480p(worker);

    storeThrough(worker, startedJobs(worker).getLast(), 11);

    assertThat(commandsTo(worker)).containsExactly(SESSION_ACCEPTED, START_VARIANT);
  }

  @Test
  @DisplayName(
      "Should deliver each requested segment when a viewer plays, seeks and switches variants")
  void shouldDeliverEachRequestedSegmentWhenAViewerPlaysSeeksAndSwitchesVariants()
      throws Exception {
    var worker = playback.connectWorkerWithoutSupport(2);
    var starts = new StartedJobAttempts(worker);
    var session = playback.playing480p(worker);
    var first = starts.next();

    try (var playing = playback.requesting(session, "480p/segment1.m4s")) {
      first.store("segment1.m4s");
      assertThat(playing.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }

    try (var seeking = playback.requesting(session, "480p/segment300.m4s")) {
      starts.next().store("segment300.m4s");
      assertThat(seeking.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }

    try (var switching = playback.requesting(session, "1080p/segment301.m4s")) {
      starts.next().store("segment301.m4s");
      assertThat(switching.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }
  }

  private static List<CommandCase> commandsTo(ReportingWorker worker) {
    return worker.commands().stream().map(EstablishWorkerSessionResponse::getCommandCase).toList();
  }
}
