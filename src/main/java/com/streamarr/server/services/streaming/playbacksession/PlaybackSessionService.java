package com.streamarr.server.services.streaming.playbacksession;

import com.google.common.base.Throwables;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.PlaybackSessionClosedException;
import com.streamarr.server.exceptions.StreamSessionStartsLaterException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.events.watchprogress.StreamSessionTimelineReportedEvent;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackAuthorityGate;
import com.streamarr.server.services.streaming.PlaybackSessionClose;
import com.streamarr.server.services.streaming.StartPlaybackSessionRejection;
import com.streamarr.server.services.streaming.StreamUrlLimit;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.events.CopiedStreamsWithoutSamplesEvent;
import com.streamarr.server.services.streaming.events.CopiedVariantRanShortEvent;
import com.streamarr.server.services.streaming.events.DolbyVisionConversionFailedEvent;
import com.streamarr.server.services.streaming.events.FetchedAudioTrackChangedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.ProducedRangeMayHaveMovedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantChangedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantWithoutAWorkerEvent;
import com.streamarr.server.services.streaming.events.ShortCopyEndedNormallyEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VariantRecoveryExhaustedEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;

@Slf4j
public class PlaybackSessionService implements AutoCloseable {
  private static final Duration CLOSE_BOUND = Duration.ofSeconds(1);
  private final StreamingService streamingService;
  private final StreamUrlLimit streamUrlLimit;
  private final PlaybackAuthorityGate authorityGate;
  private final Executor executor;
  private final Optional<ExecutorService> ownedExecutor;
  private final FormatRecoveryPolicy recoveryPolicy;
  private final Clock clock;
  private final ApplicationEventPublisher eventPublisher;
  private final ConcurrentHashMap<UUID, PlaybackSession> sessions = new ConcurrentHashMap<>();
  private final StreamSessionOwners streamOwners = new StreamSessionOwners();
  private volatile boolean closed;

  @Builder
  PlaybackSessionService(
      @NonNull StreamingService streamingService,
      StreamUrlLimit streamUrlLimit,
      @NonNull PlaybackAuthorityGate authorityGate,
      Executor executor,
      int maximumFormatAttempts,
      Clock clock,
      @NonNull ApplicationEventPublisher eventPublisher) {
    this.eventPublisher = eventPublisher;
    this.recoveryPolicy = new FormatRecoveryPolicy(maximumFormatAttempts);
    this.streamingService = streamingService;
    // Without a limit, the server accepts every stream URL.
    this.streamUrlLimit = streamUrlLimit == null ? _ -> true : streamUrlLimit;
    this.authorityGate = authorityGate;
    this.clock = clock == null ? Clock.systemUTC() : clock;
    if (executor == null) {
      var owned = Executors.newVirtualThreadPerTaskExecutor();
      this.executor = owned;
      this.ownedExecutor = Optional.of(owned);
      return;
    }

    this.executor = executor;
    this.ownedExecutor = Optional.empty();
  }

  /**
   * Starts a playback session and its first format attempt. A capability declaration that the API
   * boundary refuses starts nothing and returns every reason together, and a named subtitle track
   * that is neither an image track nor extracted ends the first stream session.
   */
  public Outcome<PlaybackSessionSnapshot, StartPlaybackSessionRejection> start(
      @NonNull StartPlaybackSessionCommand command) {
    if (command.identity().profileId() == null) {
      throw new AuthenticationRequiredException();
    }

    authorityGate.requireAllowed(command.identity(), command.identity().playbackAuthority());
    var declarationRejections =
        CapabilityDeclarationRules.rejectionsOf(command.capabilityDeclaration());
    if (!declarationRejections.isEmpty()) {
      return Outcome.rejected(List.<StartPlaybackSessionRejection>copyOf(declarationRejections));
    }

    var first =
        FormatAttemptPlanner.planTheFirstFormatAttempt(
            newRegistration(), requestedQuality(command));
    var registered = register(command, first);
    if (registered.isEmpty()) {
      return Outcome.rejected(new StartPlaybackSessionRejection.PlaybackSessionIdInUse());
    }

    var outcome = startTheFirstFormatAttempt(registered.get(), first, command);
    // A shutdown that began meanwhile ends whatever the start came to.
    if (closed) {
      throw new PlaybackSessionClosedException();
    }

    return outcome;
  }

  private Outcome<PlaybackSessionSnapshot, StartPlaybackSessionRejection>
      startTheFirstFormatAttempt(
          PlaybackSession playback,
          PlannedStreamSession first,
          StartPlaybackSessionCommand command) {
    try {
      var outcome = createStreamSession(playback.commandFor(first));
      return switch (outcome) {
        case Outcome.Accepted(var session) when !holdsTheNamedSubtitleTrack(command, session) -> {
          streamingService.endStreamSession(session.getRegistration());
          discard(playback);
          yield Outcome.rejected(new StartPlaybackSessionRejection.SubtitleTrackNotExtracted());
        }
        case Outcome.Accepted(var session) -> {
          carryOut(playback, started(playback, session));
          yield Outcome.accepted(
              playback.snapshot().orElseThrow(PlaybackSessionClosedException::new));
        }
        case Outcome.Rejected(var rejections) -> {
          discard(playback);
          yield Outcome.rejected(List.<StartPlaybackSessionRejection>copyOf(rejections));
        }
      };
    } catch (RuntimeException failure) {
      // A close ends the stream session, which fails a start that waits for a worker.
      var closedMeanwhile = !playback.isOpen();
      discardAfterFailure(playback, failure);
      throw closed || closedMeanwhile ? new PlaybackSessionClosedException(failure) : failure;
    }
  }

