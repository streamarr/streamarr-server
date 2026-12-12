package com.streamarr.server.domain.streaming;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import lombok.NonNull;

/** One file's FLAC measurement, independent of its packet measurement (ADR 0054). */
public sealed interface FlacMeasurement {

  enum Unavailable implements FlacMeasurement {
    FAILED_ATTEMPTS,
    INVALID_SAMPLE_RATE
  }

  record Track(@NonNull FlacOutput output, @NonNull MeasuredStream frames) {

    private boolean covers(int intervalCount) {
      return frames.timeBaseNumerator() == 1
          && frames.timeBaseDenominator() == output.samples().sampleRateHz()
          && frames.keyframeIntervalBytes().intervalCount() == intervalCount
          && frames.measuredDuration() > 0
          && frames.packetCount() > 0
          && frames.measuredBytes() > 0
          && frames.measuredBytes() == frames.keyframeIntervalBytes().total()
          && frames.packetCount() == frames.keyframeIntervalPacketCounts().total()
          && intervalsFitFrames();
    }

    private boolean intervalsFitFrames() {
      var largest = output.samples().largestFlacFrameBytes(output.channelLayout().getChannels());
      for (var i = 0; i < frames.keyframeIntervalBytes().intervalCount(); i++) {
        var bytes = frames.keyframeIntervalBytes().countOf(i);
        var count = frames.keyframeIntervalPacketCounts().countOf(i);
        if ((bytes == 0) != (count == 0) || Math.ceilDiv(bytes, largest) > count) {
          return false;
        }
      }

      return true;
    }
  }

  record Measured(@NonNull List<Track> tracks) implements FlacMeasurement {

    public Measured {
      tracks = List.copyOf(tracks);
    }

    /**
     * Each source audio stream occurs once, with frames and counts covering the entire timeline.
     */
    public boolean covers(@NonNull Collection<Integer> streamIndexes, int intervalCount) {
      var remaining = new HashSet<>(streamIndexes);
      if (remaining.isEmpty()) {
        return false;
      }

      for (var track : tracks) {
        if (!remaining.remove(track.frames().streamIndex()) || !track.covers(intervalCount)) {
          return false;
        }
      }

      return remaining.isEmpty();
    }
  }
}
