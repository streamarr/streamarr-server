package com.streamarr.server.domain.task;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * {@code failedAttempts} counts the result-less attempts of the chunk at {@code
 * failedKeyframeInterval}; {@code failedAssemblies}, the scans whose chunks could not be joined.
 * FLAC deferrals delay another request without consuming either budget.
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
    int failedAssemblies,
    Integer flacDeferrals) {

  public BitrateScanTaskRequest {
    // Packet tasks written before FLAC scheduling have no deferral count.
    if (flacDeferrals == null) {
      flacDeferrals = 0;
    }
  }

  public BitrateScanKey key() {
    return new BitrateScanKey(snapshot, keyframePositionsDigest, measurementVersion);
  }
}
