package com.streamarr.server.domain.streaming;

import java.util.Optional;
import java.util.OptionalInt;
import lombok.Builder;
import lombok.NonNull;

/**
 * A video stream's coding and color signaling; empty values are ones the probe could not name, and
 * {@code codecLevel} is major × 10 + minor. A Presence is ABSENT only once {@code firstFramesRead},
 * and neither an omitted HDR metadata half nor unread first frames prove PQ10.
 */
@Builder
public record VideoStreamProperties(
    @NonNull Optional<VideoCodecProfile> codecProfile,
    @NonNull OptionalInt codecLevel,
    @NonNull Optional<VideoCodecTier> codecTier,
    @NonNull Optional<ColorPrimaries> colorPrimaries,
    @NonNull Optional<TransferCharacteristics> transferCharacteristics,
    @NonNull Optional<MatrixCoefficients> matrixCoefficients,
    @NonNull Optional<ColorRange> colorRange,
    boolean firstFramesRead,
    boolean masteringDisplayOmitted,
    boolean contentLightLevelOmitted,
    @NonNull Optional<Boolean> firstPacketsCarryPresentationTimes,
    @NonNull Optional<Boolean> copyKeepsPacketBytes) {

  // Lombok builder defaults — its generated setters assign them
  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class VideoStreamPropertiesBuilder {
    private Optional<VideoCodecProfile> codecProfile = Optional.empty();
    private OptionalInt codecLevel = OptionalInt.empty();
    private Optional<VideoCodecTier> codecTier = Optional.empty();
    private Optional<ColorPrimaries> colorPrimaries = Optional.empty();
    private Optional<TransferCharacteristics> transferCharacteristics = Optional.empty();
    private Optional<MatrixCoefficients> matrixCoefficients = Optional.empty();
    private Optional<ColorRange> colorRange = Optional.empty();
    private Optional<Boolean> firstPacketsCarryPresentationTimes = Optional.empty();
    private Optional<Boolean> copyKeepsPacketBytes = Optional.empty();
  }
}
