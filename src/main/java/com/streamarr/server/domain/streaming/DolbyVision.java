package com.streamarr.server.domain.streaming;

import java.util.Optional;
import java.util.OptionalInt;
import lombok.Builder;
import lombok.NonNull;

/** What a probe found out about Dolby Vision in one video stream (ADR 0036). */
public sealed interface DolbyVision {

  /** The probe could not check for Dolby Vision. */
  record Unspecified() implements DolbyVision {}

  /** The probe checked the record, the sample entry and the samples, and found no Dolby Vision. */
  record Absent() implements DolbyVision {}

  /**
   * The probe found a configuration record, a Dolby Vision sample entry or an RPU. RPU facts are
   * empty before probe version 5, and the enhancement layer and RPU light levels before version 8.
   */
  @Builder(toBuilder = true)
  record Present(
      @NonNull Optional<DolbyVisionConfiguration> declared,
      @NonNull Presence observedRpu,
      @NonNull Optional<DolbyVisionRpuHeader> firstRpuHeader,
      @NonNull DolbyVisionRpuPlacement rpuPlacement,
      @NonNull DolbyVisionEnhancementLayer enhancementLayer,
      @NonNull Optional<ContentLightLevel> rpuContentLightLevel)
      implements DolbyVision {

    // Lombok builder defaults — its generated setters assign them
    @SuppressWarnings({"java:S1068", "java:S9438"})
    public static class PresentBuilder {
      private Optional<DolbyVisionConfiguration> declared = Optional.empty();
      private Presence observedRpu = Presence.UNSPECIFIED;
      private Optional<DolbyVisionRpuHeader> firstRpuHeader = Optional.empty();
      private DolbyVisionRpuPlacement rpuPlacement = DolbyVisionRpuPlacement.UNSPECIFIED;
      private DolbyVisionEnhancementLayer enhancementLayer =
          DolbyVisionEnhancementLayer.UNSPECIFIED;
      private Optional<ContentLightLevel> rpuContentLightLevel = Optional.empty();
    }

    /** What a probe that reads no RPU header and no RPU placement reports. */
    public Present(
        @NonNull Optional<DolbyVisionConfiguration> declared, @NonNull Presence observedRpu) {
      this(declared, observedRpu, Optional.empty(), DolbyVisionRpuPlacement.UNSPECIFIED);
    }

    /** What a probe before version 8 reports, without the RPUs' enhancement layer and level 6. */
    public Present(
        @NonNull Optional<DolbyVisionConfiguration> declared,
        @NonNull Presence observedRpu,
        @NonNull Optional<DolbyVisionRpuHeader> firstRpuHeader,
        @NonNull DolbyVisionRpuPlacement rpuPlacement) {
      this(
          declared,
          observedRpu,
          firstRpuHeader,
          rpuPlacement,
          DolbyVisionEnhancementLayer.UNSPECIFIED,
          Optional.empty());
    }

    /**
     * This Dolby Vision after a copy converts single-track profile 7 to 8.1 (ADR 0036, #651). The
     * conversion keeps the RPUs' extension blocks, so their level 6 light levels stay.
     */
    public Present convertedToProfile81() {
      var configuration =
          DolbyVisionConfiguration.builder()
              .profile(OptionalInt.of(8))
              .level(declared.map(DolbyVisionConfiguration::level).orElse(OptionalInt.empty()))
              .baseLayerCompatibilityId(OptionalInt.of(1))
              .baseLayer(true)
              .rpu(true)
              .build();
      return new Present(
          Optional.of(configuration),
          Presence.PRESENT,
          firstRpuHeader.map(Present::withoutEnhancementLayer),
          DolbyVisionRpuPlacement.AFTER_OWN_PICTURE,
          withoutResidual(enhancementLayer),
          rpuContentLightLevel);
    }

    private static DolbyVisionEnhancementLayer withoutResidual(
        DolbyVisionEnhancementLayer enhancementLayer) {
      return switch (enhancementLayer) {
        case UNSPECIFIED -> DolbyVisionEnhancementLayer.UNSPECIFIED;
        case NONE, MEL, FEL -> DolbyVisionEnhancementLayer.NONE;
      };
    }

    private static DolbyVisionRpuHeader withoutEnhancementLayer(DolbyVisionRpuHeader header) {
      return DolbyVisionRpuHeader.builder()
          .vdrRpuProfile(1)
          .baseLayerFullRange(header.baseLayerFullRange())
          .disableResidual(true)
          .vdrBitDepth(header.vdrBitDepth())
          .build();
    }
  }
}
