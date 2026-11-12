package com.streamarr.server.services.streaming.delivery;

import com.streamarr.server.services.streaming.HeldRequestQuery;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;
import lombok.NonNull;

/**
 * Wakes the segment requests that the server holds until their segment is stored. A held request
 * takes its next wake before it looks for its segment, so a segment stored or a job attempt ended
 * while it looks still wakes it. Once the server shuts down, every wake fires as it is taken.
 */
public final class HeldSegmentRequests implements HeldRequestQuery {

  private static final String HELD_REQUESTS_METRIC = "streamarr.streaming.held_segment_requests";

  private final ConcurrentHashMap<VariantKey, WakeState> wakes = new ConcurrentHashMap<>();

  // Audio rendition wakes, indexed by stream session: waking one of a session's variants wakes
  // every rendition of the session in one lookup (ADR 0043).
  private final ConcurrentHashMap<UUID, ConcurrentHashMap<RenditionKey, WakeState>> renditionWakes =
      new ConcurrentHashMap<>();

  // The audio rendition requests that wait on each variant's job attempt, counted per variant: a
  // rendition's request waits on the requested variant's attempt, not on a wake of its own
  // (ADR 0043).
  private final ConcurrentHashMap<VariantKey, Integer> renditionDemands = new ConcurrentHashMap<>();
  private volatile boolean shuttingDown;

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
    var key = new VariantKey(sessionId, variantLabel);
    var wake =
        new Wake(
            wakes.compute(key, (_, current) -> withOneMoreHolder(current)),
            state -> wakes.computeIfPresent(key, (_, current) -> withoutHolderOf(current, state)));
    // The shutdown marks itself before it fires the wakes, so a wake taken while it fires them is
    // fired either by the shutdown or here.
    if (shuttingDown) {
      fire(wakes.remove(key));
    }

