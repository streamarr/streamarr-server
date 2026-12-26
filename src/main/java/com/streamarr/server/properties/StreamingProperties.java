package com.streamarr.server.properties;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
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
    Duration probeWaitLimit) {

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

    // The sweep counts idle time in whole seconds. A held segment request counts as access after
    // half the session timeout, so a timeout near zero would make its wait a busy loop.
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
