package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.JobAttemptDescription;
import com.streamarr.server.domain.streaming.JobAttemptPurpose;
import com.streamarr.server.domain.streaming.TimelineReport;
import com.streamarr.server.domain.streaming.ViewerPosition;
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
 * What one start of a stream session has told the workers about its job attempts, and the facts
 * that the next descriptions need. Its monitor covers only memory. A description reads the variant
 * under it, so of two descriptions the one with the higher revision holds the later facts.
 */
@RequiredArgsConstructor
final class DescribedStreamSession {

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

  /** What a description says of a job attempt's variant, apart from its viewer. */
  @Builder
  record DescribedVariant(
      @NonNull String label, @NonNull JobAttemptPurpose purpose, boolean requestedVariantRuns) {}

  private record Told(UUID jobAttemptId, JobAttemptDescription description, Instant at) {

    private boolean stillHolds(JobAttemptDescription current, Instant now) {
      return description.purpose() == current.purpose()
          && description.seekWaits() == current.seekWaits()
          && description.requestedVariantRuns() == current.requestedVariantRuns()
          && placesTheViewerAt(current.viewerPosition(), now);
    }

    private boolean placesTheViewerAt(Optional<ViewerPosition> current, Instant now) {
      var believed =
          description.viewerPosition().map(position -> position.after(Duration.between(at, now)));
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

  synchronized boolean hasNewsOf(Supplier<DescribedVariant> variant, UUID jobAttemptId) {
    return news(variant.get(), jobAttemptId).isPresent();
  }

  /** Counts what it returns as told. Empty when the job attempt's last description still holds. */
  synchronized Optional<JobAttemptDescription> describe(
      Supplier<DescribedVariant> variant, UUID jobAttemptId) {
    var current = variant.get();
    var next = news(current, jobAttemptId);
    next.ifPresent(description -> {
      revision = description.revision();
      told.put(current.label(), new Told(jobAttemptId, description, clock.instant()));
    });
    return next;
  }

  private Optional<JobAttemptDescription> news(DescribedVariant variant, UUID jobAttemptId) {
    var now = clock.instant();
    var current =
        JobAttemptDescription.builder()
            .revision(revision + 1)
            .purpose(variant.purpose())
            .requestedVariantRuns(variant.requestedVariantRuns())
            .seekWaits(pendingSeeks.containsKey(variant.label()))
            .viewerPosition(viewer.position(now))
            .build();
    var stillHolds =
        Optional.ofNullable(told.get(variant.label()))
            .filter(earlier -> earlier.jobAttemptId().equals(jobAttemptId))
            .filter(earlier -> earlier.stillHolds(current, now));
    return stillHolds.isPresent() ? Optional.empty() : Optional.of(current);
  }
}
