package com.streamarr.server.domain.streaming;

import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import lombok.NonNull;

/**
 * The part of a stream session that knows its running job attempts. Each variant has one owner, and
 * only an owner can change its job attempt. Everything else reads a view.
 */
abstract class RunningJobAttempts {

  static final String DEFAULT_VARIANT = "default";

  private final Map<String, RunningJobAttempt> owners = new ConcurrentHashMap<>();
  private final Function<String, RunningJobAttempt> newOwner;
  private final Map<String, TranscodeHandle> readOnlyHandles;
  private final AtomicInteger currentSegment = new AtomicInteger();

  RunningJobAttempts() {
    var handles = new ConcurrentHashMap<String, TranscodeHandle>();
    newOwner = variantLabel -> new RunningJobAttempt(variantLabel, handles);
    readOnlyHandles = Collections.unmodifiableMap(handles);
  }

  /** The owner of the variant's running job attempt, its status and its stored media segments. */
  public RunningJobAttempt runningJobAttempt(@NonNull String variantLabel) {
    return owners.computeIfAbsent(variantLabel, newOwner);
  }

  /** Live view — reflects concurrent handle mutations; not a snapshot. */
  public Map<String, TranscodeHandle> getVariantHandles() {
    return readOnlyHandles;
  }

  public Optional<TranscodeHandle> getHandle() {
    return getVariantHandle(DEFAULT_VARIANT);
  }

  public void setHandle(TranscodeHandle handle) {
    setVariantHandle(DEFAULT_VARIANT, handle);
  }

  public void setVariantHandle(String variantLabel, TranscodeHandle handle) {
    runningJobAttempt(variantLabel).accept(handle);
  }

  public Optional<TranscodeHandle> getVariantHandle(String variantLabel) {
    return Optional.ofNullable(getVariantHandles().get(variantLabel));
  }

  public void removeVariantHandle(String variantLabel) {
    getVariantHandle(variantLabel)
        .ifPresent(handle -> runningJobAttempt(variantLabel).removeIfCurrent(handle.attemptId()));
  }

  /** Each accepted attempt sets the fallback segment. */
  public void installAcceptedAttempt(
      @NonNull String variantLabel, @NonNull TranscodeHandle handle) {
    runningJobAttempt(variantLabel).accept(handle);
    setCurrentSegment(handle.startSequenceNumber());
  }

  public void suspendActiveVariants() {
    getVariantHandles().keySet().forEach(label -> runningJobAttempt(label).suspend());
  }

  /**
   * Whether a variant waits for the player to resume it and every other one waits too or failed. A
   * suspension leaves a failed variant as it is.
   */
  public boolean isSuspended() {
    var statuses = getVariantHandles().values().stream().map(TranscodeHandle::status).toList();
    return statuses.contains(TranscodeStatus.SUSPENDED)
        && statuses.stream()
            .allMatch(
                status -> status == TranscodeStatus.SUSPENDED || status == TranscodeStatus.FAILED);
  }

  public boolean hasActiveTranscodes() {
    return getVariantHandles().values().stream()
        .anyMatch(h -> h.status() == TranscodeStatus.ACTIVE);
  }

  /**
   * The first media segment of the most recently started job attempt, or the segment at which the
   * stream session starts before any job attempt starts. The current segment of ADR 0019 falls back
   * to it until the player requests a media segment.
   */
  public int getCurrentSegment() {
    return currentSegment.get();
  }

  public void setCurrentSegment(int mediaSegmentIndex) {
    currentSegment.set(mediaSegmentIndex);
  }
}
