package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.reportFailed;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.stoppedJobAttempts;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.PreemptionPolicy;
import com.streamarr.transcode.v1.StartVariantCommand;
import com.streamarr.transcode.v1.Uuid;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Hands a test the start commands of several workers in the order in which the server sent them.
 */
final class StartedJobAttempts {

  private final List<ReportingWorker> workers;
  private final BlockingQueue<Started> notHandedOut = new LinkedBlockingQueue<>();

  /** Hands out the starts from now on. */
  StartedJobAttempts(ReportingWorker... workers) {
    this.workers = List.of(workers);
    this.workers.forEach(worker -> worker.onCommand(command -> note(worker, command)));
  }

  private void note(ReportingWorker worker, EstablishWorkerSessionResponse command) {
    if (command.hasStartVariant()) {
      notHandedOut.add(new Started(worker, command.getStartVariant()));
    }
  }

  record Started(ReportingWorker worker, StartVariantCommand command) {

    Uuid jobAttemptId() {
      return command.getJob().getJobAttemptId();
    }

    UUID streamSessionId() {
      return fromProto(command.getJob().getStreamSessionId());
    }

    String variantLabel() {
      return command.getJob().getVariant().getVariantLabel();
    }

    int firstSegment() {
      return command.getJob().getExecution().getStartSequenceNumber();
    }

    /** What the worker may stop to run this job attempt. */
    PreemptionPolicy preemptionPolicy() {
      return command.getPreemptionPolicy();
    }

    /** The worker is full, although this server counts a free place there. */
    void refuse() {
      reportFailed(worker, command.getJob(), JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED);
    }

    /** The worker has no room for another copy, which this server does not count. */
    void refuseCopy() {
      reportFailed(worker, command.getJob(), JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED);
    }

    void fail(JobAttemptFailure failure) {
      reportFailed(worker, command.getJob(), failure);
    }

    void reportStarted() {
      FakeWorkerPlayback.reportStarted(worker, command.getJob());
    }

    void store(String segmentName) {
      FakeWorkerPlayback.store(worker, command.getJob(), segmentName);
    }

    /** Whether the server still accepts this job attempt's upload of the segment. */
    boolean canStore(String segmentName) {
      return worker.upload(worker.segmentOf(command.getJob(), segmentName)).isOk();
    }
  }

  /** The first start command that this has not handed out yet, once it arrives. */
  Started next() {
    try {
      var next = notHandedOut.poll(BOUND.toNanos(), TimeUnit.NANOSECONDS);
      assertThat(next).as("the server sent another start command").isNotNull();
      return next;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while waiting for a start command", interrupted);
    }
  }

  /** As {@link #next}, without a wait; empty while every start command is handed out. */
  Optional<Started> nextIfPresent() {
    return Optional.ofNullable(notHandedOut.poll());
  }

  List<Uuid> notHandedOutIds() {
    return notHandedOut.stream().map(Started::jobAttemptId).toList();
  }

  List<Uuid> stopped() {
    return workers.stream().flatMap(worker -> stoppedJobAttempts(worker).stream()).toList();
  }
}
