package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.serverConfigurationBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.streaming.ProbeExecutionRequest;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.ProbePriority;
import com.streamarr.server.exceptions.ProbeExecutionException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fixtures.WorkerContainerFixture;
import com.streamarr.server.services.streaming.remote.probe.RemoteFfprobeService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("IntegrationTest")
@DisplayName("Remote Probe Deadline")
class RemoteProbeDeadlineIT {
  @TempDir Path mediaRoot;

  @Test
  @DisplayName("Should stop a hung native probe and reuse the worker when its deadline expires")
  void shouldStopHungNativeProbeAndReuseWorkerWhenDeadlineExpires() throws Exception {
    Files.writeString(mediaRoot.resolve("held.mkv"), "held media");
    var source = getClass().getResource("/BigBuckBunny_320x180_10s.mp4");
    assertThat(source).isNotNull();
    Files.copy(Path.of(source.toURI()), mediaRoot.resolve("next.mp4"));
    var configuration = serverConfigurationBuilder().probeTimeout(Duration.ofSeconds(1)).build();
    var server = new WorkerSessionServer(configuration);
    try (var calls = Executors.newVirtualThreadPerTaskExecutor();
        var sessions =
            WorkerSessions.builder()
                .stillRegistered(_ -> true)
                .eventPublisher(new CapturingEventPublisher())
                .configuration(configuration)
                .listener(server)
                .segmentStore(new FakeSegmentStore())
                .meterRegistry(new SimpleMeterRegistry())
                .build();
        var worker =
            WorkerContainerFixture.builder()
                .server(server)
                .sourceNamespaceId(SOURCE_NAMESPACE_ID)
                .sourceRoot(mediaRoot)
                .ffprobeScript(
                    """
                    for argument in "$@"; do
                      if [[ $argument == /media/held.mkv ]]; then
                        printf '%s' "$$" > /tmp/held-probe
                        exec sleep 300
                      fi
                    done
                    """)
                .build()) {
      sessions.start();
      worker.start();
      var service = new RemoteFfprobeService(sessions, SOURCE_NAMESPACE_ID, mediaRoot);
      var heldRequest = request("held.mkv");

      var pending = calls.submit(() -> service.probe(heldRequest));
      try {
        await()
            .alias("native probe start marker")
            .atMost(5, TimeUnit.SECONDS)
            .until(worker::probeStarted);
        assertThatThrownBy(() -> pending.get(5, TimeUnit.SECONDS))
            .hasCauseInstanceOf(ProbeExecutionException.class)
            .hasRootCauseInstanceOf(TimeoutException.class);
      } finally {
        pending.cancel(true);
      }

      await()
          .atMost(5, TimeUnit.SECONDS)
          .untilAsserted(() -> {
            assertThat(worker.probeRunning())
                .as("the worker must stop the hung native probe")
                .isFalse();
            assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID))
                .as("the worker must stay connected with its free slot")
                .isEqualTo(1);
          });

      var outcome = service.probe(request("next.mp4"));
      assertThat(outcome)
          .isInstanceOfSatisfying(
              ProbeOutcome.Success.class,
              success -> assertThat(success.mediaProbe().videoCodec()).isEqualTo("h264"));
    }
  }

  private ProbeExecutionRequest request(String filename) {
    return ProbeExecutionRequest.builder()
        .sourcePath(mediaRoot.resolve(filename))
        .attemptId(UUID.randomUUID())
        .probeVersion(ProbeVersion.CURRENT)
        .priority(ProbePriority.BACKGROUND)
        .build();
  }
}
