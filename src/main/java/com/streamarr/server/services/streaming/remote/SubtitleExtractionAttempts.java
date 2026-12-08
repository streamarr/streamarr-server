package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;

import com.streamarr.server.services.subtitle.SubtitleExtractionAttemptEnd;
import com.streamarr.server.services.subtitle.SubtitleExtractionCapacity;
import com.streamarr.transcode.v1.CancelSubtitleExtractionCommand;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.StartSubtitleExtractionCommand;
import com.streamarr.transcode.v1.SubtitleExtractionRequest;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import io.grpc.Status;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * The subtitle extraction attempts that the connected worker sessions run (ADR 0113). An attempt
 * holds a unit of its worker's capacity from its start command until its report call ends, the
 * worker's event ends it, or its worker session ends.
 */
final class SubtitleExtractionAttempts {

  private static final Executor TIMEOUT_CALLBACKS =
      command -> Thread.ofVirtual().name("worker-subtitle-extraction-timeout").start(command);
  private static final Status CANCELLED =
      Status.CANCELLED.withDescription("Server cancelled the subtitle extraction attempt");
  private static final Status ENDED_WITHOUT_REPORT =
      Status.PERMISSION_DENIED.withDescription(
          "Worker ended the subtitle extraction attempt without a report");
  private static final Status WORKER_SESSION_ENDED =
      Status.PERMISSION_DENIED.withDescription("Worker session ended");

  private final long timeoutNanos;
  private final Map<UUID, ExtractingSession> sessions = new ConcurrentHashMap<>();

  SubtitleExtractionAttempts(Duration timeout) {
    timeoutNanos = timeout.toNanos();
  }

  /** An attempt that a worker took, and that the server waits for. */
  interface Running {

    /**
     * Waits for the attempt's end. Empty when the attempt stays untaken, which never counts as a
     * failed attempt: its session ended first, its worker had no free unit, or storing failed.
     */
    Optional<SubtitleExtractionAttemptEnd> awaitEnd() throws InterruptedException;

    /**
     * Tells the worker to cancel the attempt. Its unit stays taken until the worker ends it, unless
     * the attempt's report call was open, which this ends.
     */
    void stopWaiting();
  }

  /** An attempt whose report call the server admitted. */
  interface ReportedAttempt {

    SubtitleReportTarget target();

    /**
     * Ends the attempt as its report call ends, which frees its unit. False when the attempt ended
     * first, which ends the call too.
     */
    boolean end(Optional<SubtitleExtractionAttemptEnd> end);
  }

  /** The admitted report call of an attempt, as the attempt's end sees it. */
  @FunctionalInterface
  interface ReportCall {

    /**
     * Ends the call with the status unless it has ended. The stage completes once the call can
     * create and write no file of the attempt.
     */
    CompletionStage<Void> end(Status status);
  }

  /**
   * Lets the worker session take attempts at the versions, in the source namespaces and up to the
   * capacity that its registration advertises. {@code commands} sends to the worker session and
   * returns whether the command was sent.
   */
  void connect(
      UUID workerSessionId,
      WorkerRegistration registration,
      Predicate<EstablishWorkerSessionResponse> commands) {
    sessions.put(workerSessionId, new ExtractingSession(registration, commands));
  }

  /** Ends the worker session's attempts, which leaves each of them untaken. */
  void disconnect(UUID workerSessionId) {
    Optional.ofNullable(sessions.remove(workerSessionId)).ifPresent(ExtractingSession::end);
  }

  SubtitleExtractionCapacity capacity(UUID sourceNamespaceId, int version) {
    var sourceNamespace = toProto(sourceNamespaceId);
    return sessions.values().stream()
        .filter(session -> session.runs(sourceNamespace, version))
        .map(ExtractingSession::capacity)
        .reduce(SubtitleExtractionCapacity.NONE, SubtitleExtractionCapacity::plus);
  }

  /**
   * Sends the attempt to a worker session that runs its version, holds its source namespace and has
   * a free unit. Empty when none does. The attempt's report goes to the target.
   */
  Optional<Running> start(SubtitleExtractionRequest request, SubtitleReportTarget target) {
    for (var session : List.copyOf(sessions.values())) {
      var started = session.tryStart(request, target);
      if (started.isPresent()) {
        return started;
      }
    }

    return Optional.empty();
  }

  /**
   * Ends the attempt that the worker session reports ended without a report, and frees its unit.
   * Returns false when that session runs no such attempt.
   */
  boolean endWithoutReport(UUID workerSessionId, UUID attemptId) {
    var session = sessions.get(workerSessionId);
    return session != null && session.endWithoutReport(attemptId);
  }

