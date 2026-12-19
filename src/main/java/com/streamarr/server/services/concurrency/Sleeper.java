package com.streamarr.server.services.concurrency;

import java.time.Duration;
import java.util.concurrent.locks.LockSupport;

/** Sleeps for at most the duration. */
@FunctionalInterface
public interface Sleeper {

  void sleep(Duration duration) throws InterruptedException;

  /** Parks the thread, so that {@link LockSupport#unpark} ends the sleep early. */
  static Sleeper parking() {
    return duration -> {
      LockSupport.parkNanos(duration.toNanos());
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
    };
  }
}
