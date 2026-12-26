package com.streamarr.server.domain.streaming;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;
import lombok.AccessLevel;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/**
 * The one owner of a variant's running job attempt, its status and the media segments that it
 * stored. A suspended or failed job attempt stays until it stops or another one starts. The owner
 * takes no lock, so an upload reports here while another thread holds a playback lock.
 */
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public final class RunningJobAttempt {

  @NonNull private final String variantLabel;

  // The stream session lists every variant's job attempt from here. Each owner writes one entry.
  @NonNull private final ConcurrentMap<String, TranscodeHandle> handles;

  // It stays when its job attempt stops, because a refused switch can keep that job attempt.
  private final AtomicReference<Optional<Output>> newestOutput =
      new AtomicReference<>(Optional.empty());

  // The media segments that one job attempt stored. It names the job attempt, so that an upload
  // checks which one it belongs to and counts its media segment in one step.
  private record Output(UUID attemptId, int start, int storedThrough) {

    private static Output atStartOf(TranscodeHandle accepted) {
      var start = accepted.startSequenceNumber();
      return new Output(accepted.attemptId(), start, start - 1);
    }

    private boolean isOf(UUID otherAttemptId) {
      return attemptId.equals(otherAttemptId);
    }

    private Output through(int segmentIndex) {
      return new Output(attemptId, start, Math.max(storedThrough, segmentIndex));
    }

    private boolean contains(int segmentIndex) {
      return start <= segmentIndex && segmentIndex <= storedThrough;
    }
  }

  /** Empty before the variant's first job attempt starts, and once its job attempt stopped. */
  public Optional<TranscodeHandle> handle() {
    return Optional.ofNullable(handles.get(variantLabel));
  }

  /** A worker accepted this job attempt, which replaces the variant's earlier one. */
  void accept(@NonNull TranscodeHandle accepted) {
    newestOutput.set(Optional.of(Output.atStartOf(accepted)));
    handles.put(variantLabel, accepted);
  }

  /** Marks this job attempt as failed if the variant still has it, and answers whether it did. */
  public boolean markFailed(@NonNull UUID attemptId) {
    var current = current(attemptId);
    return current.isPresent() && changeStatus(current.get(), TranscodeStatus.FAILED);
  }

  /**
   * Removes this stopped job attempt if the variant still has it, and answers whether it did. What
   * it stored counts again if the variant keeps it as suspended.
   */
  public boolean removeIfCurrent(@NonNull UUID attemptId) {
    var current = current(attemptId);
    return current.isPresent() && handles.remove(variantLabel, current.get());
  }

  /** An active job attempt stopped with its idle stream session, so that a request resumes it. */
  void suspend() {
    handle()
        .filter(handle -> handle.status() == TranscodeStatus.ACTIVE)
        .ifPresent(active -> changeStatus(active, TranscodeStatus.SUSPENDED));
  }

  private Optional<TranscodeHandle> current(UUID attemptId) {
    return handle().filter(handle -> handle.attemptId().equals(attemptId));
  }

  private boolean changeStatus(TranscodeHandle current, TranscodeStatus status) {
    return handles.replace(variantLabel, current, current.withStatus(status));
  }

  /**
   * Keeps this stopped job attempt as suspended, unless the variant has a job attempt. Answers
   * whether it kept it.
   */
  public boolean keepSuspended(@NonNull TranscodeHandle stopped) {
    return handles.putIfAbsent(variantLabel, stopped.withStatus(TranscodeStatus.SUSPENDED)) == null;
  }

  /** An upload of this job attempt stored the media segment. A replaced job attempt counts none. */
  public void mediaSegmentStored(@NonNull UUID attemptId, int segmentIndex) {
    newestOutput.updateAndGet(newest ->
        newest.map(output -> output.isOf(attemptId) ? output.through(segmentIndex) : output));
  }

  /**
   * Whether the variant's job attempt stored the media segment itself, uploading in order from its
   * first one (ADR 0019). One that only another job attempt stored does not count, although its
   * file exists. It does not say whether the segment store still holds the media segment.
   */
  public boolean hasStored(int segmentIndex) {
    return handle()
        .flatMap(handle -> newestOutput.get().filter(output -> output.isOf(handle.attemptId())))
        .filter(output -> output.contains(segmentIndex))
        .isPresent();
  }
}
