package com.streamarr.server.services.streaming.remote.protocol;

import com.streamarr.server.domain.streaming.JobAttemptPurpose;
import com.streamarr.server.domain.streaming.ViewerPosition;
import com.streamarr.server.domain.streaming.ViewerStatus;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import lombok.NonNull;

public final class RemoteViewerStatusMapper {

  private RemoteViewerStatusMapper() {}

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  public static com.streamarr.transcode.v1.ViewerStatus toProto(
      @NonNull ViewerStatus viewerStatus) {
    var proto =
        com.streamarr.transcode.v1.ViewerStatus.newBuilder()
            .setRevision(viewerStatus.revision())
            .setPurpose(purpose(viewerStatus.purpose()))
            .setSeekWaitsForFirstMediaSegment(viewerStatus.seekWaits())
            .setRequestedVariantRuns(viewerStatus.requestedVariantRuns());
    viewerStatus.viewerPosition().ifPresent(position -> setPosition(proto, position));
    return proto.build();
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static void setPosition(
      com.streamarr.transcode.v1.ViewerStatus.Builder proto, ViewerPosition position) {
    var mediaTime = inWholeMilliseconds(position.mediaTime());
    if (position.advances()) {
      proto.setAdvancingMediaTime(mediaTime);
      return;
    }

    proto.setStandingMediaTime(mediaTime);
  }

  // Rounded up, so the worker never counts media as ahead of a viewer that has requested it.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.google.protobuf.Duration inWholeMilliseconds(Duration mediaTime) {
    var rounded = mediaTime.plus(Duration.ofMillis(1).minusNanos(1)).truncatedTo(ChronoUnit.MILLIS);
    return com.google.protobuf.Duration.newBuilder()
        .setSeconds(rounded.getSeconds())
        .setNanos(rounded.getNano())
        .build();
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.streamarr.transcode.v1.JobAttemptPurpose purpose(JobAttemptPurpose purpose) {
    return switch (purpose) {
      case NEEDED_VARIANT ->
          com.streamarr.transcode.v1.JobAttemptPurpose.JOB_ATTEMPT_PURPOSE_NEEDED_VARIANT;
      case LEFT_VARIANT ->
          com.streamarr.transcode.v1.JobAttemptPurpose.JOB_ATTEMPT_PURPOSE_LEFT_VARIANT;
    };
  }
}
