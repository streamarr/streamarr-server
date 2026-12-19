package com.streamarr.server.services.concurrency;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;
import lombok.Builder;
import lombok.NonNull;

/**
 * Waits until no stored result is pending, listening before its first read. Results that events
 * name are read together once per check interval. A wake reads all pending results at once, and a
 * full read every 30 s covers a lost event (at every check during shutdown).
 */
@Builder
public final class ResultWait<K> {

  private static final Duration FULL_CHECK_INTERVAL = Duration.ofSeconds(30);

  @NonNull private final ResultEvents<K> events;
  @NonNull private final Clock clock;
  @NonNull private final Sleeper sleeper;
  @NonNull private final Duration checkInterval;
  @NonNull private final Set<K> pending;

  // Each read returns the keys still pending. Reading all may find keys that the wait did not know.
  @NonNull private final UnaryOperator<Set<K>> readAll;
  @NonNull private final UnaryOperator<Set<K>> readNamed;

  // Read only with all pending results, so a missed event delays the end by one full check.
  @Builder.Default private final BooleanSupplier ended = () -> false;

  // A library operation's wait reads nothing once the server instance begins to shut down (ADR
  // 0122).
  @Builder.Default private final boolean endsAtShutdown = false;

  // Keys can join while the wait runs, so a named read that leaves no key pending reads all pending
  // results once more before the wait ends.
  @Builder.Default private final boolean keysCanJoin = false;

  /**
   * Waits until no key is pending or the end is reached, and returns the keys still pending. A wait
   * that ends at shutdown throws {@link InterruptedException} instead of its next read or result.
   */
  public Set<K> await() throws InterruptedException {
    try (var listening = events.listen()) {
      var waiting = new Waiting(listening);
      waiting.readAll();
      while (waiting.continues()) {
        waiting.nextRound();
      }

      throwIfShuttingDown();
      return waiting.stillPending;
    }
  }

  private void throwIfShuttingDown() throws InterruptedException {
    if (endsAtShutdown && events.isShuttingDown()) {
      throw new InterruptedException("The server instance began to shut down");
    }
  }

  private final class Waiting {

    private final ResultEvents.Listening<K> listening;
    private final Set<K> named = new HashSet<>();
    private Set<K> stillPending = Set.copyOf(pending);
    private boolean endReached;
    private Instant fullReadAt;
    private Instant eventReadAt = Instant.MIN;

    private Waiting(ResultEvents.Listening<K> listening) {
      this.listening = listening;
    }

    private boolean continues() {
      return !stillPending.isEmpty() && !endReached;
    }

    private void nextRound() throws InterruptedException {
      var now = clock.instant();
      if (listening.takeWake() || !now.isBefore(nextFullReadAt())) {
        readAll();
        return;
      }

      named.addAll(listening.takeNamed());
      named.retainAll(stillPending);
      var nextEventReadAt = eventReadAt.plus(checkInterval);
      if (!named.isEmpty() && !now.isBefore(nextEventReadAt)) {
        readNamed(now);
        return;
      }

      sleeper.sleep(Duration.between(now, wakeAt(now, nextEventReadAt)));
    }

    // Sleeps until the named keys' check interval ends, or else one check interval at most, and
    // never past the 30 s full read. A signal or a wake unparks the sleep sooner.
    private Instant wakeAt(Instant now, Instant nextEventReadAt) {
      var wakeAt = earlier(now.plus(checkInterval), nextFullReadAt());
      if (named.isEmpty()) {
        return wakeAt;
      }

      return earlier(wakeAt, nextEventReadAt);
    }

    private Instant nextFullReadAt() {
      if (events.arrive()) {
        return fullReadAt.plus(FULL_CHECK_INTERVAL);
      }

      return fullReadAt.plus(checkInterval);
    }

    // Reads the keys that events named before it, so it drops them; keys named during it stay.
    private void readAll() throws InterruptedException {
      throwIfShuttingDown();
      listening.takeNamed();
      named.clear();
      fullReadAt = clock.instant();
      events.countFullRead();
      stillPending = Set.copyOf(ResultWait.this.readAll.apply(stillPending));
      if (stillPending.isEmpty()) {
        return;
      }

      throwIfShuttingDown();
      endReached = ended.getAsBoolean();
    }

    private void readNamed(Instant now) throws InterruptedException {
      throwIfShuttingDown();
      eventReadAt = now;
      events.countEventRead();
      var read = Set.copyOf(named);
      named.clear();
      var stillNamed = ResultWait.this.readNamed.apply(read);
      var remaining = new HashSet<>(stillPending);
      remaining.removeAll(read);
      remaining.addAll(stillNamed);
      stillPending = Set.copyOf(remaining);
      if (stillPending.isEmpty() && keysCanJoin) {
        readAll();
      }
    }

    private static Instant earlier(Instant first, Instant second) {
      if (second.isBefore(first)) {
        return second;
      }

      return first;
    }
  }
}
