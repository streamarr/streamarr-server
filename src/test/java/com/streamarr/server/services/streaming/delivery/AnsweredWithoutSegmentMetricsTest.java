package com.streamarr.server.services.streaming.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Answered Without Segment Metrics Tests")
class AnsweredWithoutSegmentMetricsTest {

  @Test
  @DisplayName(
      "Should reject a missing meter registry when the answered-without-segment metrics are"
          + " created")
  void shouldRejectMissingMeterRegistryWhenTheAnsweredWithoutSegmentMetricsAreCreated() {
    assertThatThrownBy(() -> new AnsweredWithoutSegmentMetrics(null))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("meterRegistry");
  }

  @Test
  @DisplayName(
      "Should report every cause at zero when no segment request has been answered without a"
          + " segment")
  void shouldReportEveryCauseAtZeroWhenNoSegmentRequestHasBeenAnsweredWithoutASegment() {
    var meterRegistry = new SimpleMeterRegistry();

    new AnsweredWithoutSegmentMetrics(meterRegistry);

    assertThat(
            meterRegistry
                .find("streamarr.streaming.segment_requests_answered_without_segment")
                .counters())
        .extracting(counter -> counter.getId().getTag("cause"), Counter::count)
        .containsExactly(tuple("passed_over", 0.0));
  }
}
