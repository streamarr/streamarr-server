package com.streamarr.server.services.streaming.local;

import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.StreamSessionAccess;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import lombok.NonNull;

public class InMemoryStreamSessionRegistry implements RuntimeStreamSessionRegistry {

  private final ConcurrentHashMap<UUID, StreamSession> sessions = new ConcurrentHashMap<>();

  @Override
  public boolean register(@NonNull StreamSession session) {
    return sessions.putIfAbsent(session.getStreamSessionId(), session) == null;
  }

  @Override
  public void save(@NonNull StreamSession session) {
    sessions.merge(
        session.getStreamSessionId(),
        session,
        (registered, saved) ->
            registered.getRegistration().equals(saved.getRegistration()) ? saved : registered);
  }

  @Override
  public StreamSessionAccess access(
      @NonNull UUID sessionId,
      @NonNull Predicate<StreamSession> admitsRequest,
      @NonNull Instant accessedAt) {
    var access = new AtomicReference<StreamSessionAccess>(new StreamSessionAccess.Missing());
    sessions.computeIfPresent(
        sessionId,
        (_, session) -> {
          if (!admitsRequest.test(session)) {
            access.set(new StreamSessionAccess.Refused());
            return session;
          }

          moveLastAccessForward(session, accessedAt);
          access.set(new StreamSessionAccess.Granted(session));
          return session;
        });
    return access.get();
  }

  @Override
  public void touch(@NonNull StreamSessionRegistration registration, @NonNull Instant accessedAt) {
    change(registration, session -> moveLastAccessForward(session, accessedAt));
  }

  private static void moveLastAccessForward(StreamSession session, Instant accessedAt) {
    if (accessedAt.isAfter(session.getLastAccessedAt())) {
      session.setLastAccessedAt(accessedAt);
    }
  }

  @Override
  public void updatePlaybackState(
      @NonNull StreamSessionRegistration registration,
      int positionSeconds,
      @NonNull PlaybackState state) {
    change(registration, session -> session.updatePlaybackState(positionSeconds, state));
  }

  private void change(StreamSessionRegistration registration, Consumer<StreamSession> change) {
    sessions.computeIfPresent(
        registration.streamSessionId(),
        (_, session) -> {
          if (session.getRegistration().equals(registration)) {
            change.accept(session);
          }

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
  public Optional<StreamSession> remove(@NonNull StreamSessionRegistration registration) {
    return removeIf(registration, _ -> true);
  }

  @Override
  public Optional<StreamSession> removeIfLastAccessedBefore(
      @NonNull StreamSessionRegistration registration, @NonNull Instant cutoff) {
    return removeIf(registration, session -> session.getLastAccessedAt().isBefore(cutoff));
  }

  private Optional<StreamSession> removeIf(
      StreamSessionRegistration registration, Predicate<StreamSession> condition) {
    var removed = new AtomicReference<StreamSession>();
    sessions.computeIfPresent(
        registration.streamSessionId(),
        (_, session) -> {
          if (!session.getRegistration().equals(registration) || !condition.test(session)) {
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
