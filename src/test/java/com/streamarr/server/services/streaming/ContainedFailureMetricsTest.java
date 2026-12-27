package com.streamarr.server.services.streaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Contained Failure Metrics Tests")
class ContainedFailureMetricsTest {

  @Test
  @DisplayName(
      "Should reject a missing meter registry when the contained failure metrics are created")
  void shouldRejectMissingMeterRegistryWhenTheContainedFailureMetricsAreCreated() {
    assertThatThrownBy(() -> new ContainedFailureMetrics(null))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("meterRegistry");
  }

  @Test
  @DisplayName("Should report each of its own operations at zero when no failure has been counted")
  void shouldReportEachOfItsOwnOperationsAtZeroWhenNoFailureHasBeenCounted() {
    var meterRegistry = new SimpleMeterRegistry();

    new ContainedFailureMetrics(meterRegistry);

    assertThat(meterRegistry.find("streamarr.streaming.contained_failures").counters())
        .extracting(counter -> counter.getId().getTag("operation"), Counter::count)
        .containsExactlyInAnyOrder(
            tuple("learned_stream_end_store", 0.0),
            tuple("segment_upload_discard", 0.0),
            tuple("retention_read", 0.0),
            tuple("stored_progress_read", 0.0),
            tuple("disk_space_read", 0.0),
            tuple("subtitle_extraction_notice", 0.0),
            tuple("removed_media_file_read", 0.0),
            tuple("upload_budget_use_notice", 0.0));
  }
}
