package com.streamarr.server.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Starts segment requests and tells a test when one of them waits for its segment. The request
 * itself gives the signal, on its own thread, so requests that run at the same time never mix.
 */
public final class SegmentRequestWaits {

  private static final Duration BOUND = Duration.ofSeconds(5);

  private final ThreadLocal<Signal> signalOfThisThread = new ThreadLocal<>();
  private final Map<BoundedTask<SegmentDelivery>, Signal> signals = new ConcurrentHashMap<>();

  /** The nano clock for the coordinator, which a request reads right before it waits. */
  public long nanoTime() {
    signalOfThisThread().ifPresent(Signal::waits);
    return System.nanoTime();
  }

  /**
   * The segment store calls this when it looks for a segment, which a request does before it waits.
   */
  public void looks() {
    signalOfThisThread().ifPresent(Signal::looks);
  }

  private Optional<Signal> signalOfThisThread() {
    return Optional.ofNullable(signalOfThisThread.get());
  }

  public BoundedTask<SegmentDelivery> start(Callable<SegmentDelivery> request) {
    var signal = new Signal();
    var task =
        BoundedTask.start(() -> {
          signalOfThisThread.set(signal);
          try {
            return request.call();
          } finally {
            signal.ends();
          }
        });
    signals.put(task, signal);
    return task;
  }

  /** Returns once the request waits for its segment, and fails when it ends without that. */
  public BoundedTask<SegmentDelivery> awaitWaiting(BoundedTask<SegmentDelivery> request) {
    assertThat(signals.get(request).waiting())
        .as("the request waits for its segment")
        .succeedsWithin(BOUND)
        .isEqualTo(true);
    return request;
  }

  /** Lets the next {@link #awaitWaiting} return only once the request has begun another wait. */
  public void forgetWait(BoundedTask<SegmentDelivery> request) {
    signals.get(request).forgetWait();
  }

  /** Holds the waiting request at its next look until {@link #letLook}, so another looks first. */
  public void holdAtTheNextLook(BoundedTask<SegmentDelivery> request) {
    signals.get(request).holdAtTheNextLook();
  }

  public void letLook(BoundedTask<SegmentDelivery> request) {
    signals.get(request).letLook();
  }

  // Each look for the segment begins a new answer, which says whether the request waited after it.
  private static final class Signal {

    private final AtomicReference<CompletableFuture<Boolean>> waiting =
        new AtomicReference<>(new CompletableFuture<>());
    private final AtomicReference<CountDownLatch> hold =
        new AtomicReference<>(new CountDownLatch(0));

    void holdAtTheNextLook() {
      hold.set(new CountDownLatch(1));
    }

    void letLook() {
      hold.get().countDown();
    }

    private void awaitTheEndOfTheHold() {
      try {
        assertThat(hold.get().await(BOUND.toNanos(), TimeUnit.NANOSECONDS))
            .as("the test let the held request look")
            .isTrue();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AssertionError("Interrupted while a test held the request", interrupted);
      }
    }

    CompletableFuture<Boolean> waiting() {
      return waiting.get();
    }

    void looks() {
      waiting.updateAndGet(answer -> answer.isDone() ? new CompletableFuture<>() : answer);
      awaitTheEndOfTheHold();
    }

    void waits() {
      waiting.get().complete(true);
    }

    void forgetWait() {
      waiting.set(new CompletableFuture<>());
    }

    void ends() {
      waiting.getAndSet(CompletableFuture.completedFuture(false)).complete(false);
    }
  }
}
