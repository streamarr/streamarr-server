package com.streamarr.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.BitrateScanChunkRequest;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.ProbeExecutionRequest;
import com.streamarr.server.domain.streaming.ProbePriority;
import com.streamarr.server.domain.streaming.StreamMeasurements;
import com.streamarr.server.exceptions.ProbeWorkersBusyException;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.probe.BitrateScanner;
import com.streamarr.server.services.streaming.probe.FfprobeService;
import com.streamarr.server.services.streaming.probe.KeyframePacketScanner;
import com.streamarr.server.services.streaming.remote.probe.RemoteFfprobeService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

@Tag("UnitTest")
@DisplayName("Ffprobe configuration tests")
class FfprobeConfigurationTest {

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withUserConfiguration(RemoteProbeConfiguration.class, WorkerSessionConfiguration.class)
          .withBean(SegmentStore.class, FakeSegmentStore::new)
          .withBean(RuntimeStreamSessionRegistry.class, FakeRuntimeStreamSessionRegistry::new)
          .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
          .withPropertyValues(
              "streaming.worker-session.port=0",
              "streaming.remote.source-namespace-id=cccccccc-cccc-cccc-cccc-cccccccccccc",
              "streaming.remote.source-root=/media");

  @Test
  @DisplayName(
      "Should bound a bitrate scan chunk by the measured keyframe interval limit of probe reports"
          + " when the limit is configured")
  void shouldBoundBitrateScanChunkByMeasuredKeyframeIntervalLimitOfProbeReportsWhenConfigured() {
    contextRunner
        .withPropertyValues(
            "streaming.worker-session.probe-report.measured-keyframe-interval-limit=1234")
        .run(context ->
            assertThat(context.getBean(BitrateScanner.class).measuredKeyframeIntervalLimit())
                .isEqualTo(1_234));
  }

  @Test
  @DisplayName("Should use worker probing when the server starts")
  void shouldUseWorkerProbingWhenTheServerStarts() {
    contextRunner.run(context -> {
      assertThat(context)
          .hasNotFailed()
          .hasSingleBean(FfprobeService.class)
          .hasSingleBean(KeyframePacketScanner.class)
          .hasSingleBean(BitrateScanner.class);
      var service = context.getBean(FfprobeService.class);
      assertThat(service).isInstanceOf(RemoteFfprobeService.class);
      var request =
          ProbeExecutionRequest.builder()
              .sourcePath(Path.of("/media/movie.mkv"))
              .attemptId(UUID.randomUUID())
              .probeVersion(1)
              .priority(ProbePriority.BACKGROUND)
              .build();

      assertThatThrownBy(() -> service.probe(request))
          .as("No worker is connected to probe the source")
          .isInstanceOf(ProbeWorkersBusyException.class);
      var scanner = context.getBean(KeyframePacketScanner.class);
      assertThatThrownBy(() -> scanner.scanKeyframePackets(request))
          .as("No worker is connected to scan the source")
          .isInstanceOf(ProbeWorkersBusyException.class);
      var chunk =
          BitrateScanChunkRequest.builder()
              .sourcePath(Path.of("/media/movie.mkv"))
              .attemptId(UUID.randomUUID())
              .measurementVersion(StreamMeasurements.CURRENT_VERSION)
              .measuredStreamIndexes(List.of(0))
              .timeBaseNumerator(1)
              .timeBaseDenominator(90_000)
              .keyframes(List.of(new KeyframePosition(0, 0)))
              .end(Optional.empty())
              .firstChunk(true)
              .build();
      var bitrateScanner = context.getBean(BitrateScanner.class);
      assertThatThrownBy(() -> bitrateScanner.scanChunk(chunk))
          .as("No worker is connected to measure the chunk")
          .isInstanceOf(ProbeWorkersBusyException.class);
    });
  }
}
