package com.streamarr.server.services.library;

import com.streamarr.server.domain.task.ProbeState;
import com.streamarr.server.domain.task.RequestedProbe;
import com.streamarr.server.domain.task.RequestedProbeResult;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.services.concurrency.ResultWait;
import com.streamarr.server.services.concurrency.Sleeper;
import com.streamarr.server.services.probe.ProbeAttemptEnds;
import com.streamarr.server.services.streaming.ProbeCapacitySource;
import java.time.Clock;
import java.time.Duration;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Opens probe runs and waits until each probe a run requested has a stored outcome or a recorded
 * failure. Probes run in db-scheduler, so the end of an attempt only prompts a read of the stored
 * results. A probe that waits for a busy worker keeps the run waiting.
 */
@Service
@Builder
@RequiredArgsConstructor
@Slf4j
public class ProbeRuns {

  private static final Duration PROGRESS_REPORT_INTERVAL = Duration.ofSeconds(30);

  private final MediaFileProbeTaskScheduler scheduler;
  private final MediaFileContainerInfoRepository outcomes;
  private final Sleeper sleeper;
  private final Clock clock;
  private final ProbeSchedulingProperties properties;
  private final ProbeCapacitySource capacitySource;
  private final ScanProbesWaiting scanProbesWaiting;
  private final ProbeAttemptEnds attemptEnds;

  public ProbeRun open() {
    return new ProbeRun(scheduler, clock);
  }

  /**
   * Waits until no probe of the run is pending or the admission end is reached. A file whose inputs
   * were replaced, or that was removed, no longer belongs to the run.
   */
  public ProbeRunSummary awaitResults(ProbeRun run, String description, AdmissionEnd admissionEnd)
      throws InterruptedException {
    try {
      return awaitPendingResults(run, description, admissionEnd);
    } finally {
      scanProbesWaiting.ended(run);
    }
  }

  private ProbeRunSummary awaitPendingResults(
      ProbeRun run, String description, AdmissionEnd admissionEnd) throws InterruptedException {
    var waiting = new Waiting(run, description);
    var scanEvents = attemptEnds.forScans();
    ResultWait.<UUID>builder()
        .events(scanEvents)
        .clock(clock)
        .sleeper(sleeper)
        .checkInterval(properties.resultCheckInterval())
        .pending(waiting.pending.keySet())
        .readAll(waiting::read)
        .readNamed(waiting::read)
        .ended(() -> scanEvents.isShuttingDown() || admissionEnd.isReached())
        .build()
        .await();
    return ProbeRunSummary.builder().counts(waiting.counts).elapsed(elapsed(run)).build();
  }

  private Duration elapsed(ProbeRun run) {
    return run.firstRequestedAt()
        .map(requestedAt -> Duration.between(requestedAt, clock.instant()))
        .orElse(Duration.ZERO);
  }

  private static void logProgress(String description, ProbeRunProgress progress) {
    var capacity = progress.capacity();
    // A scan's probes are background probes, so a scan waits while no worker grants a unit.
    if (capacity.backgroundProbeCapacity() == 0) {
      log.warn(
          "Probing for {}: {} of {} saved, {} waiting for a connected worker that can run probes",
          description,
          progress.finished(),
          progress.finished() + progress.pending(),
          progress.pending());
      return;
    }

    log.info(
        "Probing for {}: {} of {} saved, {} waiting, {} files per second, probe capacities of the"
            + " connected workers: {} playback, {} background, {} keyframe packet scans",
        description,
        progress.finished(),
        progress.finished() + progress.pending(),
        progress.pending(),
        String.format(Locale.ROOT, "%.1f", progress.filesPerSecond()),
        capacity.playbackProbeCapacity(),
        capacity.backgroundProbeCapacity(),
        capacity.keyframePacketScanCapacity());
  }

  // The probes of one run that are still pending, and the results of those that finished.
  private final class Waiting {

    private final ProbeRun run;
    private final String description;
    private final int requested;
    private final Map<UUID, RequestedProbe> pending;
    private final Map<RequestedProbeResult, Integer> counts =
        new EnumMap<>(RequestedProbeResult.class);
    private final ProgressReportInterval progressReports;

    private Waiting(ProbeRun run, String description) {
      this.run = run;
      this.description = description;
      pending = new HashMap<>(run.requested());
      requested = pending.size();
      progressReports = new ProgressReportInterval(PROGRESS_REPORT_INTERVAL, clock.instant());
    }

    // Reads the stored states of the given pending probes and returns those still pending.
    private Set<UUID> read(Set<UUID> mediaFileIds) {
      var reading = new HashMap<UUID, RequestedProbe>();
      mediaFileIds.forEach(mediaFileId -> reading.put(mediaFileId, pending.get(mediaFileId)));
      finishedProbes(reading)
          .forEach((mediaFileId, result) -> {
            pending.remove(mediaFileId);
            counts.merge(result, 1, Integer::sum);
          });
      scanProbesWaiting.pending(run, pending.size());
      reportProgressIfDue();
      return mediaFileIds.stream().filter(pending::containsKey).collect(Collectors.toSet());
    }

    private void reportProgressIfDue() {
      if (pending.isEmpty() || !progressReports.tryTakeReport(clock.instant())) {
        return;
      }

      logProgress(
          description,
          ProbeRunProgress.builder()
              .finished(requested - pending.size())
              .pending(pending.size())
              .elapsed(elapsed(run))
              .capacity(capacitySource.probeCapacity())
              .build());
    }
  }

  private Map<UUID, RequestedProbeResult> finishedProbes(Map<UUID, RequestedProbe> pending) {
    var states =
        outcomes.findProbeStates(pending.keySet()).stream()
            .collect(Collectors.toMap(ProbeState::mediaFileId, Function.identity()));
    var finished = new HashMap<UUID, RequestedProbeResult>();
    pending.forEach((mediaFileId, probe) -> {
      var result = resultOf(states.get(mediaFileId), probe);
      if (result != RequestedProbeResult.PENDING) {
        finished.put(mediaFileId, result);
      }
    });
    return finished;
  }

  // A media file without a state row was deleted.
  private static RequestedProbeResult resultOf(ProbeState state, RequestedProbe probe) {
    if (state == null) {
      return RequestedProbeResult.REMOVED;
    }

    return state.resultFor(probe);
  }
}
