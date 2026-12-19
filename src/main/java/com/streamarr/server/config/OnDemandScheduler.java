package com.streamarr.server.config;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.streamarr.server.services.scheduler.SchedulerChecks;
import java.util.function.Supplier;
import lombok.NonNull;
import org.springframework.context.SmartLifecycle;

/**
 * One of the server's db-schedulers, built anew each time Spring's lifecycle starts it. Starting a
 * running scheduler and stopping a stopped one do nothing.
 */
abstract class OnDemandScheduler implements SmartLifecycle {

  private final Supplier<Scheduler> newScheduler;
  private final boolean autoStartup;
  // Written under this monitor; read without it, so a check never waits for a stop to end.
  private volatile Scheduler running;

  OnDemandScheduler(Supplier<Scheduler> newScheduler, boolean autoStartup) {
    this.newScheduler = newScheduler;
    this.autoStartup = autoStartup;
  }

  @Override
  public final synchronized void start() {
    if (running != null) {
      return;
    }

    running = newScheduler.get();
    running.start();
  }

  @Override
  public final synchronized void stop() {
    if (running == null) {
      return;
    }

    running.stop();
    running = null;
  }

  @Override
  public final void stop(@NonNull Runnable callback) {
    BackgroundWorkStop.onItsOwnThread(getClass().getSimpleName() + "-stop", this::stop, callback);
  }

  @Override
  public final synchronized boolean isRunning() {
    return running != null;
  }

  @Override
  public final boolean isAutoStartup() {
    return autoStartup;
  }

  @Override
  public final int getPhase() {
    return BackgroundWorkStop.PHASE;
  }

  final boolean triggerCheckForDueExecutions() {
    var scheduler = running;
    if (scheduler == null) {
      return false;
    }

    return SchedulerChecks.trigger(scheduler);
  }
}
