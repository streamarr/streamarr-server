package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.JobAttemptPurpose;
import com.streamarr.server.domain.streaming.TimelineReport;
import com.streamarr.server.domain.streaming.ViewerPosition;
import com.streamarr.server.domain.streaming.ViewerStatus;
import com.streamarr.server.services.streaming.SegmentRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/**
 * What one start of a stream session has told the workers about its viewer, and the facts that the
 * next updates need. Its monitor covers only memory. An update reads the variant's role under it,
 * so of two updates the one with the higher revision holds the later facts.
 */
@RequiredArgsConstructor
final class ViewerStatusTracker {

  // A viewer further ahead than the worker believes needs a correction sooner, because that error
  // can pause a job attempt whose media the viewer already needs (ADR 0137).
  private static final Duration AHEAD_LIMIT = Duration.ofSeconds(2);

  private final Clock clock;
  private final ViewerEvidence viewer = new ViewerEvidence();
  // Both by variant label. The arrival names the segment request that started the seek.
  private final Map<String, Long> pendingSeeks = new HashMap<>();
  private final Map<String, Told> told = new HashMap<>();
  private Optional<TimelineReport> lastReport = Optional.empty();
  // Grows across all job attempts, so it also grows for each of them.
  private long revision;

  /** What an update says of a job attempt's variant, apart from its viewer. */
  @Builder
  record VariantRole(
      @NonNull String label, @NonNull JobAttemptPurpose purpose, boolean requestedVariantRuns) {}

  private record Told(UUID jobAttemptId, ViewerStatus status, Instant at) {

    private boolean stillHolds(ViewerStatus current, Instant now) {
      return status.purpose() == current.purpose()
          && status.seekWaits() == current.seekWaits()
          && status.requestedVariantRuns() == current.requestedVariantRuns()
          && placesTheViewerAt(current.viewerPosition(), now);
    }

    private boolean placesTheViewerAt(Optional<ViewerPosition> current, Instant now) {
      var believed =
          status.viewerPosition().map(position -> position.after(Duration.between(at, now)));
      if (believed.isEmpty() || current.isEmpty()) {
        return believed.equals(current);
      }

      var ahead = current.get().mediaTime().minus(believed.get().mediaTime());
      return believed.get().advances() == current.get().advances()
          && ahead.compareTo(AHEAD_LIMIT) <= 0
          && ahead.negated().compareTo(ViewerEvidence.BEHIND_LIMIT) <= 0;
    }
  }

  synchronized void mediaRequested(SegmentRequest request, Duration end) {
    viewer.requested(request, end, clock.instant());
  }

  synchronized void seekStarted(SegmentRequest starting, Duration end) {
    pendingSeeks.put(starting.variantLabel(), starting.arrival());
    viewer.seekStarted(starting, end, clock.instant());
  }

  /**
   * Reads the latest report here, so of two reports at once the later one stays. It counts once,
   * from now on this clock, because the viewer can have sought before the next call.
   */
  synchronized void viewerReported(Supplier<Optional<TimelineReport>> latest) {
    var report = latest.get();
    if (report.equals(lastReport)) {
      return;
    }

    lastReport = report;
    report
        .map(received ->
            new TimelineReport(received.positionSeconds(), received.state(), clock.instant()))
        .ifPresent(viewer::reported);
  }

  synchronized void requestEnded(SegmentRequest ended) {
    pendingSeeks.values().removeIf(arrival -> arrival == ended.arrival());
  }

  synchronized boolean hasUpdateFor(Supplier<VariantRole> role, UUID jobAttemptId) {
    return nextUpdateFor(role.get(), jobAttemptId).isPresent();
  }

  /** Counts what it returns as told. Empty when the job attempt's last update still holds. */
  synchronized Optional<ViewerStatus> takeUpdateFor(Supplier<VariantRole> role, UUID jobAttemptId) {
    var current = role.get();
    var next = nextUpdateFor(current, jobAttemptId);
    next.ifPresent(status -> {
      revision = status.revision();
      told.put(current.label(), new Told(jobAttemptId, status, clock.instant()));
    });
    return next;
  }

  private Optional<ViewerStatus> nextUpdateFor(VariantRole role, UUID jobAttemptId) {
    var now = clock.instant();
    var current =
        ViewerStatus.builder()
            .revision(revision + 1)
            .purpose(role.purpose())
            .requestedVariantRuns(role.requestedVariantRuns())
            .seekWaits(pendingSeeks.containsKey(role.label()))
            .viewerPosition(viewer.position(now))
            .build();
    var stillHolds =
        Optional.ofNullable(told.get(role.label()))
            .filter(earlier -> earlier.jobAttemptId().equals(jobAttemptId))
            .filter(earlier -> earlier.stillHolds(current, now));
    return stillHolds.isPresent() ? Optional.empty() : Optional.of(current);
  }
}