    return wake;
  }

  /**
   * Takes the wake that the rendition's next stored segment, any variant of the session waking or
   * the session waking fires. The request closes the wake when it stops waiting on it.
   */
  public Wake nextAudioRenditionWake(@NonNull UUID sessionId, int streamIndex) {
    var key = new RenditionKey(sessionId, streamIndex);
    var taken = new WakeState[1];
    renditionWakes.compute(
        sessionId,
        (_, current) -> {
          var renditions =
              current == null ? new ConcurrentHashMap<RenditionKey, WakeState>() : current;
          taken[0] = takeRenditionWake(renditions, key);
          return renditions;
        });
    var wake = new Wake(taken[0], state -> forgetRenditionWake(sessionId, key, state));
    if (shuttingDown) {
      fireRenditionWakes(sessionId);
    }

    return wake;
  }

  /**
   * Wakes every held request because the server shuts down, and every request that is held later at
   * once.
   */
  public void wakeEveryRequestForShutdown() {
    shuttingDown = true;
    wakes.keySet().stream().toList().forEach(key -> fire(wakes.remove(key)));
    renditionWakes.keySet().stream().toList().forEach(this::fireRenditionWakes);
  }

  /** Whether the server shuts down, so a held request ends instead of waiting again. */
  public boolean isShuttingDown() {
    return shuttingDown;
  }

  /**
   * Whether a segment request of the variant holds its next wake or waits on the variant's job
   * attempt as an audio rendition's request does: a player waits on it.
   */
  @Override
  public boolean holdsRequestsOn(UUID sessionId, String variantLabel) {
    var key = new VariantKey(sessionId, variantLabel);
    return wakes.containsKey(key) || renditionDemands.containsKey(key);
  }

  /**
   * Wakes the requests held on the variant and on every audio rendition of the session: one of its
   * segments is stored, a job attempt ended or its progress advanced.
   */
  public void wakeVariant(UUID sessionId, String variantLabel) {
    fire(wakes.remove(new VariantKey(sessionId, variantLabel)));
    fireRenditionWakes(sessionId);
  }

  /**
   * Wakes the requests held on the rendition: its next segment is stored. It fires no variant's
   * wake.
   */
  public void wakeAudioRendition(@NonNull UUID sessionId, int streamIndex) {
    renditionWakes.computeIfPresent(
        sessionId,
        (_, renditions) -> {
          fire(renditions.remove(new RenditionKey(sessionId, streamIndex)));
          return renditions.isEmpty() ? null : renditions;
        });
  }

  /**
   * Wakes the requests held on every audio rendition of the session: its requested variant changed.
   * It fires no variant's wake.
   */
  public void wakeAudioRenditions(@NonNull UUID sessionId) {
    fireRenditionWakes(sessionId);
  }

  /** Wakes every request held on the stream session, such as when the session is destroyed. */
  public void wakeSession(UUID sessionId) {
    wakes.keySet().stream()
        .filter(key -> key.sessionId().equals(sessionId))
        .map(wakes::remove)
        .forEach(HeldSegmentRequests::fire);
    fireRenditionWakes(sessionId);
  }

  /**
   * Counts one audio rendition's request as waiting on the variant's job attempt, which holds the
   * attempt's lead back and keeps a yield from naming it until the request stops waiting (ADR
   * 0043).
   */
  public void holdRenditionDemand(@NonNull UUID sessionId, @NonNull String variantLabel) {
    // Counted inside the map: a demand released to zero cannot orphan a count landing after it.
    renditionDemands.merge(new VariantKey(sessionId, variantLabel), 1, Integer::sum);
  }

  /** Ends one audio rendition's request's count on the variant's job attempt. */
  public void releaseRenditionDemand(@NonNull UUID sessionId, @NonNull String variantLabel) {
    renditionDemands.computeIfPresent(
        new VariantKey(sessionId, variantLabel), (_, count) -> count == 1 ? null : count - 1);
  }

  private void fireRenditionWakes(UUID sessionId) {
    fireEvery(renditionWakes.remove(sessionId));
  }

  private static void fireEvery(ConcurrentHashMap<RenditionKey, WakeState> renditions) {
    if (renditions != null) {
      renditions.values().forEach(HeldSegmentRequests::fire);
    }
  }

  private static void fire(WakeState wake) {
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

  // Takes the wake inside the session entry's compute: a variant or session wake removes the
  // entry and fires its wakes, and a wake taken into a removed entry would never fire.
  private static WakeState takeRenditionWake(
      ConcurrentHashMap<RenditionKey, WakeState> renditions, RenditionKey key) {
    return renditions.compute(key, (_, wake) -> withOneMoreHolder(wake));
  }

  // A closed holder leaves its rendition's wake, and the session's entry leaves when its last wake
  // leaves, so no empty entry outlives the wakes it held.
  private void forgetRenditionWake(UUID sessionId, RenditionKey key, WakeState closed) {
    renditionWakes.computeIfPresent(
        sessionId,
        (_, renditions) -> {
          if (withoutHolderOf(renditions.get(key), closed) == null) {
            renditions.remove(key);
          }

          return renditions.isEmpty() ? null : renditions;
        });
  }

  private double heldRequestCount() {
    var renditionWakeStates =
        renditionWakes.values().stream().flatMap(renditions -> renditions.values().stream());
    return Stream.concat(wakes.values().stream(), renditionWakeStates)
        .mapToInt(wake -> wake.holders.get())
        .sum();
  }

  private record VariantKey(UUID sessionId, String variantLabel) {}

  private record RenditionKey(UUID sessionId, int streamIndex) {}

  private static final class WakeState {

    private final CountDownLatch fired = new CountDownLatch(1);
    private final AtomicInteger holders = new AtomicInteger();
  }

  /** One request's hold on its wake, which every request held there shares. */
  public final class Wake implements AutoCloseable {

    private final WakeState state;
    private final Consumer<WakeState> release;

    private Wake(WakeState state, Consumer<WakeState> release) {
      this.state = state;
      this.release = release;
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
      release.accept(state);
    }
  }
}
