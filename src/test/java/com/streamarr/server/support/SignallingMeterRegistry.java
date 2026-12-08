package com.streamarr.server.support;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Counts as a {@link SimpleMeterRegistry} does and signals each count by the counter's {@code
 * outcome} tag. When a count is the only outcome of work on another thread, a test waits for the
 * signal.
 */
public final class SignallingMeterRegistry extends SimpleMeterRegistry {

  private static final Duration BOUND = Duration.ofSeconds(10);

  private final Map<String, Semaphore> counted = new ConcurrentHashMap<>();

  @Override
  protected Counter newCounter(Meter.Id id) {
    var counter = super.newCounter(id);
    var signal = signalOf(id.getTag("outcome"));
    return new Counter() {
      @Override
      public void increment(double amount) {
        counter.increment(amount);
        signal.release();
      }

      @Override
      public double count() {
        return counter.count();
      }

      @Override
      public Id getId() {
        return id;
      }
    };
  }

  /** Waits until a counter counts the outcome. Each count answers one wait. */
  public void awaitCounted(String outcome) {
    try {
      assertThat(signalOf(outcome).tryAcquire(BOUND.toSeconds(), TimeUnit.SECONDS))
          .as("A counter counted the outcome %s", outcome)
          .isTrue();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting for a count", interrupted);
    }
  }

  private Semaphore signalOf(String outcome) {
    return counted.computeIfAbsent(String.valueOf(outcome), _ -> new Semaphore(0));
  }
}
