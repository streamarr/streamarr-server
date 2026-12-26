package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import lombok.RequiredArgsConstructor;

/**
 * A worker stream whose write of a matching command waits until the test releases it, so every
 * later command waits for the stream too.
 */
@RequiredArgsConstructor
final class ParkedWorkerStream implements StreamObserver<EstablishWorkerSessionResponse> {

  private final Predicate<EstablishWorkerSessionResponse> parksAt;
  private final CountDownLatch parked = new CountDownLatch(1);
  private final CountDownLatch released = new CountDownLatch(1);
  private final List<EstablishWorkerSessionResponse> commands = new CopyOnWriteArrayList<>();

  @Override
  public void onNext(EstablishWorkerSessionResponse command) {
    commands.add(command);
    if (!parksAt.test(command)) {
      return;
    }

    parked.countDown();
    try {
      assertThat(released.await(15, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  void awaitParked(Duration bound) throws InterruptedException {
    assertThat(parked.await(bound.toMillis(), TimeUnit.MILLISECONDS))
        .as("the server writes the command")
        .isTrue();
  }

  void release() {
    released.countDown();
  }

  List<String> variantCommands() {
    return commands.stream()
        .<String>mapMulti((command, names) -> {
          if (command.hasStartVariant()) {
            names.accept(
                "start " + fromProto(command.getStartVariant().getJob().getJobAttemptId()));
          }

          if (command.hasStopVariant()) {
            names.accept("stop " + fromProto(command.getStopVariant().getJobAttemptId()));
          }
        })
        .toList();
  }

  @Override
  public void onError(Throwable failure) {
    // The tests read only the commands that the server sends.
  }

  @Override
  public void onCompleted() {
    // The tests read only the commands that the server sends.
  }
}
