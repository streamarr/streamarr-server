package com.streamarr.server.services.library;

import com.github.kagkarlsson.scheduler.ScheduledExecution;
import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.exceptions.TaskInstanceCurrentlyExecutingException;
import com.github.kagkarlsson.scheduler.exceptions.TaskInstanceNotFoundException;
import com.github.kagkarlsson.scheduler.task.Priority;
import com.github.kagkarlsson.scheduler.task.Task;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.streamarr.server.domain.task.ProbeTaskRequest;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.repositories.media.ProbeTaskPriorityRepository;
import com.streamarr.server.services.probe.ProbeTaskRequests;
import com.streamarr.server.services.scheduler.SchedulerChecks;
import com.streamarr.server.services.scheduler.ServerScheduler;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The single entry point for requesting a probe, idempotent per media file: new inputs never move a
 * pending instance earlier, and requested inputs stay durable while an execution runs.
 */
@Service
@Builder
public class SchedulerProbeTaskRequests implements ProbeTaskRequests {

  // The db-scheduler starter's scheduler both stores probe requests and runs them.
  private final Scheduler client;

  private final Task<ProbeTaskRequest> task;
  private final MediaFileContainerInfoRepository outcomes;
  private final ProbeTaskPriorityRepository priorities;
  private final SchedulerChecks checks;
  private final Clock clock;

  @Override
  @Transactional
  public void request(ProbeTaskRequest request) {
    enqueue(request);
  }

  @Override
  @Transactional
  public void requestRetryingFailure(ProbeTaskRequest request) {
    // Read before enqueue, which clears the saved failure when the request carries new inputs.
    var lastAttemptFailed = hasSavedFailure(request.mediaFileId());
    enqueue(request);
    if (!lastAttemptFailed) {
      return;
    }

    var instance = task.instance(request.mediaFileId().toString(), request);
    var now = clock.instant();
    client
        .getScheduledExecution(instance)
        .filter(pending -> !pending.isPicked())
        .filter(pending -> now.isBefore(pending.getExecutionTime()))
        .ifPresent(_ -> replacePendingInputs(instance, request, now));
  }

  @Override
  @Transactional
  public void requestAheadOfQueuedProbes(ProbeTaskRequest request) {
    var instance =
        task.instanceBuilder(request.mediaFileId().toString())
            .data(request)
            .priority(Priority.HIGH)
            .build();
    var stored = enqueue(request, instance);
    if (stored.isEmpty()) {
      return;
    }

    // A probe that was already pending may wait for background capacity, which its raised priority
    // no longer needs.
    var raised = priorities.tryRaisePendingPriority(instance, Priority.HIGH);
    promptCheck(stored.get(), raised);
  }

  // The listener checks and wakes the other server instances for a probe it heard of that is due by
  // the commit. Otherwise playback checks here, and wakes them only for a due probe whose priority
  // it raised.
  private void promptCheck(Stored stored, boolean raised) {
    if (stored.due() && stored.announced()) {
      return;
    }

    if (stored.due() && raised) {
      checks.scheduled(ServerScheduler.PROBE, clock.instant());
      return;
    }

    if (stored.announced()) {
      checks.checkAfterCommitUnlessDue(ServerScheduler.PROBE, stored.executionTime());
      return;
    }

    checks.checkAfterCommit(ServerScheduler.PROBE);
  }

  private boolean hasSavedFailure(UUID mediaFileId) {
    return outcomes.findProbeStates(List.of(mediaFileId)).stream()
        .anyMatch(state -> state.failure().isPresent());
  }

  private void enqueue(ProbeTaskRequest request) {
    enqueue(request, task.instance(request.mediaFileId().toString(), request));
  }

  // Empty when the media file no longer exists, so no probe is requested.
  private Optional<Stored> enqueue(
      ProbeTaskRequest request, TaskInstance<ProbeTaskRequest> instance) {
    if (!outcomes.trySaveProbeRequest(request.mediaFileId(), request.inputs())) {
      return Optional.empty();
    }

    var now = clock.instant();
    if (client.scheduleIfNotExists(instance, now)) {
      return Optional.of(new Stored(true, true, now));
    }

    var pending = client.getScheduledExecution(instance);
    var unchanged =
        pending.filter(existing -> existing.isPicked() || request.equals(existing.getData()));
    if (unchanged.isPresent()) {
      return unchanged.map(existing ->
          new Stored(
              !existing.isPicked() && !now.isBefore(existing.getExecutionTime()),
              false,
              existing.getExecutionTime()));
    }

    return Optional.of(
        replacePendingInputs(
            instance,
            request,
            pending.map(ScheduledExecution::getExecutionTime).filter(now::isBefore).orElse(now)));
  }

  private Stored replacePendingInputs(
      TaskInstance<ProbeTaskRequest> instance, ProbeTaskRequest request, Instant executionTime) {
    var now = clock.instant();
    try {
      client.reschedule(instance, executionTime, request);
      return new Stored(!now.isBefore(executionTime), true, executionTime);
    } catch (TaskInstanceCurrentlyExecutingException _) {
      // Completion compares the retained desired inputs before removing the running instance.
      return new Stored(false, false, executionTime);
    } catch (TaskInstanceNotFoundException _) {
      return new Stored(true, client.scheduleIfNotExists(instance, now), now);
    }
  }

  // Whether the pending probe is due and not yet claimed, whether this request's write reached the
  // scheduler's listener, which checks and wakes the other server instances for it, and its time.
  private record Stored(boolean due, boolean announced, Instant executionTime) {}
}