  // Playback never adopts a stream session whose stream URLs the server would refuse, so a refused
  // switch or format attempt fails as when the streaming service refuses its stream session.
  private Outcome<StreamSession, CreateStreamSessionRejection> createStreamSession(
      CreateStreamSessionCommand command) {
    var outcome = streamingService.createSession(command);
    if (outcome instanceof Outcome.Accepted(var session) && !streamUrlLimit.admits(session)) {
      streamingService.endStreamSession(session.getRegistration());
      return Outcome.rejected(new CreateStreamSessionRejection.StreamUrlTooLong());
    }

    return outcome;
  }

  // As a switch does, a start names an image track, which the stream session burns in or the
  // client's layer draws, or a text track that the stream session serves.
  private static boolean holdsTheNamedSubtitleTrack(
      StartPlaybackSessionCommand command, StreamSession session) {
    if (command.subtitleTrackPosition().isEmpty()) {
      return true;
    }

    var position = command.subtitleTrackPosition().getAsInt();
    return session.getMediaProbe().burnedInSubtitleAt(position).isPresent()
        || session.servesSubtitleTrackAt(position);
  }

  // A missing quality is Auto.
  private static VideoQuality requestedQuality(StartPlaybackSessionCommand command) {
    return Optional.ofNullable(command.options().quality()).orElse(VideoQuality.AUTO);
  }

  // The client chooses the playback session ID (ADR 0119), so a start can name one already in use.
  private Optional<PlaybackSession> register(
      StartPlaybackSessionCommand command, PlannedStreamSession first) {
    var playback =
        PlaybackSession.builder()
            .command(command)
            .requestedChoice(requestedQuality(command))
            .viewerChoices(
                ViewerChoices.startingOn(startingChoiceOf(command), command.startPosition()))
            .first(first)
            .clock(clock)
            .recoveryPolicy(recoveryPolicy)
            .streamOwners(streamOwners)
            .build();
    return tryRegister(playback, PlaybackSessionClosedException::new);
  }

  // A shutdown marks the service as closed and then closes all that the map holds. The look after
  // the registration makes one of the two always see the other. The look before it only keeps a
  // late start out of the map and from waiting for a holder.
  private Optional<PlaybackSession> tryRegister(
      PlaybackSession playback, Supplier<RuntimeException> shutdownAnswer) {
    var registered = registerUnlessAnOpenOneHoldsItsId(playback);
    if (!closed) {
      return registered ? Optional.of(playback) : Optional.empty();
    }

    if (registered) {
      forgetQuietly(playback);
    }

    throw shutdownAnswer.get();
  }

  // Asks the holder without the lock of the new playback session, so no thread holds two of them.
  private boolean registerUnlessAnOpenOneHoldsItsId(PlaybackSession playback) {
    while (!closed) {
      var holder = playback.registerOrFindHolder(sessions);
      if (holder.isEmpty()) {
        return true;
      }

      if (holder.get().isOpen()) {
        return false;
      }

      remove(holder.get());
    }

    return false;
  }

  /**
   * Holds the playback session of a stream session that a stream request rebuilt, then starts that
   * stream session as its ready format attempt (ADR 0119). Starts nothing while this process holds
   * either, and throws {@link StreamSessionStartsLaterException} if a shutdown interrupts it.
   */
  public void startAgain(@NonNull StartPlaybackSessionAgainCommand command) {
    var registered = registerAgain(command);
    if (registered.isEmpty()) {
      return;
    }

    playAgain(registered.get(), command.streamSession());
    if (closed) {
      throw new StreamSessionStartsLaterException();
    }
  }

  private void playAgain(PlaybackSession playback, StreamSession session) {
    try {
      if (!streamingService.startAgain(session)) {
        forgetQuietly(playback);
        return;
      }
    } catch (RuntimeException failure) {
      discardAfterFailure(playback, failure);
      throw closed ? new StreamSessionStartsLaterException(failure) : failure;
    }

    carryOut(playback, playback.apply(new PlaybackSessionEvent.StartedAgain()));
  }

  // No subscriber saw this playback session start, so it leaves without a change. A close that
  // came first ends whatever it started, so only that close frees this ID.
  private void forgetQuietly(PlaybackSession playback) {
    if (playback.apply(new PlaybackSessionEvent.Closed()) instanceof NextStep.EndStreamSessions) {
      remove(playback);
    }
  }

  // Two stream sessions of one playback session can start again at once, and only one plays.
  private Optional<PlaybackSession> registerAgain(StartPlaybackSessionAgainCommand command) {
    var playback =
        PlaybackSession.startedAgainBuilder()
            .id(command.playbackSessionId())
            .identity(command.identity())
            .playing(command.streamSession())
            .signedChoice(command.signedChoice())
            .clock(clock)
            .recoveryPolicy(recoveryPolicy)
            .streamOwners(streamOwners)
            .build();
    return tryRegister(playback, StreamSessionStartsLaterException::new);
  }

  /**
   * Refuses a caller who may not play, as {@link #start} does. It reads no playback session, so its
   * answer says nothing about one.
   */
  public void requirePlaybackAuthority(@NonNull AuthenticatedIdentity identity) {
    authorityGate.requireAllowed(identity, identity.playbackAuthority());
  }

  /**
   * Whether this process holds the playback session and it is open, also after its playback failed.
   * No stream session of an open one starts again. A shutdown ends them all, so none counts then.
   */
  public boolean holds(@NonNull UUID playbackSessionId) {
    return !closed
        && Optional.ofNullable(sessions.get(playbackSessionId))
            .filter(PlaybackSession::isOpen)
            .isPresent();
  }

  public Optional<PlaybackSessionSnapshot> access(@NonNull PlaybackSessionRequest request) {
    return accessibleSession(request.playbackSessionId(), request.identity())
        .flatMap(PlaybackSession::snapshot);
  }

