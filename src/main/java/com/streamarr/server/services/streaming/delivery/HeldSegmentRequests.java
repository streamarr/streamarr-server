package com.streamarr.server.services.streaming.delivery;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.HeldRequestQuery;
import com.streamarr.server.services.streaming.VariantWakes;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import lombok.NonNull;

/**
 * Wakes the segment requests that the server holds until their segment is stored. A held request
 * takes its variant's or rendition's next wake before it looks for its segment, so a segment stored
 * or a job attempt ended while it looks still wakes it.
 */
public final class HeldSegmentRequests implements HeldRequestQuery, VariantWakes {

  private static final String HELD_REQUESTS_METRIC = "streamarr.streaming.held_segment_requests";

  private final ConcurrentHashMap<VariantKey, WakeState> wakes = new ConcurrentHashMap<>();

  // Audio rendition wakes, indexed by stream session: waking one of a session's variants wakes
  // every rendition of the session in one lookup (ADR 0043).
  private final ConcurrentHashMap<
          StreamSessionRegistration, ConcurrentHashMap<RenditionKey, WakeState>>
      renditionWakes = new ConcurrentHashMap<>();

  // The audio rendition requests that wait on each variant's job attempt, counted per variant: a
  // rendition's request waits on the requested variant's attempt, not on a wake of its own
  // (ADR 0043).
  private final ConcurrentHashMap<VariantKey, Integer> renditionDemands = new ConcurrentHashMap<>();

  // The requests that wait for a restart of the stream session with the identifier. They wait
  // before the restart has a registration.
  private final ConcurrentHashMap<UUID, WakeState> restartWakes = new ConcurrentHashMap<>();

  private volatile boolean shuttingDown;

  public HeldSegmentRequests(@NonNull MeterRegistry meterRegistry) {
    Gauge.builder(HELD_REQUESTS_METRIC, this, HeldSegmentRequests::heldRequestCount)
        .description(
            "Segment requests and waiting first starts that hold their variant's or rendition's"
                + " next wake")
        .register(meterRegistry);
  }

  /**
   * Takes the wake that the variant's next stored segment or ended job attempt fires, or a full
   * worker's report that it started one. The request closes the wake when it stops waiting on it.
   */
  @Override
  public Wake nextWake(@NonNull StreamSessionRegistration registration, String variantLabel) {
    var key = new VariantKey(registration, variantLabel);
    return new Wake(
        wakes.compute(key, (_, current) -> withOneMoreHolder(current)),
        state -> wakes.computeIfPresent(key, (_, current) -> withoutHolderOf(current, state)));
  }

  /**
   * Takes the wake that the rendition's next stored segment, any variant of the session waking or
   * the session waking fires. The request closes the wake when it stops waiting on it.
   */
  public Wake nextAudioRenditionWake(
      @NonNull StreamSessionRegistration registration, int streamIndex) {
    var key = new RenditionKey(registration, streamIndex);
    var taken = new WakeState[1];
    renditionWakes.compute(
        registration,
        (_, current) -> {
          var renditions =
              current == null ? new ConcurrentHashMap<RenditionKey, WakeState>() : current;
          taken[0] = takeRenditionWake(renditions, key);
          return renditions;
        });
    return new Wake(taken[0], state -> forgetRenditionWake(registration, key, state));
  }

  /**
   * Takes the wake that the end of the running restart of the stream session fires. The request
   * closes the wake when it stops waiting on it.
   */
  public Wake nextRestartWake(@NonNull UUID streamSessionId) {
    return new Wake(
        restartWakes.compute(streamSessionId, (_, current) -> withOneMoreHolder(current)),
        state ->
            restartWakes.computeIfPresent(
                streamSessionId, (_, current) -> withoutHolderOf(current, state)));
  }

  /**
   * Wakes the requests that wait for a restart of the stream session, because the restart ended.
   */
  public void wakeRestart(@NonNull UUID streamSessionId) {
    fire(restartWakes.remove(streamSessionId));
  }

