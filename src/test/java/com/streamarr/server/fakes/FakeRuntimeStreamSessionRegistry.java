package com.streamarr.server.fakes;

import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

public class FakeRuntimeStreamSessionRegistry implements RuntimeStreamSessionRegistry {

  private final Map<UUID, StreamSession> sessions = new ConcurrentHashMap<>();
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
  public void save(StreamSession session) {
    sessions.put(session.getSessionId(), session);
  }

  @Override
  public void touch(UUID sessionId, Instant accessedAt) {
    sessions.computeIfPresent(
        sessionId,
        (_, session) -> {
          if (accessedAt.isAfter(session.getLastAccessedAt())) {
            session.setLastAccessedAt(accessedAt);
          }

          return session;
        });
  }

  @Override
  public void updatePlaybackState(UUID sessionId, int positionSeconds, PlaybackState state) {
    sessions.computeIfPresent(
        sessionId,
        (_, session) -> {
          session.updatePlaybackState(positionSeconds, state);
          return session;
        });
  }

  @Override
  public Optional<StreamSession> findById(UUID sessionId) {
    Optional.ofNullable(beforeNextLookup.remove(sessionId)).ifPresent(Runnable::run);
    return Optional.ofNullable(sessions.get(sessionId));
  }

  @Override
  public Optional<StreamSession> removeById(UUID sessionId) {
    runBeforeRemoval();
    return Optional.ofNullable(sessions.remove(sessionId));
  }

  @Override
  public Optional<StreamSession> removeIfLastAccessedBefore(UUID sessionId, Instant cutoff) {
    runBeforeRemoval();
    var removed = new AtomicReference<StreamSession>();
    sessions.computeIfPresent(
        sessionId,
        (_, session) -> {
          if (!session.getLastAccessedAt().isBefore(cutoff)) {
            return session;
          }

          removed.set(session);
          return null;
        });
    if (removed.get() != null) {
      runAfterConditionalRemoval();
    }

    return Optional.ofNullable(removed.get());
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

  @Override
  public Collection<StreamSession> findAll() {
    return Collections.unmodifiableCollection(sessions.values());
  }

  @Override
  public int count() {
    return sessions.size();
  }
}
