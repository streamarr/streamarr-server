package com.streamarr.server.services.streaming.signed;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.streamarr.server.domain.streaming.AssumedSourceMatrix;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.EncodeCodecProfile;
import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.ImageSubtitleFormat;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.SubtitleMode;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoRange;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * The choices of one stream session that the server signs into each of its stream URLs (ADR 0119):
 * enough for another process to reproduce the advertised stream, and nothing more.
 */
@Builder
public record SignedDecisions(
    @JsonProperty("ps") @NonNull UUID playbackSessionId,
    @JsonProperty("ss") @NonNull UUID streamSessionId,
    @JsonProperty("ac") @NonNull UUID accountId,
    @JsonProperty("pf") @NonNull UUID profileId,
    @JsonProperty("mf") @NonNull UUID mediaFileId,
    @JsonProperty("src") @NonNull Optional<Source> source,
    @JsonProperty("sx") @NonNull Optional<UUID> subtitleExtractionAttemptId,
    @JsonProperty("sp") @NonNull OptionalLong startPositionNanos,
    @JsonProperty("d") @NonNull Delivery delivery) {

  /** The size and modification time of the source file that the server decided from. */
  public record Source(
      @JsonProperty("n") long size,
      @JsonProperty("ms") long modifiedAtEpochSecond,
      @JsonProperty("mn") int modifiedAtNano) {}

  /** How the stream session delivers the media file. */
  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "k")
  @JsonSubTypes({
    @JsonSubTypes.Type(value = DirectPlay.class, name = "dp"),
    @JsonSubTypes.Type(value = Hls.class, name = "hls")
  })
  public sealed interface Delivery permits DirectPlay, Hls {}

  /** The source file as it is, which the player's own audio track selection plays. */
  @Builder
  public record DirectPlay(
      @JsonProperty("c") @NonNull SourceContainer container,
      @JsonProperty("at") @NonNull OptionalInt audioTrackPosition)
      implements Delivery {}

  /** HLS media that workers produce from the source. */
  @Builder
  public record Hls(
      @JsonProperty("m") @NonNull TranscodeMode transcodeMode,
      @JsonProperty("v") @NonNull Video video,
      @JsonProperty("ai") @NonNull OptionalInt audioStreamIndex,
      @JsonProperty("a") @NonNull Audio audio,
      @JsonProperty("ar") @NonNull Optional<AudioRenditions> audioRenditions,
      @JsonProperty("s") @NonNull Subtitles subtitles,
      @JsonProperty("l") @NonNull List<Variant> ladder,
      @JsonProperty("g") @NonNull Segments segments)
      implements Delivery {

    public Hls {
      ladder = List.copyOf(ladder);
    }
  }

  /** The video decision that every variant shares. */
  @Builder
  public record Video(
      @JsonProperty("cf") @NonNull String codecFamily,
      @JsonProperty("cp") @NonNull Optional<EncodeCodecProfile> encodeCodecProfile,
      @JsonProperty("r") @NonNull VideoRange encodeRange,
      @JsonProperty("bd") int encodeBitDepth,
      @JsonProperty("sw") boolean softwareEncoder,
      @JsonProperty("br") @NonNull List<BitstreamRewrite> bitstreamRewrites,
      @JsonProperty("dv") @NonNull Optional<DolbyVision> dolbyVisionOutput,
      @JsonProperty("am") @NonNull Optional<AssumedSourceMatrix> assumedSourceMatrix) {

    public Video {
      bitstreamRewrites = List.copyOf(bitstreamRewrites);
    }
  }

  public record DolbyVision(
      @JsonProperty("p") @NonNull DolbyVisionProfile profile, @JsonProperty("l") int level) {}

  /** An audio decision; a copy takes its codec string from the source's probe. */
  @Builder
  public record Audio(
      @JsonProperty("m") @NonNull AudioMode mode,
      @JsonProperty("c") @NonNull String codec,
      @JsonProperty("ch") int channels,
      @JsonProperty("b") long bitrate,
      @JsonProperty("cl") @NonNull Optional<ChannelLayout> channelLayout,
      @JsonProperty("ws") @NonNull Optional<WrittenSamples> writtenSamples) {}

  public record WrittenSamples(
      @JsonProperty("r") int sampleRateHz, @JsonProperty("d") int bitDepth) {}

  /** The audio renditions that the multivariant playlist lists. */
  @Builder
  public record AudioRenditions(
      @JsonProperty("dt") int defaultTrackStreamIndex,
      @JsonProperty("r") @NonNull List<AudioRendition> renditions,
      @JsonProperty("rt") @NonNull List<Integer> replacementAudioTrackStreamIndexes) {

    public AudioRenditions {
      renditions = List.copyOf(renditions);
      replacementAudioTrackStreamIndexes = List.copyOf(replacementAudioTrackStreamIndexes);
    }
  }

  public record AudioRendition(
      @JsonProperty("i") int streamIndex, @JsonProperty("a") @NonNull Audio audio) {}

  /**
   * How the video carries subtitles; the subtitle extraction attempt decides the subtitle
   * renditions.
   */
  @Builder
  public record Subtitles(
      @JsonProperty("m") @NonNull SubtitleMode mode,
      @JsonProperty("i") @NonNull OptionalInt streamIndex,
      @JsonProperty("bi") @NonNull Optional<BurnedIn> burnedIn) {}

  public record BurnedIn(
      @JsonProperty("i") int streamIndex, @JsonProperty("f") @NonNull ImageSubtitleFormat format) {}

  /** One variant of the quality ladder with the encoder that every job attempt of it runs. */
  @Builder
  public record Variant(
      @JsonProperty("l") @NonNull String label,
      @JsonProperty("w") int width,
      @JsonProperty("h") int height,
      @JsonProperty("b") long videoBitrate,
      @JsonProperty("fn") int frameRateNumerator,
      @JsonProperty("fd") int frameRateDenominator,
      @JsonProperty("e") @NonNull Optional<Encoder> encoder) {}

  /** An encoder backend of the video decision's codec family, with its preset. */
  @Builder
  public record Encoder(
      @JsonProperty("n") @NonNull String name,
      @JsonProperty("k") @NonNull EncoderBackend.Kind kind,
      @JsonProperty("kv") boolean keyframeVerified,
      @JsonProperty("f") @NonNull Set<VideoEncodeFeature> encodeFeatures,
      @JsonProperty("p") @NonNull EncoderPreset preset) {

    public Encoder {
      encodeFeatures = Set.copyOf(encodeFeatures);
    }
  }

  /**
   * The segment list: a plain grid's target duration and media end, plus a fingerprint of the
   * stored keyframes when a stream copy's segments open at them (ADR 0093).
   */
  @Builder
  public record Segments(
      @JsonProperty("t") long targetDurationNanos,
      @JsonProperty("e") long mediaEndNanos,
      @JsonProperty("k") @NonNull Optional<String> keyframesFingerprint) {}
}
