package com.streamarr.server.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;

/** An end whose cleanup hangs in one of its steps until the test finishes it. */
@RequiredArgsConstructor
public final class HangingCleanup implements AutoCloseable {

  private static final Duration BOUND = Duration.ofSeconds(10);

  // Hands a callback to the fake that runs it once in the step, as duringNextStreamSessionEnd does.
  private final Consumer<Runnable> duringTheStep;
  private final CountDownLatch reached = new CountDownLatch(1);
  private final CountDownLatch mayGoOn = new CountDownLatch(1);
  private volatile Optional<BoundedTask<Void>> ending = Optional.empty();

  public static HangingCleanup of(Consumer<Runnable> duringTheStep, BoundedTask.Action end) {
    var cleanup = new HangingCleanup(duringTheStep);
    cleanup.begin(end);
    return cleanup;
  }

  /** Runs the end on a thread of its own, and returns once the step hangs. */
  public void begin(BoundedTask.Action end) {
    duringTheStep.accept(() -> {
      reached.countDown();
      awaitWithinTheBound(mayGoOn);
    });
    ending = Optional.of(BoundedTask.start(end));
    awaitWithinTheBound(reached);
  }

  /** Lets the step go on, and returns once the cleanup is done. */
  public void finish() throws Exception {
    var cleanup = ending.orElseThrow();
    assertThat(cleanup.isDone()).as("the cleanup is done before the step goes on").isFalse();
    mayGoOn.countDown();
    cleanup.await(BOUND);
  }

  @Override
  public void close() {
    mayGoOn.countDown();
    ending.ifPresent(BoundedTask::close);
  }

  private static void awaitWithinTheBound(CountDownLatch latch) {
    try {
      assertThat(latch.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }
}
