package com.streamarr.server.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fixtures.LoopbackProbeWorker;
import com.streamarr.server.properties.WorkerSessionProperties;
import com.streamarr.server.services.streaming.ConnectedWorkers;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.remote.WorkerSessionServer;
import com.streamarr.server.services.streaming.remote.WorkerSessions;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

@Tag("UnitTest")
@DisplayName("Worker Session Configuration Tests")
class WorkerSessionConfigurationTest {

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withUserConfiguration(WorkerSessionConfiguration.class)
          .withBean(SegmentStore.class, FakeSegmentStore::new)
          .withBean(RuntimeStreamSessionRegistry.class, FakeRuntimeStreamSessionRegistry::new)
          .withBean(MeterRegistry.class, SimpleMeterRegistry::new);

  @ParameterizedTest
  @CsvSource({
    "probe-timeout,0s",
    "probe-timeout,-1s",
    "keyframe-scan-timeout,0s",
    "keyframe-scan-timeout,-1s",
    "bitrate-scan-chunk-timeout,0s",
    "bitrate-scan-chunk-timeout,-1s",
    "probe-cancellation-timeout,0s",
    "probe-cancellation-timeout,-1s",
    "start-report-timeout,0s",
    "start-report-timeout,-1s",
    "keepalive.timeout,0s",
    "keepalive.timeout,-1s"
  })
  @DisplayName("Should reject a nonpositive worker session deadline when starting the listener")
  void shouldRejectNonpositiveWorkerSessionDeadlineWhenStartingListener(
      String property, String value) {
    contextRunner
        .withPropertyValues(
            "streaming.worker-session.port=0", "streaming.worker-session." + property + "=" + value)
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .rootCause()
              .isInstanceOf(IllegalArgumentException.class)
              .hasMessageContaining("must be positive");
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"-1s", "0s", "9999ms"})
  @DisplayName("Should reject a keepalive time shorter than ten seconds when starting the listener")
  void shouldRejectKeepaliveTimeShorterThanTenSecondsWhenStartingListener(String time) {
    contextRunner
        .withPropertyValues(
            "streaming.worker-session.port=0", "streaming.worker-session.keepalive.time=" + time)
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .rootCause()
              .isInstanceOf(IllegalArgumentException.class)
              .hasMessage("Worker keepalive time must be at least 10 seconds");
        });
  }

  @Test
  @DisplayName(
      "Should start the listener when the keepalive time is ten seconds and its timeout short")
  void shouldStartListenerWhenKeepaliveTimeIsTenSecondsAndItsTimeoutShort() {
    contextRunner
        .withPropertyValues(
            "streaming.worker-session.port=0",
            "streaming.worker-session.keepalive.time=10s",
            "streaming.worker-session.keepalive.timeout=1s")
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(WorkerSessionServer.class).port()).isPositive();
        });
  }

  @Test
  @DisplayName("Should report the direct memory in use and its limit when a worker is connected")
  void shouldReportDirectMemoryInUseAndItsLimitWhenWorkerIsConnected() {
    contextRunner
        .withPropertyValues("streaming.worker-session.port=0")
        .run(context -> {
          var meters = new SimpleMeterRegistry();
          context.getBeansOfType(MeterBinder.class).values().forEach(b -> b.bindTo(meters));
          var port = context.getBean(WorkerSessionServer.class).port();

          try (var _ =
              LoopbackProbeWorker.builder()
                  .sessions(context.getBean(WorkerSessions.class))
                  .port(port)
                  .probeVersion(ProbeVersion.CURRENT)
                  .build()) {
            var used = meters.get("streamarr.streaming.worker_sessions_direct_memory_used").gauge();
            var limit =
                meters.get("streamarr.streaming.worker_sessions_direct_memory_limit").gauge();

            assertThat(used.value()).isPositive().isLessThanOrEqualTo(limit.value());
          }
        });
  }

  @Test
  @DisplayName(
      "Should keep the worker keepalive at thirty seconds with a ten second timeout when none is"
          + " configured")
  void shouldKeepWorkerKeepaliveAtThirtySecondsWithTenSecondTimeoutWhenNoneIsConfigured() {
    contextRunner
        .withPropertyValues("streaming.worker-session.port=0")
        .run(context ->
            assertThat(context.getBean(WorkerSessionProperties.class).keepalive())
                .isEqualTo(
                    new WorkerSessionProperties.Keepalive(
                        Duration.ofSeconds(30), Duration.ofSeconds(10))));
  }

  @ParameterizedTest(name = "{0}={1}")
  @CsvSource({
    "keyframe-limit,0,Worker probe report keyframe limit must be positive",
    "keyframe-limit,-1,Worker probe report keyframe limit must be positive",
    "measured-keyframe-interval-limit,0,"
        + "Worker probe report measured keyframe interval limit must be positive",
    "measured-keyframe-interval-limit,-1,"
        + "Worker probe report measured keyframe interval limit must be positive",
    "length-limit,0B,Worker probe report length limit must be positive",
    "length-limit,-1B,Worker probe report length limit must be positive",
    "result-length-limit,0B,Worker probe report result length limit must be positive",
    "result-length-limit,-1B,Worker probe report result length limit must be positive",
    "idle-timeout,0s,Worker probe report idle timeout must be positive",
    "idle-timeout,-1s,Worker probe report idle timeout must be positive",
    "memory-budget,0B,Worker probe report memory budget must be positive",
    "memory-budget,-1B,Worker probe report memory budget must be positive"
  })
  @DisplayName("Should reject a nonpositive probe report setting when starting the listener")
  void shouldRejectNonpositiveProbeReportSettingWhenStartingListener(
      String property, String value, String message) {
    contextRunner
        .withPropertyValues(
            "streaming.worker-session.port=0",
            "streaming.worker-session.probe-report." + property + "=" + value)
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .rootCause()
              .isInstanceOf(IllegalArgumentException.class)
              .hasMessage(message);
        });
  }

  @Test
  @DisplayName(
      "Should reject a probe report length limit below the limit of one message when starting the"
          + " listener")
  void shouldRejectProbeReportLengthLimitBelowLimitOfOneMessageWhenStartingListener() {
    contextRunner
        .withPropertyValues(
            "streaming.worker-session.port=0",
            "streaming.worker-session.probe-report.length-limit=131071B")
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .rootCause()
              .isInstanceOf(IllegalArgumentException.class)
              .hasMessage("Worker probe report length limit must be at least 131072 bytes");
        });
  }

  @Test
  @DisplayName(
      "Should reject a probe report result length limit below 48KB when starting the listener")
  void shouldRejectProbeReportResultLengthLimitBelow48KilobytesWhenStartingListener() {
    contextRunner
        .withPropertyValues(
            "streaming.worker-session.port=0",
            "streaming.worker-session.probe-report.result-length-limit=49151B")
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .rootCause()
              .isInstanceOf(IllegalArgumentException.class)
              .hasMessage("Worker probe report result length limit must be at least 49152 bytes");
        });
  }

  @Test
  @DisplayName(
      "Should reject a probe report result length limit above the length limit when starting the"
          + " listener")
  void shouldRejectProbeReportResultLengthLimitAboveLengthLimitWhenStartingListener() {
    contextRunner
        .withPropertyValues(
            "streaming.worker-session.port=0",
            "streaming.worker-session.probe-report.length-limit=1MB",
            "streaming.worker-session.probe-report.result-length-limit=1048577B")
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .rootCause()
              .isInstanceOf(IllegalArgumentException.class)
              .hasMessage(
                  "Worker probe report result length limit must be at most the probe report"
                      + " length limit");
        });
  }

  @Test
  @DisplayName(
      "Should reject a probe report memory budget below the length limit plus the result length"
          + " limit when starting the listener")
  void shouldRejectProbeReportMemoryBudgetBelowLengthLimitPlusResultLimitWhenStartingListener() {
    contextRunner
        .withPropertyValues(
            "streaming.worker-session.port=0",
            "streaming.worker-session.probe-report.length-limit=1MB",
            "streaming.worker-session.probe-report.result-length-limit=128KB",
            "streaming.worker-session.probe-report.memory-budget=1179647B")
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .rootCause()
              .isInstanceOf(IllegalArgumentException.class)
              .hasMessage(
                  "Worker probe report memory budget must be at least the probe report length"
                      + " limit plus the result length limit");
        });
  }

  @Test
  @DisplayName(
      "Should start the listener when the probe report length limit is the limit of one message"
          + " and the memory budget is that limit plus the result length limit")
  void shouldStartListenerWhenLengthLimitIsLimitOfOneMessageAndBudgetIsItPlusResultLimit() {
    contextRunner
        .withPropertyValues(
            "streaming.worker-session.port=0",
            "streaming.worker-session.probe-report.length-limit=128KB",
            "streaming.worker-session.probe-report.result-length-limit=48KB",
            "streaming.worker-session.probe-report.memory-budget=176KB")
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(WorkerSessionServer.class).port()).isPositive();
        });
  }

  @Test
  @DisplayName(
      "Should state the configured subtitle document, ASS document, PGS document and font length"
          + " limits when it accepts a worker session")
  void shouldStateTheConfiguredSubtitleDocumentAndFontLengthLimitsWhenItAcceptsAWorkerSession() {
    contextRunner
        .withPropertyValues(
            "streaming.worker-session.port=0",
            "subtitle-extraction.document-length-limit-bytes=1000",
            "subtitle-extraction.font-length-limit-bytes=2000",
            "subtitle-extraction.pgs-document-length-limit-bytes=3000",
            "subtitle-extraction.ass-document-length-limit-bytes=4000")
        .run(context -> {
          var port = context.getBean(WorkerSessionServer.class).port();
          try (var worker =
              LoopbackProbeWorker.builder()
                  .sessions(context.getBean(WorkerSessions.class))
                  .port(port)
                  .probeVersion(ProbeVersion.CURRENT)
                  .build()) {
            assertThat(worker.accepted().getSubtitleDocumentLengthLimitBytes()).isEqualTo(1000);
            assertThat(worker.accepted().getSubtitleFontLengthLimitBytes()).isEqualTo(2000);
            assertThat(worker.accepted().getSubtitlePgsDocumentLengthLimitBytes()).isEqualTo(3000);
            assertThat(worker.accepted().getSubtitleAssDocumentLengthLimitBytes()).isEqualTo(4000);
          }
        });
  }

  @ParameterizedTest
  @ValueSource(ints = {-1, 65536})
  @DisplayName("Should reject an invalid port when starting the worker listener")
  void shouldRejectInvalidPortWhenStartingWorkerListener(int port) {
    contextRunner
        .withPropertyValues("streaming.worker-session.port=" + port)
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .rootCause()
              .isInstanceOf(IllegalArgumentException.class)
              .hasMessage("Worker session port must be between 0 and 65535");
        });
  }

  @Test
  @DisplayName("Should select remote execution when no TLS configuration is supplied")
  void shouldSelectRemoteExecutionWhenNoTlsConfigurationIsSupplied() {
    contextRunner
        .withUserConfiguration(RemoteTranscodeConfiguration.class)
        .withPropertyValues(
            "streaming.worker-session.port=0",
            "streaming.remote.source-namespace-id=cccccccc-cccc-cccc-cccc-cccccccccccc",
            "streaming.remote.source-root=/media")
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context).hasSingleBean(WorkerSessionServer.class);
          assertThat(context.getBean(ConnectedWorkers.class))
              .isInstanceOf(RemoteTranscodeExecutor.class);
          assertThat(context.getBean(WorkerSessionServer.class).port()).isPositive();
        });
  }
}
