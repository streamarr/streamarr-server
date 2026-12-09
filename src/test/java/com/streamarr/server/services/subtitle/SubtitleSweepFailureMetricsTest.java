package com.streamarr.server.services.subtitle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Subtitle sweep failure metrics")
class SubtitleSweepFailureMetricsTest {

  @Test
  @DisplayName(
      "Should report the sweep's operations at zero on the contained failure metric when nothing"
          + " has failed")
  void shouldReportTheSweepsOperationsAtZeroOnTheContainedFailureMetricWhenNothingHasFailed() {
    var meterRegistry = new SimpleMeterRegistry();

    new SubtitleSweepFailureMetrics(meterRegistry);

    assertThat(meterRegistry.find("streamarr.streaming.contained_failures").counters())
        .extracting(counter -> counter.getId().getTag("operation"), Counter::count)
        .containsExactlyInAnyOrder(
            tuple("subtitle_attempt_folder_sweep", 0.0),
            tuple("subtitle_attempt_folder_sweep_run", 0.0));
  }
}
