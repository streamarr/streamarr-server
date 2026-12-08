package com.streamarr.server.config;

import com.github.kagkarlsson.scheduler.Scheduler;
import java.util.function.Supplier;
import org.springframework.context.SmartLifecycle;

/**
 * One of the server's db-schedulers, built anew each time Spring's lifecycle starts it. Starting a
 * running scheduler and stopping a stopped one do nothing.
 */
abstract class OnDemandScheduler implements SmartLifecycle {

  private final Supplier<Scheduler> newScheduler;
  private final boolean autoStartup;
  private Scheduler running;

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
  public final synchronized boolean isRunning() {
    return running != null;
  }

  @Override
  public final boolean isAutoStartup() {
    return autoStartup;
  }

  final synchronized void triggerCheckForDueExecutions() {
    if (running == null) {
      return;
    }

    running.triggerCheckForDueExecutions();
  }
}
