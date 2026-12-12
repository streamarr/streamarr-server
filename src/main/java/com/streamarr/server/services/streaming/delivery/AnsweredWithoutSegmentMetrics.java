package com.streamarr.server.services.streaming.delivery;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.NonNull;
import org.springframework.stereotype.Component;

/**
 * Counts the segment requests that the server answered without a segment, under one metric name.
 * The {@code cause} label names why the server answered without one. Only a cause with a method
 * here counts.
 */
@Component
public class AnsweredWithoutSegmentMetrics {

  private static final String ANSWERED_WITHOUT_SEGMENT =
      "streamarr.streaming.segment_requests_answered_without_segment";

  private final Counter passedOver;

  public AnsweredWithoutSegmentMetrics(@NonNull MeterRegistry meterRegistry) {
    passedOver =
        Counter.builder(ANSWERED_WITHOUT_SEGMENT)
            .description(
                "Segment requests that the server answered without a segment, by the cause")
            .tag("cause", "passed_over")
            .register(meterRegistry);
  }

  /** A job attempt passed over the audio rendition's segment, so no job attempt will store it. */
  void countPassedOver() {
    passedOver.increment();
  }
}
