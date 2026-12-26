package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.dispatched;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.serverConfigurationBuilder;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fixtures.WorkerContainerFixture;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.ProbeRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("IntegrationTest")
@DisplayName("Remote Worker Capacity Integration Tests")
class RemoteWorkerCapacityIT {
  @TempDir Path mediaRoot;

  @Test
  @DisplayName(
      "Should hold the background probe unit until the probe stops in the worker when a running"
          + " probe is cancelled")
  void shouldHoldTheBackgroundProbeUnitUntilTheProbeStopsInTheWorkerWhenARunningProbeIsCancelled()
      throws Exception {
    Files.writeString(mediaRoot.resolve("held.mkv"), "held media");
    var source = getClass().getResource("/BigBuckBunny_320x180_10s.mp4");
    assertThat(source).isNotNull();
    Files.copy(Path.of(source.toURI()), mediaRoot.resolve("next.mp4"));
    var request = request("held.mkv");
    var nextRequest = request("next.mp4");

    var configuration = serverConfigurationBuilder().address("127.0.0.1").build();
    var server = new WorkerSessionServer(configuration);
    try (var sessions =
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
                .backgroundProbeCapacity(1)
                .ffprobeScript(
                    """
                    for argument in "$@"; do
                      if [[ $argument == /media/held.mkv ]]; then
                        printf '%s' "$$" > /tmp/held-probe.tmp
                        mv /tmp/held-probe.tmp /tmp/held-probe
                        exec sleep 300
                      fi
                    done
                    """)
                .build()) {
      sessions.start();
      worker.start();
      var pending = dispatched(sessions.dispatchProbe(request));
      await().atMost(5, TimeUnit.SECONDS).until(worker::probeRunning);
      // Freeze the real producer and worker before cancellation can acknowledge its termination.
      worker.pause();
      try {
        assertThat(pending.cancel(true)).isTrue();
        assertThat(sessions.dispatchProbe(nextRequest))
            .as("The cancelled probe still runs in the frozen worker, so it keeps the only unit")
            .isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.WORKERS_BUSY));
      } finally {
        worker.unpause();
      }

      var next =
          dispatched(
              await()
                  .atMost(10, TimeUnit.SECONDS)
                  .until(
                      () -> sessions.dispatchProbe(nextRequest),
                      ProbeDispatch.Dispatched.class::isInstance));
      var result = next.get(10, TimeUnit.SECONDS).getResult();

      assertThat(worker.probeRunning())
          .as("The unit returns only after the cancelled probe stops")
          .isFalse();
      assertThat(result.getProbeAttemptId()).isEqualTo(nextRequest.getProbeAttemptId());
      assertThat(result.hasMedia()).as("The next probe must run in the released unit").isTrue();
      assertThat(result.getMedia().getStreamsList())
          .anySatisfy(stream -> assertThat(stream.getCodec()).isEqualTo("h264"));
    }
  }

  private ProbeRequest request(String relativeKey) {
    return ProbeRequest.newBuilder()
        .setProbeAttemptId(toProto(UUID.randomUUID()))
        .setProbeVersion(ProbeVersion.CURRENT)
        .setSource(
            MediaSourceRef.newBuilder()
                .setSourceNamespaceId(toProto(SOURCE_NAMESPACE_ID))
                .setRelativeKey(relativeKey))
        .build();
  }
}
