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
import com.streamarr.server.services.streaming.events.ShortCopyEndedNormallyEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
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
  private final Object startLock = new Object();
  private boolean closed;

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
            aNewStreamSession(), requestedQuality(command));
    var registered = register(command, first);
    if (registered.isEmpty()) {
      return Outcome.rejected(new StartPlaybackSessionRejection.PlaybackSessionIdInUse());
    }

    var playback = registered.get();
    try {
      var outcome = createStreamSession(playback.commandFor(first));
      return switch (outcome) {
        case Outcome.Accepted(var session) when !holdsTheNamedSubtitleTrack(command, session) -> {
          streamingService.destroySession(session.getRegistration());
          discard(playback);
          yield Outcome.rejected(new StartPlaybackSessionRejection.SubtitleTrackNotExtracted());
        }
        case Outcome.Accepted(var session) -> {
          settle(playback, session);
          yield Outcome.accepted(
              playback.snapshot().orElseThrow(PlaybackSessionClosedException::new));
        }
        case Outcome.Rejected(var rejections) -> {
          discard(playback);
          yield Outcome.rejected(List.<StartPlaybackSessionRejection>copyOf(rejections));
        }
      };
    } catch (RuntimeException failure) {
      discardAfterFailure(playback, failure);
      throw failure;
    }
  }

  // Playback never adopts a stream session whose stream URLs the server would refuse, so a refused
  // switch or format attempt fails as when the streaming service refuses its stream session.
  private Outcome<StreamSession, CreateStreamSessionRejection> createStreamSession(
      CreateStreamSessionCommand command) {
    var outcome = streamingService.createSession(command);
    if (outcome instanceof Outcome.Accepted(var session) && !streamUrlLimit.admits(session)) {
      streamingService.destroySession(session.getRegistration());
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
    synchronized (startLock) {
      if (closed) {
        throw new PlaybackSessionClosedException();
      }

      var playback =
          PlaybackSession.builder()
              .command(command)
              .requestedChoice(requestedQuality(command))
              .viewerChoices(
                  ViewerChoices.startingOn(startingChoiceOf(command), command.startPosition()))
              .first(first)
              .clock(clock)
              .recoveryPolicy(recoveryPolicy)
              .streamingService(streamingService)
              .streamOwners(streamOwners)
              .build();
      return hold(playback);
    }
  }

  // Only for a caller that holds the start lock, so no other start takes the ID in between. The
  // lock of the new playback session comes inside it, and is free because nobody can see it yet.
  private Optional<PlaybackSession> hold(PlaybackSession playback) {
    var holder = Optional.ofNullable(sessions.get(playback.id()));
    if (holder.isPresent() && !holder.get().hasClosed()) {
      return Optional.empty();
    }

    playback.ownItsFirstStreamSessionInOneStepWith(() -> sessions.put(playback.id(), playback));
    return Optional.of(playback);
  }

  /**
   * Holds the playback session of a stream session that a stream request rebuilt, then starts that
   * stream session as its ready format attempt (ADR 0119). Starts nothing while this process holds
   * either, and throws {@link StreamSessionStartsLaterException} once it closed.
   */
  public void startAgain(@NonNull StartPlaybackSessionAgainCommand command) {
    var registered = registerAgain(command);
    if (registered.isEmpty()) {
      return;
    }

    var playback = registered.get();
    try {
      if (!streamingService.startAgain(command.streamSession())) {
        forgetQuietly(playback);
        return;
      }
    } catch (RuntimeException failure) {
      discardAfterFailure(playback, failure);
      throw failure;
    }

    carryOut(playback, playback.apply(new PlaybackSessionEvent.StartedAgain()));
  }

  // No subscriber saw this playback session start, so it leaves without a change. A close that
  // came first still ends the stream session, so only that close frees this ID.
  private void forgetQuietly(PlaybackSession playback) {
    if (!streamsToEndOf(playback.apply(new PlaybackSessionEvent.Closed())).isEmpty()) {
      sessions.remove(playback.id(), playback);
    }
  }

  // Two stream sessions of one playback session can start again at once, and only one plays.
  private Optional<PlaybackSession> registerAgain(StartPlaybackSessionAgainCommand command) {
    synchronized (startLock) {
      if (closed) {
        throw new StreamSessionStartsLaterException();
      }

      var playing = command.streamSession();
      var playback =
          PlaybackSession.startedAgainBuilder()
              .id(command.playbackSessionId())
              .identity(command.identity())
              .playing(playing)
              .clock(clock)
              .recoveryPolicy(recoveryPolicy)
              .streamingService(streamingService)
              .streamOwners(streamOwners)
              .build();
      return hold(playback);
    }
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
   * No stream session of an open one starts again.
   */
  public boolean holds(@NonNull UUID playbackSessionId) {
    return Optional.ofNullable(sessions.get(playbackSessionId))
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
                      command.streamSessionId(), command.reason(), aNewStreamSession())));
          return playback.snapshot();
        });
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
    return switch (playback.switchAudioTrack(
        command.streamSessionId(), command.selection(), command.position())) {
      case Outcome.Accepted(var trackSwitch) ->
          audioTrackSwitchOutcome(startTrackSwitch(playback, trackSwitch));
      case Outcome.Rejected(var rejections) -> Outcome.rejected(rejections);
    };
  }

  private static Outcome<PlaybackSessionSnapshot, AudioTrackSwitchRejection>
      audioTrackSwitchOutcome(Outcome<PlaybackSessionSnapshot, ReplacementFailure> outcome) {
    return outcome.fold(
        Outcome::accepted,
        failures ->
            Outcome.rejected(
                switch (failures.getFirst()) {
                  case ReplacementFailure.PlaybackSessionClosed() ->
                      new AudioTrackSwitchRejection.PlaybackSessionClosed();
                  case ReplacementFailure.StreamSessionFailed(),
                      ReplacementFailure.TrackNotServed() ->
                      new AudioTrackSwitchRejection.StreamSessionFailed();
                  case ReplacementFailure.AudioTrackEnded() ->
                      new AudioTrackSwitchRejection.AudioTrackEnded();
                  case ReplacementFailure.StreamSessionRefused(var rejection) ->
                      new AudioTrackSwitchRejection.StreamSessionRefused(rejection);
                  case ReplacementFailure.PlaybackSessionFailed(var failure) ->
                      new AudioTrackSwitchRejection.PlaybackSessionFailed(failure);
                }));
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
    var track = new ChosenTrack.Subtitle(choiceOf(command), command.position());
    return switch (playback.switchSubtitleTrack(command.streamSessionId(), track)) {
      case Outcome.Accepted(var trackSwitch) ->
          subtitleTrackSwitchOutcome(startTrackSwitch(playback, trackSwitch));
      case Outcome.Rejected(var rejections) -> Outcome.rejected(rejections);
    };
  }

  private static Outcome<PlaybackSessionSnapshot, SubtitleTrackSwitchRejection>
      subtitleTrackSwitchOutcome(Outcome<PlaybackSessionSnapshot, ReplacementFailure> outcome) {
    return outcome.fold(
        Outcome::accepted,
        failures ->
            Outcome.rejected(
                switch (failures.getFirst()) {
                  case ReplacementFailure.PlaybackSessionClosed() ->
                      new SubtitleTrackSwitchRejection.PlaybackSessionClosed();
                  case ReplacementFailure.StreamSessionFailed(),
                      ReplacementFailure.AudioTrackEnded() ->
                      new SubtitleTrackSwitchRejection.StreamSessionFailed();
                  case ReplacementFailure.TrackNotServed() ->
                      new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted();
                  case ReplacementFailure.StreamSessionRefused(var rejection) ->
                      new SubtitleTrackSwitchRejection.StreamSessionRefused(rejection);
                  case ReplacementFailure.PlaybackSessionFailed(var failure) ->
                      new SubtitleTrackSwitchRejection.PlaybackSessionFailed(failure);
                }));
  }

  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> startTrackSwitch(
      PlaybackSession playback, TrackSwitch trackSwitch) {
    return switch (trackSwitch) {
      case TrackSwitch.Unchanged() -> playback.currentSnapshot();
      case TrackSwitch.AudioSelectionChanged() -> {
        changed(playback);
        yield playback.currentSnapshot();
      }
      case TrackSwitch.StartsBeside(var id) ->
          answeringOnce(playback, id, () -> startReplacement(playback, id));
      case TrackSwitch.StartsAfter(var id) ->
          answeringOnce(playback, id, () -> startAfterTheEncode(playback, id));
      case TrackSwitch.NewPlaybackSessionNeeded() ->
          Outcome.rejected(new ReplacementFailure.PlaybackSessionClosed());
    };
  }

  // The switch's call reads the switch until it returns or throws, so the switch stays readable.
  private <T> T answeringOnce(PlaybackSession playback, TrackSwitchId id, Supplier<T> call) {
    try {
      return call.get();
    } finally {
      playback.answered(id);
    }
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

  // The encode ended to make room, so nothing plays once the replacement fails to start: a stream
  // session on the earlier choice starts in its place, or playback ends with the earlier choice's
  // own stream session failure (ADR 0106).
  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> startAfterTheEncode(
      PlaybackSession playback, TrackSwitchId id) {
    var replacement = playback.formatAttemptOf(id);
    changed(playback);
    startFormatAttempt(replacement);
    return playback.answerOf(id);
  }

  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> startReplacement(
      PlaybackSession playback, TrackSwitchId id) {
    var outcome =
        abandoningTheReplacementIfItThrows(playback, id, () -> createReplacement(playback, id));
    return switch (outcome) {
      case Outcome.Accepted(var session) -> completeReplacement(playback, id, session);
      case Outcome.Rejected(var failures) -> {
        abandonReplacement(playback, id, failures.getFirst());
        yield playback.answerOf(id);
      }
    };
  }

  // A transcode that cannot start fails the replacement alone, so the switch's outcome names it.
  private Outcome<StreamSession, ReplacementFailure> createReplacement(
      PlaybackSession playback, TrackSwitchId id) {
    try {
      return createStreamSession(playback.commandBeside(id))
          .fold(
              Outcome::accepted,
              rejections ->
                  Outcome.rejected(
                      new ReplacementFailure.StreamSessionRefused(rejections.getFirst())));
    } catch (TranscodeException failure) {
      log.warn(
          "The stream session of a track switch failed to start for playback session {}",
          playback.id(),
          failure);
      return Outcome.rejected(new ReplacementFailure.StreamSessionFailed());
    }
  }

  // No call reads the answer of a switch whose start threw.
  private <T> T abandoningTheReplacementIfItThrows(
      PlaybackSession playback, TrackSwitchId id, Supplier<T> start) {
    try {
      return start.get();
    } catch (RuntimeException failure) {
      try {
        abandonReplacement(playback, id, new ReplacementFailure.StreamSessionFailed());
      } catch (RuntimeException cleanupFailure) {
        suppress(failure, cleanupFailure);
      }

      throw failure;
    }
  }

  // The replaced stream session ends after the replacement became current, so the replacement
  // can fail and return to the earlier choice before the switch answers.
  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> completeReplacement(
      PlaybackSession playback, TrackSwitchId id, StreamSession session) {
    switch (playback.replacementStarted(id, session)) {
      case EndedReplacement.Completed(var replaced, var continuation) -> {
        // Adoption is final even when retirement fails. A continuation announces its own change.
        try {
          streamingService.destroySession(replaced);
        } finally {
          continuation.ifPresentOrElse(this::scheduleAfterChange, () -> changed(playback));
        }
      }
      case EndedReplacement.Abandoned(var registration, var recovery) ->
          destroyThenStartTheRecovery(registration, recovery);
    }

    return playback.answerOf(id);
  }

  // The recovery that the replacement held back is reserved as the replacement is taken. Another
  // switch that arrives while its stream session is destroyed then finds a format attempt that
  // starts, and changes nothing.
  private void abandonReplacement(
      PlaybackSession playback, TrackSwitchId id, ReplacementFailure failure) {
    var abandoned = playback.replacementFailed(id, failure);
    destroyThenStartTheRecovery(abandoned.registration(), abandoned.recovery());
  }

  // The replacement's stream session can hold the transcode slot that the recovery needs, so it
  // goes first. The recovery is reserved already, so it starts even when that cleanup throws.
  private void destroyThenStartTheRecovery(
      StreamSessionRegistration registration, Optional<FormatAttemptReservation> recovery) {
    try {
      streamingService.destroySession(registration);
    } finally {
      recovery.ifPresent(this::scheduleAfterChange);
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
  public void abandonStart(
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
        announceTheEndOf(playback);
      } catch (RuntimeException failure) {
        log.warn(
            "Failed to close logical playback for expired stream {}",
            removed.getSessionId(),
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
    synchronized (startLock) {
      closed = true;
    }

    discardEach(playback -> playback.apply(new PlaybackSessionEvent.Closed()));
  }

  @EventListener
  public void onVideoCopyOutputMismatch(@NonNull VideoCopyOutputMismatchEvent event) {
    handleJobFailure(
        new StreamSessionFailure.CopyFailed(
            event.registration(), new PlaybackSessionFailure.OutputMismatch()));
  }

  @EventListener
  public void onShortCopyEndedNormally(@NonNull ShortCopyEndedNormallyEvent event) {
    tellTheOwnerOf(
        event.registration(),
        new PlaybackSessionEvent.ShortCopyEndedNormally(event.registration()));
  }

  /** A copy that ran short while a source stream still has media fails as a copy does. */
  @EventListener
  public void onCopiedVariantRanShort(@NonNull CopiedVariantRanShortEvent event) {
    handleJobFailure(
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
        new StreamSessionFailure.CopyFailed(
            event.registration(), new PlaybackSessionFailure.DolbyVisionConversionFailed()));
  }

  /**
   * Fails the playback session without another format attempt, which would fail the same way. A
   * segment over the cap on the segment list starts a new format attempt instead, as a failed copy
   * does, because that attempt's stream session encodes on the plain grid (ADR 0037).
   */
  @EventListener
  public void onTerminalTranscodeFailure(@NonNull TerminalTranscodeFailureEvent event) {
    handleJobFailure(failureOf(event));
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

  private void handleJobFailure(StreamSessionFailure failure) {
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
                .streamSession(failed.map(StreamSession::facts))
                .endedNormally(failed.flatMap(StreamSession::getNormalEnd).isPresent())
                .build();
        carryOut(
            playback,
            playback.apply(
                new PlaybackSessionEvent.WorkerReportedFailure(
                    failure, reported, aNewStreamSession())));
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
        new StreamSessionFailure.RequestedVariantHardwareEncoderFailed(event.registration()));
  }

  // The reservation changed the current format attempt, so listeners hear of it before the next
  // format attempt starts.
  private void scheduleAfterChange(FormatAttemptReservation work) {
    changed(work.playback());
    schedule(work);
  }

  private void schedule(FormatAttemptReservation work) {
    try {
      executor.execute(() -> startFormatAttempt(work));
    } catch (RejectedExecutionException failure) {
      failFormatAttempt(work, failure, true);
    }
  }

  private void startFormatAttempt(FormatAttemptReservation work) {
    var playback = work.playback();
    var switchStreamSession = switchStreamSessionOf(work);
    try {
      if (!allowsRecovery(playback)) {
        return;
      }

      streamingService.destroySession(work.retired());
      var next = work.next().flatMap(playback::commandFor);
      if (next.isEmpty()) {
        return;
      }

      switch (createStreamSession(next.get())) {
        case Outcome.Accepted(var session) -> settle(playback, session);
        case Outcome.Rejected(var rejections) -> {
          refused(work, switchStreamSession, rejections.getFirst());
          streamingService.destroySession(next.get().registration());
        }
      }
    } catch (RuntimeException failure) {
      if (failure instanceof TranscodeException startFailure
          && recoveredFromAFailedStart(work, switchStreamSession, startFailure)) {
        return;
      }

      failFormatAttempt(work, failure, false);
    }
  }

  // A switch's stream session returns to the earlier choices (ADR 0106), and a software encode of
  // PQ, HLG or 10-bit SDR fails as when the streaming service refuses it (ADR 0100).
  private boolean recoveredFromAFailedStart(
      FormatAttemptReservation work,
      Optional<StreamSessionRegistration> switchStreamSession,
      TranscodeException failure) {
    var playback = work.playback();
    if (returnedToTheEarlierChoice(playback, switchStreamSession)) {
      return true;
    }

    var afterTheFailedEncode = work.next().flatMap(playback::softwareContinuationFailedToStart);
    if (afterTheFailedEncode.isEmpty()) {
      return false;
    }

    log.warn("A software encode failed to start for playback session {}", playback.id(), failure);
    scheduleAfterChange(afterTheFailedEncode.get());
    return true;
  }

  // The stream session of a switch whose encode ended, or of a switch's software continuation, that
  // fails to start returns the earlier choices (ADR 0106).
  private static Optional<StreamSessionRegistration> switchStreamSessionOf(
      FormatAttemptReservation work) {
    if (work.trackSwitch().isPresent()) {
      return work.next();
    }

    return work.next().filter(work.playback()::startsATrackSwitch);
  }

  // The refusal of a switch's stream session after its encode ended belongs to that switch.
  private void refused(
      FormatAttemptReservation work,
      Optional<StreamSessionRegistration> switchStreamSession,
      CreateStreamSessionRejection rejection) {
    var playback = work.playback();
    if (work.trackSwitch().isPresent()) {
      playback.trackSwitchRefused(work.trackSwitch().get(), rejection).ifPresent(this::startReturn);
      return;
    }

    if (returnedToTheEarlierChoice(playback, switchStreamSession)) {
      return;
    }

    var refusedRegistration = work.next().orElseThrow();
    var afterTheFailedEncode = playback.softwareContinuationRefused(refusedRegistration, rejection);
    if (afterTheFailedEncode.isPresent()) {
      scheduleAfterChange(afterTheFailedEncode.get());
      return;
    }

    if (playback.streamSessionRefused(refusedRegistration, rejection)) {
      changed(playback);
    }
  }

  private boolean returnedToTheEarlierChoice(
      PlaybackSession playback, Optional<StreamSessionRegistration> switchStreamSession) {
    var returned = switchStreamSession.flatMap(playback::trackSwitchFailedToStart);
    returned.ifPresent(this::startReturn);
    return returned.isPresent();
  }

  // The earlier choice has its own pending id. Its creation can block the switch's answer.
  private void startReturn(FormatAttemptReservation earlier) {
    changed(earlier.playback());
    startFormatAttempt(earlier);
  }

  private void failFormatAttempt(
      FormatAttemptReservation work, RuntimeException failure, boolean retireOld) {
    var children = new HashSet<StreamSessionRegistration>();
    work.next()
        .ifPresent(next -> {
          failedToStart(work.playback(), next);
          children.add(next);
        });
    if (retireOld) {
      children.add(work.retired());
    }

    try {
      streamingService.destroySessions(children);
    } catch (RuntimeException cleanupFailure) {
      suppress(failure, cleanupFailure);
    }

    log.warn("Format attempt failed for playback session {}", work.playback().id(), failure);
  }

  private void failedToStart(PlaybackSession playback, StreamSessionRegistration registration) {
    if (playback.streamSessionFailedToStart(registration)) {
      changed(playback);
    }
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
    try {
      discard(playback);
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
            () -> announceTheEndOf(playback), () -> streamingService.destroySessions(streamsToEnd)),
        Runnable::run);
  }

  private void announceTheEndOf(PlaybackSession playback) {
    sessions.remove(playback.id(), playback);
    changed(playback);
  }

  // Only the first close has something to stop.
  private static Set<StreamSessionRegistration> streamsToEndOf(NextStep nextStep) {
    return nextStep instanceof NextStep.StopStreamSessions stop ? stop.registrations() : Set.of();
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

  private void settle(PlaybackSession playback, StreamSession session) {
    var settled = playback.streamSessionStarted(session);
    if (!settled.adopted()) {
      settled.continuation().ifPresent(this::startReturn);
      streamingService.destroySession(session.getRegistration());
      return;
    }

    settled.continuation().ifPresentOrElse(this::scheduleAfterChange, () -> changed(playback));
  }

  private void tellTheOwnerOf(StreamSessionRegistration registration, PlaybackSessionEvent event) {
    streamOwners
        .ownerOf(registration)
        .ifPresent(playback -> carryOut(playback, playback.apply(event)));
  }

  /** Carries out what the state of {@code playback} decided, without its lock. */
  private void carryOut(PlaybackSession playback, NextStep step) {
    switch (step) {
      case NextStep.DoNothing() -> {
        // Nothing changed that a subscriber or a stream session must hear of.
      }
      case NextStep.AnnounceChange() -> changed(playback);
      case NextStep.StopStreamSessions stop -> stop(playback, stop);
    }
  }

  // Nothing succeeds a stream session when its change could not be announced.
  private void stop(PlaybackSession playback, NextStep.StopStreamSessions step) {
    try {
      if (step.announcement() == NextStep.Announcement.BEFORE_THE_STOPS) {
        changed(playback);
      }
    } finally {
      streamingService.destroySessions(step.registrations());
    }

    step.retirement().ifPresent(retirement -> schedule(playback, retirement));
  }

  private void schedule(PlaybackSession playback, NextStep.Retirement retirement) {
    schedule(
        FormatAttemptReservation.builder()
            .playback(playback)
            .retired(retirement.retired())
            .next(retirement.successor())
            .trackSwitch(Optional.empty())
            .build());
  }

  private static StreamSessionRegistration aNewStreamSession() {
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
    tellTheOwnerOf(
        event.registration(),
        new PlaybackSessionEvent.FirstMediaSegmentStored(event.registration()));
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
    tellTheOwnerOf(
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
