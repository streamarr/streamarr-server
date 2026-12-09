package com.streamarr.server.domain.streaming;

import java.util.Optional;
import java.util.OptionalInt;
import lombok.Builder;
import lombok.NonNull;

/**
 * The chosen video stream's playback facts; the job carries its index, codec family, dynamic range
 * and codec string as ADR 0036's source description. {@code rotationDegrees} is counterclockwise,
 * and {@code containerCropping} counts the pixels the container removes before the rotation.
 */
@Builder
public record VideoPlaybackFacts(
    int streamIndex,
    @NonNull Optional<ProbedCodecFamily> codecFamily,
    @NonNull VideoDynamicRange dynamicRange,
    @NonNull OptionalInt bitDepth,
    @NonNull Optional<ChromaSubsampling> chromaSubsampling,
    @NonNull Optional<String> codecString,
    @NonNull OptionalInt rotationDegrees,
    @NonNull Optional<ContainerCropping> containerCropping,
    @NonNull FrameRateRule frameRateRule,
    @NonNull Optional<VideoStreamProperties> videoProperties,
    @NonNull Optional<MasteringDisplayColorVolume> masteringDisplay,
    @NonNull Optional<ContentLightLevel> contentLightLevel,
    @NonNull Optional<String> sampleEntry,
    @NonNull Optional<Fraction> maximumFrameRate) {

  /**
   * The output frame rate that the rule chose for the stream (ADR 0037), empty when the rule
   * refuses one. A deinterlaced encode can run at twice this rate ({@link
   * TranscodeDecision#outputFrameRate}).
   */
  public Optional<Fraction> outputFrameRate() {
    return frameRateRule.outputFrameRate();
  }

  /** The field order of an interlaced stream; empty for a progressive or unspecified order. */
  public Optional<FieldOrder> interlacedFieldOrder() {
    return frameRateRule.inputs().fieldOrder().filter(FieldOrder::isInterlaced);
  }

  /**
   * How an encode of the stream deinterlaces it; empty for a progressive or unspecified field
   * order.
   */
  public Optional<Deinterlace> deinterlace() {
    return interlacedFieldOrder().map(fieldOrder -> Deinterlace.of(fieldOrder, outputFrameRate()));
  }

  /**
   * The rate at which an encode of the stream runs: the output frame rate, or the deinterlacer's
   * rate for an interlaced stream. Empty when the rule refuses an output frame rate.
   */
  public Optional<Fraction> encodedFrameRate() {
    return outputFrameRate()
        .map(rate -> deinterlace().map(it -> it.outputFrameRate(rate)).orElse(rate));
  }

  /**
   * The size FFmpeg scales an encode from and a player shows: the coded picture cropped, rounded
   * down to whole chroma samples, then turned only for a rotation of ±90 degrees. A crop that
   * leaves no picture keeps the coded size.
   */
  public PictureSize displayedSize(@NonNull PictureSize coded) {
    var cropped = containerCropping.flatMap(crop -> cropped(coded, crop)).orElse(coded);
    if (rotationDegrees.isEmpty() || Math.abs(rotationDegrees.getAsInt()) != 90) {
      return cropped;
    }

    return new PictureSize(cropped.height(), cropped.width());
  }

  private Optional<PictureSize> cropped(PictureSize coded, ContainerCropping crop) {
    var width = (long) coded.width() - crop.left() - crop.right();
    var height = (long) coded.height() - crop.top() - crop.bottom();
    if (sharesChromaAcrossColumns()) {
      width -= width % 2;
    }

    if (sharesChromaAcrossRows()) {
      height -= height % 2;
    }

    if (width <= 0 || height <= 0) {
      return Optional.empty();
    }

    return Optional.of(new PictureSize((int) width, (int) height));
  }

  // A stream without a known chroma subsampling crops as 4:2:0, the subsampling of nearly every
  // source.
  private boolean sharesChromaAcrossColumns() {
    return chromaSubsampling
        .map(
            subsampling ->
                subsampling == ChromaSubsampling.CHROMA_420
                    || subsampling == ChromaSubsampling.CHROMA_422)
        .orElse(true);
  }

  private boolean sharesChromaAcrossRows() {
    return chromaSubsampling
        .map(subsampling -> subsampling == ChromaSubsampling.CHROMA_420)
        .orElse(true);
  }

  // Lombok builder defaults — its generated setters assign them
  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class VideoPlaybackFactsBuilder {
    private Optional<ProbedCodecFamily> codecFamily = Optional.empty();
    private VideoDynamicRange dynamicRange = VideoDynamicRange.UNSPECIFIED;
    private OptionalInt bitDepth = OptionalInt.empty();
    private Optional<ChromaSubsampling> chromaSubsampling = Optional.empty();
    private Optional<String> codecString = Optional.empty();
    private OptionalInt rotationDegrees = OptionalInt.empty();
    private Optional<ContainerCropping> containerCropping = Optional.empty();
    private Optional<VideoStreamProperties> videoProperties = Optional.empty();
    private Optional<MasteringDisplayColorVolume> masteringDisplay = Optional.empty();
    private Optional<ContentLightLevel> contentLightLevel = Optional.empty();
    private Optional<String> sampleEntry = Optional.empty();
    private Optional<Fraction> maximumFrameRate = Optional.empty();
  }
}
