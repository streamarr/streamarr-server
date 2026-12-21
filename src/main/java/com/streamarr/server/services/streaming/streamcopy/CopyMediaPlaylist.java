package com.streamarr.server.services.streaming.streamcopy;

import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.MediaSegmentTimeline;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.segment.ExtinfDurations;
import com.streamarr.server.services.streaming.segment.MediaSegmentTimelines;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import lombok.Builder;
import lombok.NonNull;

/**
 * The segments a stream copy's media playlist lists, with the EXTINF and EXT-X-TARGETDURATION it
 * writes, over which a measured copy's bandwidth is counted (ADR 0054). Each segment takes its
 * audio from its exact start, in ticks of {@code startTimeBase}, to the next's (ADR 0093).
 */
public record CopyMediaPlaylist(
    @NonNull List<Segment> segments, int targetDurationSeconds, @NonNull Fraction startTimeBase) {

  private static final Fraction WHOLE_SECONDS = new Fraction(1, 1);

  /** The media playlist of a source that a stream copy cannot open at its keyframes. */
  static final CopyMediaPlaylist UNKNOWN = new CopyMediaPlaylist(List.of(), 0, WHOLE_SECONDS);

  public CopyMediaPlaylist {
    segments = List.copyOf(segments);
  }

  /**
   * A media segment that opens in the keyframe interval at {@code openingKeyframeIndex}, at its
   * keyframe for a stream copy, starts {@code startTicks} into the media and lasts {@code
   * extinfSeconds} as the media playlist writes it.
   */
  @Builder
  public record Segment(
      int openingKeyframeIndex, long startTicks, @NonNull BigDecimal extinfSeconds) {}

  /** The media playlist that a stream copy of the source would list. */
  public static CopyMediaPlaylist of(
      @NonNull MediaProbe source, @NonNull StreamingProperties properties) {
    var positions = source.keyframes().usablePositions();
    if (positions.isEmpty()) {
      return UNKNOWN;
    }

    return MediaSegmentTimelines.streamCopyOf(source, properties)
        .map(timeline -> of(timeline, positions.get()))
        .orElse(UNKNOWN);
  }

  static CopyMediaPlaylist of(
      @NonNull MediaSegmentTimeline.StreamCopy timeline, @NonNull KeyframePositions positions) {
    if (timeline.mediaSegmentCount() == 0) {
      return UNKNOWN;
    }

    var durations = ExtinfDurations.of(timeline);
    var starts = timeline.exactStartsIn(positions);
    var segments = new ArrayList<Segment>();
    for (var index = 0; index < durations.size(); index++) {
      segments.add(
          Segment.builder()
              .openingKeyframeIndex(timeline.openingKeyframes().get(index).keyframeIndex())
              .startTicks(starts.ticks().get(index))
              .extinfSeconds(durations.get(index))
              .build());
    }

    return new CopyMediaPlaylist(
        segments, ExtinfDurations.targetDurationSeconds(timeline, durations), starts.timeBase());
  }

  /**
   * The media playlist of a copied track beside an encode of the source: the encode's segments on
   * the plain grid, each opening in the keyframe interval that holds its start.
   */
  public static CopyMediaPlaylist ofEncode(
      @NonNull MediaProbe source, @NonNull MediaSegmentTimeline.PlainGrid grid) {
    return source
        .keyframes()
        .usablePositions()
        .map(positions -> onGrid(grid, positions))
        .orElse(UNKNOWN);
  }

  private static CopyMediaPlaylist onGrid(
      MediaSegmentTimeline.PlainGrid grid, KeyframePositions positions) {
    var durations = ExtinfDurations.of(grid);
    var segments = new ArrayList<Segment>();
    var interval = 0;
    for (var index = 0; index < durations.size(); index++) {
      var startSeconds = grid.mediaSegmentStartSeconds(index);
      interval = intervalHolding(positions, Duration.ofSeconds(startSeconds), interval);
      segments.add(
          Segment.builder()
              .openingKeyframeIndex(interval)
              .startTicks(startSeconds)
              .extinfSeconds(durations.get(index))
              .build());
    }

    return new CopyMediaPlaylist(
        segments, ExtinfDurations.targetDurationSeconds(grid, durations), WHOLE_SECONDS);
  }

  // Rounding up keeps out a keyframe that presents a fraction of a nanosecond after the start.
  private static int intervalHolding(KeyframePositions positions, Duration start, int from) {
    var keyframes = positions.keyframes();
    var interval = from;
    while (interval + 1 < keyframes.size()
        && positions
                .timeOf(keyframes.get(interval + 1).presentationTime(), RoundingMode.CEILING)
                .compareTo(start)
            <= 0) {
      interval++;
    }

    return interval;
  }

  int segmentCount() {
    return segments.size();
  }

  /** The sum of the EXTINF durations that the media playlist writes. */
  BigDecimal durationSeconds() {
    return segments.stream().map(Segment::extinfSeconds).reduce(BigDecimal.ZERO, BigDecimal::add);
  }

  /** Whether the playlist lists a segment and lasts longer than zero seconds. */
  boolean isKnown() {
    return !segments.isEmpty() && durationSeconds().signum() > 0;
  }
}
