package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.MeasuredStream;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.MediaSegmentTimeline;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.VideoPlaybackFacts;
import com.streamarr.server.services.streaming.PeakSegmentBitRate.SegmentSize;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.function.Function;
import java.util.function.ToLongFunction;
import lombok.NonNull;

/**
 * What a video copy costs beside the session's audio: its advertised AVERAGE-BANDWIDTH and the cost
 * the viewer's maximum bitrate bounds (ADR 0050, 0054), a measured copy's BANDWIDTH, and whether
 * its segments fit the segment cap, measured or estimated (ADR 0037).
 */
final class VideoCopyBandwidth {

  private static final BigDecimal UNMEASURED_SEGMENT_RATE_FACTOR = BigDecimal.TWO;

  private VideoCopyBandwidth() {}

  /**
   * A copy's cost beside each audio step: whether the copy's cost is known, and the copy's cost
   * beside the step's audio (ADR 0050, 0054).
   */
  record CopyCost(boolean known, ToLongFunction<AudioDecision> besideStep) {}

  /**
   * The CopyCost of a copy over a media playlist, whose cost beside each step comes from the
   * renditions under that step (ADR 0050).
   */
  static CopyCost copyCost(
      @NonNull MediaProbe source,
      @NonNull CopyMediaPlaylist playlist,
      @NonNull Function<AudioDecision, List<CountedAudioRendition>> renditionsUnderStep) {
    return new CopyCost(
        isKnown(source, playlist),
        step -> averageBandwidthOfRenditions(source, renditionsUnderStep.apply(step), playlist));
  }

  /**
   * The copied video's bitrate plus the session's audio, never below what the player downloads: the
   * measured segment bytes over the EXTINF sum (ADR 0054), else the probed rate, the container's
   * standing in and bounding a copy whose audio takes a nominal rate, as it holds every track.
   */
  static long averageBandwidth(
      @NonNull MediaProbe source,
      @NonNull AudioDecision audio,
      @NonNull CopyMediaPlaylist playlist) {
    return measuredCost(source, audio, playlist).orElseGet(() -> unmeasuredCost(source, audio));
  }

  /**
   * The copied video's bitrate plus the largest counted rendition's audio, never below what the
   * player downloads: the largest of the renditions' single-track costs (ADR 0043, 0054). The list
   * holds at least the session's audio, none included.
   */
  static long averageBandwidthOfRenditions(
      @NonNull MediaProbe source,
      @NonNull List<CountedAudioRendition> renditions,
      @NonNull CopyMediaPlaylist playlist) {
    return renditions.stream()
        .mapToLong(rendition -> averageBandwidth(rendition, playlist))
        .max()
        .orElseThrow();
  }

  // Beside unmeasured video a rendition adds its count, framing included (#503).
  private static long averageBandwidth(
      CountedAudioRendition rendition, CopyMediaPlaylist playlist) {
    var source = rendition.probe();
    return measuredCost(source, rendition.decision(), playlist)
        .orElseGet(() -> unmeasuredCost(source, AudioCount.of(rendition), source.bitrate()));
  }

  /**
   * A measured copy's peak segment bit rate, video peak plus copied audio peak over the listed
   * segments (RFC 8216 §4.1, ADR 0054), never below its average. Empty without a measured average
   * or when the measured keyframe intervals do not follow the source's keyframe positions.
   */
  static OptionalLong peakBandwidth(
      @NonNull MediaProbe source,
      @NonNull AudioDecision audio,
      @NonNull CopyMediaPlaylist playlist) {
    var average = measuredCost(source, audio, playlist);
    var positions = keyframePositions(source);
    if (average.isEmpty() || positions.isEmpty()) {
      return OptionalLong.empty();
    }

    var video = measuredVideo(source).orElseThrow();
    if (!followsKeyframes(video, positions.get())) {
      return OptionalLong.empty();
    }

    var videoPeak =
        PeakSegmentBitRate.of(
            CopySegmentSizes.video(video, playlist), playlist.targetDurationSeconds());
    var audioPeak = audioPeak(source, audio, positions.get(), playlist);
    if (audioPeak.isEmpty()) {
      return OptionalLong.empty();
    }

    // A peak over runs that miss the densest segment can fall below the average, which RFC 8216
    // never lets BANDWIDTH do.
    return OptionalLong.of(Math.max(saturatedSum(videoPeak, audioPeak.get()), average.get()));
  }

