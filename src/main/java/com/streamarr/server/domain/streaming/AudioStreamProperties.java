package com.streamarr.server.domain.streaming;

import java.util.Optional;
import java.util.OptionalInt;
import lombok.Builder;
import lombok.NonNull;

/**
 * The audio stream facts probe version 7 adds, as ffprobe reports them. {@code StreamInfo.comment}
 * holds the seventh disposition, because subtitle streams report it too.
 */
@Builder
public record AudioStreamProperties(
    @NonNull Optional<String> channelLayout,
    @NonNull Optional<String> sampleFormat,
    boolean visualImpaired,
    boolean descriptions,
    boolean original,
    boolean dub,
    boolean cleanEffects,
    boolean dependent,
    @NonNull OptionalInt flacMinimumBlockSizeSamples) {

  // Lombok builder defaults — its generated setters assign them
  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class AudioStreamPropertiesBuilder {
    private Optional<String> channelLayout = Optional.empty();
    private Optional<String> sampleFormat = Optional.empty();
    private OptionalInt flacMinimumBlockSizeSamples = OptionalInt.empty();
  }
}
