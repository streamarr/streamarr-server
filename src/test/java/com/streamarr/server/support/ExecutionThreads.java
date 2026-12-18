package com.streamarr.server.support;

import com.github.kagkarlsson.scheduler.CurrentlyExecuting;
import com.github.kagkarlsson.scheduler.event.AbstractSchedulerListener;
import com.streamarr.server.config.persistence.SecurityAuditActorSource;
import com.streamarr.server.domain.audit.AuditActor;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/** Records the thread that runs each execution a scheduler starts. */
public final class ExecutionThreads extends AbstractSchedulerListener {

  /** The thread of system work: a virtual thread that runs as the System actor. */
  public static final ExecutionThread SYSTEM_WORK = new ExecutionThread(true, true);

  private final List<ExecutionThread> started = new CopyOnWriteArrayList<>();

  // db-scheduler tells its listeners of a start on the thread that runs the execution.
  @Override
  public void onExecutionStart(CurrentlyExecuting currentlyExecuting) {
    started.add(
        new ExecutionThread(
            Thread.currentThread().isVirtual(),
            new SecurityAuditActorSource()
                .currentActor()
                .equals(Optional.of(new AuditActor.System()))));
  }

  public List<ExecutionThread> started() {
    return List.copyOf(started);
  }

  public record ExecutionThread(boolean virtual, boolean runsAsTheSystemActor) {}
}