  /** Check permission again when the operation actually registers, even if playback just ended. */
  public boolean ownsOpenSession(@NonNull PlaybackSessionRequest request) {
    return readThenRequireLiveAuthority(
        request, owned -> owned.filter(PlaybackSession::isOpen).isPresent());
  }

  /** Recheck authority even when losing it already closed the playback session. */
  public Optional<PlaybackSessionSnapshot> observe(@NonNull PlaybackSessionRequest request) {
    return readThenRequireLiveAuthority(
        request, owned -> owned.flatMap(PlaybackSession::observedState));
  }

  // The token's Profile comes first, so its refusal says nothing about the session. The session is
  // read before live authority, the reverse of the order in which they change, so a closed answer
  // never rests on authority read before the close.
  private <T> T readThenRequireLiveAuthority(
      PlaybackSessionRequest request, Function<Optional<PlaybackSession>, T> read) {
    var identity = request.identity();
    var caller = identity.playbackAuthority();
    var answer = read.apply(ownedSession(request.playbackSessionId(), identity));
    authorityGate.requireAllowed(identity, caller);
    return answer;
  }

  /**
   * A change that the server instance holding the playback session published, if the caller owns
   * it. Rechecks live authority even for a change that the caller does not own, as {@link #observe}
   * does.
   */
  public Optional<PlaybackSessionChange> observePublished(
      @NonNull PlaybackSessionRequest request, @NonNull PlaybackSessionChange change) {
    requirePlaybackAuthority(request.identity());
    if (!request.identity().playbackAuthority().equals(change.owner())) {
      return Optional.empty();
    }

    return Optional.of(change);
  }

  public Optional<PlaybackSessionSnapshot> reportFormatFailure(
      @NonNull ReportPlaybackFormatFailureCommand command) {
    return accessibleSession(command.playbackSessionId(), command.identity())
        // Without the declaration, no format attempt follows, so the client starts a new playback
        // session (ADR 0119).
        .filter(playback -> !playback.startedAgain())
        .flatMap(playback -> {
          carryOut(
              playback,
              playback.apply(
                  new PlaybackSessionEvent.FormatErrorReported(
                      command.streamSessionId(),
                      playedVariantIn(playback, command.streamSessionId()),
                      command.reason(),
                      newRegistration())));
          return playback.snapshot();
        });
  }

  // The report names no variant, so the server attributes it to the one that the player plays.
  private Optional<String> playedVariantIn(PlaybackSession playback, UUID streamSessionId) {
    return playback.registrationOf(streamSessionId).flatMap(streamingService::playedVariantOf);
  }

  // A rendition switch leaves the playlist's default track in the probe. A later subtitle
  // extraction follows the viewer's choice while this same stream session plays.
  public MediaProbe probeForSubtitlePreference(StreamSession session) {
    var source = session.getMediaProbe();
    var chosen =
        streamOwners
            .ownerOf(session.getRegistration())
            .map(owner -> owner.chosenAudioFor(session))
            .orElseGet(OptionalInt::empty);
    return chosen.isPresent() ? source.withSessionAudioTrackAt(chosen.getAsInt()) : source;
  }

  /**
   * Stores the viewer's audio track and replaces a stream session that cannot play it at the
   * viewer's position, spending no format attempt (ADR 0043): direct play (ADR 0045), HLS without
   * the track as a rendition, or HLS whose forced image track changes with the audio (ADR 0097).
   */
  public Outcome<PlaybackSessionSnapshot, AudioTrackSwitchRejection> switchAudioTrack(
      @NonNull SwitchPlaybackAudioTrackCommand command) {
    if (command.position().isNegative()) {
      return Outcome.rejected(
          new AudioTrackSwitchRejection.StreamSessionRefused(
              new CreateStreamSessionRejection.StartPositionOutOfRange()));
    }

    var accessible = accessibleSession(command.playbackSessionId(), command.identity());
    if (accessible.isEmpty()) {
      return Outcome.rejected(new AudioTrackSwitchRejection.PlaybackSessionClosed());
    }

    var playback = accessible.get();
    var request =
        TrackSwitchRequest.Audio.builder()
            .id(TrackSwitchId.random())
            .streamSessionId(command.streamSessionId())
            .selection(command.selection())
            .position(command.position())
            .lookedUp(List.of())
            .next(newRegistration())
            .build();
    return answerTo(playback, request)
        .fold(
            Outcome::accepted,
            failures -> Outcome.rejected(audioTrackRejectionOf(failures.getFirst())));
  }

  private static AudioTrackSwitchRejection audioTrackRejectionOf(TrackSwitchError failure) {
    return switch (failure) {
      case TrackSwitchError.PlaybackSessionClosed() ->
          new AudioTrackSwitchRejection.PlaybackSessionClosed();
      case TrackSwitchError.StreamSessionReplaced(var playing) ->
          new AudioTrackSwitchRejection.StreamSessionReplaced(playing);
      case TrackSwitchError.AudioTrackNotInFile() ->
          new AudioTrackSwitchRejection.AudioTrackNotInFile();
      case TrackSwitchError.AudioRenditionNotFound() ->
          new AudioTrackSwitchRejection.AudioRenditionNotFound();
      case TrackSwitchError.StreamSessionFailed(), TrackSwitchError.TrackNotServed() ->
          new AudioTrackSwitchRejection.StreamSessionFailed();
      case TrackSwitchError.AudioTrackEnded() -> new AudioTrackSwitchRejection.AudioTrackEnded();
      case TrackSwitchError.StreamSessionRefused(var rejection) ->
          new AudioTrackSwitchRejection.StreamSessionRefused(rejection);
      case TrackSwitchError.PlaybackSessionFailed(var reason) ->
          new AudioTrackSwitchRejection.PlaybackSessionFailed(reason);
    };
  }

