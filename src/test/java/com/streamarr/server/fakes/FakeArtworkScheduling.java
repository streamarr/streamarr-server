package com.streamarr.server.fakes;

import com.github.kagkarlsson.scheduler.event.SchedulerListener;
import com.github.kagkarlsson.scheduler.event.SchedulerListeners;
import com.github.kagkarlsson.scheduler.task.Execution;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.ExecutionOperations;
import com.github.kagkarlsson.scheduler.task.RescheduleUpdate;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.streamarr.server.domain.media.ArtworkPriority;
import com.streamarr.server.domain.media.ArtworkTarget;
import com.streamarr.server.repositories.media.ArtworkRequestRepository;
import com.streamarr.server.services.artwork.ArtworkScheduling;
import com.streamarr.server.services.artwork.ArtworkStepsOutcome;
import com.streamarr.server.services.artwork.ArtworkStepsRunner;
import com.streamarr.server.services.artwork.ArtworkStepsTask;
import com.streamarr.server.services.artwork.ArtworkStepsTaskCompletion;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Runs scheduled artwork steps through the real {@link ArtworkStepsRunner} on the calling thread,
 * as soon as they are scheduled unless a test holds them. The real {@link
 * ArtworkStepsTaskCompletion} completes each attempt, and then the listener learns that it ended.
 */
public class FakeArtworkScheduling implements ArtworkScheduling {

  private final Set<ArtworkTarget> pending = ConcurrentHashMap.newKeySet();
  private final Semaphore unfinishedAttempts = new Semaphore(0);
  private final FakeTaskRepository artworkTasks = new FakeTaskRepository();
  private volatile ArtworkStepsRunner stepsRunner;
  private volatile ArtworkStepsTaskCompletion completion;
  private volatile Clock clock;
  private volatile SchedulerListener listener = SchedulerListeners.NOOP;
  private volatile boolean runWhenScheduled = true;
  private volatile boolean runBackgroundWhenScheduled = true;

  public void runStepsWith(
      ArtworkStepsRunner stepsRunner, ArtworkRequestRepository requests, Clock clock) {
    this.stepsRunner = stepsRunner;
    this.clock = clock;
    this.completion =
        ArtworkStepsTaskCompletion.builder()
            .requests(requests)
            .transactionManager(new FakeTransactionManager())
            .artworkTasks(artworkTasks)
            .clock(clock)
            .build();
  }

  public void tellAttemptEndsTo(SchedulerListener listener) {
    this.listener = listener;
  }

  /** Keeps scheduled steps pending until the test calls {@link #runPendingSteps}. */
  public void holdScheduledSteps() {
    runWhenScheduled = false;
  }

  /** Keeps scheduled person and company steps pending until the test runs them. */
  public void holdBackgroundSteps() {
    runBackgroundWhenScheduled = false;
  }

  @Override
  public void scheduleSteps(ArtworkTarget target) {
    pending.add(target);
    if (isHeld(target)) {
      return;
    }

    run(target);
  }

  private boolean isHeld(ArtworkTarget target) {
    if (!runWhenScheduled) {
      return true;
    }

    return !runBackgroundWhenScheduled
        && ArtworkPriority.of(target.targetType()) == ArtworkPriority.BACKGROUND;
  }

  /** Runs every pending target's steps once and returns how each attempt ended. */
  public List<ArtworkStepsOutcome> runPendingSteps() {
    return List.copyOf(pending).stream().map(this::run).toList();
  }

  public Set<ArtworkTarget> pendingTargets() {
    return Set.copyOf(pending);
  }

  /** Waits until an attempt ends with a step left to retry, failing after {@code bound}. */
  public void awaitUnfinishedAttempt(Duration bound) throws InterruptedException {
    if (!unfinishedAttempts.tryAcquire(bound.toNanos(), TimeUnit.NANOSECONDS)) {
      throw new AssertionError("No artwork attempt ended unfinished within " + bound);
    }
  }

  private ArtworkStepsOutcome run(ArtworkTarget target) {
    var outcome = stepsRunner.runSteps(target);
    var completed = complete(target, outcome);
    if (completed == Completion.REMOVED) {
      pending.remove(target);
      return outcome;
    }

    if (completed == Completion.RUN_AGAIN_NOW) {
      return run(target);
    }

    unfinishedAttempts.release();
    return outcome;
  }

  private enum Completion {
    REMOVED,
    RUN_AGAIN_NOW,
    LEFT_PENDING
  }

  // The fake task repository is shared, so one completion at a time reads what it did.
  private synchronized Completion complete(ArtworkTarget target, ArtworkStepsOutcome outcome) {
    var now = clock.instant();
    var execution =
        new Execution(
            now,
            new TaskInstance<>("artwork-steps", ArtworkStepsTask.instanceId(target), target),
            true,
            "fake-artwork-scheduling",
            null,
            null,
            0,
            now,
            1L);
    var removedBefore = artworkTasks.removed().size();
    var complete = ExecutionComplete.success(execution, now, now);
    completion
        .handlerFor(target, outcome)
        .complete(
            complete,
            new ExecutionOperations<>(artworkTasks, SchedulerListeners.NOOP, execution, () -> now));
    listener.onExecutionComplete(complete);
    if (artworkTasks.removed().size() > removedBefore) {
      return Completion.REMOVED;
    }

    var runNow = RescheduleUpdate.toExecutionTime(now).resetFailures().build();
    if (artworkTasks.rescheduled().getLast().equals(runNow)) {
      return Completion.RUN_AGAIN_NOW;
    }

    return Completion.LEFT_PENDING;
  }
}
