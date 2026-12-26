package com.streamarr.server.domain.streaming;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentMap;
import lombok.AccessLevel;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/**
 * The one owner of a variant's running job attempt and of its status. A suspended or failed job
 * attempt stays with the variant until it stops or another one starts.
 */
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public final class RunningJobAttempt {

  @NonNull private final String variantLabel;

  // The stream session lists every variant's job attempt from here. Each owner writes one entry.
  @NonNull private final ConcurrentMap<String, TranscodeHandle> handles;

  /** Empty before the variant's first job attempt starts, and once its job attempt stopped. */
  public Optional<TranscodeHandle> handle() {
    return Optional.ofNullable(handles.get(variantLabel));
  }

  /** A worker accepted this job attempt, which replaces the variant's earlier one. */
  public void accept(@NonNull TranscodeHandle accepted) {
    handles.put(variantLabel, accepted);
  }

  /** Answers whether this job attempt was still the variant's own, and so has failed. */
  public boolean markFailed(@NonNull UUID attemptId) {
    return handle()
        .filter(handle -> handle.attemptId().equals(attemptId))
        .filter(handle ->
            handles.replace(variantLabel, handle, handle.withStatus(TranscodeStatus.FAILED)))
        .isPresent();
  }

  /** Answers whether this job attempt was still the variant's own, and so has left it. */
  public boolean markStopped(@NonNull UUID attemptId) {
    return handle()
        .filter(handle -> handle.attemptId().equals(attemptId))
        .filter(handle -> handles.remove(variantLabel, handle))
        .isPresent();
  }

  /** An active job attempt stopped with its idle stream session, so that a request resumes it. */
  public void suspend() {
    handle()
        .filter(handle -> handle.status() == TranscodeStatus.ACTIVE)
        .ifPresent(handle ->
            handles.replace(variantLabel, handle, handle.withStatus(TranscodeStatus.SUSPENDED)));
  }

  /**
   * Keeps this stopped job attempt as suspended, unless the variant has a job attempt. Answers
   * whether it kept it.
   */
  public boolean keepSuspended(@NonNull TranscodeHandle stopped) {
    return handles.putIfAbsent(variantLabel, stopped.withStatus(TranscodeStatus.SUSPENDED)) == null;
  }
}