  /**
   * A measured copy's peak segment bit rate over its counted renditions: the largest
   * single-rendition peak, empty when any rendition's peak is empty (ADR 0043, 0054). The list
   * holds at least the session's audio, none included.
   */
  static OptionalLong peakBandwidthOfRenditions(
      @NonNull MediaProbe source,
      @NonNull List<CountedAudioRendition> renditions,
      @NonNull CopyMediaPlaylist playlist) {
    var peaks =
        renditions.stream()
            .map(rendition -> peakBandwidth(rendition.probe(), rendition.decision(), playlist))
            .toList();
    if (peaks.stream().anyMatch(OptionalLong::isEmpty)) {
      return OptionalLong.empty();
    }

    return OptionalLong.of(peaks.stream().mapToLong(OptionalLong::getAsLong).max().orElseThrow());
  }

  /**
   * Whether a measured segment of the copy, with the session's audio for its interval, exceeds the
   * segment cap (ADR 0037); unmeasured copied audio counts nothing. False without a video
   * measurement over the keyframe positions, where the estimate or the worker's own check applies.
   */
  static boolean exceedsSegmentCap(
      @NonNull MediaProbe source,
      @NonNull AudioDecision audio,
      @NonNull CopyMediaPlaylist playlist) {
    var positions = keyframePositions(source);
    var video = measuredVideo(source);
    if (positions.isEmpty()
        || video.isEmpty()
        || !playlist.isKnown()
        || !followsKeyframes(video.get(), positions.get())) {
      return false;
    }

    return SegmentCap.isExceededBy(
        CopySegmentSizes.video(video.get(), playlist),
        audioSegmentSizes(source, audio, positions.get(), playlist));
  }

  /**
   * Whether a measured segment of the copy exceeds the segment cap with every counted rendition's
   * segments in it (ADR 0037, 0043): the video plus the renditions' segment sizes added per
   * segment.
   */
  static boolean exceedsSegmentCapOfRenditions(
      @NonNull MediaProbe source,
      @NonNull List<CountedAudioRendition> renditions,
      @NonNull CopyMediaPlaylist playlist) {
    var positions = keyframePositions(source);
    var video = measuredVideo(source);
    if (positions.isEmpty()
        || video.isEmpty()
        || !playlist.isKnown()
        || !followsKeyframes(video.get(), positions.get())) {
      return false;
    }

    return SegmentCap.isExceededBy(
        CopySegmentSizes.video(video.get(), playlist),
        summedAudioSegmentSizes(renditions, positions.get(), playlist));
  }

  // The renditions' audio segment sizes added per segment: their bytes and samples together, the
  // segment's own length unchanged, as one list of sizes (ADR 0037).
  private static List<SegmentSize> summedAudioSegmentSizes(
      List<CountedAudioRendition> renditions,
      KeyframePositions positions,
      CopyMediaPlaylist playlist) {
    var sizes = new ArrayList<SegmentSize>();
    for (var segment = 0; segment < playlist.segmentCount(); segment++) {
      sizes.add(
          new SegmentSize(
              BigDecimal.ZERO, playlist.segments().get(segment).extinfSeconds(), BigInteger.ZERO));
    }

    for (var rendition : renditions) {
      var renditionSizes =
          audioSegmentSizes(rendition.probe(), rendition.decision(), positions, playlist);
      if (renditionSizes.size() != sizes.size()) {
        continue;
      }

      for (var segment = 0; segment < sizes.size(); segment++) {
        sizes.set(segment, summed(sizes.get(segment), renditionSizes.get(segment)));
      }
    }

    return sizes;
  }

  private static SegmentSize summed(SegmentSize first, SegmentSize second) {
    return new SegmentSize(
        first.bytes().add(second.bytes()),
        first.extinfSeconds(),
        first.samples().add(second.samples()));
  }

