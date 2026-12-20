package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.services.events.streaming.WorkerCapacityGrantedEvent;
import com.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.v1.ProbeAttemptResult;
import com.streamarr.transcode.v1.ProbeFailure;
import com.streamarr.transcode.v1.ProbeRequest;
import io.grpc.Status;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;

@Slf4j
@RequiredArgsConstructor
final class ProbeAttempts {
  private static final String DEFERRED_PROBES_METRIC = "streamarr.probes.deferred";
  // A probe refused for one of these reasons runs again later, when a worker can take it.
  private static final Set<ProbeRefusal> WAITING_FOR_WORKER =
      EnumSet.of(
          ProbeRefusal.WORKERS_BUSY,
          ProbeRefusal.NO_COMPATIBLE_WORKER,
          ProbeRefusal.NO_CONNECTED_WORKER);
  private static final Duration DEFERRAL_WARNING_INTERVAL = Duration.ofMinutes(1);
  // Ends the open report call of a probe attempt that ended with its worker session.
  private static final Status WORKER_SESSION_ENDED =
      Status.PERMISSION_DENIED.withDescription("Worker session ended");
  // Ends the open report call of a probe attempt that its worker ended without a probe report. A
  // report call whose first message arrives after that end gets the same code.
  private static final Status ENDED_WITHOUT_REPORT =
      Status.PERMISSION_DENIED.withDescription(
          "Worker ended the probe attempt without a probe report");
  private final ProbeDeferralWarnings deferralWarnings =
      new ProbeDeferralWarnings(DEFERRAL_WARNING_INTERVAL);
  private final Map<UUID, CompletableFuture<ProbeAttemptReport>> pendingProbes =
      new ConcurrentHashMap<>();
  private final MeterRegistry meterRegistry;
  private final ApplicationEventPublisher eventPublisher;

  void countIfWaitingForWorker(ProbeRefusal refusal) {
    if (!WAITING_FOR_WORKER.contains(refusal)) {
      return;
    }

    countDeferredProbe(refusal.name().toLowerCase(Locale.ROOT), refusal.description());
  }

  private void countDeferredProbe(String reason, String description) {
    meterRegistry.counter(DEFERRED_PROBES_METRIC, "reason", reason).increment();
    deferralWarnings
        .tryTakeDeferredCount(reason, System.nanoTime())
        .ifPresent(deferred ->
            log.warn(
                "{} ({}), so probes wait. Probes deferred since the previous warning: {}",
                description,
                reason,
                deferred));
  }

  Session openSession() {
    return new Session();
  }

  // IDs are unique across live sessions. Only this session can release its own pending
  // report or cancel it when its worker disconnects.
  final class Session {
    private final Map<UUID, PendingProbe> active = new ConcurrentHashMap<>();

    private Session() {}

    List<ProbeKind> runningKinds() {
      return active.values().stream().map(probe -> ProbeKind.of(probe.request())).toList();
    }

    boolean awaitingCancellation(UUID id, PendingProbe pending) {
      return active.get(id) == pending && !pending.terminated().isDone();
    }

    boolean reserve(UUID id, PendingProbe pending) {
      if (pendingProbes.putIfAbsent(id, pending.result()) != null) {
        return false;
      }

      active.put(id, pending);
      return true;
    }

    void undoSend(UUID id, PendingProbe pending) {
      active.remove(id, pending);
      pendingProbes.remove(id, pending.result());
    }

    boolean claimTimeout(UUID id, PendingProbe pending) {
      if (!active.remove(id, pending)) {
        return false;
      }

      pendingProbes.remove(id, pending.result());
      pending.endReportCall(WORKER_SESSION_ENDED);
      return true;
    }

    void drain() {
      active.keySet().forEach(id -> failProbe(id, "Worker session ended", WORKER_SESSION_ENDED));
    }

    void abandonProbe(UUID attemptId) {
      failProbe(attemptId, "Worker disconnected during probe dispatch", WORKER_SESSION_ENDED);
    }

