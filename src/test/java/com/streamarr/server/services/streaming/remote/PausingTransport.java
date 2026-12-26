package com.streamarr.server.services.streaming.remote;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/** A slow connection to one worker: it holds one command that the server writes until released. */
final class PausingTransport implements StreamObserver<EstablishWorkerSessionResponse> {

  private static final Duration BOUND = Duration.ofSeconds(5);

  private final CountDownLatch paused = new CountDownLatch(1);
  private final CountDownLatch released = new CountDownLatch(1);
  private volatile Predicate<EstablishWorkerSessionResponse> pausesAt = _ -> false;

  /** Holds the next command that matches. */
  void pauseAt(Predicate<EstablishWorkerSessionResponse> command) {
    pausesAt = command;
  }

  void awaitPausedCommand() throws InterruptedException {
    assertThat(paused.await(BOUND.toSeconds(), TimeUnit.SECONDS))
        .as("the server is writing the command")
        .isTrue();
  }

  void release() {
    released.countDown();
  }

  @Override
  public void onNext(EstablishWorkerSessionResponse command) {
    if (!pausesAt.test(command)) {
      return;
    }

    pausesAt = _ -> false;
    paused.countDown();
    try {
      assertThat(released.await(BOUND.toSeconds(), TimeUnit.SECONDS))
          .as("the test released the command")
          .isTrue();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public void onError(Throwable failure) {
    // The worker records how the session ended.
  }

  @Override
  public void onCompleted() {
    // The worker records how the session ended.
  }
}
