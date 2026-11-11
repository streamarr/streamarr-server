package com.streamarr.server.domain.streaming;

import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import lombok.Builder;
import lombok.NonNull;

/**
 * The video a transcode decision plans: a stream copy or an encode (ADR 0013), never with an
 * UNSPECIFIED base, HDR10+ or Dolby Vision presence (ADR 0036). A Dolby Vision copy keeps the
 * probe's stored facts, RPU observations it could not make included, as it passes the RPUs through.
 */
public sealed interface PlannedVideoOutput {

  VideoDynamicRange dynamicRange();

  private static void requireSpecified(VideoDynamicRange range) {
    if (range.compatibleBase() == CompatibleBase.UNSPECIFIED
        || range.hdr10Plus() == Presence.UNSPECIFIED
        || range.dolbyVision() instanceof DolbyVision.Unspecified) {
      throw new IllegalArgumentException(
          "A planned output's dynamic range cannot hold an UNSPECIFIED value");
    }
  }

  /**
   * A stream copy of the chosen video stream. Only a PQ copy holds static HDR metadata, the values
   * the probe stored, which the worker writes into the hvcC record (ADR 0036); {@code
   * dolbyVisionOutput} is present only on a copy the playlist describes as Dolby Vision (ADR 0013).
   */
  @Builder(toBuilder = true)
  record StreamCopy(
      @NonNull VideoDynamicRange dynamicRange,
      @NonNull Optional<VideoCodecProfile> codecProfile,
      @NonNull OptionalInt codecLevel,
      @NonNull OptionalInt bitDepth,
      @NonNull Optional<ChromaSubsampling> chromaSubsampling,
      @NonNull List<BitstreamRewrite> bitstreamRewrites,
      @NonNull Optional<MasteringDisplayColorVolume> masteringDisplay,
      @NonNull Optional<ContentLightLevel> contentLightLevel,
      @NonNull Optional<DolbyVisionOutput> dolbyVisionOutput)
      implements PlannedVideoOutput {

    public StreamCopy {
      requireSpecified(dynamicRange);
      bitstreamRewrites = List.copyOf(bitstreamRewrites);
      if (dolbyVisionOutput.isPresent()
          && !(dynamicRange.dolbyVision() instanceof DolbyVision.Present)) {
        throw new IllegalArgumentException(
            "A planned copy without Dolby Vision cannot hold a Dolby Vision output");
      }
    }

    /** This copy, described as Dolby Vision with the output. */
    public StreamCopy withDolbyVisionOutput(@NonNull DolbyVisionOutput output) {
      return toBuilder().dolbyVisionOutput(Optional.of(output)).build();
    }

    /** The copy of the chosen video stream with the bitstream rewrites. */
    public static StreamCopy of(
        @NonNull VideoPlaybackFacts source, @NonNull List<BitstreamRewrite> bitstreamRewrites) {
      var properties = source.videoProperties();
      var range = plannedRange(source.dynamicRange().afterRewrites(bitstreamRewrites));
      var copy =
          StreamCopy.builder()
              .dynamicRange(range)
              .codecProfile(properties.flatMap(VideoStreamProperties::codecProfile))
              .codecLevel(
                  properties.map(VideoStreamProperties::codecLevel).orElseGet(OptionalInt::empty))
              .bitDepth(source.bitDepth())
              .chromaSubsampling(source.chromaSubsampling())
              .bitstreamRewrites(bitstreamRewrites);
      if (range.compatibleBase() == CompatibleBase.PQ) {
        copy.masteringDisplay(source.masteringDisplay())
            .contentLightLevel(source.contentLightLevel());
      }

      return copy.build();
    }

    /**
     * The format of an encode in this copy's range and bit depth, which the lower variants beside
     * it keep (ADR 0086). Dolby Vision without a compatible base is PQ. Empty when no encode writes
     * them: SDR has 8 or 10 bits, and PQ or HLG has 10.
     */
    public Optional<EncodeFormat> encodeFormatInItsRangeAndBitDepth() {
      var range = VideoRange.ofCompatibleBase(dynamicRange.compatibleBase());
      var depth = bitDepth.orElse(0);
      if (range == VideoRange.SDR && depth == 8) {
        return Optional.of(EncodeFormat.SDR_8_BIT);
      }

      if (depth != 10) {
        return Optional.empty();
      }

      return Optional.of(new EncodeFormat(range, depth));
    }

    /**
     * Whether only a worker that checks a copy against its planned output can deliver this copy: a
     * copy whose output is not SDR, or that lists a rewrite. An SDR copy without rewrites passes
     * the source through, so any worker delivers it (ADR 0013).
     */
    public boolean requiresPlannedOutputSupport() {
      return dynamicRange.compatibleBase() != CompatibleBase.SDR || !bitstreamRewrites.isEmpty();
    }

    // A copy of a source whose compatible base is UNSPECIFIED plans SDR (ADR 0013). HDR10+ or
    // Dolby Vision that the probe could not check plans as absent, as the playlist announces it.
    private static VideoDynamicRange plannedRange(VideoDynamicRange source) {
      var base = source.compatibleBase();
      if (base == CompatibleBase.UNSPECIFIED) {
        base = CompatibleBase.SDR;
      }

      var hdr10Plus = source.hdr10Plus();
      if (hdr10Plus == Presence.UNSPECIFIED) {
        hdr10Plus = Presence.ABSENT;
      }

      var dolbyVision = source.dolbyVision();
      if (dolbyVision instanceof DolbyVision.Unspecified) {
        dolbyVision = new DolbyVision.Absent();
      }

      return new VideoDynamicRange(base, hdr10Plus, dolbyVision);
    }

    // Lombok builder defaults — its generated setters assign them
    @SuppressWarnings({"java:S1068", "java:S9438"})
    public static class StreamCopyBuilder {
      private OptionalInt bitDepth = OptionalInt.empty();
      private Optional<ChromaSubsampling> chromaSubsampling = Optional.empty();
      private Optional<MasteringDisplayColorVolume> masteringDisplay = Optional.empty();
      private Optional<ContentLightLevel> contentLightLevel = Optional.empty();
      private Optional<DolbyVisionOutput> dolbyVisionOutput = Optional.empty();
    }
  }