  /**
   * Whether, without a video measurement, a segment's estimate exceeds the cap (ADR 0037): twice
   * the copy's unmeasured cost over its EXTINF duration, for above-average segments, framing and
   * heap, file size standing in for a missing container bitrate.
   */
  static boolean estimateExceedsSegmentCap(
      @NonNull MediaProbe source,
      @NonNull AudioDecision audio,
      @NonNull CopyMediaPlaylist playlist) {
    if (measuredVideo(source).isPresent()) {
      return false;
    }

    return estimateExceedsSegmentCapAt(
        unmeasuredCost(source, audio, containerOrFileBitrate(source, playlist)), playlist);
  }

  /**
   * Whether, without a video measurement, a segment's estimate exceeds the cap with the counted
   * renditions in it (ADR 0037, 0043): the default rendition's single-track estimate, the first in
   * the list, plus each other rendition's count.
   */
  static boolean estimateExceedsSegmentCapOfRenditions(
      @NonNull MediaProbe source,
      @NonNull List<CountedAudioRendition> renditions,
      @NonNull CopyMediaPlaylist playlist) {
    if (measuredVideo(source).isPresent()) {
      return false;
    }

    var defaultTrack = renditions.getFirst();
    var others =
        renditions.stream()
            .skip(1)
            .mapToLong(rendition -> countBesideTheDefault(source, rendition))
            .reduce(0L, VideoCopyBandwidth::saturatedSum);
    var cost =
        unmeasuredCost(
            defaultTrack.probe(),
            defaultTrack.decision(),
            containerOrFileBitrate(source, playlist));
    return estimateExceedsSegmentCapAt(saturatedSum(cost, others), playlist);
  }

  // Without the copied video's own bitrate the container's stands in, and it already holds every
  // copied track (ADR 0037).
  private static long countBesideTheDefault(MediaProbe source, CountedAudioRendition rendition) {
    if (rendition.decision().mode() == AudioMode.COPY && copiedStreamBitrate(source).isEmpty()) {
      return 0L;
    }

    return rendition.count();
  }

  // Twice the copy's unmeasured cost per second, as each segment's estimate over its EXTINF
  // duration, checked against the cap (ADR 0037).
  private static boolean estimateExceedsSegmentCapAt(long cost, CopyMediaPlaylist playlist) {
    var bytesPerSecond =
        BigDecimal.valueOf(cost)
            .multiply(UNMEASURED_SEGMENT_RATE_FACTOR)
            .divide(BigDecimal.valueOf(Byte.SIZE));
    var estimates =
        playlist.segments().stream()
            .map(
                segment ->
                    new SegmentSize(
                        bytesPerSecond.multiply(segment.extinfSeconds()),
                        segment.extinfSeconds(),
                        BigInteger.ZERO))
            .toList();
    return SegmentCap.isExceededBy(estimates, List.of());
  }

  /**
   * The container bitrate, or without one the source file's size over the playlist's duration. Zero
   * when the server knows neither, or no stream copy lists the playlist.
   */
  private static long containerOrFileBitrate(MediaProbe source, CopyMediaPlaylist playlist) {
    if (source.bitrate() > 0 || !playlist.isKnown()) {
      return source.bitrate();
    }

    return source
        .sourceSnapshot()
        .map(
            snapshot ->
                averageBitRate(BigInteger.valueOf(snapshot.size()), playlist.durationSeconds()))
        .orElse(0L);
  }

  private static List<SegmentSize> audioSegmentSizes(
      MediaProbe source,
      AudioDecision audio,
      KeyframePositions positions,
      CopyMediaPlaylist playlist) {
    return switch (audio.mode()) {
      case NONE -> List.of();
      case COPY ->
          copiedAudio(source)
              .filter(copied -> followsKeyframes(copied, positions))
              .map(copied -> CopySegmentSizes.copiedAudio(copied, positions, playlist))
              .orElseGet(List::of);
      case TRANSCODE ->
          encodedAudioFrames(source, audio)
              .map(encoded -> CopySegmentSizes.encodedAudio(encoded, audio, playlist))
              .orElseGet(List::of);
    };
  }

