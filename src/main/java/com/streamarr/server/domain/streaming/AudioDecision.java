package com.streamarr.server.domain.streaming;

import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import lombok.Builder;
import lombok.NonNull;

/**
 * {@code channelLayout} names an encode's output layout (ADR 0050). A copy keeps the source's own
 * layout, so it names none. {@code writtenSamples} gives the rate and depth that a FLAC encode
 * writes, and only a FLAC encode gives them; its {@code bitrate} is the count of those samples
 * (#503).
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

  // Every HLS variant is multiplexed fragmented MP4, which carries exactly these audio codecs.
  // Encodes use these codec strings; copies carry the source's probed codec string instead.
  // MP3 is transcoded rather than copied: the muxer refuses it below 16 kHz and writes a different
  // esds objectTypeIndication at or below 24 kHz than above.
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

    if (writtenSamples.isPresent() != (encodes && FLAC.equals(codec))) {
      throw new IllegalArgumentException(
          "A FLAC encode names the samples that it writes, and no other decision names them");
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
   * The largest frame that a FLAC encode writes, in bytes, which bounds its peak (#503); empty for
   * any other decision.
   */
  public OptionalLong largestFlacFrameBytes() {
    return writtenSamples.stream()
        .mapToLong(samples -> samples.largestFlacFrameBytes(channels))
        .findFirst();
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

  // AC-3 takes 640 kb/s, the most that FFmpeg's AC-3 encoder produces however much more it is asked
  // for. E-AC-3 takes 768 kb/s, the highest 5.1 bitrate that streamed E-AC-3 commonly uses. Every
  // other codec keeps 384 kb/s. A track of 7 or more channels never announces less than its codec's
  // 5.1 bitrate.
  private static long fivePointOneBitrate(String codec) {
    return switch (codec) {
      case "ac3" -> 640_000L;
      case "eac3" -> 768_000L;
      default -> 384_000L;
    };
  }
}