  /**
   * Replaces a stream session that does not play the chosen track with one at the viewer's
   * position, spending no format attempt (ADR 0043). One that plays it already plays on, and the
   * choice holds for later format attempts.
   */
  Outcome<PlaybackSessionSnapshot, SubtitleTrackSwitchRejection> switchSubtitleTrack(
      @NonNull SwitchPlaybackSubtitleTrackCommand command) {
    var accessible = accessibleSession(command.playbackSessionId(), command.identity());
    if (accessible.isEmpty()) {
      return Outcome.rejected(new SubtitleTrackSwitchRejection.PlaybackSessionClosed());
    }

    var playback = accessible.get();
    var request =
        TrackSwitchRequest.Subtitle.builder()
            .id(TrackSwitchId.random())
            .streamSessionId(command.streamSessionId())
            .track(new ChosenTrack.Subtitle(choiceOf(command), command.position()))
            .next(newRegistration())
            .build();
    return answerTo(playback, request)
        .fold(
            Outcome::accepted,
            failures -> Outcome.rejected(subtitleTrackRejectionOf(failures.getFirst())));
  }

  private static SubtitleTrackSwitchRejection subtitleTrackRejectionOf(TrackSwitchError failure) {
    return switch (failure) {
      case TrackSwitchError.PlaybackSessionClosed() ->
          new SubtitleTrackSwitchRejection.PlaybackSessionClosed();
      case TrackSwitchError.StreamSessionReplaced(var playing) ->
          new SubtitleTrackSwitchRejection.StreamSessionReplaced(playing);
      case TrackSwitchError.StreamSessionFailed(),
          TrackSwitchError.AudioTrackEnded(),
          TrackSwitchError.AudioTrackNotInFile(),
          TrackSwitchError.AudioRenditionNotFound() ->
          new SubtitleTrackSwitchRejection.StreamSessionFailed();
      case TrackSwitchError.TrackNotServed() ->
          new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted();
      case TrackSwitchError.StreamSessionRefused(var rejection) ->
          new SubtitleTrackSwitchRejection.StreamSessionRefused(rejection);
      case TrackSwitchError.PlaybackSessionFailed(var reason) ->
          new SubtitleTrackSwitchRejection.PlaybackSessionFailed(reason);
    };
  }

  // The state keeps the switch until its call returns or throws, so the answer finds it.
  private Outcome<PlaybackSessionSnapshot, TrackSwitchError> answerTo(
      PlaybackSession playback, TrackSwitchRequest request) {
    try {
      carryOut(playback, request(playback, request));
      return playback.takeAnswerTo(request.id());
    } finally {
      playback.apply(new PlaybackSessionEvent.TrackSwitchAnswered(request.id()));
    }
  }

  private NextStep request(PlaybackSession playback, TrackSwitchRequest request) {
    var lowerVariantRuns =
        playback
            .registrationOf(request.streamSessionId())
            .filter(streamingService::runsALowerVariant)
            .isPresent();
    return playback.request(request, lowerVariantRuns);
  }

  private static SubtitleTrackChoice choiceOf(SwitchPlaybackSubtitleTrackCommand command) {
    if (command.subtitleTrackPosition().isEmpty()) {
      return new SubtitleTrackChoice.Off();
    }

    return new SubtitleTrackChoice.AtPosition(command.subtitleTrackPosition().getAsInt());
  }

  private static SubtitleTrackChoice startingChoiceOf(StartPlaybackSessionCommand command) {
    if (command.subtitleTrackPosition().isEmpty()) {
      return new SubtitleTrackChoice.LanguagePreferences();
    }

    return new SubtitleTrackChoice.AtPosition(command.subtitleTrackPosition().getAsInt());
  }

  private void startBeside(PlaybackSession playback, StreamSessionRegistration registration) {
    playback
        .commandFor(registration)
        .ifPresent(
            command -> carryOut(playback, createStreamSessionForTrackSwitch(playback, command)));
  }

  // A transcode that cannot start fails the switch alone, so the switch's answer names it. No call
  // reads the answer of a switch whose start threw anything else.
  private NextStep createStreamSessionForTrackSwitch(
      PlaybackSession playback, CreateStreamSessionCommand command) {
    try {
      return createStreamSessionFor(playback, command);
    } catch (TranscodeException failure) {
      log.warn(
          "The stream session of a track switch failed to start for playback session {}",
          playback.id(),
          failure);
      return playback.apply(
          notStarted(command.registration(), new PlaybackSessionEvent.NotStarted.FailedToStart()));
    } catch (RuntimeException failure) {
      var ended =
          notStarted(command.registration(), new PlaybackSessionEvent.NotStarted.ServerFailed());
      cleaningUpAfter(failure, () -> carryOut(playback, playback.apply(ended)));
      throw failure;
    }
  }

  public void close(@NonNull PlaybackSessionRequest request) {
    accessibleSession(request.playbackSessionId(), request.identity()).ifPresent(this::discard);
  }

  private Optional<PlaybackSession> accessibleSession(
      UUID playbackSessionId, AuthenticatedIdentity identity) {
    // A closed one answers as if it were gone, without a live check.
    var owned = ownedSession(playbackSessionId, identity).filter(PlaybackSession::isOpen);
    owned.ifPresent(playback ->
        authorityGate.requireAllowed(identity, playback.identity().playbackAuthority()));
    return owned;
  }

