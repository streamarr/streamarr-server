package com.streamarr.server.domain.streaming;

import java.time.Duration;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * Times lie on the zero-based media timeline of the keyframe positions and segment grid, so a
 * chapter that starts before the container's start time has a negative start time.
 */
@Builder
public record Chapter(
    @NonNull Optional<Duration> startTime,
    @NonNull Optional<Duration> endTime,
    @NonNull Optional<String> title) {

  /** The longest title, in bytes of UTF-8, that a probe reports. */
  public static final int MAXIMUM_TITLE_BYTES = 512;

  // Lombok builder defaults — its generated setters assign them
  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class ChapterBuilder {
    private Optional<Duration> startTime = Optional.empty();
    private Optional<Duration> endTime = Optional.empty();
    private Optional<String> title = Optional.empty();
  }
}
