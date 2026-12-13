package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;

import com.streamarr.transcode.v1.SegmentUploadMetadata;
import com.streamarr.transcode.v1.VariantJob;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import lombok.Getter;
import lombok.NonNull;

// Conditional removal must compare the installed object by identity, even for equal jobs.
final class ActiveJobAttempt {

  final JobAttemptRoute route;
  final UUID id;
  final VariantJob job;
  final VariantDispatch dispatch;
  private final Optional<CompletableFuture<Boolean>> confirmation;
  // Progress and completion can read the assignment without taking the registration monitor.
  @Getter private volatile boolean sent;

  ActiveJobAttempt(
      @NonNull JobAttemptRoute route, @NonNull VariantJob job, @NonNull VariantDispatch dispatch) {
    this.route = route;
    id = fromProto(job.getJobAttemptId());
    this.job = job;
    this.dispatch = dispatch;
    confirmation =
        dispatch instanceof VariantDispatch.Encode
            ? Optional.of(new CompletableFuture<>())
            : Optional.empty();
  }

  boolean send() {
    sent = route.commands.startVariant(job);
    return sent;
  }

  boolean matches(UUID streamSessionId, String variantLabel) {
    return fromProto(job.getStreamSessionId()).equals(streamSessionId)
        && job.getVariant().getVariantLabel().equals(variantLabel);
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
