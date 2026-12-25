package com.streamarr.server.fakes;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecision;

import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackRequest;
import com.streamarr.server.services.streaming.PlaybackSessionClose;
import com.streamarr.server.services.streaming.StreamSessionAccess;
import com.streamarr.server.services.streaming.StreamingService;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

public final class FakeCreatingStreamingService implements StreamingService {
  private final FakeRuntimeStreamSessionRegistry registry;
  private final FakeStreamingService streams;
  private Runnable beforeNextEnd = () -> {};
  private Runnable whileNextSessionStarts = () -> {};
  private Runnable afterNextSnapshot = () -> {};
  private Runnable duringNextCopiedAudioEnd = () -> {};
  private BiFunction<
          CreateStreamSessionCommand,
          StreamSession.StreamSessionBuilder,
          StreamSession.StreamSessionBuilder>
      sessionShape = (_, session) -> session;
  private final Set<UUID> failingEnds = ConcurrentHashMap.newKeySet();
  private final Map<StreamSessionRegistration, String> playedVariants = new ConcurrentHashMap<>();
  private Optional<CreateStreamSessionRejection> nextRejection = Optional.empty();
  private int transcodeSlots = Integer.MAX_VALUE;

  public FakeCreatingStreamingService() {
    this(new FakeRuntimeStreamSessionRegistry());
  }

  public FakeCreatingStreamingService(FakeRuntimeStreamSessionRegistry registry) {
    this.registry = registry;
    streams = new FakeStreamingService(registry);
  }

  public void beforeNextEnd(Runnable callback) {
    beforeNextEnd = callback;
  }

  public void afterNextSnapshot(Runnable callback) {
    afterNextSnapshot = callback;
  }

  /** Runs once while the next end of a copied audio track is read, which asks the workers. */
  public void duringNextCopiedAudioEnd(Runnable callback) {
    duringNextCopiedAudioEnd = callback;
  }

  /**
   * Runs once while the next created stream session starts, after it is registered, as worker
   * events can. A callback that throws fails the start, which removes the stream session.
   */
  public void whileNextSessionStarts(Runnable callback) {
    whileNextSessionStarts = callback;
  }

  /** Every later start of a stream session again runs {@code action} before it registers. */
  public void whileStartingAgain(Runnable action) {
    streams.whileStartingAgain(action);
  }

  /** The stream session leaves, then its cleanup throws, as in the streaming service. */
  public void failNextEnd(UUID sessionId) {
    failingEnds.add(sessionId);
  }

  /** Changes every stream session that this service creates from now on. */
  public void shapeSessions(UnaryOperator<StreamSession.StreamSessionBuilder> shape) {
    sessionShape = (_, session) -> shape.apply(session);
  }

  /** Changes every stream session that this service creates from now on, by its command. */
  public void shapeSessionsByCommand(
      BiFunction<
              CreateStreamSessionCommand,
              StreamSession.StreamSessionBuilder,
              StreamSession.StreamSessionBuilder>
          shape) {
    sessionShape = shape;
  }

  /** Refuses the next stream session, after its shape ran, and creates the ones after it. */
  public void rejectNextCreation(CreateStreamSessionRejection rejection) {
    nextRejection = Optional.of(rejection);
  }

  /**
   * Refuses a stream session that encodes while this many encode already, as a worker with that
   * many transcode slots does. A copy and a direct play hold no slot.
   */
  public void limitEncodingStreamSessionsTo(int slots) {
    transcodeSlots = slots;
  }

  /** The player plays this variant until the stream session ends. */
  public void playVariant(StreamSession session, String variantLabel) {
    playedVariants.put(session.getRegistration(), variantLabel);
  }

  @Override
  public Optional<String> playedVariantOf(StreamSessionRegistration registration) {
    return findSession(registration).map(_ -> playedVariants.get(registration));
  }

  public void addSession(StreamSession session) {
    streams.addSession(session);
  }

