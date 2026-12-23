package com.streamarr.server.fakes;

import com.streamarr.server.services.concurrency.MutexFactory;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/** Its one mutex stops a thread just before it locks, or just after it released the mutex. */
public final class PausingMutexFactory extends MutexFactory<UUID> {

  private final ThreadLocal<Runnable> beforeTheNextLock = ThreadLocal.withInitial(() -> () -> {});
  private final ThreadLocal<Runnable> afterTheNextUnlock = ThreadLocal.withInitial(() -> () -> {});
  private final ReentrantLock mutex =
      new ReentrantLock() {
        @Override
        public void lock() {
          var pause = beforeTheNextLock.get();
          beforeTheNextLock.remove();
          pause.run();
          super.lock();
        }

        @Override
        public void unlock() {
          super.unlock();
          if (!isHeldByCurrentThread()) {
            var pause = afterTheNextUnlock.get();
            afterTheNextUnlock.remove();
            pause.run();
          }
        }
      };

  @Override
  public ReentrantLock getMutex(UUID sessionId) {
    return mutex;
  }

  public void beforeThisThreadsNextLock(Runnable pause) {
    beforeTheNextLock.set(pause);
  }

  public void afterThisThreadsNextUnlock(Runnable pause) {
    afterTheNextUnlock.set(pause);
  }
}
