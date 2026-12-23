package com.streamarr.server.services.streaming.remote;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeSegmentStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Serves worker sessions without a socket. A worker calls the gRPC service that the sessions hand
 * this listener when they start, as the network listener would.
 */
final class InProcessListener implements WorkerSessions.Listener {

  private WorkerSessions sessions;
  private WorkerSessionGrpcService service;
  private final CountDownLatch closeReached = new CountDownLatch(1);
  private final CountDownLatch closeRelease = new CountDownLatch(1);
  private volatile boolean holdsClose;

  private InProcessListener() {}

  /** The default configuration, a fake segment store, meters and an event capture. */
  static WorkerSessions.WorkerSessionsBuilder defaultSessions() {
    return WorkerSessions.builder()
        .configuration(WorkerSessionServerConfiguration.builder().build())
        .segmentStore(new FakeSegmentStore())
        .meterRegistry(new SimpleMeterRegistry())
        .eventPublisher(new CapturingEventPublisher());
  }

  static InProcessListener withDefaults() {
    return serving(defaultSessions());
  }

  /** Builds the sessions on a new listener and starts them. */
  static InProcessListener serving(WorkerSessions.WorkerSessionsBuilder sessions) {
    var listener = new InProcessListener();
    listener.sessions = sessions.listener(listener).build();
    try {
      listener.sessions.start();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }

    return listener;
  }

  WorkerSessions sessions() {
    return sessions;
  }

  WorkerSessionGrpcService service() {
    assertThat(service).as("The service that the sessions served").isNotNull();
    return service;
  }

  @Override
  public void serve(WorkerSessionGrpcService service) {
    this.service = service;
  }

  /** Makes the sessions' close wait here, as it does for calls that are slow to end. */
  void holdClose() {
    holdsClose = true;
  }

  void awaitClose() throws InterruptedException {
    assertThat(closeReached.await(5, TimeUnit.SECONDS))
        .as("the sessions closed their listener")
        .isTrue();
  }

  void releaseClose() {
    closeRelease.countDown();
  }

  // No socket was opened, so only a held close has anything to wait for.
  @Override
  public void close() {
    closeReached.countDown();
    if (!holdsClose) {
      return;
    }

    try {
      assertThat(closeRelease.await(5, TimeUnit.SECONDS))
          .as("the test released the held close")
          .isTrue();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }
}
