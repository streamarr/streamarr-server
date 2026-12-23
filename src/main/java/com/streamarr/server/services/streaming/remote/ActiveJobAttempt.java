package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.StartRefusal;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import com.streamarr.transcode.v1.VariantJob;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import lombok.NonNull;

/**
 * One job attempt on one worker session, removed by identity even for equal jobs. Lock order: the
 * registry monitor, the registration monitor, the operation lock, then the commands' send lock.
 */
final class ActiveJobAttempt {

  enum State {
    RESERVED,
    RUNNING,
    // A failure report claimed the end. Recovery sees the variant running until the report has
    // recorded its outcome and forgotten the attempt, so it cannot replace a terminal failure.
    ENDING,
    STOPPING,
    ENDED
  }

  enum StopOutcome {
    // The attempt did not run, or the condition did not hold.
    NOT_STOPPED,
    STOPPED,
    // The condition held, then a drain ended the attempt while the command was being written.
    DRAINED
  }

  final JobAttemptRoute route;
  final UUID id;
  final StreamSessionRegistration registration;
  final VariantJob job;
  final VariantDispatch dispatch;
  private final Optional<CompletableFuture<Boolean>> confirmation;
  // Held across the start send, each publication, the stop and the end, so each waits for the last.
  private final Object operation = new Object();
  // Holding it, take no other lock. The drain ends an attempt with this lock alone.
  private final Object stateLock = new Object();
  private State state = State.RESERVED;

  ActiveJobAttempt(
      @NonNull JobAttemptRoute route,
      @NonNull StreamSessionJob streamSessionJob,
      @NonNull VariantDispatch dispatch) {
    this.route = route;
    registration = streamSessionJob.registration();
    job = streamSessionJob.job();
    id = fromProto(job.getJobAttemptId());
    this.dispatch = dispatch;
    confirmation =
        dispatch instanceof VariantDispatch.Encode
            ? Optional.of(new CompletableFuture<>())
            : Optional.empty();
  }

  /**
   * Sends the start command once the attempt is reserved. Returns the refusal if the attempt does
   * not run.
   */
  Optional<StartRefusal> start(BooleanSupplier reserve) {
    synchronized (operation) {
      var sent = false;
      try {
        if (!reserve.getAsBoolean()) {
          return Optional.of(StartRefusal.ALREADY_ASSIGNED);
        }

        sent = route.commands.startVariant(job);
        return sent ? Optional.empty() : Optional.of(StartRefusal.SEND_FAILED);
      } finally {
        moveTo(sent ? State.RUNNING : State.ENDED);
      }
    }
  }

  boolean isRunning() {
    synchronized (stateLock) {
      return state == State.RUNNING;
    }
  }

  boolean holdsItsVariant() {
    synchronized (stateLock) {
      return state == State.RUNNING || state == State.ENDING;
    }
  }

  <T> Optional<T> whileRunning(Supplier<T> publication) {
    synchronized (operation) {
      return isRunning() ? Optional.of(publication.get()) : Optional.empty();
    }
  }

  /**
   * Stops the running attempt only if the condition holds once the operation in flight has ended.
   * The stop command is sent while the attempt still runs, so its slot stays taken until the worker
   * has been told.
   */
  StopOutcome stopIf(BooleanSupplier condition) {
    synchronized (operation) {
      if (!isRunning() || !condition.getAsBoolean()) {
        return StopOutcome.NOT_STOPPED;
      }

      route.commands.stopVariant(job.getJobAttemptId());
      synchronized (stateLock) {
        if (state != State.RUNNING) {
          return StopOutcome.DRAINED;
        }

        state = State.STOPPING;
        return StopOutcome.STOPPED;
      }
    }
  }

  /** Ends the attempt after its operation in flight, and returns the state it ended from. */
  State end() {
    synchronized (operation) {
      return abandon();
    }
  }

  /**
   * Claims the end for a failure report after the operation in flight, and returns the state it
   * claimed from. A running attempt is ending until the report forgets it.
   */
  State claimEnd() {
    synchronized (operation) {
      synchronized (stateLock) {
        var claimed = state;
        state =
            switch (claimed) {
              case RUNNING -> State.ENDING;
              case STOPPING -> State.ENDED;
              default -> claimed;
            };
        return claimed;
      }
    }
  }

  /** Ends a running or stopping attempt without waiting for a publication in flight. */
  State abandon() {
    synchronized (stateLock) {
      var ended = state;
      if (ended == State.RUNNING || ended == State.STOPPING) {
        state = State.ENDED;
      }

      return ended;
    }
  }

  private void moveTo(State next) {
    synchronized (stateLock) {
      state = next;
    }
  }

  boolean belongsTo(StreamSessionRegistration candidate) {
    return registration.equals(candidate);
  }

  boolean matches(StreamSessionRegistration candidate, String variantLabel) {
    return belongsTo(candidate) && job.getVariant().getVariantLabel().equals(variantLabel);
  }

  boolean authorizes(SegmentUploadMetadata metadata) {
    return route.isThisWorkerSession(metadata.getWorkerSessionId(), metadata.getWorker())
        && job.getStreamSessionId().equals(metadata.getStreamSessionId())
        && job.getJobId().equals(metadata.getJobId())
        && job.getVariant().getVariantLabel().equals(metadata.getVariantLabel())
        && namesNoStreamOrOneOfTheJobs(job, metadata);
  }

  // A named stream must be one of the job's audio renditions (#1025). An upload naming none is
  // a variant's, or a rendition's that the metadata check refuses as invalid.
  private static boolean namesNoStreamOrOneOfTheJobs(
      VariantJob job, SegmentUploadMetadata metadata) {
    var rendition = metadata.getAudioRenditionSegment();
    if (!rendition.hasStreamIndex()) {
      return true;
    }

    return job.getDecision()
        .getAudioRenditions()
        .containsRenditionsByStreamIndex(rendition.getStreamIndex());
  }

  void confirmEncoder() {
    confirmation.orElseThrow().complete(true);
  }

  void releaseUploads() {
    confirmation.ifPresent(pending -> pending.complete(false));
  }

  // Only this upload times out. A later start report can still authorize another upload.
  boolean awaitEncoder(long timeoutNanos) {
    return confirmation.isEmpty()
        || confirmation
            .get()
            .copy()
            .completeOnTimeout(false, timeoutNanos, TimeUnit.NANOSECONDS)
            .join();
  }
}
