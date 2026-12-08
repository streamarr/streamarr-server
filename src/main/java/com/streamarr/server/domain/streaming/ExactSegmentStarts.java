package com.streamarr.server.domain.streaming;

import java.util.List;
import lombok.NonNull;

/**
 * Where each segment starts on the zero-based timeline, in ticks of {@code timeBase}. A stream copy
 * starts each at its keyframe's stored tick, so no start is rounded; a plain grid that merges its
 * final slot counts whole seconds in the time base 1/1 (ADR 0093).
 */
public record ExactSegmentStarts(@NonNull List<Long> ticks, @NonNull Fraction timeBase) {

  public ExactSegmentStarts {
    ticks = List.copyOf(ticks);
    if (ticks.isEmpty() || ticks.getFirst() != 0) {
      throw new IllegalArgumentException("A segment list starts its first segment at zero");
    }

    for (var index = 1; index < ticks.size(); index++) {
      if (ticks.get(index) <= ticks.get(index - 1)) {
        throw new IllegalArgumentException(
            "Segment " + index + " must start after segment " + (index - 1));
      }
    }
  }
}