  /**
   * Admits the report call of the worker session's attempt. The attempt ends the call when it ends
   * without it, and never under a monitor of these attempts.
   */
  SubtitleReportAdmission admitReport(UUID workerSessionId, UUID attemptId, ReportCall call) {
    var session = sessions.get(workerSessionId);
    return session == null
        ? new SubtitleReportAdmission.NotOwned()
        : session.admitReport(attemptId, call);
  }

  private final class ExtractingSession {

    private final WorkerIdentity worker;
    private final Set<Uuid> sourceNamespaceIds;
    private final Set<Integer> versions;
    private final int capacity;
    private final Predicate<EstablishWorkerSessionResponse> commands;
    // Guarded by this session's monitor, as is ended.
    private final Map<UUID, Attempt> attempts = new HashMap<>();
    private boolean ended;

    private ExtractingSession(
        WorkerRegistration registration, Predicate<EstablishWorkerSessionResponse> commands) {
      worker = registration.getWorker();
      sourceNamespaceIds = Set.copyOf(registration.getCapabilities().getSourceNamespaceIdsList());
      versions = Set.copyOf(registration.getCapabilities().getSubtitleExtractionVersionsList());
      capacity = registration.getSubtitleExtractionCapacity();
      this.commands = commands;
    }

    private boolean runs(Uuid sourceNamespaceId, int version) {
      return sourceNamespaceIds.contains(sourceNamespaceId) && versions.contains(version);
    }

    private synchronized SubtitleExtractionCapacity capacity() {
      var waited = attempts.values().stream().filter(Attempt::isWaited).count();
      return new SubtitleExtractionCapacity(capacity - attempts.size(), (int) waited);
    }

    // Sends outside this session's monitor, so the session's end never waits behind a send.
    private Optional<Running> tryStart(
        SubtitleExtractionRequest request, SubtitleReportTarget target) {
      var reserved = reserve(request, target);
      if (reserved.isEmpty()) {
        return Optional.empty();
      }

      var attempt = reserved.get();
      // Armed before the send, so a stalled send counts against the timeout.
      attempt.timeOutAfter(timeoutNanos);
      var sent =
          commands.test(
              EstablishWorkerSessionResponse.newBuilder()
                  .setStartSubtitleExtraction(
                      StartSubtitleExtractionCommand.newBuilder()
                          .setTarget(worker)
                          .setRequest(request))
                  .build());
      if (!sent) {
        release(attempt);
        return Optional.empty();
      }

      synchronized (this) {
        attempt.state = AttemptState.DELIVERED;
      }

      sendCancelIfStopped(attempt);
      return Optional.of(attempt);
    }

    private synchronized Optional<Attempt> reserve(
        SubtitleExtractionRequest request, SubtitleReportTarget target) {
      var attemptId = fromProto(request.getSubtitleExtractionAttemptId());
      if (ended
          || !runs(
              request.getSource().getSourceNamespaceId(), request.getSubtitleExtractionVersion())
          || attempts.size() >= capacity
          || attempts.containsKey(attemptId)) {
        return Optional.empty();
      }

      var attempt = new Attempt(this, attemptId, target);
      attempts.put(attemptId, attempt);
      return Optional.of(attempt);
    }

    // The worker never got the start, so its unit is free and the attempt is untaken, even after
    // the timeout passed.
    private void release(Attempt attempt) {
      Runnable ending;
      synchronized (this) {
        attempts.remove(attempt.id, attempt);
        ending = attempt.endingAfterItsCall(WORKER_SESSION_ENDED, Optional.empty());
      }

      ending.run();
    }

    // Sends one cancel, and only after the start, once the server stopped waiting for the attempt.
    private void sendCancelIfStopped(Attempt attempt) {
      cancelCommand(attempt).ifPresent(commands::test);
    }

    private synchronized Optional<EstablishWorkerSessionResponse> cancelCommand(Attempt attempt) {
      if (attempt.state != AttemptState.DELIVERED
          || !attempt.end.isDone()
          || attempts.get(attempt.id) != attempt) {
        return Optional.empty();
      }

      attempt.state = AttemptState.CANCELLED;
      return Optional.of(
          EstablishWorkerSessionResponse.newBuilder()
              .setCancelSubtitleExtraction(
                  CancelSubtitleExtractionCommand.newBuilder()
                      .setTarget(worker)
                      .setSubtitleExtractionAttemptId(toProto(attempt.id)))
              .build());
    }

    private boolean endWithoutReport(UUID attemptId) {
      Runnable ending;
      synchronized (this) {
        var attempt = attempts.remove(attemptId);
        if (attempt == null) {
          return false;
        }

        ending =
            attempt.endingAfterItsCall(
                ENDED_WITHOUT_REPORT,
                Optional.of(new SubtitleExtractionAttemptEnd.EndedWithoutReport()));
      }

      ending.run();
      return true;
    }

