package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** Closes the playback session of a stream session that a sweep ends. */
@FunctionalInterface
public interface PlaybackSessionClose {

  /**
   * Runs {@code removal}, and closes the playback session in the same step when the removal took
   * the stream session. The caller holds the stream session's mutex, so this step only changes
   * memory.
   */
  default Optional<StreamSession> inOneStepWith(Supplier<Optional<StreamSession>> removal) {
    return removal.get();
  }

  /**
   * The other stream sessions of the playback session that closed, as during a track switch. They
   * end together with the removed one.
   */
  default Set<StreamSessionRegistration> othersToEnd() {
    return Set.of();
  }

  /** Runs without a lock, before the cleanup of {@code removed}. */
  void afterTheRemovalOf(StreamSession removed);
}
