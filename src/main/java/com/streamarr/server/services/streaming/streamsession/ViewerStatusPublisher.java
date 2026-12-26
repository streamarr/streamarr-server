package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.JobAttemptPurpose;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.domain.streaming.ViewerStatusSource;
import com.streamarr.server.services.streaming.JobAttemptControl;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.streamsession.ViewerStatusTracker.VariantRole;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import lombok.Builder;
import lombok.NonNull;

/**
 * Tells each worker what its job attempts are for and where their viewers are (ADR 0137). Every
 * change of a fact compares what the worker should know with what it was last told, so no change is
 * lost while a start is being sent. No two stream sessions share a lock here.
 */
@Builder
final class ViewerStatusPublisher {

  @NonNull private final JobAttemptControl jobAttemptControl;
  @NonNull private final RuntimeStreamSessionRegistry runtimeRegistry;
  @NonNull private final Clock clock;

  /** The variants that the stream session's player requests and last received. */
  @NonNull
  private final Function<StreamSessionRegistration, Optional<VariantSwitchState>> selection;

  private final ConcurrentHashMap<StreamSessionRegistration, ViewerStatusTracker> trackers =
      new ConcurrentHashMap<>();

  /** Covers each job attempt of the variant that a start tries, from its first command on. */
  ViewerStatusSource sourceFor(
      @NonNull StreamSessionRegistration registration, @NonNull String variantLabel) {
    return jobAttemptId ->
        trackerOf(registration)
            .flatMap(tracker ->
                tracker.takeUpdateFor(() -> roleOf(registration, variantLabel), jobAttemptId));
  }

  /** The player requested media up to the end. */
  void mediaRequested(@NonNull SegmentRequest request, @NonNull Duration end) {
    trackerOf(request.registration()).ifPresent(tracker -> tracker.mediaRequested(request, end));
  }

  /** A relocation for the request is about to start. The end is that of the requested media. */
  void seekStarted(@NonNull SegmentRequest starting, @NonNull Duration end) {
    trackerOf(starting.registration()).ifPresent(tracker -> tracker.seekStarted(starting, end));
  }

  /** The player reported a position, which the stream session holds. */
  void viewerReported(@NonNull StreamSessionRegistration registration) {
    runtimeRegistry
        .find(registration)
        .ifPresent(reported ->
            trackerOf(registration)
                .ifPresent(tracker -> tracker.viewerReported(reported::getLatestTimelineReport)));
  }

  /** The request ended in any way, which ends the seek that it started. */
  void requestEnded(@NonNull SegmentRequest ended) {
    trackerOf(ended.registration()).ifPresent(tracker -> tracker.requestEnded(ended));
  }

  /**
   * Tells the workers what changed about the stream session's viewer. The caller holds none of the
   * playback locks, because a slow connection to a worker can delay the send.
   */
  void sendUpdates(@NonNull StreamSessionRegistration registration) {
    runtimeRegistry
        .find(registration)
        .ifPresent(session ->
            session
                .getVariantHandles()
                .forEach((label, handle) -> sendUpdate(session, label, handle)));
  }

  private void sendUpdate(StreamSession session, String variantLabel, TranscodeHandle handle) {
    var registration = session.getRegistration();
    if (handle.status() != TranscodeStatus.ACTIVE
        || trackerOf(registration)
            .filter(tracker ->
                tracker.hasUpdateFor(() -> roleOf(registration, variantLabel), handle.attemptId()))
            .isEmpty()) {
      return;
    }

    jobAttemptControl.sendViewerStatus(handle.attemptId(), sourceFor(registration, variantLabel));
  }

  void forget(@NonNull StreamSessionRegistration registration) {
    trackers.remove(registration);
  }

  // A stream session leaves the registry before it is forgotten here, so state made for one that
  // has left would never be removed.
  private Optional<ViewerStatusTracker> trackerOf(StreamSessionRegistration registration) {
    return Optional.ofNullable(
        trackers.computeIfAbsent(
            registration,
            _ ->
                runtimeRegistry
                    .find(registration)
                    .map(_ -> new ViewerStatusTracker(clock))
                    .orElse(null)));
  }

  // Read under the tracker's monitor, so it takes no lock that covers more than memory.
  private VariantRole roleOf(StreamSessionRegistration registration, String variantLabel) {
    var requested =
        selection
            .apply(registration)
            .filter(state -> state.isLeft(variantLabel))
            .map(VariantSwitchState::requestedLabel);
    return VariantRole.builder()
        .label(variantLabel)
        .purpose(
            requested.isPresent()
                ? JobAttemptPurpose.LEFT_VARIANT
                : JobAttemptPurpose.NEEDED_VARIANT)
        .requestedVariantRuns(requested.filter(label -> runs(registration, label)).isPresent())
        .build();
  }

  // A worker can still refuse a start that it has not confirmed.
  private boolean runs(StreamSessionRegistration registration, String variantLabel) {
    return runtimeRegistry
        .find(registration)
        .flatMap(session -> session.getVariantHandle(variantLabel))
        .filter(handle -> jobAttemptControl.hasStarted(handle.attemptId()))
        .isPresent();
  }
}
