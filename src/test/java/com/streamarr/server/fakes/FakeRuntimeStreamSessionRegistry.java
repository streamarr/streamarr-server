package com.streamarr.server.fakes;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.StreamSessionAccess;
import com.streamarr.server.services.streaming.local.InMemoryStreamSessionRegistry;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/** The in-memory registry, with callbacks at the moments that a test needs to interleave. */
public class FakeRuntimeStreamSessionRegistry extends InMemoryStreamSessionRegistry {

  private final AtomicReference<Runnable> afterNextLookUp = new AtomicReference<>();
  private final AtomicReference<Runnable> beforeNextRemoval = new AtomicReference<>();
  private final AtomicReference<Runnable> afterNextConditionalRemoval = new AtomicReference<>();
  private final Map<UUID, Runnable> beforeNextLookup = new ConcurrentHashMap<>();

  /** Runs once after the next look-up, before its caller uses what it found. */
  public void afterNextLookUp(Runnable callback) {
    afterNextLookUp.set(callback);
  }

  /** Runs once just before the next removal decides, as a request that arrives then would. */
  public void beforeNextRemoval(Runnable callback) {
    beforeNextRemoval.set(callback);
  }

  /** Runs once on the thread that next looks the stream session up, before it gets its answer. */
  public void beforeNextLookupOf(UUID sessionId, Runnable callback) {
    beforeNextLookup.put(sessionId, callback);
  }

  /** Runs once when the next conditional removal has removed, before its caller learns of it. */
  public void afterNextConditionalRemoval(Runnable callback) {
    afterNextConditionalRemoval.set(callback);
  }

  /** The registration of the running stream session, for a test that knows only its identifier. */
  public StreamSessionRegistration registrationOf(UUID sessionId) {
    return findById(sessionId).orElseThrow().getRegistration();
  }

  @Override
  public Optional<StreamSession> findById(UUID sessionId) {
    Optional.ofNullable(beforeNextLookup.remove(sessionId)).ifPresent(Runnable::run);
    var found = super.findById(sessionId);
    runOnce(afterNextLookUp);
    return found;
  }

  @Override
  public StreamSessionAccess access(
      UUID sessionId, Predicate<StreamSession> admitsRequest, Instant accessedAt) {
    var access = super.access(sessionId, admitsRequest, accessedAt);
    runOnce(afterNextLookUp);
    return access;
  }

  @Override
  public Optional<StreamSession> remove(StreamSessionRegistration registration) {
    runOnce(beforeNextRemoval);
    return super.remove(registration);
  }

  @Override
  public Optional<StreamSession> removeIfLastAccessedBefore(
      StreamSessionRegistration registration, Instant cutoff) {
    runOnce(beforeNextRemoval);
    var removed = super.removeIfLastAccessedBefore(registration, cutoff);
    if (removed.isPresent()) {
      runOnce(afterNextConditionalRemoval);
    }

    return removed;
  }

  private static void runOnce(AtomicReference<Runnable> callback) {
    Optional.ofNullable(callback.getAndSet(null)).ifPresent(Runnable::run);
  }
}
