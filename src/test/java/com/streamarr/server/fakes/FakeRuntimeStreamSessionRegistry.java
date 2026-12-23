package com.streamarr.server.fakes;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.local.InMemoryStreamSessionRegistry;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** The in-memory registry, with callbacks at the moments that a test needs to interleave. */
public class FakeRuntimeStreamSessionRegistry extends InMemoryStreamSessionRegistry {

  private Runnable beforeNextRemoval = () -> {};
  private Runnable afterNextConditionalRemoval = () -> {};
  private final Map<UUID, Runnable> beforeNextLookup = new ConcurrentHashMap<>();

  /** Runs once just before the next removal decides, as a request that arrives then would. */
  public void beforeNextRemoval(Runnable callback) {
    beforeNextRemoval = callback;
  }

  /** Runs once on the thread that next looks the stream session up, before it gets its answer. */
  public void beforeNextLookupOf(UUID sessionId, Runnable callback) {
    beforeNextLookup.put(sessionId, callback);
  }

  /** Runs once when the next conditional removal has removed, before its caller learns of it. */
  public void afterNextConditionalRemoval(Runnable callback) {
    afterNextConditionalRemoval = callback;
  }

  /** The registration of the running stream session, for a test that knows only its identifier. */
  public StreamSessionRegistration registrationOf(UUID sessionId) {
    return findById(sessionId).orElseThrow().getRegistration();
  }

  @Override
  public Optional<StreamSession> findById(UUID sessionId) {
    Optional.ofNullable(beforeNextLookup.remove(sessionId)).ifPresent(Runnable::run);
    return super.findById(sessionId);
  }

  @Override
  public Optional<StreamSession> removeById(UUID sessionId) {
    runBeforeRemoval();
    return super.removeById(sessionId);
  }

  @Override
  public Optional<StreamSession> removeIfLastAccessedBefore(UUID sessionId, Instant cutoff) {
    runBeforeRemoval();
    var removed = super.removeIfLastAccessedBefore(sessionId, cutoff);
    if (removed.isPresent()) {
      runAfterConditionalRemoval();
    }

    return removed;
  }

  private void runAfterConditionalRemoval() {
    var callback = afterNextConditionalRemoval;
    afterNextConditionalRemoval = () -> {};
    callback.run();
  }

  private void runBeforeRemoval() {
    var callback = beforeNextRemoval;
    beforeNextRemoval = () -> {};
    callback.run();
  }
}
