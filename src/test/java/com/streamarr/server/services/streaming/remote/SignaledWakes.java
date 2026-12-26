package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.VariantWakes;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Wakes that tell a test when a call begins to wait on one, which it does after it has looked. */
final class SignaledWakes implements VariantWakes {

  private final VariantWakes wakes;
  private final Semaphore begunWaits = new Semaphore(0);

  SignaledWakes(VariantWakes wakes) {
    this.wakes = wakes;
  }

  /** Blocks until one more wait has begun. */
  void awaitBegunWait() {
    try {
      assertThat(begunWaits.tryAcquire(BOUND.toNanos(), TimeUnit.NANOSECONDS))
          .as("the call began to wait")
          .isTrue();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted before the call began to wait", interrupted);
    }
  }

  @Override
  public Wake nextWake(StreamSessionRegistration registration, String variantLabel) {
    var wake = wakes.nextWake(registration, variantLabel);
    return new Wake() {
      @Override
      public boolean await(Duration timeout) throws InterruptedException {
        begunWaits.release();
        return wake.await(timeout);
      }

      @Override
      public void close() {
        wake.close();
      }
    };
  }
}
