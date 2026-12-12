package com.streamarr.server.services.library;

import com.github.kagkarlsson.scheduler.task.CompletionHandler;
import com.github.kagkarlsson.scheduler.task.Priority;
import com.github.kagkarlsson.scheduler.task.Task;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.github.kagkarlsson.scheduler.task.schedule.Schedule;
import com.streamarr.server.domain.streaming.FlacOutput;
import com.streamarr.server.repositories.media.ProbedMediaFileRepository;
import com.streamarr.server.services.concurrency.CappedExponentialBackoff;
import java.time.Clock;
import java.util.UUID;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** A versioned pass over existing probe outcomes, one page per scheduler execution. */
@Service
@RequiredArgsConstructor
public class FlacMeasurementBackfill {

  public static final String NAME = "flac-measurement-backfill";

  private static final int PAGE_SIZE = 16;
  private static final UUID BEFORE_EVERY_ID = new UUID(0, 0);

  private final ProbedMediaFileRepository probedFiles;
  private final BitrateScanRequester scans;

  public Task<UUID> task(Clock clock) {
    return Tasks.custom(NAME, UUID.class)
        .defaultPriority(Priority.LOW)
        .scheduleOnStartup(
            Integer.toString(FlacOutput.MEASUREMENT_VERSION), BEFORE_EVERY_ID, Function.identity())
        .onDeadExecutionRevive()
        .onFailure(new CappedExponentialBackoff<>(clock))
        .execute((instance, _) -> queuePage(instance.getData()));
  }

  // A crash before the cursor advances replays the page through the idempotent requester.
  private CompletionHandler<UUID> queuePage(UUID after) {
    var page = probedFiles.findPageAfter(after, PAGE_SIZE);
    for (var file : page) {
      scans.requestIfNeeded(file.mediaFileId(), file.filepathUri());
    }

    if (page.size() < PAGE_SIZE) {
      // Retain this version's completed instance, so another server cannot start the pass again.
      return (complete, operations) -> operations.reschedule(complete, Schedule.NEVER);
    }

    var next = page.getLast().mediaFileId();
    return (complete, operations) ->
        operations.reschedule(complete, complete.getTimeDone().plusSeconds(1), next);
  }
}