  /**
   * The peak segment bit rate of the source's first audio track over a stream copy's media playlist
   * (ADR 0054). Empty when the track is unmeasured or its intervals do not follow the keyframes.
   */
  static OptionalLong copiedAudioPeak(
      @NonNull MediaProbe source, @NonNull CopyMediaPlaylist playlist) {
    return keyframePositions(source)
        .filter(_ -> playlist.isKnown())
        .flatMap(positions -> copiedAudioPeak(source, positions, playlist))
        .map(OptionalLong::of)
        .orElseGet(OptionalLong::empty);
  }

  private static Optional<Long> audioPeak(
      MediaProbe source,
      AudioDecision audio,
      KeyframePositions positions,
      CopyMediaPlaylist playlist) {
    return switch (audio.mode()) {
      case NONE -> Optional.of(0L);
      case COPY -> copiedAudioPeak(source, positions, playlist);
      case TRANSCODE ->
          encodedAudioFrames(source, audio)
              .map(
                  encoded ->
                      PeakSegmentBitRate.of(
                          CopySegmentSizes.encodedAudio(encoded, audio, playlist),
                          playlist.targetDurationSeconds()));
    };
  }

  private static Optional<Long> copiedAudioPeak(
      MediaProbe source, KeyframePositions positions, CopyMediaPlaylist playlist) {
    return copiedAudio(source)
        .filter(copied -> followsKeyframes(copied, positions))
        .map(
            copied ->
                PeakSegmentBitRate.of(
                    CopySegmentSizes.copiedAudio(copied, positions, playlist),
                    playlist.targetDurationSeconds()));
  }

  private static Optional<KeyframePositions> keyframePositions(MediaProbe source) {
    return source.keyframes().usablePositions();
  }

  private static boolean followsKeyframes(MeasuredStream stream, KeyframePositions positions) {
    return stream.keyframeIntervalBytes().intervalCount() == positions.keyframes().size();
  }

  private static long unmeasuredCost(MediaProbe source, AudioDecision audio) {
    return unmeasuredCost(source, audio, source.bitrate());
  }

  private static long unmeasuredCost(
      MediaProbe source, AudioDecision audio, long containerBitrate) {
    return unmeasuredCost(source, AudioCount.of(audio), containerBitrate);
  }

  private static long unmeasuredCost(MediaProbe source, AudioCount audio, long containerBitrate) {
    var copiesAudio = audio.copied();
    var videoBitrate = copiedStreamBitrate(source);
    if (videoBitrate.isEmpty() && copiesAudio) {
      return Math.max(containerBitrate, audio.bitrate());
    }

    var averageBandwidth = videoBitrate.orElse(containerBitrate) + audio.bitrate();
    if (copiesAudio && source.audioBitrate().isEmpty()) {
      return Math.max(averageBandwidth, containerBitrate);
    }

    return averageBandwidth;
  }

  // An audio's bitrate beside unmeasured video, and whether it copies a source track, whose bits
  // the container's bitrate already holds.
  private record AudioCount(boolean copied, long bitrate) {

    static AudioCount of(AudioDecision audio) {
      return new AudioCount(audio.mode() == AudioMode.COPY, audio.bitrate());
    }

    static AudioCount of(CountedAudioRendition rendition) {
      return new AudioCount(rendition.decision().mode() == AudioMode.COPY, rendition.count());
    }
  }

  /**
   * Whether the server measured the copied video over a media playlist that a stream copy lists, or
   * the probe knows its bitrate or the container bitrate.
   */
  static boolean isKnown(@NonNull MediaProbe source, @NonNull CopyMediaPlaylist playlist) {
    return (playlist.isKnown() && measuredVideo(source).isPresent())
        || copiedStreamBitrate(source).isPresent()
        || source.bitrate() > 0;
  }

