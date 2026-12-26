package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.serverConfigurationBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.services.streaming.remote.WorkerSessionServer;
import com.streamarr.server.services.streaming.remote.WorkerSessionServerConfiguration;
import com.streamarr.server.services.streaming.remote.WorkerSessions;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Loopback Probe Worker Tests")
class LoopbackProbeWorkerTest {

  private static final WorkerSessionServerConfiguration CONFIGURATION =
      serverConfigurationBuilder().build();

  private final WorkerSessionServer server = new WorkerSessionServer(CONFIGURATION);

  @Test
  @DisplayName("Should end the worker session when closing is interrupted")
  void shouldEndTheWorkerSessionWhenClosingIsInterrupted() throws Exception {
    try (var sessions = sessions()) {
      sessions.start();
      var worker = worker(server, sessions);
      try {
        Thread.currentThread().interrupt();
        assertThatThrownBy(worker::close).isExactlyInstanceOf(InterruptedException.class);
        assertThat(worker.terminated().get(5, TimeUnit.SECONDS)).isNotNull();
      } finally {
        Thread.interrupted();
        worker.disconnect();
      }
    }
  }

  private WorkerSessions sessions() {
    return WorkerSessions.builder()
        .stillRegistered(_ -> true)
        .eventPublisher(new CapturingEventPublisher())
        .configuration(CONFIGURATION)
        .listener(server)
        .segmentStore(new FakeSegmentStore())
        .meterRegistry(new SimpleMeterRegistry())
        .build();
  }

  private static LoopbackProbeWorker worker(WorkerSessionServer server, WorkerSessions sessions)
      throws Exception {
    return LoopbackProbeWorker.builder()
        .sessions(sessions)
        .port(server.port())
        .probeVersion(ProbeVersion.CURRENT)
        .backgroundProbeCapacity(1)
        .build();
  }
}
