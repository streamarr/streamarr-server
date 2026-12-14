package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.context.ApplicationEventPublisher;

// Used only during construction. Neither the running server nor any request handler
// retains this object. All owners share the same live registrations and attempt indexes.
final class WorkerServices {
  final LiveWorkerConnectionRegistry connections;
  final WorkerPlacement placement;
  final PlaybackControl control;
  final JobAttempts jobs;
  final WorkerProbes probes;
  final JobAttemptEvents reports;
  final WorkerUploads uploads;
  final SubtitleExtractionAttempts subtitles;
  final WorkerSubtitleReports subtitleReports;

  @Builder
  WorkerServices(
      @NonNull WorkerSessionServerConfiguration configuration,
      @NonNull MeterRegistry meterRegistry,
      @NonNull HeldSegmentRequests heldRequests,
      @NonNull ApplicationEventPublisher eventPublisher) {
    jobs = new JobAttempts(heldRequests, meterRegistry);
    var attempts = new ProbeAttempts(meterRegistry);
    var meters = new WorkerCapacityMeters(meterRegistry);
    subtitles = new SubtitleExtractionAttempts(configuration.subtitleExtractionTimeout());
    connections =
        LiveWorkerConnectionRegistry.builder()
            .configuration(configuration)
            .jobAttempts(jobs)
            .probeAttempts(attempts)
            .subtitleExtractions(subtitles)
            .capacityMeters(meters)
            .build();
    placement = new WorkerPlacement(connections, jobs);
    control = new PlaybackControl(connections, jobs, meterRegistry);
    probes = new WorkerProbes(connections, attempts, configuration);
    reports =
        JobAttemptEvents.builder()
            .registry(connections)
            .jobAttempts(jobs)
            .heldRequests(heldRequests)
            .eventPublisher(eventPublisher)
            .meterRegistry(meterRegistry)
            .build();
    uploads =
        WorkerUploads.builder()
            .registry(connections)
            .jobAttempts(jobs)
            .reports(reports)
            .heldRequests(heldRequests)
            .eventPublisher(eventPublisher)
            .capacityMeters(meters)
            .containedFailures(new ContainedFailureMetrics(meterRegistry))
            .startReportTimeoutNanos(configuration.startReportTimeout().toNanos())
            .build();
    subtitleReports =
        new WorkerSubtitleReports(connections, subtitles, configuration.subtitleReportLimits());
  }

  WorkerSessionGrpcService.Routes routes() {
    var events =
        WorkerSessionEvents.builder()
            .connections(connections)
            .reports(reports)
            .placement(placement)
            .probes(probes)
            .subtitles(subtitles)
            .build();
    return WorkerSessionGrpcService.Routes.builder()
        .events(events)
        .uploads(uploads)
        .probes(probes)
        .subtitles(subtitleReports)
        .build();
  }
}
