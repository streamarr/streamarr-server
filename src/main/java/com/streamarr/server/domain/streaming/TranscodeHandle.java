package com.streamarr.server.domain.streaming;

import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import lombok.NonNull;

/**
 * One producer run for a variant. {@code attemptId} survives status transitions, so a handle seen
 * later matches the attempt that produced it. Only a local OS process has a {@code processId}, and
 * a copy has no {@code encoder}.
 */
public record TranscodeHandle(
    @NonNull OptionalLong processId,
    @NonNull UUID attemptId,
    @NonNull TranscodeStatus status,
    int startSequenceNumber,
    @NonNull Optional<WorkerVerifiedEncoder> encoder) {

  public TranscodeHandle(
      long processId, UUID attemptId, TranscodeStatus status, int startSequenceNumber) {
    this(OptionalLong.of(processId), attemptId, status, startSequenceNumber, Optional.empty());
  }

  public static TranscodeHandle remoteDispatch(
      UUID attemptId, TranscodeStatus status, int startSequenceNumber) {
    return new TranscodeHandle(
        OptionalLong.empty(), attemptId, status, startSequenceNumber, Optional.empty());
  }

  public TranscodeHandle withStatus(TranscodeStatus newStatus) {
    return new TranscodeHandle(processId, attemptId, newStatus, startSequenceNumber, encoder);
  }

  public TranscodeHandle withEncoder(@NonNull WorkerVerifiedEncoder dispatchedEncoder) {
    return new TranscodeHandle(
        processId, attemptId, status, startSequenceNumber, Optional.of(dispatchedEncoder));
  }
}
