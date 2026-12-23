package com.streamarr.server.support;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;

/**
 * Runs a task on its own virtual thread and waits for it with a bound. A task that outlives its
 * bound, or a wait that is interrupted, interrupts the task and waits a bound for its thread to
 * stop, so a stuck task fails its test instead of outliving it.
 */
public final class BoundedTask<T> implements AutoCloseable {

  private static final Duration CLOSE_BOUND = Duration.ofSeconds(5);

  private final Thread thread;
  private final CompletableFuture<T> result;

  private BoundedTask(Thread thread, CompletableFuture<T> result) {
    this.thread = thread;
    this.result = result;
  }

  public static <T> BoundedTask<T> start(Callable<T> task) {
    var result = new CompletableFuture<T>();
    var thread =
        Thread.ofVirtual()
            .start(() -> {
              try {
                result.complete(task.call());
              } catch (Throwable failure) {
                result.completeExceptionally(failure);
              }
            });
    return new BoundedTask<>(thread, result);
  }

  public static BoundedTask<Void> start(Action action) {
    return start(() -> {
      action.run();
      return null;
    });
  }

  public static void runWithin(Duration bound, Action action) throws Exception {
    try (var task = start(action)) {
      task.await(bound);
    }
  }

  /** Returns whether the task has finished, with a result or a failure. */
  public boolean isDone() {
    return result.isDone();
  }

  /** Returns whether the task's thread is parked, for example waiting for a lock or a permit. */
  public boolean isWaiting() {
    var state = thread.getState();
    return state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING;
  }

  /** Returns whether the task's thread waits to enter a monitor that another thread holds. */
  public boolean isBlockedOnAMonitor() {
    return thread.getState() == Thread.State.BLOCKED;
  }

  /**
   * Returns whether the task's thread waits to enter the synchronized method, which another thread
   * keeps it from. A wait for any other monitor never counts.
   */
  public boolean isBlockedEntering(Class<?> type, String methodName) {
    var frames = List.of(thread.getStackTrace());
    return !frames.isEmpty()
        && isFrameOf(frames.getFirst(), type, methodName)
        && isBlockedOnAMonitor();
  }

  /**
   * Returns whether the task's thread waits for a {@link CountDownLatch} without a deadline. One
   * snapshot of the thread's stack answers, so a lock wait or a wait with a deadline never counts,
   * even when it comes just before or after a latch wait.
   */
  public boolean isAwaitingALatchWithoutDeadline() {
    var frames = List.of(thread.getStackTrace());
    return frames.stream().anyMatch(frame -> isFrameOf(frame, LockSupport.class, "park"))
        && frames.stream().anyMatch(frame -> isFrameOf(frame, CountDownLatch.class, "await"));
  }

  /**
   * Returns whether the task's thread waits for a {@link CountDownLatch} with a deadline, from one
   * snapshot of the thread's stack.
   */
  public boolean isAwaitingALatchWithDeadline() {
    return isAwaitingALatchWithDeadline(thread);
  }

  /** Returns whether the thread waits for a {@link CountDownLatch} with a deadline. */
  public static boolean isAwaitingALatchWithDeadline(Thread thread) {
    var frames = List.of(thread.getStackTrace());
    return frames.stream().anyMatch(frame -> isFrameOf(frame, LockSupport.class, "parkNanos"))
        && frames.stream().anyMatch(frame -> isFrameOf(frame, CountDownLatch.class, "await"));
  }

  private static boolean isFrameOf(StackTraceElement frame, Class<?> type, String methodName) {
    return frame.getClassName().equals(type.getName()) && frame.getMethodName().equals(methodName);
  }

  /** Interrupts the task's thread, as a stopping server interrupts its workers. */
  public void interrupt() {
    thread.interrupt();
  }

  /**
   * Returns the task's result or rethrows its own failure. The task gets the same bound again to
   * stop after its interrupt.
   */
  public T await(Duration bound) throws Exception {
    try {
      return result.get(bound.toNanos(), TimeUnit.NANOSECONDS);
    } catch (TimeoutException _) {
      stop(bound);
      throw new AssertionError("Task did not finish within " + bound);
    } catch (InterruptedException interrupted) {
      stop(bound);
      throw interrupted;
    } catch (ExecutionException failure) {
      throw switch (failure.getCause()) {
        case Error error -> throw error;
        case Exception exception -> exception;
        default -> failure;
      };
    }
  }

  @Override
  public void close() {
    stop(CLOSE_BOUND);
  }

  private void stop(Duration bound) {
    thread.interrupt();
    boolean stopped;
    try {
      stopped = thread.join(bound);
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      stopped = !thread.isAlive();
    }

    if (!stopped) {
      throw new AssertionError("Task did not stop within " + bound + " of its interrupt");
    }
  }

  @FunctionalInterface
  public interface Action {

    void run() throws Exception;
  }
}