  /** Wakes every held request because the server shuts down. */
  public void wakeEveryRequestForShutdown() {
    shuttingDown = true;
    wakes.keySet().forEach(key -> fire(wakes.remove(key)));
    restartWakes.keySet().forEach(this::wakeRestart);
    renditionWakes.keySet().forEach(this::fireRenditionWakes);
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
  public boolean holdsRequestsOn(
      @NonNull StreamSessionRegistration registration, String variantLabel) {
    var key = new VariantKey(registration, variantLabel);
    return wakes.containsKey(key) || renditionDemands.containsKey(key);
  }

  /**
   * Wakes the requests held on the variant and on every audio rendition of the session: one of its
   * segments is stored, a job attempt ended or its progress advanced.
   */
  public void wakeVariant(@NonNull StreamSessionRegistration registration, String variantLabel) {
    fire(wakes.remove(new VariantKey(registration, variantLabel)));
    fireRenditionWakes(registration);
  }

  /**
   * Wakes the requests held on the rendition: its next segment is stored. It fires no variant's
   * wake.
   */
  public void wakeAudioRendition(@NonNull StreamSessionRegistration registration, int streamIndex) {
    renditionWakes.computeIfPresent(
        registration,
        (_, renditions) -> {
          fire(renditions.remove(new RenditionKey(registration, streamIndex)));
          return renditions.isEmpty() ? null : renditions;
        });
  }

  /**
   * Wakes the requests held on every audio rendition of the session: its requested variant changed.
   * It fires no variant's wake.
   */
  public void wakeAudioRenditions(@NonNull StreamSessionRegistration registration) {
    fireRenditionWakes(registration);
  }

  /** Wakes every request held on the stream session, such as when it ends. */
  public void wakeSession(@NonNull StreamSessionRegistration registration) {
    wakes.keySet().stream()
        .filter(key -> key.registration().equals(registration))
        .map(wakes::remove)
        .forEach(HeldSegmentRequests::fire);
    fireRenditionWakes(registration);
  }

  /**
   * Counts one audio rendition's request as waiting on the variant's job attempt, which holds the
   * attempt's lead back and keeps a yield from naming it until the request stops waiting (ADR
   * 0043).
   */
  public void holdRenditionDemand(
      @NonNull StreamSessionRegistration registration, @NonNull String variantLabel) {
    // Counted inside the map: a demand released to zero cannot orphan a count landing after it.
    renditionDemands.merge(new VariantKey(registration, variantLabel), 1, Integer::sum);
  }

  /** Ends one audio rendition's request's count on the variant's job attempt. */
  public void releaseRenditionDemand(
      @NonNull StreamSessionRegistration registration, @NonNull String variantLabel) {
    renditionDemands.computeIfPresent(
        new VariantKey(registration, variantLabel), (_, count) -> count == 1 ? null : count - 1);
  }

  private void fireRenditionWakes(StreamSessionRegistration registration) {
    fireEvery(renditionWakes.remove(registration));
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
  private void forgetRenditionWake(
      StreamSessionRegistration registration, RenditionKey key, WakeState closed) {
    renditionWakes.computeIfPresent(
        registration,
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
    return Stream.of(wakes.values().stream(), restartWakes.values().stream(), renditionWakeStates)
        .flatMap(Function.identity())
        .mapToInt(wake -> wake.holders.get())
        .sum();
  }

  private record VariantKey(StreamSessionRegistration registration, String variantLabel) {}

  private record RenditionKey(StreamSessionRegistration registration, int streamIndex) {}

  private static final class WakeState {

    private final CountDownLatch fired = new CountDownLatch(1);
    private final AtomicInteger holders = new AtomicInteger();
  }

  /** One request's hold on its wake, which every request held there shares. */
  public final class Wake implements VariantWakes.Wake {

    private final WakeState state;
    private final Consumer<WakeState> release;

    private Wake(WakeState state, Consumer<WakeState> release) {
      this.state = state;
      this.release = release;
    }

    @Override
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
