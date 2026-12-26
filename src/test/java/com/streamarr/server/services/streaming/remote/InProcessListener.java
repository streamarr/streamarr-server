package com.streamarr.server.services.streaming.remote;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeSegmentStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * Serves worker sessions without a socket. A worker calls the gRPC service that the sessions hand
 * this listener when they start, as the network listener would.
 */
final class InProcessListener implements WorkerSessions.Listener {

  private WorkerSessions sessions;
  private WorkerSessionGrpcService service;

  private InProcessListener() {}

  /** The default configuration, a fake segment store, meters and an event capture. */
  static WorkerSessions.WorkerSessionsBuilder defaultSessions() {
    return WorkerSessions.builder()
        .stillRegistered(_ -> true)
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

  @Override
  public void close() {
    // Nothing to release: no socket was opened.
  }
}
