package com.streamarr.server.services.streaming.streamcopy;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.MeasuredStream;
import com.streamarr.server.services.streaming.segment.EncodedAudioFrames;
import com.streamarr.server.services.streaming.segment.PeakSegmentBitRate.SegmentSize;
import com.streamarr.server.services.streaming.segment.SegmentFraming;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * The bytes that each media segment of a measured stream copy delivers for one track: the track's
 * measured bytes and samples in the segment's keyframe intervals, plus the segment's framing (ADR
 * 0054).
 */
final class CopySegmentSizes {

  // ADR 0054: an encoded audio rendition's peak is 1.2 × its bitrate, the headroom that ADR 0044
  // gives every encoded rate, except a FLAC encode's, which has no target bitrate.
  private static final BigDecimal ENCODED_AUDIO_PEAK_HEADROOM = new BigDecimal("1.2");

  private static final int NANOSECOND_DIGITS = 9;

  private CopySegmentSizes() {}

  /**
   * Each segment's copied video: the keyframe intervals from its opening keyframe to the next
   * segment's, with the segment's own framing and the video track's.
   */
  static List<SegmentSize> video(MeasuredStream video, CopyMediaPlaylist playlist) {
    var keyframeCount = video.keyframeIntervalBytes().intervalCount();
    var sizes = new ArrayList<SegmentSize>();
    for (var segment = 0; segment < playlist.segmentCount(); segment++) {
      var intervals = videoIntervals(playlist, segment, keyframeCount);
      var bytes =
          SegmentFraming.segmentBytes(BigInteger.ONE)
              .add(trackBytes(video, intervals.first(), intervals.end()));
      sizes.add(
          sizeOf(bytes, samples(video, intervals.first(), intervals.end()), playlist, segment));
    }

    return sizes;
  }

  /**
   * Each segment's copied audio: the worker puts a sample in the last segment starting at or before
   * it, and the copy can snap a sample across a start, so the bound is every keyframe interval
   * overlapping the segment widened by an audio frame each side, plus the track's framing.
   */
  static List<SegmentSize> copiedAudio(
      MeasuredStream audio, KeyframePositions positions, CopyMediaPlaylist playlist) {
    var intervals = new AudioIntervals(positions, audioFrameTicks(audio, positions));
    var lastSegment = playlist.segmentCount() - 1;
    var first = 0;
    var end = 1;
    var sizes = new ArrayList<SegmentSize>();
    for (var segment = 0; segment <= lastSegment; segment++) {
      if (segment > 0) {
        first = intervals.firstEndingAfter(startEdge(positions, playlist, segment), first);
      }

      end =
          segment == lastSegment
              ? positions.keyframes().size()
              : intervals.endStartingBefore(startEdge(positions, playlist, segment + 1), end);

      sizes.add(
          sizeOf(trackBytes(audio, first, end), samples(audio, first, end), playlist, segment));
    }

    return sizes;
  }

  /**
   * Each segment's encoded audio from its exact start to the next one's: the frames over it, with
   * the priming in segment 0, one more that the snap can move, and their framing. A frame carries
   * 1.2 × the bitrate over its length (ADR 0054), or a FLAC encode's largest frame (#503).
   */
  static List<SegmentSize> encodedAudio(
      EncodedAudioFrames encoded, AudioDecision audio, CopyMediaPlaylist playlist) {
    var peakPayloadBytes = peakPayloadBytes(encoded, audio);
    var sizes = new ArrayList<SegmentSize>();
    for (var segment = 0; segment < playlist.segmentCount(); segment++) {
      var audioSeconds = audioSeconds(playlist, segment);
      var frames = encoded.over(audioSeconds, segment == 0).add(BigInteger.ONE);
      var framing = SegmentFraming.trackBytes(BigInteger.ONE, frames);
      var bytes = peakPayloadBytes.apply(frames).add(new BigDecimal(framing));
      sizes.add(new SegmentSize(bytes, playlist.segments().get(segment).extinfSeconds(), frames));
    }

    return sizes;
  }

  private static Function<BigInteger, BigDecimal> peakPayloadBytes(
      EncodedAudioFrames encoded, AudioDecision audio) {
    var largestLosslessFrameBytes = audio.largestLosslessFrameBytes();
    if (largestLosslessFrameBytes.isPresent()) {
      var frameBytes = BigInteger.valueOf(largestLosslessFrameBytes.getAsLong());
      return frames -> new BigDecimal(frames.multiply(frameBytes));
    }

    var bytesPerSecond =
        BigDecimal.valueOf(audio.bitrate())
            .multiply(ENCODED_AUDIO_PEAK_HEADROOM)
            .divide(BigDecimal.valueOf(Byte.SIZE));
    return frames -> bytesPerSecond.multiply(encoded.secondsOf(frames));
  }

  /**
   * Segment {@code N} holds the keyframe intervals from its opening keyframe to the next segment's;
   * segment 0 also holds those presenting before zero, and the last those at or after the media
   * end.
   */
  private static Intervals videoIntervals(
      CopyMediaPlaylist playlist, int segment, int keyframeCount) {
    var segments = playlist.segments();
    var first = 0;
    if (segment > 0) {
      first = segments.get(segment).openingKeyframeIndex();
    }

    var end = keyframeCount;
    if (segment + 1 < segments.size()) {
      end = segments.get(segment + 1).openingKeyframeIndex();
    }

    return new Intervals(first, end);
  }

