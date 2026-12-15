package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;

import com.streamarr.transcode.v1.VariantJob;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import lombok.NonNull;

// Conditional removal must compare the installed object by identity, even for equal jobs.
final class ActiveJobAttempt {

  final UUID id;
  final VariantJob job;
  final VariantDispatch dispatch;
  private final Optional<CompletableFuture<Boolean>> confirmation;

  ActiveJobAttempt(@NonNull VariantJob sent, @NonNull VariantDispatch dispatch) {
    id = fromProto(sent.getJobAttemptId());
    job = sent;
    this.dispatch = dispatch;
    confirmation =
        dispatch instanceof VariantDispatch.Encode
            ? Optional.of(new CompletableFuture<>())
            : Optional.empty();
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
