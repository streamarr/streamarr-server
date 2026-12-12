package com.streamarr.server.domain.streaming;

import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import lombok.Builder;
import lombok.NonNull;

/**
 * {@code channelLayout} names an encode's output layout (ADR 0105); a copy keeps the source's.
 * {@code writtenSamples} gives the rate and depth that a FLAC or ALAC encode writes, and its {@code
 * bitrate} counts the average before segment framing (ADR 0116).
 */
@Builder(toBuilder = true)
public record AudioDecision(
    AudioMode mode,
    String codec,
    int channels,
    long bitrate,
    @NonNull Optional<String> sourceCodecString,
    @NonNull Optional<ChannelLayout> channelLayout,
    @NonNull Optional<WrittenSamples> writtenSamples) {

  private static final int SEVEN_CHANNELS = 7;
  private static final String FLAC = "flac";
  private static final String ALAC = "alac";
  private static final String OPUS = "opus";
  private static final long OPUS_COUNTED_PERCENT = 102;
  private static final long PERCENT = 100;

  // Every HLS variant is fragmented MP4, which carries exactly these codecs; copies carry the
  // source's probed codec string. MP3 is encoded, not copied: the muxer refuses it below 16 kHz and
  // writes a different esds objectTypeIndication at or below 24 kHz.
  private static final Map<String, String> HLS_CODEC_STRINGS =
      Map.of(
          "aac", "mp4a.40.2",
          "ac3", "ac-3",
          "eac3", "ec-3",
          "flac", "fLaC",
          "opus", "Opus",
          "alac", "alac");

  public AudioDecision {
    if (mode == AudioMode.COPY && sourceCodecString.isEmpty()) {
      throw new IllegalArgumentException(
          "A decision that copies the audio needs the source's codec string");
    }

    var encodes = mode == AudioMode.TRANSCODE;
    if (encodes != channelLayout.isPresent()) {
      throw new IllegalArgumentException(
          "An audio encode names its output layout, and no other decision names one");
    }

    if (channelLayout.filter(layout -> layout.getChannels() != channels).isPresent()) {
      throw new IllegalArgumentException(
          "An encode's output layout must hold the encode's channel count");
    }

    if (writtenSamples.isPresent() != (encodes && (FLAC.equals(codec) || ALAC.equals(codec)))) {
      throw new IllegalArgumentException(
          "A FLAC or ALAC encode names the samples that it writes, and no other decision names"
              + " them");
    }
  }

  // Lombok builder default — its generated setter assigns it
  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class AudioDecisionBuilder {
    private Optional<String> sourceCodecString = Optional.empty();
    private Optional<ChannelLayout> channelLayout = Optional.empty();
    private Optional<WrittenSamples> writtenSamples = Optional.empty();
  }

  public static AudioDecision stereoAac() {
    return AudioDecision.builder()
        .mode(AudioMode.TRANSCODE)
        .codec("aac")
        .channels(2)
        .bitrate(128_000L)
        .channelLayout(Optional.of(ChannelLayout.STEREO))
        .build();
  }

  public static AudioDecision none() {
    return AudioDecision.builder().mode(AudioMode.NONE).build();
  }

  /** The audio codecs that HLS delivery carries, by their probed codec names. */
  public static Set<String> deliverableCodecs() {
    return HLS_CODEC_STRINGS.keySet();
  }

  /**
   * The largest frame that a FLAC or ALAC encode writes, in bytes, which bounds its peak (#503);
   * empty for any other decision.
   */
  public OptionalLong largestLosslessFrameBytes() {
    return writtenSamples.stream()
        .mapToLong(
            samples ->
                ALAC.equals(codec)
                    ? samples.largestAlacFrameBytes(channels)
                    : samples.largestFlacFrameBytes(channels))
        .findFirst();
  }

  /**
   * The bits per second that the decision's audio counts beside its video (#503): an Opus encode's
   * bitrate plus 2 %, rounded up, and any other decision's bitrate.
   */
  public long countedBitrate() {
    if (mode != AudioMode.TRANSCODE || !OPUS.equals(codec)) {
      return bitrate;
    }

    return Math.ceilDiv(bitrate * OPUS_COUNTED_PERCENT, PERCENT);
  }

  public String hlsCodecString() {
    return switch (mode) {
      case NONE -> "";
      case COPY -> sourceCodecString.orElseThrow();
      case TRANSCODE -> encodedCodecString();
    };
  }

  private String encodedCodecString() {
    return Optional.ofNullable(HLS_CODEC_STRINGS.get(codec))
        .orElseThrow(
            () -> new IllegalStateException("HLS delivery cannot carry audio codec " + codec));
  }

  public static long bitrateFor(@NonNull String codec, int channels) {
    if (OPUS.equals(codec)) {
      return opusBitrate(channels);
    }

    if (channels >= SEVEN_CHANNELS) {
      return Math.max(512_000L, fivePointOneBitrate(codec));
    }

    return switch (channels) {
      // A mono downmix limited to -3 dBTP decoded above 0 dBTP from FFmpeg's AAC at 64 kb/s.
      case 1 -> 96_000L;
      case 5, 6 -> fivePointOneBitrate(codec);
      default -> 128_000L;
    };
  }

  // AC-3 takes 640 kb/s, the most FFmpeg's encoder produces; E-AC-3 takes 768 kb/s, the highest
  // common streamed 5.1 rate; others keep 384 kb/s. Seven or more channels never announce less.
  private static long fivePointOneBitrate(String codec) {
    return switch (codec) {
      case "ac3" -> 640_000L;
      case "eac3" -> 768_000L;
      default -> 384_000L;
    };
  }

  // #503's rates for FFmpeg's Opus encoder: 96 kb/s mono, 160 kb/s stereo, 448 kb/s through 5.1,
  // 576 kb/s for 6.1, and 640 kb/s for 7.1, the highest.
  private static long opusBitrate(int channels) {
    return switch (channels) {
      case 1 -> 96_000L;
      case 2 -> 160_000L;
      case 3, 4, 5, 6 -> 448_000L;
      case 7 -> 576_000L;
      default -> 640_000L;
    };
  }
}
