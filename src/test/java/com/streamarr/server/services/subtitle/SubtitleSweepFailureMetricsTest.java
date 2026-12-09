package com.streamarr.server.services.subtitle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
  @DisplayName("Should reject a missing meter registry when the sweep failure metrics are created")
  void shouldRejectMissingMeterRegistryWhenTheSweepFailureMetricsAreCreated() {
    assertThatThrownBy(() -> new SubtitleSweepFailureMetrics(null))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("meterRegistry");
  }

  @Test
  @DisplayName(
      "Should report the sweep's operation at zero on the contained failure metric when no folder"
          + " has been left")
  void shouldReportTheSweepsOperationAtZeroOnTheContainedFailureMetricWhenNoFolderHasBeenLeft() {
    var meterRegistry = new SimpleMeterRegistry();

    new SubtitleSweepFailureMetrics(meterRegistry);

    assertThat(meterRegistry.find("streamarr.streaming.contained_failures").counters())
        .extracting(counter -> counter.getId().getTag("operation"), Counter::count)
        .containsExactly(tuple("subtitle_attempt_folder_sweep", 0.0));
  }
}
