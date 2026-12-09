package com.streamarr.server.services.streaming;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import lombok.NonNull;

/**
 * Wakes the segment requests that the server holds until their segment is stored. A held request
 * takes its variant's or rendition's next wake before it looks for its segment, so a segment stored
 * or a job attempt ended while it looks still wakes it.
 */
public final class HeldSegmentRequests {

  private static final String HELD_REQUESTS_METRIC = "streamarr.streaming.held_segment_requests";

  private final ConcurrentHashMap<WakeKey, WakeState> wakes = new ConcurrentHashMap<>();

  public HeldSegmentRequests(@NonNull MeterRegistry meterRegistry) {
    Gauge.builder(HELD_REQUESTS_METRIC, this, HeldSegmentRequests::heldRequestCount)
        .description("Segment requests that hold their variant's or rendition's next wake")
        .register(meterRegistry);
  }

  /**
   * Takes the wake that the variant's next stored segment or ended job attempt fires. The request
   * closes the wake when it stops waiting on it.
   */
  public Wake nextWake(UUID sessionId, String variantLabel) {
    return takeWake(new VariantKey(sessionId, variantLabel));
  }

  /**
   * Takes the wake that the rendition's next stored segment, any variant of the session waking or
   * the session waking fires. The request closes the wake when it stops waiting on it.
   */
  public Wake nextAudioRenditionWake(UUID sessionId, int streamIndex) {
    return takeWake(new RenditionKey(sessionId, streamIndex));
  }

  /** Whether a segment request of the variant holds its next wake: a player waits on it. */
  public boolean holdsRequestsOn(UUID sessionId, String variantLabel) {
    return wakes.containsKey(new VariantKey(sessionId, variantLabel));
  }

  /**
   * Wakes the requests held on the variant and on every audio rendition of the session: one of its
   * segments is stored, a job attempt ended or its progress advanced.
   */
  public void wakeVariant(UUID sessionId, String variantLabel) {
    fire(new VariantKey(sessionId, variantLabel));
    fireKeysOfSession(sessionId, key -> key instanceof RenditionKey);
  }

  /**
   * Wakes the requests held on the rendition: its next segment is stored. It fires no variant's
   * wake.
   */
  public void wakeAudioRendition(UUID sessionId, int streamIndex) {
    fire(new RenditionKey(sessionId, streamIndex));
  }

  /** Wakes every request held on the stream session, such as when the session is destroyed. */
  public void wakeSession(UUID sessionId) {
    fireKeysOfSession(sessionId, _ -> true);
  }

  private void fireKeysOfSession(UUID sessionId, Predicate<WakeKey> kept) {
    wakes.keySet().stream()
        .filter(kept)
        .filter(key -> key.sessionId().equals(sessionId))
        .toList()
        .forEach(this::fire);
  }

  private Wake takeWake(WakeKey key) {
    return new Wake(key, wakes.compute(key, (_, current) -> withOneMoreHolder(current)));
  }

  private void fire(WakeKey key) {
    var wake = wakes.remove(key);
    if (wake != null) {
      wake.fired.countDown();
    }
  }

  private static WakeState withOneMoreHolder(WakeState current) {
    var wake = current;
    if (wake == null) {
      wake = new WakeState();
    }

    wake.holders.incrementAndGet();
    return wake;
  }

  // A wake that already fired has left the map, and the next wake may have replaced it,
  // so closing the fired wake must leave the next wake's holders alone.
  private static WakeState withoutHolderOf(WakeState current, WakeState closed) {
    if (current != closed) {
      return current;
    }

    if (current.holders.decrementAndGet() == 0) {
      return null;
    }

    return current;
  }

  private double heldRequestCount() {
    return wakes.values().stream().mapToInt(wake -> wake.holders.get()).sum();
  }

  private sealed interface WakeKey permits VariantKey, RenditionKey {
    UUID sessionId();
  }

  private record VariantKey(UUID sessionId, String variantLabel) implements WakeKey {}

  private record RenditionKey(UUID sessionId, int streamIndex) implements WakeKey {}

  private static final class WakeState {

    private final CountDownLatch fired = new CountDownLatch(1);
    private final AtomicInteger holders = new AtomicInteger();
  }

  /** One request's hold on its wake, which every request held there shares. */
  public final class Wake implements AutoCloseable {

    private final WakeKey key;
    private final WakeState state;

    private Wake(WakeKey key, WakeState state) {
      this.key = key;
      this.state = state;
    }

    /** Blocks until the wake fires or the timeout elapses; answers whether the wake fired. */
    public boolean await(Duration timeout) throws InterruptedException {
      return state.fired.await(timeout.toNanos(), TimeUnit.NANOSECONDS);
    }

    /** Blocks until the wake fires. */
    public void await() throws InterruptedException {
      state.fired.await();
    }

    /** Ends this request's hold. The map forgets an unfired wake that no request holds. */
    @Override
    public void close() {
      wakes.computeIfPresent(key, (_, current) -> withoutHolderOf(current, state));
    }
  }
}