  /**
   * One audio frame in ticks of the keyframe positions' time base: the audio stream's average
   * packet duration, rounded up. Zero for a stream without packets.
   */
  private static BigInteger audioFrameTicks(MeasuredStream audio, KeyframePositions positions) {
    if (audio.packetCount() == 0) {
      return BigInteger.ZERO;
    }

    var audioTicksTimesBases =
        BigInteger.valueOf(audio.measuredDuration())
            .multiply(BigInteger.valueOf(audio.timeBaseNumerator()))
            .multiply(BigInteger.valueOf(positions.timeBaseDenominator()));
    var packetsTimesBases =
        BigInteger.valueOf(audio.packetCount())
            .multiply(BigInteger.valueOf(audio.timeBaseDenominator()))
            .multiply(BigInteger.valueOf(positions.timeBaseNumerator()));
    return new BigDecimal(audioTicksTimesBases)
        .divide(new BigDecimal(packetsTimesBases), 0, RoundingMode.CEILING)
        .toBigIntegerExact();
  }

  /**
   * The seconds of audio in a segment: up to the next segment's start, rounded up, or for the last
   * segment the rest of the playlist from its start, rounded down.
   */
  private static BigDecimal audioSeconds(CopyMediaPlaylist playlist, int segment) {
    var segments = playlist.segments();
    var startTicks = segments.get(segment).startTicks();
    if (segment + 1 < segments.size()) {
      var ticks = segments.get(segment + 1).startTicks() - startTicks;
      return secondsOf(ticks, playlist, RoundingMode.CEILING);
    }

    return playlist.durationSeconds().subtract(secondsOf(startTicks, playlist, RoundingMode.FLOOR));
  }

  private static BigDecimal secondsOf(
      long ticks, CopyMediaPlaylist playlist, RoundingMode rounding) {
    var timeBase = playlist.startTimeBase();
    return new BigDecimal(
            BigInteger.valueOf(ticks).multiply(BigInteger.valueOf(timeBase.numerator())))
        .divide(BigDecimal.valueOf(timeBase.denominator()), NANOSECOND_DIGITS, rounding);
  }

  /**
   * Where segment {@code segment} starts, in ticks of the keyframe positions' time base times their
   * numerator, from its start in ticks of the playlist's own start time base.
   */
  private static BigInteger startEdge(
      KeyframePositions positions, CopyMediaPlaylist playlist, int segment) {
    var timeBase = playlist.startTimeBase();
    return BigInteger.valueOf(playlist.segments().get(segment).startTicks())
        .multiply(BigInteger.valueOf(timeBase.numerator()))
        .multiply(BigInteger.valueOf(positions.timeBaseDenominator()))
        .divide(BigInteger.valueOf(timeBase.denominator()));
  }

  /**
   * The keyframe intervals a copied audio track's samples can fill, with one audio frame of slack
   * each side; the first is open below and the last above. Times count ticks of the keyframe
   * positions' time base times their numerator, as segment start edges do.
   */
  private record AudioIntervals(KeyframePositions positions, BigInteger frameTicks) {

    /** The first interval from {@code from} on that ends more than one frame after the edge. */
    int firstEndingAfter(BigInteger edge, int from) {
      var first = from;
      while (first < lastInterval() && scaledTime(first + 1, frameTicks).compareTo(edge) <= 0) {
        first++;
      }

      return first;
    }

    /**
     * The end of the intervals from {@code from} on that start less than one frame past the edge.
     */
    int endStartingBefore(BigInteger edge, int from) {
      var end = from;
      while (end <= lastInterval() && scaledTime(end, frameTicks.negate()).compareTo(edge) < 0) {
        end++;
      }

      return end;
    }

    private int lastInterval() {
      return positions.keyframes().size() - 1;
    }

    private BigInteger scaledTime(int keyframe, BigInteger offset) {
      return BigInteger.valueOf(positions.keyframes().get(keyframe).presentationTime())
          .add(offset)
          .multiply(BigInteger.valueOf(positions.timeBaseNumerator()));
    }
  }

  /** A track's measured bytes in intervals {@code [first, end)} and its framing in one segment. */
  private static BigInteger trackBytes(MeasuredStream stream, int first, int end) {
    var bytes = 0L;
    for (var interval = first; interval < end; interval++) {
      bytes += stream.keyframeIntervalBytes().countOf(interval);
    }

    return BigInteger.valueOf(bytes)
        .add(SegmentFraming.trackBytes(BigInteger.ONE, samples(stream, first, end)));
  }

  /** A track's measured samples in intervals {@code [first, end)}. */
  private static BigInteger samples(MeasuredStream stream, int first, int end) {
    var samples = 0L;
    for (var interval = first; interval < end; interval++) {
      samples += stream.keyframeIntervalPacketCounts().countOf(interval);
    }

    return BigInteger.valueOf(samples);
  }

  private static SegmentSize sizeOf(
      BigInteger bytes, BigInteger samples, CopyMediaPlaylist playlist, int segment) {
    return new SegmentSize(
        new BigDecimal(bytes), playlist.segments().get(segment).extinfSeconds(), samples);
  }

  private record Intervals(int first, int end) {}
}
