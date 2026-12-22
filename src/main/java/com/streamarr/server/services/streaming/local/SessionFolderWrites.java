package com.streamarr.server.services.streaming.local;

import com.google.common.util.concurrent.Uninterruptibles;
import com.streamarr.server.services.streaming.SegmentPublication;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * The publications into one stream session's folder until the folder's deletion ends them. A stream
 * session that starts again under the same identifier gets an object of its own, so an upload from
 * before the restart stays refused.
 */
@Slf4j
@RequiredArgsConstructor
final class SessionFolderWrites {

  // Moving one file takes far less. The bound keeps a stuck disk from holding up a server shutdown
  // here (ADR 0072).
  private static final Duration PUBLICATION_WAIT = Duration.ofSeconds(2);

  private final UUID sessionId;
  // Publications share it, so none waits for another segment's file, and a deletion takes it
  // alone. Lock order: this lock, then the segment path's lock.
  private final ReadWriteLock lock = new ReentrantReadWriteLock();
  private volatile boolean ended;

  SegmentPublication publishUnlessEnded(Supplier<SegmentPublication> publication) {
    lock.readLock().lock();
    try {
      return ended ? SegmentPublication.STREAM_SESSION_ENDED : publication.get();
    } finally {
      lock.readLock().unlock();
    }
  }

  boolean haveEnded() {
    return ended;
  }

  /**
   * Refuses every later publication, and runs the deletion after the publications in progress. A
   * publication that outlasts the wait finds that the writes have ended, and withdraws its file.
   */
  void end(Runnable deletion) {
    ended = true;
    var alone = Uninterruptibles.tryLockUninterruptibly(lock.writeLock(), PUBLICATION_WAIT);
    if (!alone) {
      log.warn("Deleting the folder of stream session {} while it still stores a file", sessionId);
    }

    try {
      deletion.run();
    } finally {
      if (alone) {
        lock.writeLock().unlock();
      }
    }
  }
}
