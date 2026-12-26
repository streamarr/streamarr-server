package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.VariantWakes;
import java.time.Duration;
import lombok.Builder;

/** Wakes with what a test lets happen before a call takes one, and with its own waits. */
@Builder
record SteeredWakes(VariantWakes wakes, Runnable beforeEachTake, Waiting waiting)
    implements VariantWakes {

  @FunctionalInterface
  interface Waiting {

    /** As {@link VariantWakes.Wake#await}. */
    boolean await(Wake wake, StreamSessionRegistration registration, Duration timeout)
        throws InterruptedException;
  }

  /** Wakes that do what the given ones do, until the test says otherwise. */
  static SteeredWakesBuilder steering(VariantWakes wakes) {
    return builder()
        .wakes(wakes)
        .beforeEachTake(() -> {})
        .waiting((wake, _, timeout) -> wake.await(timeout));
  }

  @Override
  public Wake nextWake(StreamSessionRegistration registration, String variantLabel) {
    beforeEachTake.run();
    var wake = wakes.nextWake(registration, variantLabel);
    return new Wake() {
      @Override
      public boolean await(Duration timeout) throws InterruptedException {
        return waiting.await(wake, registration, timeout);
      }

      @Override
      public void close() {
        wake.close();
      }
    };
  }

  @Override
  public boolean isShuttingDown() {
    return wakes.isShuttingDown();
  }
}
