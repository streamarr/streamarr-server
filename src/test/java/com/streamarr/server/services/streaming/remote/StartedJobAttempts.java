package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.reportFailed;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.stoppedJobAttempts;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED;
import static org.awaitility.Awaitility.await;

import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.StartVariantCommand;
import com.streamarr.transcode.v1.Uuid;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/** Hands a test the start commands of several workers one by one, in the order they arrive. */
final class StartedJobAttempts {

  private final List<ReportingWorker> workers;
  private final List<Uuid> handedOut = new ArrayList<>();

  StartedJobAttempts(ReportingWorker... workers) {
    this.workers = List.of(workers);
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

    /** Whether the worker may stop a left variant to run this job attempt. */
    boolean mayStopALeftVariant() {
      return command.getMayStopLeftVariant();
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
    await().atMost(BOUND).until(() -> notHandedOut().findAny().isPresent());
    return nextIfPresent().orElseThrow();
  }

  /** As {@link #next}, without a wait; empty while every start command is handed out. */
  Optional<Started> nextIfPresent() {
    var next = notHandedOut().findAny();
    next.ifPresent(started -> handedOut.add(started.jobAttemptId()));
    return next;
  }

  List<Uuid> notHandedOutIds() {
    return notHandedOut().map(Started::jobAttemptId).toList();
  }

  List<Uuid> stopped() {
    return workers.stream().flatMap(worker -> stoppedJobAttempts(worker).stream()).toList();
  }

  private Stream<Started> notHandedOut() {
    return workers.stream()
        .flatMap(worker ->
            worker.commands().stream()
                .filter(EstablishWorkerSessionResponse::hasStartVariant)
                .map(command -> new Started(worker, command.getStartVariant())))
        .filter(started -> !handedOut.contains(started.jobAttemptId()));
  }
}
