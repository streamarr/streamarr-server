package com.streamarr.server.fakes;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackRequest;
import com.streamarr.server.services.streaming.StreamingService;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

public final class FakeStreamingService implements StreamingService {

  private final FakeRuntimeStreamSessionRegistry registry;
  private final List<UUID> destroyedIds = new CopyOnWriteArrayList<>();
  private final Set<UUID> awaitingCleanup = ConcurrentHashMap.newKeySet();
  private final Map<UUID, RuntimeException> accessFailures = new ConcurrentHashMap<>();
  private RuntimeException startAgainFailure;
  private Runnable whileStartingAgain = () -> {};

  public FakeStreamingService() {
    this(new FakeRuntimeStreamSessionRegistry());
  }

  public FakeStreamingService(FakeRuntimeStreamSessionRegistry registry) {
    this.registry = registry;
  }

  public void addSession(StreamSession session) {
    registry.save(session);
  }

  public void setSession(StreamSession session) {
    addSession(session);
  }

  public void failAccess(UUID sessionId, RuntimeException failure) {
    accessFailures.put(sessionId, failure);
  }

  /** Every later start of a stream session again saves it, then throws {@code failure}. */
  public void failStartAgain(RuntimeException failure) {
    startAgainFailure = failure;
  }

  /** Every later start of a stream session again runs {@code action} before it answers. */
  public void whileStartingAgain(Runnable action) {
    whileStartingAgain = action;
  }

  public List<UUID> getDestroyedIds() {
    return List.copyOf(destroyedIds);
  }

  @Override
  public Outcome<StreamSession, CreateStreamSessionRejection> createSession(
      CreateStreamSessionCommand command) {
    throw new UnsupportedOperationException("Session creation is not configured in this fake");
  }

  @Override
  public Optional<StreamSession> accessSession(PlaybackRequest request) {
    var failure = accessFailures.get(request.streamSessionId());
    if (failure != null) {
      throw failure;
    }

    return registry
        .findById(request.streamSessionId())
        .filter(session -> session.getDelivery() == request.delivery());
  }

  @Override
  public boolean startAgain(StreamSession session) {
    whileStartingAgain.run();
    if (awaitingCleanup.contains(session.getSessionId())
        || registry.findById(session.getSessionId()).isPresent()) {
      return false;
    }

    registry.save(session);
    if (startAgainFailure != null) {
      throw startAgainFailure;
    }

    return true;
  }

  @Override
  public void destroySession(UUID sessionId) {
    registry.removeById(sessionId);
    destroyedIds.add(sessionId);
  }

  @Override
  public boolean endSessionIfLastAccessedBefore(
      UUID sessionId, Instant cutoff, Consumer<StreamSession> closeOwningPlaybackSession) {
    var removed = registry.removeIfLastAccessedBefore(sessionId, cutoff);
    removed.ifPresent(session -> cleanUpAfter(closeOwningPlaybackSession, session));
    return removed.isPresent();
  }

  private void cleanUpAfter(
      Consumer<StreamSession> closeOwningPlaybackSession, StreamSession removed) {
    awaitingCleanup.add(removed.getSessionId());
    try {
      closeOwningPlaybackSession.accept(removed);
    } finally {
      awaitingCleanup.remove(removed.getSessionId());
      destroyedIds.add(removed.getSessionId());
    }
  }

  @Override
  public boolean evictSessionIfLastAccessedBefore(
      UUID sessionId, Instant cutoff, Consumer<StreamSession> closeOwningPlaybackSession) {
    return endSessionIfLastAccessedBefore(sessionId, cutoff, closeOwningPlaybackSession);
  }

  @Override
  public void destroySession(UUID sessionId, UUID profileId) {
    destroySession(sessionId);
  }

  @Override
  public Collection<StreamSession> getAllSessions() {
    return registry.findAll();
  }

  @Override
  public int getActiveSessionCount() {
    return registry.count();
  }
}