  @Override
  public Outcome<StreamSession, CreateStreamSessionRejection> createSession(
      CreateStreamSessionCommand command) {
    var rejection = nextRejection;
    nextRejection = Optional.empty();
    var whileItStarts = whileNextSessionStarts;
    whileNextSessionStarts = () -> {};
    var session =
        sessionShape
            .apply(
                command,
                defaultSessionBuilder()
                    .registration(command.registration())
                    .playbackSessionId(command.playbackSessionId())
                    .mediaFileId(command.mediaFileId())
                    .authority(command.identity().playbackAuthority())
                    .options(command.options())
                    .transcodeDecision(
                        command.videoFormatConstraint() == VideoFormatConstraint.ENCODE_ONLY
                            ? fullTranscodeDecision("h264")
                            : remuxDecision()))
            .build();
    if (rejection.isPresent()) {
      return Outcome.rejected(rejection.get());
    }

    if (encodes(session) && encodingStreamSessions() >= transcodeSlots) {
      return Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable());
    }

    streams.addSession(session);
    try {
      whileItStarts.run();
    } catch (RuntimeException startupFailure) {
      registry.remove(session.getRegistration());
      throw startupFailure;
    }

    return Outcome.accepted(session);
  }

  private long encodingStreamSessions() {
    return streams.getAllSessions().stream().filter(FakeCreatingStreamingService::encodes).count();
  }

  private static boolean encodes(StreamSession session) {
    return session.getDelivery() == StreamDelivery.HLS
        && !session.getTranscodeDecision().transcodeMode().copiesVideo();
  }

  @Override
  public Optional<Duration> copiedAudioEnd(
      CreateStreamSessionCommand command,
      MediaProbe source,
      Optional<StreamInfo> selectedSubtitle) {
    var callback = duringNextCopiedAudioEnd;
    duringNextCopiedAudioEnd = () -> {};
    callback.run();
    return streams.copiedAudioEnd(command, source, selectedSubtitle);
  }

  @Override
  public StreamSessionAccess accessSession(PlaybackRequest request) {
    return streams.accessSession(request);
  }

  @Override
  public boolean startAgain(StreamSession session) {
    return streams.startAgain(session);
  }

  @Override
  public void endStreamSessions(Collection<StreamSessionRegistration> registrations) {
    // The real service ends nothing then.
    if (registrations.isEmpty()) {
      return;
    }

    runBeforeNextEnd();
    failCleanupsAsked(registrations.stream().filter(streams::removeSession).toList());
  }

  // As in the streaming service, the first failure leaves with the others suppressed.
  private void failCleanupsAsked(List<StreamSessionRegistration> ended) {
    var failures =
        ended.stream()
            .map(StreamSessionRegistration::streamSessionId)
            .filter(failingEnds::remove)
            .map(_ -> new IllegalStateException("Child cleanup failed"))
            .toList();
    if (failures.isEmpty()) {
      return;
    }

    var first = failures.getFirst();
    failures.stream().skip(1).forEach(first::addSuppressed);
    throw first;
  }

  private void runBeforeNextEnd() {
    var callback = beforeNextEnd;
    beforeNextEnd = () -> {};
    callback.run();
  }

  @Override
  public boolean endSessionIfLastAccessedBefore(
      @NonNull StreamSessionRegistration registration,
      @NonNull Instant cutoff,
      @NonNull PlaybackSessionClose close) {
    return streams.endSessionIfLastAccessedBefore(
        registration, cutoff, new CloseBeforeTheCleanup(close));
  }

  @RequiredArgsConstructor
  private final class CloseBeforeTheCleanup implements PlaybackSessionClose {

    private final PlaybackSessionClose close;

    @Override
    public Optional<StreamSession> inOneStepWith(Supplier<Optional<StreamSession>> removal) {
      return close.inOneStepWith(removal);
    }

    @Override
    public Set<StreamSessionRegistration> othersToEnd() {
      return close.othersToEnd();
    }

    @Override
    public void afterTheRemovalOf(StreamSession removed) {
      try {
        close.afterTheRemovalOf(removed);
      } finally {
        runBeforeNextEnd();
        failCleanupsAsked(
            Stream.concat(Stream.of(removed.getRegistration()), othersToEnd().stream()).toList());
      }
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
    var snapshot = List.copyOf(streams.getAllSessions());
    var callback = afterNextSnapshot;
    afterNextSnapshot = () -> {};
    callback.run();
    return snapshot;
  }

  @Override
  public int getActiveSessionCount() {
    return streams.getActiveSessionCount();
  }
}
