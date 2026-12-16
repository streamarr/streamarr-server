package com.streamarr.server.domain.streaming;

import java.util.UUID;
import lombok.NonNull;

/**
 * Identity of one place a producer can run. Locally there is exactly one; remotely each live worker
 * connection (its {@code worker_session_id}) is a distinct target, so a reconnecting worker is a
 * new target by construction (ADR 0018: the live connection is the fence).
 */
public record ExecutionTargetId(@NonNull String value) {

  public ExecutionTargetId {
    if (value.isBlank()) {
      throw new IllegalArgumentException("value must not be blank");
    }
  }

  public static final ExecutionTargetId LOCAL = new ExecutionTargetId("local");

  /** The target of one live worker connection, named by its worker session id. */
  public static ExecutionTargetId forWorkerSession(@NonNull UUID workerSessionId) {
    return new ExecutionTargetId(workerSessionId.toString());
  }
}
