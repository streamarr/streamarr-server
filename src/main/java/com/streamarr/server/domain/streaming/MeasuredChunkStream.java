package com.streamarr.server.domain.streaming;

import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * One stream's packets in one bitrate scan chunk (ADR 0054), with its bytes and packets in each
 * keyframe interval. {@code packetTimes} counts the stream's time-base ticks, empty without
 * packets.
 */
@Builder
public record MeasuredChunkStream(
    int streamIndex,
    long measuredBytes,
    long packetCount,
    int timeBaseNumerator,
    int timeBaseDenominator,
    @NonNull Optional<PacketTimes> packetTimes,
    @NonNull Optional<FlacOutput> flacOutput,
    @NonNull KeyframeIntervalCounts keyframeIntervalBytes,
    @NonNull KeyframeIntervalCounts keyframeIntervalPacketCounts) {

  public static MeasuredChunkStreamBuilder builder() {
    return new MeasuredChunkStreamBuilder().flacOutput(Optional.empty());
  }

  /** The stream's earliest presentation time in the chunk and the end of its last packet. */
  public record PacketTimes(long firstPresentationTime, long endTime) {}
}
