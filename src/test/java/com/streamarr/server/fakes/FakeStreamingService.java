package com.streamarr.server.fakes;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackRequest;
import com.streamarr.server.services.streaming.StreamSessionAccess;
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
import java.util.function.Supplier;
import lombok.NonNull;

public final class FakeStreamingService implements StreamingService {

  private final FakeRuntimeStreamSessionRegistry registry;
  private final MutexFactory<UUID> sessionMutex;
  private final List<UUID> destroyedIds = new CopyOnWriteArrayList<>();
  private final Set<UUID> awaitingCleanup = ConcurrentHashMap.newKeySet();
  private final Map<UUID, RuntimeException> accessFailures = new ConcurrentHashMap<>();
  private RuntimeException startAgainFailure;
  private Runnable whileStartingAgain = () -> {};
  private Runnable beforeNextAccess = () -> {};

  public FakeStreamingService() {
    this(new FakeRuntimeStreamSessionRegistry());
  }

  public FakeStreamingService(FakeRuntimeStreamSessionRegistry registry) {
    this(registry, new MutexFactory<>());
  }

  public FakeStreamingService(
      FakeRuntimeStreamSessionRegistry registry, MutexFactory<UUID> sessionMutex) {
    this.registry = registry;
    this.sessionMutex = sessionMutex;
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

  /** Runs once just before the next access looks up its stream session. */
  public void beforeNextAccess(Runnable callback) {
    beforeNextAccess = callback;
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
  public StreamSessionAccess accessSession(PlaybackRequest request) {
    var callback = beforeNextAccess;
    beforeNextAccess = () -> {};
    callback.run();
    var failure = accessFailures.get(request.streamSessionId());
    if (failure != null) {
      throw failure;
    }

    return registry.access(
        request.streamSessionId(),
        session -> request.deliveries().contains(session.getDelivery()),
        Instant.now());
  }

  @Override
  public boolean startAgain(StreamSession session) {
    whileStartingAgain.run();
    if (!tryRegister(session)) {
      return false;
    }

    if (startAgainFailure != null) {
      throw startAgainFailure;
    }

    return true;
  }

  private boolean tryRegister(StreamSession session) {
    var id = session.getSessionId();
    return withSessionLock(
        id,
        () -> {
          if (awaitingCleanup.contains(id) || registry.findById(id).isPresent()) {
            return false;
          }

          registry.save(session);
          return true;
        });
  }

  @Override
  public void destroySession(StreamSessionRegistration registration) {
    removeSession(registration);
  }

  /** Destroys the stream session and returns whether this call removed it. */
  boolean removeSession(StreamSessionRegistration registration) {
    var removed = registry.remove(registration).isPresent();
    destroyedIds.add(registration.streamSessionId());
    return removed;
  }

  @Override
  public boolean endSessionIfLastAccessedBefore(
      @NonNull StreamSessionRegistration registration,
      @NonNull Instant cutoff,
      @NonNull Consumer<StreamSession> closeOwningPlaybackSession) {
    var removed = removeAndReserve(registration, cutoff);
    removed.ifPresent(session -> cleanUpAfter(closeOwningPlaybackSession, session));
    return removed.isPresent();
  }

  // One step against a start of the same stream ID, as in the streaming service.
  private Optional<StreamSession> removeAndReserve(
      StreamSessionRegistration registration, Instant cutoff) {
    var id = registration.streamSessionId();
    return withSessionLock(
        id,
        () -> {
          var removed = registry.removeIfLastAccessedBefore(registration, cutoff);
          removed.ifPresent(_ -> awaitingCleanup.add(id));
          return removed;
        });
  }

  private void cleanUpAfter(
      Consumer<StreamSession> closeOwningPlaybackSession, StreamSession removed) {
    try {
      closeOwningPlaybackSession.accept(removed);
    } finally {
      destroyedIds.add(removed.getSessionId());
      awaitingCleanup.remove(removed.getSessionId());
    }
  }

  private <T> T withSessionLock(UUID id, Supplier<T> action) {
    var mutex = sessionMutex.getMutex(id);
    mutex.lock();
    try {
      return action.get();
    } finally {
      mutex.unlock();
    }
  }

  @Override
  public boolean evictSessionIfLastAccessedBefore(
      @NonNull StreamSessionRegistration registration,
      @NonNull Instant cutoff,
      @NonNull Consumer<StreamSession> closeOwningPlaybackSession) {
    return endSessionIfLastAccessedBefore(registration, cutoff, closeOwningPlaybackSession);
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
