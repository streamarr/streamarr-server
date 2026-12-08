package com.streamarr.server.config;

import com.github.kagkarlsson.scheduler.Scheduler;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;

/**
 * The db-scheduler behind one of the server's schedulers, built anew each time Spring's lifecycle
 * starts it. Starting a running scheduler and stopping a stopped one do nothing.
 */
@RequiredArgsConstructor
final class OnDemandScheduler {

  private final Supplier<Scheduler> newScheduler;
  private Scheduler running;

  synchronized void start() {
    if (running != null) {
      return;
    }

    running = newScheduler.get();
    running.start();
  }

  synchronized void stop() {
    if (running == null) {
      return;
    }

    running.stop();
    running = null;
  }

  synchronized boolean isRunning() {
    return running != null;
  }

  synchronized void triggerCheckForDueExecutions() {
    if (running == null) {
      return;
    }

    running.triggerCheckForDueExecutions();
  }
}