    // Removing the attempt decides that it has not ended and claims its end in one step, as every
    // other end of a probe attempt does. Takes no monitor, so a cancel's wait never waits for a job
    // attempt's start or stop that is sent under the registration monitor.
    boolean endProbeWithoutReport(UUID attemptId) {
      var pending = active.get(attemptId);
      if (pending == null) {
        return false;
      }

      return end(
          attemptId,
          pending,
          () -> {
            pending.failForRetry("Worker ended the probe attempt without a probe report");
            pending.endReportCall(ENDED_WITHOUT_REPORT);
          });
    }

    private boolean failProbe(UUID attemptId, String reason, Status reportCallEnd) {
      var pending = active.remove(attemptId);
      if (pending == null) {
        return false;
      }

      pending.failForRetry(reason);
      pendingProbes.remove(attemptId, pending.result());
      pending.endReportCall(reportCallEnd);
      return true;
    }

    // An end that the worker sends. When the server had stopped waiting for the attempt, the check
    // that its execution's end prompted found the attempt's unit still taken, so check again.
    private boolean end(UUID attemptId, PendingProbe pending, Runnable ending) {
      if (!active.remove(attemptId, pending)) {
        return false;
      }

      var unawaited = pending.result().isDone();
      try {
        ending.run();
      } finally {
        pendingProbes.remove(attemptId, pending.result());
      }

      if (unawaited) {
        eventPublisher.publishEvent(new WorkerCapacityGrantedEvent(Set.of(unitOf(pending))));
      }

      return true;
    }

    private static WorkerCapacityGrantedEvent.Kind unitOf(PendingProbe pending) {
      return switch (ProbeKind.of(pending.request())) {
        case PLAYBACK, BACKGROUND -> WorkerCapacityGrantedEvent.Kind.PROBE;
        case KEYFRAME_PACKET_SCAN -> WorkerCapacityGrantedEvent.Kind.KEYFRAME_PACKET_SCAN;
      };
    }

    ProbeReportAdmission admitProbeReport(UUID attemptId, Consumer<Status> endReportCall) {
      var pending = active.get(attemptId);
      if (pending == null) {
        return new ProbeReportAdmission.NotOwned();
      }

      if (!pending.tryStartReportCall(endReportCall)) {
        return new ProbeReportAdmission.AlreadyReported();
      }

      // A worker session that ended since the lookup has failed the attempt and found no report
      // call to end.
      if (active.get(attemptId) != pending) {
        return new ProbeReportAdmission.NotOwned();
      }

      // Stops the probe's timeout and the wait that follows a cancel command.
      pending.endOnWorker();
      return new ProbeReportAdmission.Admitted(new ReportedAttempt(attemptId, pending));
    }

    /** The probe attempt of this worker session that a report call reports. */
    @RequiredArgsConstructor
    private final class ReportedAttempt implements ReportedProbeAttempt {

      private final UUID attemptId;
      private final PendingProbe pending;

      @Override
      public ProbeRequest request() {
        return pending.request();
      }

      @Override
      public boolean complete(ProbeAttemptReport report) {
        return end(() -> {
          pending.complete(report);
          countIfNoFreeCapacity(report.getResult());
        });
      }

      private void countIfNoFreeCapacity(ProbeAttemptResult result) {
        if (result.getFailure() == ProbeFailure.PROBE_FAILURE_NO_FREE_CAPACITY) {
          countDeferredProbe(
              "no_free_capacity",
              "A worker had no free unit of the probe's capacity when it arrived");
        }
      }

      @Override
      public void failForAnotherVersion(ProbeAttemptResult reported) {
        end(() -> pending.failForAnotherVersion(reported));
      }

      @Override
      public void failForContractViolation(String message) {
        end(() -> pending.failForContractViolation(message));
      }

      @Override
      public void failForRetry(String reason) {
        end(() -> pending.failForRetry(reason));
      }

      private boolean end(Runnable ending) {
        return Session.this.end(attemptId, pending, ending);
      }
    }
  }
}
