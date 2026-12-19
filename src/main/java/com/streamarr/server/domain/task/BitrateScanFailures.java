package com.streamarr.server.domain.task;

import lombok.Builder;

/**
 * The failures of a scheduled bitrate scan's inputs: {@code failedAttempts} counts the result-less
 * attempts of the chunk at {@code failedKeyframeInterval}; {@code failedAssemblies}, the scans
 * whose chunks could not be joined.
 */
@Builder(toBuilder = true)
public record BitrateScanFailures(
    int failedAttempts, int failedKeyframeInterval, int failedAssemblies) {

  public static final BitrateScanFailures NONE = builder().build();
}
