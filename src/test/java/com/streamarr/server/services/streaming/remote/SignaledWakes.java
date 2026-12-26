package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.VariantWakes;
import java.time.Duration;

/** Wakes that tell a test when a call begins to wait on one. */
record SignaledWakes(VariantWakes wakes, BegunWaits begunWaits) implements VariantWakes {

  @Override
  public Wake nextWake(StreamSessionRegistration registration, String variantLabel) {
    var wake = wakes.nextWake(registration, variantLabel);
    return new Wake() {
      @Override
      public boolean await(Duration timeout) throws InterruptedException {
        begunWaits.add();
        return wake.await(timeout);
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