  /**
   * An encode in the codec profile it forces, writing 4:2:0 at 8 or 10 bits; H.264 is always 8-bit
   * SDR, since almost no device decodes 10-bit H.264 (#397). Only a PQ encode holds HDR10 static
   * metadata.
   */
  @Builder
  record Encode(
      @NonNull Optional<EncodeCodecProfile> codecProfile,
      @NonNull VideoDynamicRange dynamicRange,
      int bitDepth,
      @NonNull ChromaSubsampling chromaSubsampling,
      @NonNull Optional<MasteringDisplayColorVolume> masteringDisplay,
      @NonNull Optional<ContentLightLevel> contentLightLevel)
      implements PlannedVideoOutput {

    // Decision 173 of #397: a P3 D65 display of 1000 and 0.0001 cd/m², in HEVC SEI units, and a
    // content light level of 0, which CTA-861.3 reads as unknown. Never invented source values.
    private static final MasteringDisplayColorVolume FALLBACK_DISPLAY =
        MasteringDisplayColorVolume.builder()
            .red(new ChromaticityCoordinates(34_000, 16_000))
            .green(new ChromaticityCoordinates(13_250, 34_500))
            .blue(new ChromaticityCoordinates(7_500, 3_000))
            .whitePoint(new ChromaticityCoordinates(15_635, 16_450))
            .maxLuminance(10_000_000)
            .minLuminance(1)
            .build();
    private static final ContentLightLevel UNKNOWN_LIGHT_LEVEL = new ContentLightLevel(0, 0);

    public Encode {
      requireSpecified(dynamicRange);
      if (bitDepth != 8 && bitDepth != 10) {
        throw new IllegalArgumentException("A planned encode's bit depth must be 8 or 10");
      }

      if (chromaSubsampling != ChromaSubsampling.CHROMA_420) {
        throw new IllegalArgumentException("A planned encode must write 4:2:0");
      }

      if (codecProfile.filter(EncodeCodecProfile.H264_HIGH::equals).isPresent()
          && (bitDepth != 8 || dynamicRange.compatibleBase() != CompatibleBase.SDR)) {
        throw new IllegalArgumentException("A planned H.264 encode must be 8-bit SDR");
      }

      if (dynamicRange.compatibleBase() != CompatibleBase.PQ
          && (masteringDisplay.isPresent() || contentLightLevel.isPresent())) {
        throw new IllegalArgumentException("Only a planned PQ encode holds static HDR metadata");
      }
    }

    /** Every encode is 8-bit 4:2:0 SDR unless the decision names another format (#397). */
    public static Encode sdr(@NonNull Optional<EncodeCodecProfile> codecProfile) {
      return Encode.builder()
          .codecProfile(codecProfile)
          .dynamicRange(VideoDynamicRange.SDR)
          .bitDepth(8)
          .chromaSubsampling(ChromaSubsampling.CHROMA_420)
          .build();
    }

    /**
     * The 4:2:0 encode in the format. A PQ encode writes the probe's static HDR values, else the
     * RPUs' level 6 light level, else the fallback display and an unknown light level, so every job
     * attempt of a variant writes the same metadata (#397).
     */
    public static Encode of(
        @NonNull Optional<EncodeCodecProfile> codecProfile,
        @NonNull EncodeFormat format,
        @NonNull Optional<VideoPlaybackFacts> source) {
      var encode =
          Encode.builder()
              .codecProfile(codecProfile)
              .dynamicRange(
                  new VideoDynamicRange(
                      format.compatibleBase(), Presence.ABSENT, new DolbyVision.Absent()))
              .bitDepth(format.bitDepth())
              .chromaSubsampling(ChromaSubsampling.CHROMA_420);
      if (format.range() == VideoRange.PQ) {
        encode
            .masteringDisplay(
                Optional.of(
                    source.flatMap(VideoPlaybackFacts::masteringDisplay).orElse(FALLBACK_DISPLAY)))
            .contentLightLevel(
                Optional.of(
                    source
                        .flatMap(VideoPlaybackFacts::contentLightLevel)
                        .or(() -> source.flatMap(Encode::rpuContentLightLevel))
                        .orElse(UNKNOWN_LIGHT_LEVEL)));
      }

      return encode.build();
    }

    private static Optional<ContentLightLevel> rpuContentLightLevel(VideoPlaybackFacts source) {
      if (source.dynamicRange().dolbyVision() instanceof DolbyVision.Present present) {
        return present.rpuContentLightLevel();
      }

      return Optional.empty();
    }

    // Lombok builder defaults — its generated setters assign them
    @SuppressWarnings({"java:S1068", "java:S9438"})
    public static class EncodeBuilder {
      private Optional<MasteringDisplayColorVolume> masteringDisplay = Optional.empty();
      private Optional<ContentLightLevel> contentLightLevel = Optional.empty();
    }
  }
}
