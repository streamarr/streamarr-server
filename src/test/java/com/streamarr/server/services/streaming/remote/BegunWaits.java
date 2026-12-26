package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Tells a test when a call begins to wait, which it does each time after it has looked. */
final class BegunWaits {

  private final Semaphore begun = new Semaphore(0);

  void add() {
    begun.release();
  }

  void forgetEarlier() {
    begun.drainPermits();
  }

  /** Blocks until one more wait has begun. */
  void awaitNext() {
    try {
      assertThat(begun.tryAcquire(BOUND.toNanos(), TimeUnit.NANOSECONDS))
          .as("the call began to wait")
          .isTrue();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted before the call began to wait", interrupted);
    }
  }
}
