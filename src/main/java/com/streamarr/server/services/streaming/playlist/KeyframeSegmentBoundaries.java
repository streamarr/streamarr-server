package com.streamarr.server.services.streaming.playlist;

import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.MediaSegmentTimeline;
import com.streamarr.server.domain.streaming.StreamCopySegments;
import java.util.ArrayList;
import lombok.NonNull;

/**
 * Applies ADR 0093's boundary rule to a source's keyframe positions, as the worker's producer
 * applies it to a stream copy on the stream session's segment list.
 */
public final class KeyframeSegmentBoundaries {

  private KeyframeSegmentBoundaries() {}

  public static StreamCopySegments forStreamCopy(
      @NonNull KeyframePositions positions, int periodSeconds) {
    if (periodSeconds <= 0) {
      throw new IllegalArgumentException("Period must be positive, got: " + periodSeconds);
    }

    var keyframes = positions.keyframes();
    var openingKeyframes = new ArrayList<Integer>();
    var openSlot = -1L;
    var openStart = 0L;
    for (var index = 0; index < keyframes.size(); index++) {
      var presentationTime = keyframes.get(index).presentationTime();
      if (index > 0 && presentationTime < keyframes.get(index - 1).presentationTime()) {
        return new StreamCopySegments.PresentationTimeRegressed(index);
      }

      if (isOutOfRange(presentationTime, positions.timeBaseNumerator())) {
        return new StreamCopySegments.PresentationTimeOutOfRange(index);
      }

      // A keyframe in the open segment's slot joins that segment, and one before zero opens none.
      var slot = slotOf(presentationTime, positions, periodSeconds);
      if (slot <= openSlot || slot < 0) {
        continue;
      }

      var opensALaterSegment = !openingKeyframes.isEmpty();
      if (opensALaterSegment && isTooSoonAfter(openStart, presentationTime, positions)) {
        continue;
      }

      if (isOutOfRange(keyframes.get(index).decodeTime(), positions.timeBaseNumerator())) {
        return new StreamCopySegments.DecodeTimeOutOfRange(index);
      }

      openingKeyframes.add(index);
      openSlot = slot;
      if (opensALaterSegment) {
        openStart = presentationTime;
      }
    }

    return new StreamCopySegments.Starts(openingKeyframes);
  }

  // Both times lie in range and the later one presents at or after the earlier one, so neither
  // product overflows.
  private static boolean isTooSoonAfter(
      long segmentStart, long presentationTime, KeyframePositions positions) {
    var elapsed = (presentationTime - segmentStart) * positions.timeBaseNumerator();
    var minimum =
        MediaSegmentTimeline.StreamCopy.MINIMUM_SEGMENT_DURATION.toSeconds()
            * positions.timeBaseDenominator();
    return elapsed < minimum;
  }

  private static boolean isOutOfRange(long ticks, int timeBaseNumerator) {
    return ticks > Long.MAX_VALUE / timeBaseNumerator || ticks < Long.MIN_VALUE / timeBaseNumerator;
  }

  private static long slotOf(
      long presentationTime, KeyframePositions positions, int periodSeconds) {
    return Math.floorDiv(
        Math.multiplyExact(presentationTime, positions.timeBaseNumerator()),
        (long) periodSeconds * positions.timeBaseDenominator());
  }
}
