package com.streamarr.server.domain.streaming;

import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;

/**
 * Only an encode holds a codec profile; only a copy, rewrites, Dolby Vision output and the encode
 * of its lower variants. A copy's {@code videoEncodeFormat} is 8-bit SDR. Its {@code
 * assumedSourceMatrix} is for them, and for its own job only to write that matrix (ADR 0013).
 */
@Builder(toBuilder = true)
public record TranscodeDecision(
    TranscodeMode transcodeMode,
    String videoCodecFamily,
    @NonNull Optional<EncodeCodecProfile> encodeCodecProfile,
    AudioDecision audioDecision,
    SubtitleDecision subtitleDecision,
    @NonNull Optional<VideoPlaybackFacts> videoSource,
    @NonNull List<BitstreamRewrite> videoBitstreamRewrites,
    @NonNull Optional<DolbyVisionOutput> videoDolbyVisionOutput,
    @NonNull List<DecisionReason> reasons,
    @NonNull List<VideoCapabilityEntryRefusal> videoCapabilityEntryRefusals,
    @NonNull OptionalInt audioStreamIndex,
    @NonNull Optional<DynamicRangeChoice> dynamicRangeChoice,
    boolean softwareEncoder,
    @NonNull EncodeFormat videoEncodeFormat,
    @NonNull Optional<AssumedSourceMatrix> assumedSourceMatrix,
    @NonNull SessionAudioDelivery audioDelivery,
    @NonNull Optional<BurnedInSubtitle> burnedInSubtitle,
    @NonNull Optional<LowerVariantEncode> lowerVariantEncode) {

  public TranscodeDecision {
    var copiesVideo = transcodeMode != null && transcodeMode.copiesVideo();
    if (copiesVideo && videoSource.flatMap(VideoPlaybackFacts::codecString).isEmpty()) {
      throw new IllegalArgumentException(
          "A decision that copies the video needs the source's codec string");
    }

    if (copiesVideo) {
      requireNothingOfAnEncode(encodeCodecProfile, videoEncodeFormat, burnedInSubtitle);
    }

    if (!copiesVideo && !videoBitstreamRewrites.isEmpty()) {
      throw new IllegalArgumentException(
          "A decision that encodes the video cannot list a bitstream rewrite");
    }

    if (!copiesVideo && videoDolbyVisionOutput.isPresent()) {
      throw new IllegalArgumentException(
          "A decision that encodes the video cannot hold a Dolby Vision output");
    }

    requireLowerVariantsInTheCopysFormat(
        lowerVariantEncode, videoSource.filter(_ -> copiesVideo), videoBitstreamRewrites);
    requireLowerVariantsInTheCopysCodecFamily(lowerVariantEncode, videoCodecFamily);

    videoBitstreamRewrites = List.copyOf(videoBitstreamRewrites);
    reasons = List.copyOf(reasons);
    videoCapabilityEntryRefusals = List.copyOf(videoCapabilityEntryRefusals);

    if (softwareEncoder && encodeCodecProfile.isEmpty()) {
      throw new IllegalArgumentException(
          "Only a decision that encodes the video can run the software encoder");
    }

    if (encodeCodecProfile
        .filter(profile -> !profile.codecFamilyName().equals(videoCodecFamily))
        .isPresent()) {
      throw new IllegalArgumentException(
          "An encode codec profile must belong to the decision's video codec family");
    }
  }

  private static void requireNothingOfAnEncode(
      Optional<EncodeCodecProfile> encodeCodecProfile,
      EncodeFormat videoEncodeFormat,
      Optional<BurnedInSubtitle> burnedInSubtitle) {
    if (encodeCodecProfile.isPresent()) {
      throw new IllegalArgumentException(
          "A decision that copies the video cannot hold an encode codec profile");
    }

    if (!videoEncodeFormat.equals(EncodeFormat.SDR_8_BIT)) {
      throw new IllegalArgumentException(
          "A decision that copies the video cannot hold an encode format");
    }

    if (burnedInSubtitle.isPresent()) {
      throw new IllegalArgumentException(
          "A decision that copies the video cannot burn in a subtitle");
    }
  }

  // Only a copy lists lower variants. A bandwidth dip must not move a television between HDR and
  // SDR, so they keep the copy's range and bit depth (ADR 0050).
  private static void requireLowerVariantsInTheCopysFormat(
      Optional<LowerVariantEncode> lowerVariants,
      Optional<VideoPlaybackFacts> copiedVideo,
      List<BitstreamRewrite> rewrites) {
    if (lowerVariants.isEmpty()) {
      return;
    }

    if (copiedVideo.isEmpty()) {
      throw new IllegalArgumentException(
          "A decision that encodes the video cannot hold a lower variant encode");
    }

    var copyFormat =
        PlannedVideoOutput.StreamCopy.of(copiedVideo.get(), rewrites)
            .encodeFormatInItsRangeAndBitDepth();
    if (!lowerVariants.map(LowerVariantEncode::format).equals(copyFormat)) {
      throw new IllegalArgumentException(
          "A copy's lower variants must keep the copy's range and bit depth");
    }
  }

  // A player moves down and back up only between variants of one codec family, so a copy's lower
  // variants keep the copy's (ADR 0050).
  private static void requireLowerVariantsInTheCopysCodecFamily(
      Optional<LowerVariantEncode> lowerVariants, String copyCodecFamily) {
    if (lowerVariants
        .filter(encode -> !encode.codecProfile().codecFamilyName().equals(copyCodecFamily))
        .isPresent()) {
      throw new IllegalArgumentException(
          "A copy's lower variants must stay in the copy's codec family");
    }
  }

  /** The audio that delivers the default track. */
  public AudioDecision defaultTrackAudio() {
    return switch (audioDelivery) {
      case SessionAudioDelivery.Multiplexed _ -> audioDecision();
      case SessionAudioDelivery.Renditions renditions -> renditions.defaultTrackDecision();
    };
  }

  /** Whether the session delivers {@code streamIndex} as an audio rendition (ADR 0043). */
  public boolean deliversAudioRendition(int streamIndex) {
    return audioRenditionStreamIndexes().contains(streamIndex);
  }

  /** The stream index of each audio rendition the session delivers; none when multiplexed. */
  public List<Integer> audioRenditionStreamIndexes() {
    return switch (audioDelivery) {
      case SessionAudioDelivery.Multiplexed _ -> List.of();
      case SessionAudioDelivery.Renditions renditions ->
          renditions.renditions().stream().map(AudioRendition::streamIndex).toList();
    };
  }

  /**
   * This decision with a lower audio step that the viewer's maximum bitrate takes (ADR 0050), which
   * the reasons name. Audio that no longer passes through moves the mode to the one that encodes
   * the audio, and the reverse. The decision's own audio leaves it unchanged.
   */
  public TranscodeDecision withAudioDecision(@NonNull AudioDecision audio) {
    if (audio.equals(audioDecision)) {
      return this;
    }

    return toBuilder()
        .audioDecision(audio)
        .transcodeMode(TranscodeMode.of(transcodeMode.copiesVideo(), audio.mode()))
        .reasons(withReason(reasons, DecisionReason.AUDIO_LOWERED_FOR_BITRATE_LIMIT))
        .build();
  }

  /**
   * This decision under an audio step that the viewer's maximum bitrate takes (ADR 0050): the
   * default track's audio and the renditions under the step, which the reasons name.
   */
  public TranscodeDecision withAudioStep(
      @NonNull AudioDecision audio, @NonNull SessionAudioDelivery delivery) {
    var stepped = withAudioDecision(audio);
    return stepped.toBuilder()
        .audioDelivery(delivery)
        .reasons(withReason(stepped.reasons, DecisionReason.AUDIO_LOWERED_FOR_BITRATE_LIMIT))
        .build();
  }

  private static List<DecisionReason> withReason(
      List<DecisionReason> reasons, DecisionReason added) {
    if (reasons.contains(added)) {
      return reasons;
    }

    return Stream.concat(reasons.stream(), Stream.of(added)).toList();
  }

  /**
   * The decision that the encoded lower variants beside this decision's copy run: the lower variant
   * encode of the same video stream, with this decision's audio and subtitles. Empty for a decision
   * without lower variants.
   */
  public Optional<TranscodeDecision> lowerVariantDecision() {
    return lowerVariantEncode.map(encode ->
        toBuilder()
            .transcodeMode(TranscodeMode.of(false, audioDecision.mode()))
            .videoCodecFamily(encode.codecProfile().codecFamilyName())
            .encodeCodecProfile(Optional.of(encode.codecProfile()))
            .videoEncodeFormat(encode.format())
            .softwareEncoder(encode.softwareEncoder())
            .videoBitstreamRewrites(List.of())
            .videoDolbyVisionOutput(Optional.empty())
            .lowerVariantEncode(Optional.empty())
            .build());
  }

  /** This copy without its lower variants. */
  public TranscodeDecision withoutLowerVariants() {
    return toBuilder().lowerVariantEncode(Optional.empty()).build();
  }

  /**
   * How the encode deinterlaces an interlaced source; empty for a copy and for a source whose
   * stored field order is progressive or unspecified. An interlaced source is never copied.
   */
  public Optional<Deinterlace> deinterlace() {
    if (transcodeMode == null || transcodeMode.copiesVideo()) {
      return Optional.empty();
    }

    return videoSource.flatMap(VideoPlaybackFacts::deinterlace);
  }

  /**
   * The frame rate that the decision's encode runs at: the stored output frame rate of the video
   * source, or the deinterlacer's rate. Empty when the probe stored no rate.
   */
  public Optional<Fraction> outputFrameRate() {
    if (transcodeMode == null || transcodeMode.copiesVideo()) {
      return videoSource.flatMap(VideoPlaybackFacts::outputFrameRate);
    }

    return videoSource.flatMap(VideoPlaybackFacts::encodedFrameRate);
  }

  /** What the decision plans the video to become: a copy of the chosen stream or an encode. */
  public PlannedVideoOutput plannedVideoOutput() {
    if (transcodeMode == null || !transcodeMode.copiesVideo()) {
      return PlannedVideoOutput.Encode.of(encodeCodecProfile, videoEncodeFormat, videoSource);
    }

    var copy = PlannedVideoOutput.StreamCopy.of(videoSource.orElseThrow(), videoBitstreamRewrites);
    return videoDolbyVisionOutput.map(copy::withDolbyVisionOutput).orElse(copy);
  }

  /**
   * The codec string of the sample entry that a copy of the video carries, which the copy's
   * playlist entry and job name: the Dolby Vision entry's for a copy of profile 5 or 10.0 (ADR
   * 0013), otherwise the one that the probe stored.
   */
  public Optional<String> copyCodecString() {
    return videoDolbyVisionOutput
        .flatMap(DolbyVisionOutput::codecs)
        .or(() -> videoSource.flatMap(VideoPlaybackFacts::codecString));
  }

  /**
   * What the encoder of the video must list beyond 8-bit SDR: its format's features and the burn-in
   * of its image subtitle (#397).
   */
  public Set<VideoEncodeFeature> videoEncodeFeatures() {
    var sourceBase =
        videoSource
            .map(facts -> facts.dynamicRange().compatibleBase())
            .orElse(CompatibleBase.UNSPECIFIED);
    return videoEncodeFormat.encodeFeaturesFrom(
        sourceBase, burnedInSubtitle.map(BurnedInSubtitle::format));
  }

  /**
   * The dynamic range of the planned video output, as a playlist names it. Dolby Vision without a
   * compatible base is PQ.
   */
  public VideoRange videoRange() {
    return VideoRange.ofCompatibleBase(plannedVideoOutput().dynamicRange().compatibleBase());
  }

  // Lombok builder defaults — their generated setters assign them
  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class TranscodeDecisionBuilder {
    private Optional<EncodeCodecProfile> encodeCodecProfile = Optional.empty();
    private Optional<VideoPlaybackFacts> videoSource = Optional.empty();
    private List<BitstreamRewrite> videoBitstreamRewrites = List.of();
    private Optional<DolbyVisionOutput> videoDolbyVisionOutput = Optional.empty();
    private List<DecisionReason> reasons = List.of();
    private List<VideoCapabilityEntryRefusal> videoCapabilityEntryRefusals = List.of();
    private OptionalInt audioStreamIndex = OptionalInt.empty();
    private Optional<DynamicRangeChoice> dynamicRangeChoice = Optional.empty();
    private EncodeFormat videoEncodeFormat = EncodeFormat.SDR_8_BIT;
    private Optional<AssumedSourceMatrix> assumedSourceMatrix = Optional.empty();
    private SessionAudioDelivery audioDelivery = new SessionAudioDelivery.Multiplexed();
    private Optional<BurnedInSubtitle> burnedInSubtitle = Optional.empty();
    private Optional<LowerVariantEncode> lowerVariantEncode = Optional.empty();
  }
}
