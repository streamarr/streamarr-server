package com.streamarr.server.fakes;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackRequest;
import com.streamarr.server.services.streaming.PlaybackSessionClose;
import com.streamarr.server.services.streaming.StreamSessionAccess;
import com.streamarr.server.services.streaming.StreamingService;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import lombok.NonNull;

public final class FakeStreamingService implements StreamingService {

  private final FakeRuntimeStreamSessionRegistry registry;
  private final List<UUID> endedIds = new CopyOnWriteArrayList<>();
  private final Map<UUID, RuntimeException> accessFailures = new ConcurrentHashMap<>();
  private RuntimeException startAgainFailure;
  private Runnable whileStartingAgain = () -> {};
  private Runnable beforeNextAccess = () -> {};

  public FakeStreamingService() {
    this(new FakeRuntimeStreamSessionRegistry());
  }

  public FakeStreamingService(FakeRuntimeStreamSessionRegistry registry) {
    this.registry = registry;
  }

  /** Fails when a start of the same stream session is still registered. */
  public void addSession(StreamSession session) {
    if (!registry.register(session)) {
      throw new IllegalStateException(
          "Stream session " + session.getStreamSessionId() + " is still registered");
    }
  }

  public void setSession(StreamSession session) {
    addSession(session);
  }

  public void failAccess(UUID sessionId, RuntimeException failure) {
    accessFailures.put(sessionId, failure);
  }

  /** Every later start of a stream session again registers it, then throws {@code failure}. */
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

  public List<UUID> getEndedIds() {
    return List.copyOf(endedIds);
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
    if (!registry.register(session)) {
      return false;
    }

    if (startAgainFailure != null) {
      throw startAgainFailure;
    }

    return true;
  }

  @Override
  public void endStreamSessions(Collection<StreamSessionRegistration> registrations) {
    registrations.forEach(this::removeSession);
  }

  /** Ends the stream session and returns whether this call removed it. */
  boolean removeSession(StreamSessionRegistration registration) {
    var removed = registry.remove(registration).isPresent();
    endedIds.add(registration.streamSessionId());
    return removed;
  }

  @Override
  public boolean endSessionIfLastAccessedBefore(
      @NonNull StreamSessionRegistration registration,
      @NonNull Instant cutoff,
      @NonNull PlaybackSessionClose close) {
    var removed =
        close.inOneStepWith(() -> registry.removeIfLastAccessedBefore(registration, cutoff));
    removed.ifPresent(session -> cleanUpAfter(close, session));
    return removed.isPresent();
  }

  private void cleanUpAfter(PlaybackSessionClose close, StreamSession removed) {
    try {
      close.afterTheRemovalOf(removed);
    } finally {
      endStreamSessions(close.othersToEnd());
      endedIds.add(removed.getStreamSessionId());
    }
  }

  @Override
  public boolean evictSessionIfLastAccessedBefore(
      @NonNull StreamSessionRegistration registration,
      @NonNull Instant cutoff,
      @NonNull PlaybackSessionClose close) {
    return endSessionIfLastAccessedBefore(registration, cutoff, close);
  }

  @Override
  public boolean hasConnectedWorker() {
    return true;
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
