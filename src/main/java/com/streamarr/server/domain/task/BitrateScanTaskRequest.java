package com.streamarr.server.domain.task;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * {@code failedAttempts} counts the result-less attempts of the chunk at {@code
 * failedKeyframeInterval}; {@code failedAssemblies}, the scans whose chunks could not be joined.
 */
@Builder(toBuilder = true)
public record BitrateScanTaskRequest(
    @NonNull UUID mediaFileId,
    @NonNull String filepathUri,
    @NonNull SourceFileSnapshot snapshot,
    @NonNull String keyframePositionsDigest,
    int measurementVersion,
    int failedAttempts,
    int failedKeyframeInterval,
    int failedAssemblies) {

  public BitrateScanKey key() {
    return new BitrateScanKey(snapshot, keyframePositionsDigest, measurementVersion);
  }
}
