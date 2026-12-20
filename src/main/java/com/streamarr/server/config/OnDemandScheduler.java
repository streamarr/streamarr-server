package com.streamarr.server.config;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.streamarr.server.services.scheduler.SchedulerChecks;
import java.util.concurrent.atomic.AtomicReference;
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
  private final AtomicReference<Scheduler> running = new AtomicReference<>();

  OnDemandScheduler(Supplier<Scheduler> newScheduler, boolean autoStartup) {
    this.newScheduler = newScheduler;
    this.autoStartup = autoStartup;
  }

  @Override
  public final synchronized void start() {
    if (running.get() != null) {
      return;
    }

    running.set(newScheduler.get());
    running.get().start();
  }

  @Override
  public final synchronized void stop() {
    if (running.get() == null) {
      return;
    }

    running.get().stop();
    running.set(null);
  }

  @Override
  public final void stop(@NonNull Runnable callback) {
    BackgroundWorkStop.onItsOwnThread(getClass().getSimpleName() + "-stop", this::stop, callback);
  }

  @Override
  public final synchronized boolean isRunning() {
    return running.get() != null;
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
    var scheduler = running.get();
    if (scheduler == null) {
      return false;
    }

    return SchedulerChecks.trigger(scheduler);
  }
}
