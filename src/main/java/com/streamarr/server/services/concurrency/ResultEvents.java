package com.streamarr.server.services.concurrency;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import lombok.NonNull;

/**
 * Hands the keys of results that may have changed to the waits that listen, and wakes them. An
 * event only prompts a read: the stored results decide whether a wait ends.
 */
public final class ResultEvents<K> {

  static final String READS_METRIC = "streamarr.library.operations.result_reads";

  private final Set<Listening<K>> listenings = ConcurrentHashMap.newKeySet();
  private final Counter eventReads;
  private final Counter fullReads;
  private final AtomicReference<BooleanSupplier> receiving = new AtomicReference<>(() -> true);
  private volatile boolean shuttingDown;

  /** Counts the reads of stored results by cause, tagged with the {@code waiter} that reads. */
  public ResultEvents(@NonNull MeterRegistry meterRegistry, @NonNull String waiter) {
    eventReads = reads(meterRegistry, waiter, "event");
    fullReads = reads(meterRegistry, waiter, "full");
  }

  public void signal(@NonNull K key) {
    listenings.forEach(listening -> listening.name(key));
  }

  /** Wakes each wait to read all of its pending results, because it may have missed events. */
  public void wakeAll() {
    listenings.forEach(Listening::wake);
  }

  /**
   * Events from other server instances arrive only while {@code connected} reports true. Until it
   * does, each wait reads all of its pending results at every check.
   */
  public void receiveWhile(@NonNull BooleanSupplier connected) {
    receiving.set(connected);
  }

  /**
   * Wakes each wait. A wait whose end includes the shutdown ends; the others read all of their
   * pending results at every check from now on.
   */
  public void beginShutdown() {
    shuttingDown = true;
    wakeAll();
  }

  /** Whether this server instance began to shut down. */
  public boolean isShuttingDown() {
    return shuttingDown;
  }

  boolean arrive() {
    return !shuttingDown && receiving.get().getAsBoolean();
  }

  Listening<K> listen() {
    var listening = new Listening<>(this, Thread.currentThread());
    listenings.add(listening);
    return listening;
  }

  void countEventRead() {
    eventReads.increment();
  }

  void countFullRead() {
    fullReads.increment();
  }

  private static Counter reads(MeterRegistry meterRegistry, String waiter, String cause) {
    return Counter.builder(READS_METRIC)
        .description("Reads of the stored results that a library operation waits for, by cause")
        .tag("waiter", waiter)
        .tag("cause", cause)
        .register(meterRegistry);
  }

  /** The keys that events named for one wait since it last took them, and whether it was woken. */
  static final class Listening<K> implements AutoCloseable {

    private final ResultEvents<K> events;
    private final Thread waiter;
    private final Set<K> named = new HashSet<>();
    private boolean woken;

    private Listening(ResultEvents<K> events, Thread waiter) {
      this.events = events;
      this.waiter = waiter;
    }

    private void name(K key) {
      synchronized (this) {
        named.add(key);
      }

      LockSupport.unpark(waiter);
    }

    private void wake() {
      synchronized (this) {
        woken = true;
      }

      LockSupport.unpark(waiter);
    }

    synchronized Set<K> takeNamed() {
      var taken = Set.copyOf(named);
      named.clear();
      return taken;
    }

    synchronized boolean takeWake() {
      var taken = woken;
      woken = false;
      return taken;
    }

    @Override
    public void close() {
      events.listenings.remove(this);
    }
  }
}