  /**
   * The bytes the copy's segments deliver over the playlist's duration plus encoded audio's counted
   * bitrate, the encoder writing its frames and priming over that duration. Empty without measured
   * video and copied audio, known encoded framing and a stream copy's playlist.
   */
  private static Optional<Long> measuredCost(
      MediaProbe source, AudioDecision audio, CopyMediaPlaylist playlist) {
    var video = measuredVideo(source);
    if (video.isEmpty() || !playlist.isKnown()) {
      return Optional.empty();
    }

    var segments = BigInteger.valueOf(playlist.segmentCount());
    var videoBytes = SegmentFraming.segmentBytes(segments).add(trackBytes(video.get(), segments));
    var durationSeconds = playlist.durationSeconds();
    return switch (audio.mode()) {
      case NONE -> Optional.of(averageBitRate(videoBytes, durationSeconds));
      case COPY ->
          copiedAudio(source)
              .map(
                  copied ->
                      averageBitRate(
                          videoBytes.add(trackBytes(copied, segments)), durationSeconds));
      case TRANSCODE ->
          encodedAudioFrames(source, audio)
              .map(encoded -> encoded.over(durationSeconds, true))
              .map(
                  frames ->
                      averageBitRate(
                          videoBytes.add(SegmentFraming.trackBytes(segments, frames)),
                          durationSeconds))
              .map(bitRate -> saturatedSum(bitRate, audio.countedBitrate()));
    };
  }

  /**
   * A copied audio track's measured bytes × 8 over the playlist's EXTINF sum (ADR 0054), without
   * framing; empty when unmeasured or the playlist lists no segment. The copy carries the source's
   * first audio stream.
   */
  static Optional<Long> copiedAudioBitrate(
      @NonNull MediaProbe source, @NonNull MediaSegmentTimeline timeline) {
    var durationSeconds =
        ExtinfDurations.of(timeline).stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    if (durationSeconds.signum() <= 0) {
      return Optional.empty();
    }

    return copiedAudio(source)
        .map(copied -> averageBitRate(BigInteger.valueOf(copied.measuredBytes()), durationSeconds));
  }

  private static Optional<MeasuredStream> measuredVideo(MediaProbe source) {
    return copiedStreamIndex(source)
        .flatMap(index -> measuredStream(source, index))
        .filter(stream -> stream.measuredBytes() > 0);
  }

  private static Optional<MeasuredStream> copiedAudio(MediaProbe source) {
    return source.audioStreams().stream()
        .findFirst()
        .flatMap(stream -> measuredStream(source, stream.index()));
  }

  private static Optional<MeasuredStream> measuredStream(MediaProbe source, int streamIndex) {
    return source.streamMeasurements().flatMap(measurement -> measurement.stream(streamIndex));
  }

  /** A track's measured bytes and its framing in every segment. */
  private static BigInteger trackBytes(MeasuredStream stream, BigInteger segments) {
    return BigInteger.valueOf(stream.measuredBytes())
        .add(
            SegmentFraming.trackBytes(
                segments, new BigInteger(Long.toUnsignedString(stream.packetCount()))));
  }

  /**
   * The frames the session's audio encoder writes at the rate it takes for the source's first audio
   * stream, or at a FLAC encode's written rate. Empty for an encoder whose framing is not known.
   */
  private static Optional<EncodedAudioFrames> encodedAudioFrames(
      MediaProbe source, AudioDecision audio) {
    var sourceRate =
        source.audioStreams().stream()
            .findFirst()
            .map(StreamInfo::sampleRate)
            .orElse(OptionalInt.empty());
    return EncodedAudioFrames.of(audio, sourceRate);
  }

  /** The bytes in bits per second of a media playlist's EXTINF durations, rounded up. */
  private static long averageBitRate(BigInteger bytes, BigDecimal durationSeconds) {
    var bitRate =
        new BigDecimal(bytes.shiftLeft(3))
            .divide(durationSeconds, 0, RoundingMode.CEILING)
            .toBigIntegerExact();
    return bitRate.min(BigInteger.valueOf(Long.MAX_VALUE)).longValueExact();
  }

  private static long saturatedSum(long first, long second) {
    return first > Long.MAX_VALUE - second ? Long.MAX_VALUE : first + second;
  }

  private static Optional<Integer> copiedStreamIndex(MediaProbe source) {
    return source.videoPlaybackFacts().map(VideoPlaybackFacts::streamIndex);
  }

  private static OptionalLong copiedStreamBitrate(MediaProbe source) {
    var streamIndex = copiedStreamIndex(source);
    if (streamIndex.isEmpty()) {
      return OptionalLong.empty();
    }

    return source.streams().stream()
        .filter(stream -> stream.index() == streamIndex.get())
        .flatMapToLong(stream -> stream.bitrate().stream())
        .findFirst();
  }
}
