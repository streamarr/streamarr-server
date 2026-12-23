package com.streamarr.server.services.streaming.local;

import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import lombok.NonNull;

public class InMemoryStreamSessionRegistry implements RuntimeStreamSessionRegistry {

  private final ConcurrentHashMap<UUID, StreamSession> sessions = new ConcurrentHashMap<>();

  @Override
  public boolean register(@NonNull StreamSession session) {
    return sessions.putIfAbsent(session.getSessionId(), session) == null;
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
          moveLastAccessForward(session, accessedAt);
          return session;
        });
  }

  @Override
  public boolean touch(
      @NonNull StreamSessionRegistration registration, @NonNull Instant accessedAt) {
    var touched = new AtomicBoolean();
    sessions.computeIfPresent(
        registration.streamSessionId(),
        (_, session) -> {
          if (session.getRegistration().equals(registration)) {
            moveLastAccessForward(session, accessedAt);
            touched.set(true);
          }

          return session;
        });
    return touched.get();
  }

  private static void moveLastAccessForward(StreamSession session, Instant accessedAt) {
    if (accessedAt.isAfter(session.getLastAccessedAt())) {
      session.setLastAccessedAt(accessedAt);
    }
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
    return Optional.ofNullable(sessions.get(sessionId));
  }

  @Override
  public Optional<StreamSession> find(@NonNull StreamSessionRegistration registration) {
    return findById(registration.streamSessionId())
        .filter(session -> session.getRegistration().equals(registration));
  }

  @Override
  public Optional<StreamSession> removeById(UUID sessionId) {
    return Optional.ofNullable(sessions.remove(sessionId));
  }

  @Override
  public Optional<StreamSession> removeIfLastAccessedBefore(UUID sessionId, Instant cutoff) {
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
    return Optional.ofNullable(removed.get());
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
