package com.streamarr.server.config;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.subtitle.SubtitleExtractionVersion;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fixtures.LoopbackProbeWorker;
import com.streamarr.server.properties.SubtitleProperties;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.remote.WorkerSessionServer;
import com.streamarr.server.services.streaming.remote.WorkerSessions;
import com.streamarr.server.services.subtitle.SubtitleDocumentStore;
import com.streamarr.server.services.subtitle.SubtitleExtractionCapacity;
import com.streamarr.server.services.subtitle.SubtitleExtractionCapacitySource;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

@Tag("UnitTest")
@DisplayName("Remote Subtitle Extraction Configuration Tests")
class RemoteSubtitleExtractionConfigurationTest {

  @TempDir Path sourceRoot;

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withUserConfiguration(
              WorkerSessionConfiguration.class, RemoteSubtitleExtractionConfiguration.class)
          .withBean(SegmentStore.class, FakeSegmentStore::new)
          .withBean(RuntimeStreamSessionRegistry.class, FakeRuntimeStreamSessionRegistry::new)
          .withBean(
              SubtitleDocumentStore.class,
              () ->
                  new SubtitleDocumentStore(
                      new SubtitleProperties(
                          sourceRoot.resolveSibling("subtitles").toString(), Duration.ofHours(1)),
                      new FakeServerSettingsRepository()))
          .withBean(MeterRegistry.class, SimpleMeterRegistry::new);

  @Test
  @DisplayName(
      "Should claim against the free units of connected workers in the source namespace when"
          + " subtitle extractions are due")
  void shouldClaimAgainstTheFreeUnitsOfConnectedWorkersInTheSourceNamespaceWhenExtractionsAreDue() {
    contextRunner
        .withPropertyValues(
            "streaming.worker-session.port=0",
            "streaming.remote.source-namespace-id=" + SOURCE_NAMESPACE_ID,
            "streaming.remote.source-root=" + sourceRoot)
        .run(context -> {
          var port = context.getBean(WorkerSessionServer.class).port();
          try (var _ =
              LoopbackProbeWorker.builder()
                  .sessions(context.getBean(WorkerSessions.class))
                  .port(port)
                  .probeVersion(ProbeVersion.CURRENT)
                  .subtitleExtractionVersion(SubtitleExtractionVersion.TEXT_SUBTITLES)
                  .subtitleExtractionCapacity(2)
                  .build()) {
            assertThat(
                    context
                        .getBean(SubtitleExtractionCapacitySource.class)
                        .subtitleExtractionCapacity())
                .isEqualTo(SubtitleExtractionCapacity.builder().freeUnits(2).build());
          }
        });
  }
}
