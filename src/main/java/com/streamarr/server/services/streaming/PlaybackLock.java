package com.streamarr.server.services.streaming;

import com.streamarr.server.exceptions.PlaybackLockOrderException;
import java.util.List;
import java.util.stream.Stream;
import lombok.NonNull;

/**
 * The four locks of playback and the one rule about their order, so that no two threads can wait
 * for each other forever. A thread may take another of them only inside a session mutex, and never
 * a second session mutex. Whoever takes one of these locks asks here first.
 */
public enum PlaybackLock {
  /**
   * The session mutex, one for each start of a stream session, in {@code ProducerLifecycleService}.
   */
  STREAM_SESSION,
  /** One for each playback session, in {@code PlaybackSession}. */
  PLAYBACK_SESSION,
  /** One for the pauses of all job attempts, in {@code JobAttemptPauser}. */
  PAUSES,
  /** One for all worker sessions, in {@code WorkerSessions}. */
  WORKER_SESSIONS;

  // Bound only while an action runs under a lock, so nothing stays behind on the thread.
  private static final ScopedValue<List<Held>> HELD_BY_THIS_THREAD = ScopedValue.newInstance();

  private record Held(PlaybackLock kind, Object lock) {}

  /**
   * Throws when this thread may not take {@code lock} now. Otherwise the caller takes it and runs
   * its action through the result, which counts the thread as the holder meanwhile. A thread never
   * waits for a lock that it already holds, so it may always take that one again.
   */
  public ScopedValue.Carrier beforeTaking(@NonNull Object lock) {
    var held = heldByThisThread();
    if (held.stream().anyMatch(holding -> holding.lock() == lock)) {
      return ScopedValue.where(HELD_BY_THIS_THREAD, held);
    }

    requireMayTakeAnother();
    var withThisLock = Stream.concat(held.stream(), Stream.of(new Held(this, lock))).toList();
    return ScopedValue.where(HELD_BY_THIS_THREAD, withThisLock);
  }

  /** Throws when this thread may not take a lock of this kind that it does not hold yet. */
  public void requireMayTakeAnother() {
    heldByThisThread().stream()
        .map(Held::kind)
        .filter(outer -> !outer.allowsInside(this))
        .findFirst()
        .ifPresent(outer -> {
          throw new PlaybackLockOrderException(
              "Wrong order of the playback locks: a thread that holds %s may not take %s"
                  .formatted(outer, this));
        });
  }

  private boolean allowsInside(PlaybackLock inner) {
    return this == STREAM_SESSION && inner != STREAM_SESSION;
  }

  private static List<Held> heldByThisThread() {
    return HELD_BY_THIS_THREAD.orElse(List.of());
  }
}
