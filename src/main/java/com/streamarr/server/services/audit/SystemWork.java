package com.streamarr.server.services.audit;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Runs work no user requested as the System actor, only where the starting code says so, on the
 * calling thread. Threads the work starts come from this class's factories, which carry it.
 */
public final class SystemWork {

  private static final ScopedValue<Boolean> RUNNING_AS_SYSTEM_ACTOR = ScopedValue.newInstance();

  private SystemWork() {}

  /**
   * Throws {@link SystemWorkInsideTransactionException} inside an open transaction, which already
   * named its actor. After-commit callbacks still count, so they use {@link
   * #newExecutorRunningAsSystemActor}.
   */
  public static void runAsSystemActor(Runnable work) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new SystemWorkInsideTransactionException();
    }

    ScopedValue.where(RUNNING_AS_SYSTEM_ACTOR, Boolean.TRUE).run(work);
  }

  /** Returns whether the calling thread runs as the System actor. */
  public static boolean isRunningAsSystemActor() {
    return RUNNING_AS_SYSTEM_ACTOR.isBound();
  }

  /**
   * Returns a factory of virtual threads that run as the System actor for their whole life. Each
   * thread's name is {@code namePrefix} followed by a counter.
   */
  public static ThreadFactory newThreadFactoryRunningAsSystemActor(String namePrefix) {
    var threads = Thread.ofVirtual().name(namePrefix, 0).factory();
    return task -> threads.newThread(() -> runAsSystemActor(task));
  }

  /** Returns an executor that runs each task as the System actor on its own virtual thread. */
  public static ExecutorService newExecutorRunningAsSystemActor(String namePrefix) {
    return Executors.newThreadPerTaskExecutor(newThreadFactoryRunningAsSystemActor(namePrefix));
  }

  /** Starts a virtual thread named {@code name} that runs {@code work} as the System actor. */
  public static void startThreadRunningAsSystemActor(String name, Runnable work) {
    Thread.ofVirtual().name(name).start(() -> runAsSystemActor(work));
  }
}
