package com.streamarr.server.services.streaming.signed;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.EncodeCodecProfile;
import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.ImageSubtitleFormat;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatChange;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * The choices of one stream session that the server signs into each of its stream URLs (ADR 0119):
 * enough for another process to reproduce the advertised stream, with the playback session's
 * requested playback choice and format change, and nothing more.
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
    // The track number, within the subtitle extraction attempt, of the starting text rendition.
    @JsonProperty("st") @NonNull OptionalInt startingSubtitleTrackNumber,
    @JsonProperty("sp") @NonNull OptionalLong startPositionNanos,
    @JsonProperty("nr") @NonNull NetworkRoute networkRoute,
    @JsonProperty("rc") @NonNull VideoQuality requestedChoice,
    @JsonProperty("fc") @NonNull Optional<PlaybackFormatChange> formatChange,
    @JsonProperty("fs") @NonNull OptionalInt formatChangeUploadMegabitsPerSecond,
    @JsonProperty("d") @NonNull Delivery delivery) {

  public SignedDecisions {
    if (formatChangeUploadMegabitsPerSecond.isPresent()
        && !formatChange.equals(Optional.of(PlaybackFormatChange.HDR_NOT_KEPT))) {
      throw new IllegalArgumentException(
          "The upload budget causes no format change but HDR_NOT_KEPT");
    }
  }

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

  /** The source file as it is, in the container that its probe names. */
  public record DirectPlay(@JsonProperty("at") @NonNull OptionalInt audioTrackPosition)
      implements Delivery {}

  /**
   * HLS media that workers produce from the source. Every variant of the ladder runs {@code
   * encoder}; a session without audio has no {@code audio}.
   */
  @Builder
  public record Hls(
      @JsonProperty("m") @NonNull TranscodeMode transcodeMode,
      @JsonProperty("v") @NonNull Video video,
      @JsonProperty("ai") @NonNull OptionalInt audioStreamIndex,
      @JsonProperty("a") @NonNull Optional<SessionAudio> audio,
      @JsonProperty("ar") @NonNull Optional<AudioRenditions> audioRenditions,
      @JsonProperty("bi") @NonNull Optional<BurnedIn> burnedInSubtitle,
      @JsonProperty("e") @NonNull Optional<Encoder> encoder,
      @JsonProperty("l") @NonNull List<Variant> ladder,
      @JsonProperty("g") @NonNull Segments segments)
      implements Delivery {

    public Hls {
      ladder = List.copyOf(ladder);
    }
  }

  /**
   * The video decision. The probe gives a copy's codec family and any assumed source matrix. The
   * encode is the ladder's: the stream session's own, whose codec family its profile gives, or the
   * one that a copy's lower variants run (ADR 0050).
   */
  @Builder
  public record Video(
      @JsonProperty("cp") @NonNull Optional<EncodeCodecProfile> encodeCodecProfile,
      @JsonProperty("r") @NonNull VideoRange encodeRange,
      @JsonProperty("bd") int encodeBitDepth,
      @JsonProperty("sw") boolean softwareEncoder,
      @JsonProperty("br") @NonNull List<BitstreamRewrite> bitstreamRewrites,
      @JsonProperty("dv") @NonNull Optional<DolbyVision> dolbyVisionOutput) {

    public Video {
      bitstreamRewrites = List.copyOf(bitstreamRewrites);
    }
  }

  public record DolbyVision(
      @JsonProperty("p") @NonNull DolbyVisionProfile profile, @JsonProperty("l") int level) {}

  /** The session's audio decision, whose codec every audio rendition shares (ADR 0043). */
  public record SessionAudio(
      @JsonProperty("c") @NonNull String codec, @JsonProperty("d") @NonNull Audio decision) {}

  /**
   * A copy or an encode in the session's audio codec. Only a copy names its channel count, which an
   * encode's layout holds; a FLAC or ALAC encode's samples and channels give its bitrate.
   */
  @Builder
  public record Audio(
      @JsonProperty("m") @NonNull AudioMode mode,
      @JsonProperty("ch") @NonNull OptionalInt channels,
      @JsonProperty("b") @NonNull OptionalLong bitrate,
      @JsonProperty("cl") @NonNull Optional<ChannelLayout> channelLayout,
      @JsonProperty("ws") @NonNull Optional<WrittenSamples> writtenSamples) {}

  public record WrittenSamples(
      @JsonProperty("r") int sampleRateHz, @JsonProperty("d") int bitDepth) {}

  /**
   * The audio renditions that the multivariant playlist lists. The session's audio stream is the
   * default track's.
   */
  @Builder
  public record AudioRenditions(
      @JsonProperty("r") @NonNull List<AudioRendition> renditions,
      @JsonProperty("rt") @NonNull List<Integer> replacementAudioTrackStreamIndexes) {

    public AudioRenditions {
      renditions = List.copyOf(renditions);
      replacementAudioTrackStreamIndexes = List.copyOf(replacementAudioTrackStreamIndexes);
    }
  }

  public record AudioRendition(
      @JsonProperty("i") int streamIndex, @JsonProperty("a") @NonNull Audio audio) {}

  /** The image subtitle track that the encode burns into the video. */
  public record BurnedIn(
      @JsonProperty("i") int streamIndex, @JsonProperty("f") @NonNull ImageSubtitleFormat format) {}

  /** One variant of the quality ladder. */
  @Builder
  public record Variant(
      @JsonProperty("l") @NonNull String label,
      @JsonProperty("w") int width,
      @JsonProperty("h") int height,
      @JsonProperty("b") long videoBitrate,
      @JsonProperty("fn") int frameRateNumerator,
      @JsonProperty("fd") int frameRateDenominator) {}

  /**
   * An encoder backend of the video decision's codec family, with its preset. A restart reads its
   * encode features from the matching worker's current offer.
   */
  @Builder
  public record Encoder(
      @JsonProperty("n") @NonNull String name,
      @JsonProperty("k") @NonNull EncoderBackend.Kind kind,
      @JsonProperty("kv") boolean keyframeVerified,
      @JsonProperty("p") @NonNull EncoderPreset preset) {}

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
