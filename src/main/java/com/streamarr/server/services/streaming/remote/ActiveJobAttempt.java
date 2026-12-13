package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;

import com.streamarr.transcode.v1.SegmentUploadMetadata;
import com.streamarr.transcode.v1.VariantJob;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import lombok.NonNull;

// Conditional removal must compare the installed object by identity, even for equal jobs.
final class ActiveJobAttempt {

  final JobAttemptRoute route;
  final UUID id;
  final VariantJob job;
  final VariantDispatch dispatch;
  private final Optional<CompletableFuture<Boolean>> confirmation;

  ActiveJobAttempt(
      @NonNull JobAttemptRoute route, @NonNull VariantJob sent, @NonNull VariantDispatch dispatch) {
    this.route = route;
    id = fromProto(sent.getJobAttemptId());
    job = sent;
    this.dispatch = dispatch;
    confirmation =
        dispatch instanceof VariantDispatch.Encode
            ? Optional.of(new CompletableFuture<>())
            : Optional.empty();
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