    private void end() {
      List<Runnable> endings;
      synchronized (this) {
        ended = true;
        endings =
            attempts.values().stream()
                .map(attempt -> attempt.endingAfterItsCall(WORKER_SESSION_ENDED, Optional.empty()))
                .toList();
        attempts.clear();
      }

      endings.forEach(Runnable::run);
    }

    // A worker may report before the send of the start returns here. An attempt that the server
    // stopped waiting for keeps its unit until its worker ends it.
    private synchronized SubtitleReportAdmission admitReport(UUID attemptId, ReportCall call) {
      var attempt = attempts.get(attemptId);
      if (attempt == null) {
        return new SubtitleReportAdmission.NotOwned();
      }

      if (attempt.stopped) {
        return new SubtitleReportAdmission.Cancelled();
      }

      if (attempt.reportCall != null) {
        return new SubtitleReportAdmission.AlreadyReported();
      }

      attempt.reportCall = call;
      return new SubtitleReportAdmission.Admitted(attempt.reportedBy(call));
    }

    // Completes the end under this monitor, so no stop of the attempt overtakes its report.
    private synchronized boolean endReported(
        Attempt attempt, ReportCall call, Optional<SubtitleExtractionAttemptEnd> end) {
      if (attempt.reportCall != call) {
        return false;
      }

      attempt.reportCall = null;
      attempts.remove(attempt.id, attempt);
      attempt.end.complete(end);
      return true;
    }

    private synchronized Optional<ReportCall> stopReportCall(Attempt attempt) {
      attempt.stopped = true;
      return attempt.takeReportCall();
    }

    private synchronized void remove(Attempt attempt) {
      attempts.remove(attempt.id, attempt);
    }
  }

  private enum AttemptState {
    RESERVED,
    DELIVERED,
    CANCELLED
  }

  private static final class Attempt implements Running {

    private final ExtractingSession session;
    private final UUID id;
    private final SubtitleReportTarget target;
    private final CompletableFuture<Optional<SubtitleExtractionAttemptEnd>> end =
        new CompletableFuture<>();
    private final CountDownLatch ended = new CountDownLatch(1);
    // Guarded by the session's monitor, as are stopped and reportCall.
    private AttemptState state = AttemptState.RESERVED;
    private boolean stopped;
    private ReportCall reportCall;

    private Attempt(ExtractingSession session, UUID id, SubtitleReportTarget target) {
      this.session = session;
      this.id = id;
      this.target = target;
      end.thenRun(ended::countDown);
    }

    private boolean isWaited() {
      return !end.isDone();
    }

    private void timeOutAfter(long timeoutNanos) {
      var timeout = new CompletableFuture<Void>().orTimeout(timeoutNanos, TimeUnit.NANOSECONDS);
      timeout.exceptionally(
          _ -> {
            // Never run transport callbacks on CompletableFuture's shared timeout thread.
            TIMEOUT_CALLBACKS.execute(this::timeOut);
            return null;
          });
      end.whenComplete((_, _) -> timeout.complete(null));
    }

    // The worker applies no deadline of its own. A timed-out attempt counts as a failed attempt.
    private void timeOut() {
      stop(Optional.of(new SubtitleExtractionAttemptEnd.EndedWithoutReport()));
    }

    // Ends the open report call first, so the call writes no file once the attempt has ended. The
    // call's end frees the unit, after the cancel that needs the attempt.
    private void stop(Optional<SubtitleExtractionAttemptEnd> stoppedEnd) {
      var call = session.stopReportCall(this);
      call.ifPresent(open -> open.end(CANCELLED));
      end.complete(stoppedEnd);
      session.sendCancelIfStopped(this);
      call.ifPresent(_ -> session.remove(this));
    }

    // Taken under the session's monitor, with the attempt's removal, and run outside it. Ends the
    // open report call first, so the call writes no file once the attempt has ended.
    private Runnable endingAfterItsCall(
        Status callEnd, Optional<SubtitleExtractionAttemptEnd> attemptEnd) {
      var call = takeReportCall();
      return () -> {
        call.ifPresent(open -> open.end(callEnd));
        end.complete(attemptEnd);
      };
    }

    private Optional<ReportCall> takeReportCall() {
      var call = Optional.ofNullable(reportCall);
      reportCall = null;
      return call;
    }

    private ReportedAttempt reportedBy(ReportCall call) {
      return new ReportedAttempt() {
        @Override
        public SubtitleReportTarget target() {
          return target;
        }

        @Override
        public boolean end(Optional<SubtitleExtractionAttemptEnd> reportedEnd) {
          return session.endReported(Attempt.this, call, reportedEnd);
        }
      };
    }

    @Override
    public Optional<SubtitleExtractionAttemptEnd> awaitEnd() throws InterruptedException {
      ended.await();
      // Every completion of the end holds a value.
      return end.resultNow();
    }

    @Override
    public void stopWaiting() {
      stop(Optional.empty());
    }
  }
}