  private Optional<PlaybackSession> ownedSession(
      UUID playbackSessionId, AuthenticatedIdentity identity) {
    var playback = sessions.get(playbackSessionId);
    if (playback == null) {
      return Optional.empty();
    }

    if (identity.profileId() == null) {
      throw new AuthenticationRequiredException();
    }

    var owner = playback.identity().playbackAuthority();
    if (!identity.playbackAuthority().equals(owner)) {
      return Optional.empty();
    }

    return Optional.of(playback);
  }

  /**
   * Rolls back the unpublished start whose format attempt {@code started} the caller received,
   * including any format attempt reserved since. A playback session that started again stays open.
   */
  public void rollbackUnpublishedStart(
      @NonNull UUID playbackSessionId, @NonNull StreamSessionRegistration started) {
    var playback = sessions.get(playbackSessionId);
    if (playback == null) {
      return;
    }

    endClosed(playback, playback.closeIfItStarted(started));
  }

  @Override
  public void close() {
    try {
      closeAll();
    } finally {
      ownedExecutor.ifPresent(PlaybackSessionService::stopFormatAttemptStarts);
    }
  }

  // A start waits for its probe and its worker, so close interrupts the starts instead of waiting
  // for them. A start that ignores its interrupt stops holding the close after the bound.
  private static void stopFormatAttemptStarts(ExecutorService starts) {
    starts.shutdownNow();
    try {
      if (!starts.awaitTermination(CLOSE_BOUND.toMillis(), TimeUnit.MILLISECONDS)) {
        log.warn("A format attempt start still ran {} after its interrupt", CLOSE_BOUND);
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  /** Closes the playback session that plays {@code ending} in the step that removes it. */
  public PlaybackSessionClose closeOf(@NonNull StreamSessionRegistration ending) {
    return streamOwners
        .ownerOf(ending)
        .<PlaybackSessionClose>map(playback -> new CloseWithItsStreamSession(ending, playback))
        .orElse(_ -> {});
  }

  @RequiredArgsConstructor
  private final class CloseWithItsStreamSession implements PlaybackSessionClose {

    private final StreamSessionRegistration ending;
    private final PlaybackSession playback;
    private Set<StreamSessionRegistration> streamsToEnd = Set.of();

    @Override
    public Optional<StreamSession> inOneStepWith(Supplier<Optional<StreamSession>> removal) {
      var outcome = playback.closeInOneStepWith(ending, removal);
      streamsToEnd = streamsToEndOf(outcome.nextStep());
      return outcome.removed();
    }

    @Override
    public Set<StreamSessionRegistration> othersToEnd() {
      return streamsToEnd.stream()
          .filter(registration -> !registration.equals(ending))
          .collect(Collectors.toUnmodifiableSet());
    }

    // A failure here must not stop the cleanup of the stream sessions.
    @Override
    public void afterTheRemovalOf(StreamSession removed) {
      if (streamsToEnd.isEmpty()) {
        return;
      }

      try {
        remove(playback);
        announceTheEndOf(playback);
      } catch (RuntimeException failure) {
        log.warn(
            "Failed to close logical playback for expired stream {}",
            removed.getStreamSessionId(),
            failure);
      }
    }
  }

  public void closeMediaFiles(@NonNull Set<UUID> mediaFileIds) {
    discardEach(playback -> playback.closeIfItPlaysOneOf(mediaFileIds));
  }

  public void reapExpired(@NonNull Instant now, @NonNull Duration retention) {
    attemptEach(
        List.copyOf(sessions.values()),
        playback -> endClosed(playback, playback.closeIfInactive(now, retention)));
  }

  void closeAll() {
    closed = true;
    discardEach(playback -> playback.apply(new PlaybackSessionEvent.Closed()));
  }

  @EventListener
  public void onVideoCopyOutputMismatch(@NonNull VideoCopyOutputMismatchEvent event) {
    handleJobFailure(
        event.variantLabel(),
        new StreamSessionFailure.CopyFailed(
            event.registration(), new PlaybackSessionFailure.OutputMismatch()));
  }

  @EventListener
  public void onShortCopyEndedNormally(@NonNull ShortCopyEndedNormallyEvent event) {
    applyToOwnerOf(
        event.registration(),
        new PlaybackSessionEvent.ShortCopyEndedNormally(event.registration()));
  }

  /** A copy that ran short while a source stream still has media fails as a copy does. */
  @EventListener
  public void onCopiedVariantRanShort(@NonNull CopiedVariantRanShortEvent event) {
    handleJobFailure(
        event.variantLabel(),
        new StreamSessionFailure.CopyFailed(
            event.registration(), new PlaybackSessionFailure.OutputMismatch()));
  }

  /**
   * A copied stream without samples fails every replacement attempt the same way, so the named
   * streams end early in the next format attempt's decision (ADR 0094).
   */
  @EventListener
  public void onCopiedStreamsWithoutSamples(@NonNull CopiedStreamsWithoutSamplesEvent event) {
    handleJobFailure(
        event.variantLabel(),
        new StreamSessionFailure.CopiedStreamsWithoutSamples(
            event.registration(),
            event.streamIndexes(),
            event.namesCopiedVideoOrMultiplexedTrack()));
  }

  /**
   * A Dolby Vision copy whose conversion the worker cannot finish falls back to the copy with Dolby
   * Vision stripped, as one that the client rejects does (streamarr/streamarr-server#651, ADR
   * 0052).
   */
  @EventListener
  public void onDolbyVisionConversionFailed(@NonNull DolbyVisionConversionFailedEvent event) {
    handleJobFailure(
        event.variantLabel(),
        new StreamSessionFailure.CopyFailed(
            event.registration(), new PlaybackSessionFailure.DolbyVisionConversionFailed()));
  }

  /**
   * Fails the playback session, as another format attempt would fail the same way. A copy can
   * follow a lower variant (ADR 0086) or an encode that replaced it (ADR 0104), and the plain grid
   * follows a segment over the cap on the segment list (ADR 0037).
   */
  @EventListener
  public void onTerminalTranscodeFailure(@NonNull TerminalTranscodeFailureEvent event) {
    handleJobFailure(event.variantLabel(), failureOf(event));
  }

  private static StreamSessionFailure failureOf(TerminalTranscodeFailureEvent event) {
    var failedRegistration = event.registration();
    return switch (event.failure()) {
      case OUTPUT_MISMATCH ->
          new StreamSessionFailure.TranscodeFailedTerminally(
              failedRegistration, new PlaybackSessionFailure.OutputMismatch());
      case INVALID_SPECIFICATION ->
          new StreamSessionFailure.TranscodeFailedTerminally(
              failedRegistration, new PlaybackSessionFailure.InvalidSpecification());
      case DOLBY_VISION_CONVERSION_FAILED ->
          new StreamSessionFailure.TranscodeFailedTerminally(
              failedRegistration, new PlaybackSessionFailure.DolbyVisionConversionFailed());
      case SEGMENT_CAP_EXCEEDED, COPIED_STREAMS_WITHOUT_SAMPLES ->
          new StreamSessionFailure.CopyFailed(
              failedRegistration, new PlaybackSessionFailure.OutputMismatch());
      case FIRST_SEGMENT_OPENED_LATE ->
          new StreamSessionFailure.TranscodeFailedTerminally(
              failedRegistration, new PlaybackSessionFailure.FirstSegmentOpenedLate());
    };
  }

  private void handleJobFailure(String failedVariant, StreamSessionFailure failure) {
    var failedRegistration = failure.registration();
    var owner = streamOwners.ownerOfAFailedStreamSession(failedRegistration);
    if (owner.isEmpty()) {
      return;
    }

    var playback = owner.get();
    try {
      if (allowsRecovery(playback)) {
        var failed = streamingService.findSession(failedRegistration);
        var reported =
            ReportedStreamSession.builder()
                .failedVariant(failedVariant)
                .streamSession(failed.map(StreamSession::facts))
                .endedNormally(failed.flatMap(StreamSession::getNormalEnd).isPresent())
                .build();
        carryOut(
            playback,
            playback.apply(
                new PlaybackSessionEvent.WorkerReportedFailure(
                    failure, reported, newRegistration())));
      }
    } catch (RuntimeException exception) {
      discardAfterFailure(playback, exception);
      log.warn("Playback recovery failed for session {}", playback.id(), exception);
    }
  }

  /**
   * Continues the requested variant's encode in its range on the same family's software encoder, in
   * a format attempt that spends no budget. The client reopens it at the same position. A PQ, HLG
   * or 10-bit SDR encode fails when its continuation is refused or fails to start (ADR 0100).
   */
  @EventListener
  public void onRequestedVariantHardwareEncoderFailed(
      @NonNull RequestedVariantHardwareEncoderFailedEvent event) {
    handleJobFailure(
        event.variantLabel(),
        new StreamSessionFailure.RequestedVariantHardwareEncoderFailed(event.registration()));
  }

  /**
   * Plays the copy alone, or another encode when the upload budget holds no copy, after a lower
   * variant failed on every worker that can run it (ADR 0086). The exhausted recovery of any other
   * variant changes nothing.
   */
  @EventListener
  public void onVariantRecoveryExhausted(@NonNull VariantRecoveryExhaustedEvent event) {
    var registration = event.registration();
    var label = event.variantLabel();
    streamingService
        .findSession(registration)
        .flatMap(session -> session.facts().lowerVariantEncodeOf(label))
        .map(encode -> new StreamSessionFailure.LowerVariantFailed(registration, encode))
        .ifPresent(failure -> handleJobFailure(label, failure));
  }

  /**
   * Plays the copy when no worker runs the encode that replaced it to meet the upload budget (ADR
   * 0104). Without a connected worker the copy could not start either, so a later request tries
   * again. The missing worker of any other variant changes nothing.
   */
  @EventListener
  public void onRequestedVariantWithoutAWorker(@NonNull RequestedVariantWithoutAWorkerEvent event) {
    var registration = event.registration();
    var replacedACopy =
        streamingService
            .findSession(registration)
            .flatMap(StreamSession::getUploadBudgetCause)
            .isPresent();
    if (replacedACopy && streamingService.hasConnectedWorker()) {
      handleJobFailure(
          event.variantLabel(), new StreamSessionFailure.NoWorkerRunsTheEncode(registration));
    }
  }

  private void retire(PlaybackSession playback, NextStep.Retirement retirement) {
    switch (retirement.place()) {
      case IN_THE_CALL -> replace(playback, retirement);
      case ON_THE_EXECUTOR -> replaceOnTheExecutor(playback, retirement);
    }
  }

  private void replaceOnTheExecutor(PlaybackSession playback, NextStep.Retirement retirement) {
    try {
      executor.execute(() -> replace(playback, retirement));
    } catch (RejectedExecutionException failure) {
      var step = endingTheSuccessorAfter(failure, playback, retirement);
      carryOutAfter(failure, playback, step);
      cleaningUpAfter(failure, () -> streamingService.endStreamSession(retirement.retired()));
      log.warn("Format attempt failed for playback session {}", playback.id(), failure);
    }
  }

  private void replace(PlaybackSession playback, NextStep.Retirement retirement) {
    try {
      if (!allowsRecovery(playback)) {
        return;
      }

      streamingService.endStreamSession(retirement.retired());
      retirement
          .successor()
          .flatMap(playback::commandFor)
          .ifPresent(command -> carryOut(playback, createStreamSessionFor(playback, command)));
    } catch (RuntimeException failure) {
      endAfter(failure, playback, retirement);
    }
  }

  // The answer of a switch names its failed start. What retires on the executor here is a failed
  // software encode, also when nothing succeeds it.
  private void endAfter(
      RuntimeException failure, PlaybackSession playback, NextStep.Retirement retirement) {
    var step = endingTheSuccessorAfter(failure, playback, retirement);
    var next = placeOfTheRetirementIn(step);
    if (next.filter(NextStep.Place.ON_THE_EXECUTOR::equals).isPresent()) {
      log.warn("A software encode failed to start for playback session {}", playback.id(), failure);
    }

    carryOutAfter(failure, playback, step);
    if (next.isEmpty()) {
      log.warn("Format attempt failed for playback session {}", playback.id(), failure);
    }
  }

  private static Optional<NextStep.Place> placeOfTheRetirementIn(NextStep nextStep) {
    return nextStep instanceof NextStep.EndStreamSessions step
        ? step.retirement().map(NextStep.Retirement::place)
        : Optional.empty();
  }

  // An end that fails joins the failure of the start in the log. A listener's failure leaves the
  // call, as after any other event.
  private void carryOutAfter(
      RuntimeException failure, PlaybackSession playback, NextStep nextStep) {
    carryOut(
        playback,
        nextStep,
        ended -> cleaningUpAfter(failure, () -> streamingService.endStreamSessions(ended)));
  }

  private NextStep endingTheSuccessorAfter(
      RuntimeException failure, PlaybackSession playback, NextStep.Retirement retirement) {
    var cause =
        failure instanceof TranscodeException
            ? new PlaybackSessionEvent.NotStarted.FailedToStart()
            : new PlaybackSessionEvent.NotStarted.ServerFailed();
    return retirement
        .successor()
        .map(successor -> playback.apply(notStarted(successor, cause)))
        .orElseGet(NextStep.DoNothing::new);
  }

  // Creates the stream session, and tells the playback session how that went.
  private NextStep createStreamSessionFor(
      PlaybackSession playback, CreateStreamSessionCommand command) {
    return switch (createStreamSession(command)) {
      case Outcome.Accepted(var session) -> started(playback, session);
      case Outcome.Rejected(var rejections) ->
          playback.apply(
              notStarted(
                  command.registration(),
                  new PlaybackSessionEvent.NotStarted.Refused(rejections.getFirst())));
    };
  }

  private NextStep started(PlaybackSession playback, StreamSession session) {
    var registration = session.getRegistration();
    return playback.started(session, () -> streamingService.findSession(registration).isPresent());
  }

  private static PlaybackSessionEvent notStarted(
      StreamSessionRegistration registration, PlaybackSessionEvent.NotStarted cause) {
    return new PlaybackSessionEvent.StreamSessionNotStarted(registration, cause, newRegistration());
  }

  private boolean allowsRecovery(PlaybackSession playback) {
    if (!playback.isOpen()) {
      return false;
    }

    try {
      return switch (authorityGate.decide(
          playback.identity(), playback.identity().playbackAuthority())) {
        case ALLOWED -> true;
        case DENIED, UNAVAILABLE -> {
          discard(playback);
          yield false;
        }
      };
    } catch (RuntimeException failure) {
      discardAfterFailure(playback, failure);
      throw failure;
    }
  }

  private void discard(PlaybackSession playback) {
    endClosed(playback, playback.apply(new PlaybackSessionEvent.Closed()));
  }

  private void discardAfterFailure(PlaybackSession playback, RuntimeException failure) {
    cleaningUpAfter(failure, () -> discard(playback));
  }

  // The caller hears of the failure that made the cleanup necessary, whatever the cleanup throws.
  private static void cleaningUpAfter(RuntimeException failure, Runnable cleanup) {
    try {
      cleanup.run();
    } catch (RuntimeException cleanupFailure) {
      suppress(failure, cleanupFailure);
    }
  }

  // All of them close before the first cleanup, so a slow one leaves no other open meanwhile.
  private void discardEach(Function<PlaybackSession, NextStep> close) {
    var nextSteps = new HashMap<PlaybackSession, NextStep>();
    sessions.values().forEach(playback -> nextSteps.put(playback, close.apply(playback)));
    attemptEach(nextSteps.entrySet(), closed -> endClosed(closed.getKey(), closed.getValue()));
  }

  // The cleanup of its stream sessions can hang, so its ID is free and its subscribers know before
  // that. The cleanup names the starts of this playback session, so it ends no restart.
  private void endClosed(PlaybackSession playback, NextStep nextStep) {
    var streamsToEnd = streamsToEndOf(nextStep);
    if (streamsToEnd.isEmpty()) {
      return;
    }

    attemptEach(
        List.<Runnable>of(
            () -> remove(playback),
            () -> announceTheEndOf(playback),
            () -> streamingService.endStreamSessions(streamsToEnd)),
        Runnable::run);
  }

  private void remove(PlaybackSession playback) {
    sessions.remove(playback.id(), playback);
  }

  private void announceTheEndOf(PlaybackSession playback) {
    changed(playback);
  }

  // Only the first close has something to end.
  private static Set<StreamSessionRegistration> streamsToEndOf(NextStep nextStep) {
    return nextStep instanceof NextStep.EndStreamSessions step ? step.registrations() : Set.of();
  }

  // Neither a failure nor an Error stops a later item, because nothing else would end it. The first
  // one leaves with the others suppressed.
  @SuppressWarnings("java:S1181")
  private static <T> void attemptEach(Collection<T> items, Consumer<T> action) {
    Throwable failure = null;
    for (var item : items) {
      try {
        action.accept(item);
      } catch (RuntimeException | Error itemFailure) {
        if (failure == null) {
          failure = itemFailure;
          continue;
        }

        suppress(failure, itemFailure);
      }
    }

    if (failure != null) {
      Throwables.throwIfUnchecked(failure);
    }
  }

  private static void suppress(Throwable failure, Throwable cleanupFailure) {
    if (failure != cleanupFailure) {
      failure.addSuppressed(cleanupFailure);
    }
  }

  private void applyToOwnerOf(StreamSessionRegistration registration, PlaybackSessionEvent event) {
    streamOwners
        .ownerOf(registration)
        .ifPresent(playback -> carryOut(playback, playback.apply(event)));
  }

  /** Carries out what the state of {@code playback} decided, without its lock. */
  private void carryOut(PlaybackSession playback, NextStep nextStep) {
    carryOut(playback, nextStep, streamingService::endStreamSessions);
  }

  private void carryOut(
      PlaybackSession playback,
      NextStep nextStep,
      Consumer<Set<StreamSessionRegistration>> endStreamSessions) {
    switch (nextStep) {
      case NextStep.DoNothing() -> {
        // Nothing changed that a subscriber or a stream session must hear of.
      }
      case NextStep.AnnounceChange() -> changed(playback);
      case NextStep.LookUpCopiedAudioEnd(var request, var query) ->
          carryOut(playback, request(playback, request.with(query.askedOf(streamingService))));
      case NextStep.StartStreamSession(var registration) -> startBeside(playback, registration);
      case NextStep.EndStreamSessions step -> end(playback, step, endStreamSessions);
    }
  }

  // When a change could not be announced, nothing succeeds its stream session, and only the call
  // that started it ends it.
  private void end(
      PlaybackSession playback,
      NextStep.EndStreamSessions step,
      Consumer<Set<StreamSessionRegistration>> endStreamSessions) {
    Runnable retirement = () -> step.retirement().ifPresent(retiring -> retire(playback, retiring));
    switch (step.announcement()) {
      case NONE -> endStreamSessions.accept(step.registrations());
      case BEFORE_THE_END -> {
        changed(playback);
        endStreamSessions.accept(step.registrations());
        retirement.run();
      }
      case AFTER_THE_END ->
          runBoth(
              () -> endStreamSessions.accept(step.registrations()),
              () -> {
                changed(playback);
                retirement.run();
              });
    }
  }

  // The second one runs also when the first one failed.
  private static void runBoth(Runnable first, Runnable second) {
    try {
      first.run();
    } finally {
      second.run();
    }
  }

  private static StreamSessionRegistration newRegistration() {
    return StreamSessionRegistration.forNewStreamSession();
  }

  private void changed(PlaybackSession playback) {
    eventPublisher.publishEvent(new PlaybackSessionChangedEvent(playback.id()));
  }

  /**
   * The open playback session that this server instance holds, and its owner. Like a subscription
   * delivery, reading it leaves the viewer's last access time alone.
   */
  public Optional<HeldPlaybackSession> held(@NonNull UUID playbackSessionId) {
    var playback = sessions.get(playbackSessionId);
    if (playback == null) {
      return Optional.empty();
    }

    return playback
        .observedState()
        .map(
            snapshot -> new HeldPlaybackSession(playback.identity().playbackAuthority(), snapshot));
  }

  /** The activity of every open playback session. Reading it keeps no playback session open. */
  public List<PlaybackSessionActivity> activity() {
    return sessions.values().stream()
        .map(PlaybackSession::activity)
        .flatMap(Optional::stream)
        .toList();
  }

  /** The activity of the playback session, or empty once it ended. */
  public Optional<PlaybackSessionActivity> activity(@NonNull UUID playbackSessionId) {
    return Optional.ofNullable(sessions.get(playbackSessionId)).flatMap(PlaybackSession::activity);
  }

  /** A client's timeline report changed what its playback session plays. */
  @EventListener
  public void onStreamSessionTimelineReported(@NonNull StreamSessionTimelineReportedEvent event) {
    streamOwners
        .ownerOf(event.registration())
        .ifPresent(playback ->
            eventPublisher.publishEvent(
                new PlaybackSessionChangedEvent(
                    playback.id(), PlaybackSessionChangedEvent.Change.TIMELINE)));
  }

  /**
   * A job attempt stored a media segment of a playback session's stream session: the stream session
   * of its current format attempt or of a pending replacement.
   */
  @EventListener
  public void onMediaSegmentStored(@NonNull MediaSegmentStoredEvent event) {
    // A switch whose stream session stored a segment keeps its track when a later one fails.
    applyToOwnerOf(
        event.registration(), new PlaybackSessionEvent.MediaSegmentStored(event.registration()));
    announceProducedRangeMayHaveMoved(event.registration());
  }

  /** The requested variant of a playback session's stream session changed. */
  @EventListener
  public void onRequestedVariantChanged(@NonNull RequestedVariantChangedEvent event) {
    announceProducedRangeMayHaveMoved(event.registration());
  }

  /**
   * The client fetched an audio rendition of another track (ADR 0043): the playback details (#751)
   * show that track's audio until the client fetches another track's audio rendition.
   */
  @EventListener
  public void onFetchedAudioTrackChanged(@NonNull FetchedAudioTrackChangedEvent event) {
    applyToOwnerOf(
        event.registration(),
        new PlaybackSessionEvent.AudioTrackFetched(event.registration(), event.streamIndex()));
  }

  private void announceProducedRangeMayHaveMoved(StreamSessionRegistration registration) {
    streamOwners
        .ownerOf(registration)
        .ifPresent(playback ->
            eventPublisher.publishEvent(new ProducedRangeMayHaveMovedEvent(playback.id())));
  }
}
