package com.streamarr.server.properties;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import lombok.Builder;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Builder
@Validated
@ConfigurationProperties(prefix = "streaming")
public record StreamingProperties(
    Integer maxFormatAttempts,
    Duration targetSegmentDuration,
    Duration sessionTimeout,
    // A producer that publishes nothing for this long is classified stalled and replaced; the
    // recovery budget is attempt-bounded (targets × threshold), never a wall clock.
    Duration producerStallThreshold,
    String segmentBasePath,
    // How long createStreamSession waits for the probe of a file that has no probe outcome yet.
    Duration probeWaitLimit,
    // While a seek's first segment is pending, a job attempt on the seek's worker pauses when the
    // media stored ahead of its viewer outlasts the hold limit and its next segment by more than
    // this margin, which covers errors in the viewer's position (ADR 0044, seek priority).
    Duration seekPriorityPositionMargin,
    // The longest the worker keeps such a job attempt paused without a later yield command.
    Duration seekPriorityHoldLimit,
    // A job attempt whose media stored ahead of its viewer outlasts the high-water mark is held
    // back until that media falls to the low-water mark (ADR 0099).
    Duration holdBackHighWater,
    Duration holdBackLowWater) {

  private static final Duration SHORTEST_SESSION_TIMEOUT = Duration.ofSeconds(1);

  private static final Path SHARED_SEGMENT_FOLDER =
      Path.of(System.getProperty("java.io.tmpdir"), "streamarr-segments");

  public StreamingProperties {
    if (maxFormatAttempts == null) {
      maxFormatAttempts = 4;
    }

    if (maxFormatAttempts <= 0) {
      throw new IllegalArgumentException(
          "streaming.max-format-attempts must be positive, got " + maxFormatAttempts);
    }

    if (targetSegmentDuration == null) {
      targetSegmentDuration = Duration.ofSeconds(6);
    }

    // Segment duration divides the relocation gap and scales every seek offset; zero divides by
    // zero on the segment-request path.
    requirePositive("streaming.target-segment-duration", targetSegmentDuration);

    if (sessionTimeout == null) {
      sessionTimeout = Duration.ofSeconds(60);
    }

    // The sweep counts idle time in whole seconds. The server checks a held segment request twice
    // in each session timeout, so a much shorter one would keep it checking all the time.
    if (sessionTimeout.compareTo(SHORTEST_SESSION_TIMEOUT) < 0) {
      throw new IllegalArgumentException(
          "streaming.session-timeout must be at least "
              + SHORTEST_SESSION_TIMEOUT
              + ", got "
              + sessionTimeout);
    }

    if (producerStallThreshold == null) {
      producerStallThreshold = Duration.ofSeconds(10);
    }

    // A zero threshold classifies every producer stalled on its first poll, replacing healthy
    // producers until every execution target is exhausted.
    requirePositive("streaming.producer-stall-threshold", producerStallThreshold);

    if (probeWaitLimit == null) {
      probeWaitLimit = Duration.ofSeconds(15);
    }

    requirePositive("streaming.probe-wait-limit", probeWaitLimit);

    if (seekPriorityPositionMargin == null) {
      seekPriorityPositionMargin = Duration.ofSeconds(3);
    }

    if (seekPriorityPositionMargin.isNegative()) {
      throw new IllegalArgumentException(
          "streaming.seek-priority-position-margin must not be negative, got "
              + seekPriorityPositionMargin);
    }

    if (seekPriorityHoldLimit == null) {
      seekPriorityHoldLimit = Duration.ofSeconds(3);
    }

    requirePositive("streaming.seek-priority-hold-limit", seekPriorityHoldLimit);

    holdBackHighWater = Objects.requireNonNullElse(holdBackHighWater, Duration.ofSeconds(60));
    holdBackLowWater = Objects.requireNonNullElse(holdBackLowWater, Duration.ofSeconds(30));

    // A held job attempt's viewer must have the next segment, a seek's pause and the position
    // margin left when it resumes, or a hold could stall its own viewer.
    var resumeNeeds =
        targetSegmentDuration.plus(seekPriorityHoldLimit).plus(seekPriorityPositionMargin);
    if (holdBackLowWater.compareTo(resumeNeeds) < 0) {
      throw new IllegalArgumentException(
          "streaming.hold-back-low-water must cover the target segment duration, the seek priority"
              + " hold limit and position margin, "
              + resumeNeeds
              + ", got "
              + holdBackLowWater);
    }

    if (holdBackHighWater.compareTo(holdBackLowWater) <= 0) {
      throw new IllegalArgumentException(
          "streaming.hold-back-high-water must exceed streaming.hold-back-low-water, got "
              + holdBackHighWater
              + " and "
              + holdBackLowWater);
    }

    if (segmentBasePath == null || segmentBasePath.isBlank()) {
      segmentBasePath = SHARED_SEGMENT_FOLDER.toString();
    }
  }

  /**
   * The segment folder when only this server uses it. Every server process on a machine that names
   * no segment folder uses the same one in the system's temporary folder, so that folder is no
   * server's own.
   */
  public Optional<Path> ownedSegmentFolder() {
    var segmentFolder = Path.of(segmentBasePath);
    if (isSharedSegmentFolder(segmentFolder)) {
      return Optional.empty();
    }

    return Optional.of(segmentFolder);
  }

  // Another spelling of the shared folder's path, or a soft link to it, names the same folder.
  private static boolean isSharedSegmentFolder(Path segmentFolder) {
    try {
      return Files.isSameFile(segmentFolder, SHARED_SEGMENT_FOLDER);
    } catch (NoSuchFileException _) {
      // One of the two is missing. At its start the server has created the named folder, so the
      // missing one is the shared folder, which cannot be the named one.
      return false;
    } catch (IOException _) {
      // The server cannot tell the two apart, so it deletes nothing in the named folder.
      return true;
    }
  }

  private static void requirePositive(String property, Duration value) {
    if (value.isZero() || value.isNegative()) {
      throw new IllegalArgumentException(property + " must be positive, got " + value);
    }
  }
}
