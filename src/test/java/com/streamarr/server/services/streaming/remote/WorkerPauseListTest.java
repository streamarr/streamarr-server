package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.startedJobs;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.storeThrough;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.HeldBackJobAttempt;
import com.streamarr.transcode.v1.Uuid;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Worker Pause List Tests")
class WorkerPauseListTest {

  private final FakeWorkerPlayback playback = new FakeWorkerPlayback();

  @Test
  @DisplayName(
      "Should name what gives way to a seek only to the worker without support when viewers seek on both workers")
  void shouldNameWhatGivesWayToASeekOnlyToTheWorkerWithoutSupportWhenViewersSeekOnBothWorkers()
      throws Exception {
    var withoutSupport = playback.connectWorkerUsingPauseLists(2);
    var seekingThere = playback.playing480p(withoutSupport);
    playback.playing480p(withoutSupport);
    var aheadThere = startedJobs(withoutSupport).getLast();
    storeThrough(withoutSupport, aheadThere, 4);
    var withSupport = playback.connectWorkerChoosingPauses(2);
    var seekingHere = playback.playing480p(withSupport);
    playback.playing480p(withSupport);
    storeThrough(withSupport, startedJobs(withSupport).getLast(), 4);

    try (var _ = playback.requesting(seekingThere, "480p/segment300.m4s");
        var _ = playback.requesting(seekingHere, "480p/segment300.m4s")) {
      assertThat(pausedForASeek(withoutSupport)).containsExactly(aheadThere.getJobAttemptId());
      assertThat(pauseCommands(withSupport)).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "Should hold back only on the worker without support when job attempts run far ahead on both workers")
  void shouldHoldBackOnlyOnTheWorkerWithoutSupportWhenJobAttemptsRunFarAheadOnBothWorkers()
      throws Exception {
    var withoutSupport = playback.connectWorkerUsingPauseLists(1);
    playback.playing480p(withoutSupport);
    var aheadThere = startedJobs(withoutSupport).getLast();
    var withSupport = playback.connectWorkerChoosingPauses(1);
    playback.playing480p(withSupport);

    storeThrough(withoutSupport, aheadThere, 11);
    storeThrough(withSupport, startedJobs(withSupport).getLast(), 11);

    assertThat(heldBack(withoutSupport)).containsExactly(aheadThere.getJobAttemptId());
    assertThat(pauseCommands(withSupport)).isEmpty();
  }

  private static List<EstablishWorkerSessionResponse> pauseCommands(ReportingWorker worker) {
    return worker.commands().stream()
        .filter(command -> command.hasYieldToSeek() || command.hasHoldBack())
        .toList();
  }

  private static List<Uuid> pausedForASeek(ReportingWorker worker) {
    return pauseCommands(worker).stream()
        .flatMap(command -> command.getYieldToSeek().getPause().getJobAttemptIdsList().stream())
        .toList();
  }

  private static List<Uuid> heldBack(ReportingWorker worker) {
    return pauseCommands(worker).stream()
        .flatMap(command -> command.getHoldBack().getHold().getJobAttemptsList().stream())
        .map(HeldBackJobAttempt::getJobAttemptId)
        .toList();
  }
}
