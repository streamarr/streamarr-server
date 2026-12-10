package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.BurnedInSubtitle;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.ImageSubtitleTrack;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.PlaybackSessionClosedException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.events.watchprogress.StreamSessionTimelineReportedEvent;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.events.CopiedStreamsWithoutSamplesEvent;
import com.streamarr.server.services.streaming.events.CopiedVariantRanShortEvent;
import com.streamarr.server.services.streaming.events.DolbyVisionConversionFailedEvent;
import com.streamarr.server.services.streaming.events.FetchedAudioTrackChangedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.ProducedRangeMayHaveMovedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantChangedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;

@Slf4j
public class PlaybackSessionService implements AutoCloseable {
  private final StreamingService streamingService;
  private final PlaybackAuthorityGate authorityGate;
  private final Executor executor;
  private final Optional<ExecutorService> ownedExecutor;
  private final FormatRecoveryPolicy recoveryPolicy;
  private final Clock clock;
  private final ApplicationEventPublisher eventPublisher;
  private final ConcurrentHashMap<UUID, PlaybackSession> sessions = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<UUID, PlaybackSession> streamOwners = new ConcurrentHashMap<>();
  // Only a failure report resolves the playback session of a retired stream session.
  private final ConcurrentHashMap<UUID, PlaybackSession> retiredStreamOwners =
      new ConcurrentHashMap<>();
  private final MutexFactory<UUID> mutexes = new MutexFactory<>();
  private final Object registration = new Object();
  private boolean closed;

  @Builder
  public PlaybackSessionService(
      @NonNull StreamingService streamingService,
      @NonNull PlaybackAuthorityGate authorityGate,
      Executor executor,
      int maximumFormatAttempts,
      Clock clock,
      @NonNull ApplicationEventPublisher eventPublisher) {
    this.eventPublisher = eventPublisher;
    this.recoveryPolicy = new FormatRecoveryPolicy(maximumFormatAttempts);
    this.streamingService = streamingService;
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
            UUID.randomUUID(), requestedQuality(command));
    var playback = register(command, first);
    try {
      var outcome = streamingService.createSession(commandFor(playback, first));
      return switch (outcome) {
        case Outcome.Accepted(var session) when !holdsTheNamedSubtitleTrack(command, session) -> {
          streamingService.destroySession(session.getSessionId());
          discard(playback);
          yield Outcome.rejected(new StartPlaybackSessionRejection.SubtitleTrackNotExtracted());
        }
        case Outcome.Accepted(var session) -> {
          offerWhatTheSourceHolds(playback, session);
          settle(playback, session, first.playsWhenEncoding());
          yield Outcome.accepted(
              snapshot(playback).orElseThrow(PlaybackSessionClosedException::new));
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

  // Every format attempt plays the same source to the same declaration, so the first one fixes the
  // offered choices and the image subtitle tracks.
  private void offerWhatTheSourceHolds(PlaybackSession playback, StreamSession session) {
    var offered =
        QualityTier.offeredChoicesFor(
            session.getMediaProbe(), playback.command.capabilityDeclaration());
    var imageSubtitleTracks = ImageSubtitleTrack.allOf(session.getMediaProbe());
    locked(
        playback,
        () -> {
          playback.offeredChoices = offered;
          playback.imageSubtitleTracks = imageSubtitleTracks;
          return true;
        });
  }

  // A missing quality is Auto.
  private static VideoQuality requestedQuality(StartPlaybackSessionCommand command) {
    return Optional.ofNullable(command.options().quality()).orElse(VideoQuality.AUTO);
  }

  private PlaybackSession register(
      StartPlaybackSessionCommand command, PlannedStreamSession first) {
    synchronized (registration) {
      if (closed) {
        throw new PlaybackSessionClosedException();
      }

      var childId = first.streamSessionId();
      var playback =
          PlaybackSession.builder()
              .id(UUID.randomUUID())
              .command(command)
              .requestedChoice(requestedQuality(command))
              .choice(first.playsWhenCopying())
              .encodeChoice(first.playsWhenEncoding())
              .softwareEncodeCodecFamily(first.softwareEncodeCodecFamily())
              .current(new PlaybackFormatAttempt.Pending(childId))
              .viewerChoices(
                  ViewerChoices.startingOn(startingChoiceOf(command), command.startPosition()))
              .lastAccessedAt(clock.instant())
              .build();
      playback.streamIds.add(childId);
      sessions.put(playback.id, playback);
      streamOwners.put(childId, playback);
      return playback;
    }
  }

  /**
   * Refuses a caller who may not play, as {@link #start} does. It reads no playback session, so its
   * answer says nothing about one.
   */
  public void requirePlaybackAuthority(@NonNull AuthenticatedIdentity identity) {
    authorityGate.requireAllowed(identity, identity.playbackAuthority());
  }

  public Optional<PlaybackSessionSnapshot> access(@NonNull PlaybackSessionRequest request) {
    return accessibleSession(request.playbackSessionId(), request.identity())
        .flatMap(this::snapshot);
  }

  public Optional<PlaybackSessionSnapshot> reportFormatFailure(
      @NonNull ReportPlaybackFormatFailureCommand command) {
    return accessibleSession(command.playbackSessionId(), command.identity())
        .flatMap(
            playback -> {
              recover(
                  playback,
                  new StreamSessionFailure.ClientReportedFormatError(
                      command.streamSessionId(), command.reason()));
              return snapshot(playback);
            });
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
    return switch (locked(playback, () -> reserveAudioTrackSwitch(playback, command))) {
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
    var trackSwitch = locked(playback, () -> reserveSubtitleTrackSwitch(playback, command));
    return subtitleTrackSwitchOutcome(startTrackSwitch(playback, trackSwitch));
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
                  case ReplacementFailure.StreamSessionFailed() ->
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
      case TrackSwitch.Unchanged() -> currentSnapshot(playback);
      case TrackSwitch.StartsBeside(var id) ->
          answeringOnce(playback, id, () -> startReplacement(playback, id));
      case TrackSwitch.StartsAfter(var id) ->
          answeringOnce(playback, id, () -> startAfterTheEncode(playback, id));
    };
  }

  // The switch's call reads the switch until it returns or throws, so the switch stays readable.
  private <T> T answeringOnce(PlaybackSession playback, TrackSwitchId id, Supplier<T> call) {
    try {
      return call.get();
    } finally {
      locked(
          playback,
          () -> {
            playback.trackSwitches.answered(id, playback.current);
            return true;
          });
    }
  }

  // One replacement at a time: a switch that finds another one starting changes nothing.
  private TrackSwitch reserveSubtitleTrackSwitch(
      PlaybackSession playback, SwitchPlaybackSubtitleTrackCommand command) {
    if (playback.trackSwitches.beside().isPresent()
        || !isCurrentAttempt(playback, command.streamSessionId())
        || !(playback.current instanceof PlaybackFormatAttempt.Ready(var session))) {
      return new TrackSwitch.Unchanged();
    }

    var track = new ChosenTrack.Subtitle(choiceOf(command), command.position());
    if (plays(playback, session, track.choice())) {
      playback.viewerChoices = playback.viewerChoices.withSubtitleTrack(track.choice());
      return new TrackSwitch.Unchanged();
    }

    playback.knownMediaEnds = playback.knownMediaEnds.withTheNormalEndOf(session);
    return reserveTrackSwitch(playback, session, track);
  }

  private static SubtitleTrackChoice choiceOf(SwitchPlaybackSubtitleTrackCommand command) {
    if (command.subtitleTrackPosition().isEmpty()) {
      return new SubtitleTrackChoice.Off();
    }

    return new SubtitleTrackChoice.AtPosition(command.subtitleTrackPosition().getAsInt());
  }

  // An encode holds a transcode slot that its replacement, an encode too, needs. A worker with one
  // slot would refuse that replacement every time, so the encode ends before it starts.
  private TrackSwitch reserveTrackSwitch(
      PlaybackSession playback, StreamSession replaced, ChosenTrack track) {
    playback.knownMediaEnds = playback.knownMediaEnds.withEndsFoundBy(replaced);
    if (!(outputOf(replaced) instanceof FailedFormatAttempt.Encode)) {
      return new TrackSwitch.StartsBeside(reserveReplacement(playback, replaced, track));
    }

    retire(playback, replaced);
    var opened = openedOnTheEarlierChoices(playback, track);
    keepChosenTrack(playback, track);
    var planned =
        FormatAttemptPlanner.planATrackSwitchAfterTheEncode(
            UUID.randomUUID(), stateOf(playback), track);
    reserveAtTheViewersPosition(playback, replaced.getSessionId(), planned);
    var trackSwitch =
        opened
            .replacedId(replaced.getSessionId())
            .planned(planned)
            .stage(new OpenTrackSwitch.Starting())
            .build();
    playback.trackSwitches.open(trackSwitch, playback.current);
    return new TrackSwitch.StartsAfter(trackSwitch.id());
  }

  // A switch keeps the choices that it found, which return when it fails as it starts.
  private static OpenTrackSwitch.OpenTrackSwitchBuilder openedOnTheEarlierChoices(
      PlaybackSession playback, ChosenTrack track) {
    return OpenTrackSwitch.builder()
        .id(TrackSwitchId.random())
        .track(track)
        .earlierChoices(playback.viewerChoices)
        .earlierEnds(playback.knownMediaEnds);
  }

  private static SubtitleTrackChoice startingChoiceOf(StartPlaybackSessionCommand command) {
    if (command.subtitleTrackPosition().isEmpty()) {
      return new SubtitleTrackChoice.LanguagePreferences();
    }

    return new SubtitleTrackChoice.AtPosition(command.subtitleTrackPosition().getAsInt());
  }

  // The subtitle track a stream session like this one would show for the choice once it plays the
  // audio track at that position, as SessionMediaChooser chooses it. A starting text rendition
  // replaces the forced track.
  private static Optional<StreamInfo> subtitleTrackFor(
      StreamSession session, SubtitleTrackChoice choice, OptionalInt audioTrackPosition) {
    var probe = session.getMediaProbe();
    if (audioTrackPosition.isPresent()) {
      probe = probe.withSessionAudioTrackAt(audioTrackPosition.getAsInt());
    }

    return switch (choice) {
      case SubtitleTrackChoice.AtPosition(var position) -> probe.subtitleTrackAt(position);
      case SubtitleTrackChoice.Off _ ->
          SelectedSubtitle.forcedImageTrack(probe, session.getSubtitleModeAfterOff());
      case SubtitleTrackChoice.LanguagePreferences _
          when session.getStartingSubtitleRendition().isPresent() ->
          Optional.<StreamInfo>empty();
      case SubtitleTrackChoice.LanguagePreferences _ ->
          SelectedSubtitle.forcedImageTrack(probe, session.getSubtitleMode());
    };
  }

  // The client's subtitle layer draws its formats itself, so the server burns in no such track
  // (ADR 0097).
  private static Optional<BurnedInSubtitle> burnedInBy(
      PlaybackSession playback, Optional<StreamInfo> track) {
    return track.flatMap(playback.command.capabilityDeclaration()::burnedInSubtitleOf);
  }

  // The player shows and hides a text rendition itself, so a choice that the stream session
  // already plays changes only the track that later format attempts start on.
  private static boolean plays(
      PlaybackSession playback, StreamSession session, SubtitleTrackChoice choice) {
    return switch (choice) {
      case SubtitleTrackChoice.Off _ ->
          session
              .getBurnedInSubtitle()
              .equals(
                  burnedInBy(
                      playback,
                      subtitleTrackFor(
                          session, choice, playback.viewerChoices.audioTrackPosition())));
      case SubtitleTrackChoice.AtPosition(var position) ->
          playsTrackAt(playback, session, position);
      case SubtitleTrackChoice.LanguagePreferences _ -> false;
    };
  }

  // A track switch's format attempt in place of the stream session that ended, which starts at the
  // viewer's position that the viewer's choices hold.
  private FormatAttemptReservation reserveAtTheViewersPosition(
      PlaybackSession playback, UUID endedId, PlannedStreamSession planned) {
    playback.pendingAttemptCause = Optional.empty();
    return reserveNextFormatAttempt(playback, endedId, planned);
  }

  private FormatAttemptReservation reserveTheEarlierTrack(
      PlaybackSession playback, UUID endedId, OpenTrackSwitch trackSwitch) {
    returnToTheEarlierTrack(playback, trackSwitch);
    startLaterFormatAttemptsAt(playback, trackSwitch.track().position());
    return reserveAtTheViewersPosition(
        playback,
        endedId,
        FormatAttemptPlanner.planTheReturnToTheEarlierTrack(
            UUID.randomUUID(), stateOf(playback), trackSwitch.track()));
  }

  // The encode ended to make room, so nothing plays once the replacement fails to start: a stream
  // session on the earlier choice starts in its place, or playback ends with the earlier choice's
  // own stream session failure (ADR 0106).
  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> startAfterTheEncode(
      PlaybackSession playback, TrackSwitchId id) {
    var replacement = locked(playback, () -> formatAttemptOf(playback, id));
    changed(playback);
    startFormatAttempt(
        replacement,
        (_, rejection) ->
            locked(playback, () -> refuse(playback, id, rejection))
                .ifPresent(this::startFormatAttempt),
        failure ->
            failure instanceof TranscodeException
                && tryToStartTheReturnToTheEarlierChoice(playback, id));
    return locked(playback, () -> answerAfterTheEncode(playback, id));
  }

  private boolean tryToStartTheReturnToTheEarlierChoice(
      PlaybackSession playback, TrackSwitchId id) {
    var returned = locked(playback, () -> returnToTheEarlierChoice(playback, id));
    returned.ifPresent(this::startFormatAttempt);
    return returned.isPresent();
  }

  // The encode ends even when the switch returned to the earlier choice before its start, because
  // the switch's stream session replaced that encode as the current format attempt.
  private static FormatAttemptReservation formatAttemptOf(
      PlaybackSession playback, TrackSwitchId id) {
    var trackSwitch = playback.trackSwitches.find(id).orElseThrow();
    return FormatAttemptReservation.builder()
        .playback(playback)
        .retiredStreamId(trackSwitch.replacedId())
        .next(Optional.of(trackSwitch.planned()))
        .build();
  }

  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> answerAfterTheEncode(
      PlaybackSession playback, TrackSwitchId id) {
    if (returnsToTheEarlierChoiceWithoutTheTrack(
        playback, playback.trackSwitches.find(id).orElseThrow())) {
      return Outcome.rejected(new ReplacementFailure.TrackNotServed());
    }

    return answerOf(playback, id);
  }

  // The answer and the snapshot that it carries come from one critical section, so a return to
  // the earlier choice cannot fall between them (ADR 0106).
  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> answerOf(
      PlaybackSession playback, TrackSwitchId id) {
    return locked(
        playback,
        () ->
            switch (playback.trackSwitches.find(id).orElseThrow().stage()) {
              case OpenTrackSwitch.Returned(var returnStreamSessionId) ->
                  Outcome.rejected(failureAfterReturningTo(playback, returnStreamSessionId));
              case OpenTrackSwitch.Refused(var rejection, var _) ->
                  Outcome.rejected(
                      failureThatEndedPlayback(playback)
                          .orElse(new ReplacementFailure.StreamSessionRefused(rejection)));
              case OpenTrackSwitch.Abandoned(var failure) ->
                  Outcome.rejected(failureThatEndedPlayback(playback).orElse(failure));
              case OpenTrackSwitch.StartingBeside _,
                  OpenTrackSwitch.Starting _,
                  OpenTrackSwitch.Started _,
                  OpenTrackSwitch.GaveWayToTheRecovery _ ->
                  currentSnapshot(playback);
            });
  }

  // A switch whose replacement failed to start still fails. It carries playback's failure only
  // when the earlier choice that its own return started failed too and ended playback.
  private static ReplacementFailure failureAfterReturningTo(
      PlaybackSession playback, UUID earlierId) {
    return switch (playback.current) {
      case PlaybackFormatAttempt.Failed(var failedId, var reason) when failedId.equals(earlierId) ->
          new ReplacementFailure.PlaybackSessionFailed(reason);
      case PlaybackFormatAttempt.Failed _,
          PlaybackFormatAttempt.Ready _,
          PlaybackFormatAttempt.Pending _ ->
          new ReplacementFailure.StreamSessionFailed();
    };
  }

  // The refusal decides the switch's answer even after a failure returned the earlier track.
  private Optional<FormatAttemptReservation> refuse(
      PlaybackSession playback, TrackSwitchId id, CreateStreamSessionRejection rejection) {
    var trackSwitch = playback.trackSwitches.find(id).orElseThrow();
    playback.trackSwitches.replace(trackSwitch.refused(rejection));
    var refusedId = trackSwitch.planned().streamSessionId();
    if (!pending(playback, refusedId)) {
      return Optional.empty();
    }

    return Optional.of(reserveTheEarlierTrack(playback, refusedId, trackSwitch));
  }

  // A switch's new stream session that failed before storing its first media segment returns
  // playback to the earlier track at the viewer's position, spending no format attempt (ADR 0106).
  private Optional<FormatAttemptReservation> returnToTheEarlierChoice(
      PlaybackSession playback, TrackSwitchId id) {
    var trackSwitch = playback.trackSwitches.find(id).orElseThrow();
    var failedId = trackSwitch.planned().streamSessionId();
    if (!(trackSwitch.stage() instanceof OpenTrackSwitch.Starting)
        || !isCurrentAttempt(playback, failedId)
        || endedNormally(playback)) {
      return Optional.empty();
    }

    return Optional.of(reserveTheReturnToTheEarlierChoice(playback, failedId, trackSwitch));
  }

  private FormatAttemptReservation reserveTheReturnToTheEarlierChoice(
      PlaybackSession playback, UUID failedId, OpenTrackSwitch trackSwitch) {
    var returned = reserveTheEarlierTrack(playback, failedId, trackSwitch);
    playback.trackSwitches.replace(
        trackSwitch.returnedTo(
            returned.next().map(PlannedStreamSession::streamSessionId).orElseThrow()));
    return returned;
  }

  private static Optional<OpenTrackSwitch> startingTrackSwitchOf(
      PlaybackSession playback, UUID streamId) {
    return playback.trackSwitches.startingOn(streamId);
  }

  // The stored extraction can change after its tracks were listed, so the new stream session may
  // lack the track that the viewer named. The encode has ended, so that stream session plays on,
  // and later format attempts keep the earlier choice unless the viewer chose since.
  private boolean returnsToTheEarlierChoiceWithoutTheTrack(
      PlaybackSession playback, OpenTrackSwitch trackSwitch) {
    if (!owns(playback)
        || !(playback.current instanceof PlaybackFormatAttempt.Ready(var session))
        || !trackSwitch.formatAttemptStreamSessionId().equals(Optional.of(session.getSessionId()))
        || serves(playback, session, trackSwitch.track())) {
      return false;
    }

    returnToTheEarlierTrack(playback, trackSwitch);
    return true;
  }

  // A failed switch puts back only the track that it switched, and only while the viewer still
  // chooses that track.
  private static void returnToTheEarlierTrack(
      PlaybackSession playback, OpenTrackSwitch trackSwitch) {
    var earlier = trackSwitch.earlierChoicesInPlaceOf(playback.viewerChoices);
    if (earlier.isEmpty()) {
      return;
    }

    playback.viewerChoices = earlier.get();
    playback.knownMediaEnds = trackSwitch.earlierEndsInPlaceOf(playback.knownMediaEnds);
  }

  private Outcome<TrackSwitch, AudioTrackSwitchRejection> reserveAudioTrackSwitch(
      PlaybackSession playback, SwitchPlaybackAudioTrackCommand command) {
    if (playback.trackSwitches.beside().isPresent()
        || !isCurrentAttempt(playback, command.streamSessionId())
        || !(playback.current instanceof PlaybackFormatAttempt.Ready(var session))) {
      return Outcome.accepted(new TrackSwitch.Unchanged());
    }

    var trackPosition = command.audioTrackPosition();
    if (trackPosition < 0 || trackPosition >= session.getMediaProbe().audioStreams().size()) {
      return Outcome.rejected(new AudioTrackSwitchRejection.AudioTrackNotInFile());
    }

    var track = new ChosenTrack.Audio(trackPosition, command.position());
    return switch (session.getDelivery()) {
      case DIRECT_PLAY -> reserveDirectPlayAudioSwitch(playback, session, track);
      case HLS -> reserveHlsAudioSwitch(playback, session, track);
    };
  }

  private Outcome<TrackSwitch, AudioTrackSwitchRejection> reserveDirectPlayAudioSwitch(
      PlaybackSession playback, StreamSession session, ChosenTrack.Audio track) {
    if (session.getDirectPlayAudioTrackPosition().equals(OptionalInt.of(track.trackPosition()))) {
      return Outcome.accepted(new TrackSwitch.Unchanged());
    }

    return Outcome.accepted(reserveTrackSwitch(playback, session, track));
  }

  // A replacement audio track that ends at or before the viewer's position cannot start there. The
  // player plays any other track as a rendition itself, so the stream session plays on unless the
  // forced image track that it burns in changes with the audio's language.
  private Outcome<TrackSwitch, AudioTrackSwitchRejection> reserveHlsAudioSwitch(
      PlaybackSession playback, StreamSession session, ChosenTrack.Audio track) {
    var replacement =
        session.getReplacementAudioTracks().stream()
            .filter(candidate -> candidate.position() == track.trackPosition())
            .findFirst();
    if (replacement.isPresent() && track.position().compareTo(replacement.get().mediaEnd()) >= 0) {
      return Outcome.rejected(new AudioTrackSwitchRejection.AudioTrackEnded());
    }

    var chosenAudio = OptionalInt.of(track.trackPosition());
    var burnedIn =
        burnedInBy(
            playback,
            subtitleTrackFor(session, playback.viewerChoices.subtitleTrackChoice(), chosenAudio));
    if (replacement.isEmpty() && session.getBurnedInSubtitle().equals(burnedIn)) {
      keepRenditionAudioTrack(playback, session, track.trackPosition());
      return Outcome.accepted(new TrackSwitch.Unchanged());
    }

    return Outcome.accepted(reserveTrackSwitch(playback, session, track));
  }

  private static void keepRenditionAudioTrack(
      PlaybackSession playback, StreamSession playing, int trackPosition) {
    playback.viewerChoices = playback.viewerChoices.withAudioTrack(trackPosition);
    playback.knownMediaEnds =
        playback.knownMediaEnds.forTheRenditionAudioTrack(playing, trackPosition);
  }

  // The replaced stream session stays the current format attempt until the replacement completes,
  // so the reaper and a closing client act on it as on any other.
  private TrackSwitchId reserveReplacement(
      PlaybackSession playback, StreamSession replaced, ChosenTrack track) {
    var planned =
        FormatAttemptPlanner.planATrackSwitchBeside(UUID.randomUUID(), stateOf(playback), track);
    var trackSwitch =
        openedOnTheEarlierChoices(playback, track)
            .replacedId(replaced.getSessionId())
            .planned(planned)
            .stage(
                OpenTrackSwitch.StartingBeside.builder()
                    .replacedOutput(outputOf(replaced))
                    .heldBackFailure(Optional.empty())
                    .build())
            .build();
    playback.streamIds.add(planned.streamSessionId());
    streamOwners.put(planned.streamSessionId(), playback);
    playback.trackSwitches.open(trackSwitch, playback.current);
    return trackSwitch.id();
  }

  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> startReplacement(
      PlaybackSession playback, TrackSwitchId id) {
    var outcome =
        abandoningTheReplacementIfItThrows(playback, id, () -> createReplacement(playback, id));
    return switch (outcome) {
      case Outcome.Accepted(var session) -> completeReplacement(playback, id, session);
      case Outcome.Rejected(var failures) -> {
        abandonReplacement(playback, id, failures.getFirst());
        yield answerOf(playback, id);
      }
    };
  }

  // A transcode that cannot start fails the replacement alone, so the switch's outcome names it.
  private Outcome<StreamSession, ReplacementFailure> createReplacement(
      PlaybackSession playback, TrackSwitchId id) {
    try {
      return streamingService
          .createSession(
              commandFromTheStateOf(playback, state -> commandBeside(playback, id, state)))
          .fold(
              Outcome::accepted,
              rejections ->
                  Outcome.rejected(
                      new ReplacementFailure.StreamSessionRefused(rejections.getFirst())));
    } catch (TranscodeException failure) {
      log.warn(
          "The stream session of a track switch failed to start for playback session {}",
          playback.id,
          failure);
      return Outcome.rejected(new ReplacementFailure.StreamSessionFailed());
    }
  }

  private static CreateStreamSessionCommand commandBeside(
      PlaybackSession playback, TrackSwitchId id, PlaybackSessionState state) {
    var trackSwitch = playback.trackSwitches.find(id).orElseThrow();
    return FormatAttemptPlanner.commandForATrackSwitchBeside(
        trackSwitch.planned(), state, trackSwitch.track());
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
    switch (locked(playback, () -> endReplacement(playback, id, session))) {
      case EndedReplacement.Completed(var replacedId, var continuation) -> {
        destroyThenStartTheRecovery(replacedId, continuation);
        if (continuation.isEmpty()) {
          changed(playback);
        }
      }
      case EndedReplacement.Abandoned(var streamSessionId, var recovery) ->
          destroyThenStartTheRecovery(streamSessionId, recovery);
    }

    return answerOf(playback, id);
  }

  // Ending the replacement shares one critical section with adopting its stream session, or with
  // reserving the recovery that it held back, so no worker failure or second switch can fall
  // between them.
  private EndedReplacement endReplacement(
      PlaybackSession playback, TrackSwitchId id, StreamSession session) {
    var taken = takeReplacement(playback, id);
    if (taken.isEmpty()) {
      return new EndedReplacement.Abandoned(session.getSessionId(), Optional.empty());
    }

    var trackSwitch = taken.get();
    var failure = failureOf(playback, trackSwitch, session);
    if (failure.isPresent()) {
      forgetStream(playback, session.getSessionId());
      return endWithoutCompleting(playback, trackSwitch, failure.get());
    }

    var track = trackSwitch.track();
    keepChosenTrack(playback, track);
    playback.pendingAttemptCause = causeOf(playback, track);
    playback.startedFormatAttempts++;
    playback.lastAccessedAt = clock.instant();
    retireTheReplacedStreamSession(playback);
    streamOwners.remove(trackSwitch.replacedId(), playback);
    var encodeChoice = trackSwitch.planned().playsWhenEncoding();
    playback.encodeChoice = encodeChoice;
    adopt(playback, session, encodeChoice);
    playback.trackSwitches.replace(trackSwitch.completed());
    return new EndedReplacement.Completed(
        trackSwitch.replacedId(), continueAfterAHardwareFailureAsItStarted(playback, session));
  }

  // The stream session that a track switch or a recovery replaces is still current.
  private void retireTheReplacedStreamSession(PlaybackSession playback) {
    if (playback.current instanceof PlaybackFormatAttempt.Ready(var replaced)) {
      retire(playback, replaced);
    }
  }

  // A stream session that a track switch or a recovery replaced can still report a failure, which
  // enters the history unless the stream session found its normal end (ADR 0107).
  private void retire(PlaybackSession playback, StreamSession replaced) {
    if (replaced.getNormalEnd().isPresent()) {
      return;
    }

    var replacedId = replaced.getSessionId();
    playback.retiredStreamSessions.put(
        replacedId,
        RetiredStreamSession.builder()
            .output(outputOf(replaced))
            .playing(playback.choice)
            .startingTrackSwitch(startingTrackSwitchOf(playback, replacedId).isPresent())
            .build());
    retiredStreamOwners.put(replacedId, playback);
  }

  // The switch answers with its failure unless the failure that it held back recovers in its place.
  private EndedReplacement.Abandoned endWithoutCompleting(
      PlaybackSession playback, OpenTrackSwitch trackSwitch, ReplacementFailure failure) {
    var beside = trackSwitch.beside().orElseThrow();
    var abandoned = trackSwitch.abandoned(failure);
    playback.trackSwitches.replace(abandoned);
    var recovery =
        beside
            .heldBackFailure()
            .flatMap(
                heldBack -> reserveAfter(playback, heldBack, Optional.of(beside.replacedOutput())));
    if (recovery.isPresent()) {
      playback.trackSwitches.replace(abandoned.gaveWayToTheRecovery());
    }

    return new EndedReplacement.Abandoned(trackSwitch.planned().streamSessionId(), recovery);
  }

  // The first of these fails the replacement: a worker's failure of its stream session, a
  // subtitle track that it lacks because the stored extraction changed after the tracks were
  // listed, or the output that failed in the replaced stream session.
  private static Optional<ReplacementFailure> failureOf(
      PlaybackSession playback, OpenTrackSwitch trackSwitch, StreamSession replacement) {
    var beside = trackSwitch.beside().orElseThrow();
    if (beside.failed()) {
      return Optional.of(new ReplacementFailure.StreamSessionFailed());
    }

    if (!serves(playback, replacement, trackSwitch.track())) {
      return Optional.of(new ReplacementFailure.TrackNotServed());
    }

    if (repeatsTheFailedOutput(beside, replacement)) {
      return Optional.of(new ReplacementFailure.StreamSessionFailed());
    }

    return Optional.empty();
  }

  // A failure of the replaced stream session that the replacement held back fails the replacement
  // too only when it plays the same output: the same delivery, kind of copy, or encode.
  private static boolean repeatsTheFailedOutput(
      OpenTrackSwitch.StartingBeside beside, StreamSession replacement) {
    return beside.heldBackFailure().isPresent()
        && outputOf(replacement).equals(beside.replacedOutput());
  }

  private static boolean serves(
      PlaybackSession playback, StreamSession replacement, ChosenTrack track) {
    return switch (track) {
      case ChosenTrack.Subtitle(SubtitleTrackChoice.AtPosition(var trackPosition), var _) ->
          playsTrackAt(playback, replacement, trackPosition);
      case ChosenTrack.Audio _, ChosenTrack.Subtitle _ -> true;
    };
  }

  // An image track plays drawn into the video, or in the client's subtitle layer while the video
  // carries no other track. A text track plays as a rendition of an HLS stream session that draws
  // no other track over it.
  private static boolean playsTrackAt(
      PlaybackSession playback, StreamSession session, int trackPosition) {
    var imageTrack = session.getMediaProbe().burnedInSubtitleAt(trackPosition);
    if (imageTrack.isPresent()) {
      return burnedInBy(playback, session.getMediaProbe().subtitleTrackAt(trackPosition))
          .equals(session.getBurnedInSubtitle());
    }

    return session.getDelivery() != StreamDelivery.DIRECT_PLAY
        && session.getBurnedInSubtitle().isEmpty()
        && session.servesSubtitleTrackAt(trackPosition);
  }

  private static void keepChosenTrack(PlaybackSession playback, ChosenTrack track) {
    switch (track) {
      case ChosenTrack.Audio(var trackPosition, var position) -> {
        playback.viewerChoices = playback.viewerChoices.withAudioTrack(trackPosition, position);
        playback.knownMediaEnds = playback.knownMediaEnds.forAnotherAudioTrack();
      }
      case ChosenTrack.Subtitle(var choice, var position) ->
          playback.viewerChoices = playback.viewerChoices.withSubtitleTrack(choice, position);
    }

    forgetWhatEarlierFormatAttemptsReported(playback);
  }

  private static void startLaterFormatAttemptsAt(PlaybackSession playback, Duration position) {
    playback.viewerChoices = playback.viewerChoices.startingAt(position);
    forgetWhatEarlierFormatAttemptsReported(playback);
  }

  // The viewer is at the start position, whatever the earlier format attempts reported.
  private static void forgetWhatEarlierFormatAttemptsReported(PlaybackSession playback) {
    playback.readyAttempts.clear();
  }

  // Why the replaced stream session could not play the track itself, which only direct play
  // names. Direct play draws no text track; an encode names an image track's reason itself.
  private static Optional<DecisionReason> causeOf(PlaybackSession playback, ChosenTrack track) {
    return switch (track) {
      case ChosenTrack.Audio _ ->
          Optional.of(DecisionReason.DIRECT_PLAY_AUDIO_TRACK_NOT_SELECTABLE)
              .filter(_ -> playsTheSourceDirectly(playback));
      case ChosenTrack.Subtitle(SubtitleTrackChoice.AtPosition(var trackPosition), var _)
          when playsTheSourceDirectly(playback) && isTextTrackAt(playback, trackPosition) ->
          Optional.of(DecisionReason.DIRECT_PLAY_SUBTITLE_TRACK_NOT_DRAWN);
      case ChosenTrack.Subtitle _ -> Optional.empty();
    };
  }

  private static boolean isTextTrackAt(PlaybackSession playback, int trackPosition) {
    return playback.current instanceof PlaybackFormatAttempt.Ready(var session)
        && session.getMediaProbe().burnedInSubtitleAt(trackPosition).isEmpty();
  }

  private static boolean playsTheSourceDirectly(PlaybackSession playback) {
    return playback.current instanceof PlaybackFormatAttempt.Ready(var session)
        && session.getDelivery() == StreamDelivery.DIRECT_PLAY;
  }

  // The replacement ends here unless the playback session was discarded meanwhile. When the
  // replaced stream session failed during the replacement, every recovery from now on plays the
  // chosen track.
  private Optional<OpenTrackSwitch> takeReplacement(PlaybackSession playback, TrackSwitchId id) {
    var pending =
        playback.trackSwitches.find(id).filter(trackSwitch -> trackSwitch.beside().isPresent());
    if (!owns(playback) || pending.isEmpty()) {
      return Optional.empty();
    }

    if (pending.get().beside().orElseThrow().heldBackFailure().isPresent()) {
      keepChosenTrack(playback, pending.get().track());
    }

    return pending;
  }

  // The recovery that the replacement held back is reserved as the replacement is taken. Another
  // switch that arrives while its stream session is destroyed then finds a format attempt that
  // starts, and changes nothing.
  private void abandonReplacement(
      PlaybackSession playback, TrackSwitchId id, ReplacementFailure failure) {
    var abandoned = locked(playback, () -> abandon(playback, id, failure));
    destroyThenStartTheRecovery(abandoned.streamSessionId(), abandoned.recovery());
  }

  private EndedReplacement.Abandoned abandon(
      PlaybackSession playback, TrackSwitchId id, ReplacementFailure failure) {
    var trackSwitch = playback.trackSwitches.find(id).orElseThrow();
    var streamId = trackSwitch.planned().streamSessionId();
    forgetStream(playback, streamId);
    var taken = takeReplacement(playback, id);
    if (taken.isEmpty()) {
      playback.trackSwitches.replace(trackSwitch.abandoned(failure));
      return new EndedReplacement.Abandoned(streamId, Optional.empty());
    }

    return endWithoutCompleting(playback, taken.get(), failure);
  }

  // The replacement's stream session can hold the transcode slot that the recovery needs, so it
  // goes first. The recovery is reserved already, so it starts even when that cleanup throws.
  private void destroyThenStartTheRecovery(
      UUID streamSessionId, Optional<FormatAttemptReservation> recovery) {
    try {
      streamingService.destroySession(streamSessionId);
    } finally {
      recovery.ifPresent(this::scheduleAfterChange);
    }
  }

  // A failure that the playback session ignores outside a replacement changes nothing during one,
  // so the replacement does not hold that failure back.
  private Optional<FormatAttemptReservation> reserveOrHoldBack(
      PlaybackSession playback,
      StreamSessionFailure failure,
      Optional<FailedFormatAttempt.Output> failedOutput) {
    var retired =
        Optional.ofNullable(playback.retiredStreamSessions.get(failure.streamSessionId()));
    if (retired.isPresent()) {
      learnTheLateFailure(playback, retired.get(), failure);
      return Optional.empty();
    }

    learnTheFailedFormatAttempt(playback, failure);
    if (isIgnored(playback, failure) || deferToReplacement(playback, failure)) {
      return Optional.empty();
    }

    return reserveAfter(playback, failure, failedOutput);
  }

  // A failure enters the history as it arrives, also while a track switch replaces its stream
  // session. A switch's stream session that returns to the earlier track changed no format (ADR
  // 0106).
  private void learnTheFailedFormatAttempt(PlaybackSession playback, StreamSessionFailure failure) {
    if (isIgnored(playback, failure) || trackSwitchReturnedBy(playback, failure).isPresent()) {
      return;
    }

    failedFormatAttemptOf(failure, outputOfTheReadyAttempt(playback))
        .ifPresent(
            failed ->
                playback.formatFailureHistory.addFailedFormatAttempt(failed, playback.choice));
  }

  // The failure of a retired stream session enters the history and starts no format attempt. A
  // failure that returns a switch's stream session before its first segment adds none (ADR 0106).
  private static void learnTheLateFailure(
      PlaybackSession playback, RetiredStreamSession retired, StreamSessionFailure failure) {
    var history = playback.formatFailureHistory;
    history.addStreamsEndingEarly(streamsWithoutSamplesOf(failure));
    if (failure instanceof StreamSessionFailure.RequestedVariantHardwareEncoderFailed
        && retired.output() instanceof FailedFormatAttempt.Encode encode) {
      history.addFailedHardwareEncoder(encode.codecFamily());
    }

    if (retired.startingTrackSwitch() && returnsAStartingTrackSwitch(failure)) {
      return;
    }

    failedFormatAttemptOf(failure, Optional.of(retired.output()))
        .ifPresent(failed -> history.addFailedFormatAttempt(failed, retired.playing()));
  }

  private void forgetStream(PlaybackSession playback, UUID streamId) {
    playback.streamIds.remove(streamId);
    playback.hardwareEncoderFailedAsItStarted.remove(streamId);
    streamOwners.remove(streamId, playback);
  }

  // A worker failure of the stream session that a replacement starts fails only the replacement,
  // because the replaced stream session still plays.
  private boolean failPendingReplacement(
      PlaybackSession playback,
      StreamSessionFailure failure,
      Optional<StreamSession> failedStreamSession) {
    var pending = playback.trackSwitches.besideOn(failure.streamSessionId());
    if (pending.isEmpty()) {
      return false;
    }

    if (!isIgnoredWhileItStarts(failure, failedStreamSession)) {
      playback.trackSwitches.replace(pending.get().failedBeside());
    }

    return true;
  }

  // A copy uses no hardware encoder, so the worker's report that one failed changes nothing, for
  // the stream session that a replacement starts as for the current one.
  private static boolean isIgnoredWhileItStarts(
      StreamSessionFailure failure, Optional<StreamSession> starting) {
    return failure instanceof StreamSessionFailure.RequestedVariantHardwareEncoderFailed
        && starting
            .map(PlaybackSessionService::outputOf)
            .filter(FailedFormatAttempt.Encode.class::isInstance)
            .isEmpty();
  }

  // A format failure of the replaced stream session during a replacement waits for it, because
  // the replacement's stream session already starts and may leave the failed output.
  private boolean deferToReplacement(PlaybackSession playback, StreamSessionFailure failure) {
    var pending = playback.trackSwitches.beside();
    if (pending.isEmpty() || !isCurrentAttempt(playback, failure.streamSessionId())) {
      return false;
    }

    playback.trackSwitches.replace(pending.get().holdingBack(failure));
    return true;
  }

  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> currentSnapshot(
      PlaybackSession playback) {
    return locked(
        playback,
        () -> {
          var ended = failureThatEndedPlayback(playback);
          if (ended.isPresent()) {
            return Outcome.rejected(ended.get());
          }

          return snapshot(playback)
              .<Outcome<PlaybackSessionSnapshot, ReplacementFailure>>map(Outcome::accepted)
              .orElseGet(() -> Outcome.rejected(new ReplacementFailure.PlaybackSessionClosed()));
        });
  }

  private Optional<ReplacementFailure> failureThatEndedPlayback(PlaybackSession playback) {
    if (owns(playback)
        && playback.current instanceof PlaybackFormatAttempt.Failed(var _, var reason)) {
      return Optional.of(new ReplacementFailure.PlaybackSessionFailed(reason));
    }

    return Optional.empty();
  }

  public void close(@NonNull PlaybackSessionRequest request) {
    accessibleSession(request.playbackSessionId(), request.identity()).ifPresent(this::discard);
  }

  private Optional<PlaybackSession> accessibleSession(
      UUID playbackSessionId, AuthenticatedIdentity identity) {
    var playback = sessions.get(playbackSessionId);
    if (playback == null) {
      return Optional.empty();
    }

    if (identity.profileId() == null) {
      throw new AuthenticationRequiredException();
    }

    var owner = playback.command.identity().playbackAuthority();
    if (!identity.playbackAuthority().equals(owner)) {
      return Optional.empty();
    }

    authorityGate.requireAllowed(identity, owner);
    return Optional.of(playback);
  }

  /** Rolls back an unpublished start, including any format attempt already reserved. */
  public void abandonStart(@NonNull UUID playbackSessionId) {
    var playback = sessions.get(playbackSessionId);
    if (playback == null) {
      return;
    }

    discard(playback);
  }

  @Override
  public void close() {
    try {
      closeAll();
    } finally {
      ownedExecutor.ifPresent(ExecutorService::close);
    }
  }

  public void closeOwningStream(@NonNull UUID streamSessionId) {
    var playback = streamOwners.get(streamSessionId);
    if (playback == null) {
      return;
    }

    destroyChildren(
        removeIf(playback, current -> current.current.streamSessionId().equals(streamSessionId)));
  }

  public void closeMediaFiles(@NonNull Set<UUID> mediaFileIds) {
    discardMatching(playback -> mediaFileIds.contains(playback.command.mediaFileId()));
  }

  public void reapExpired(@NonNull Instant now, @NonNull Duration retention) {
    discardMatching(playback -> lastActivity(playback).plus(retention).isBefore(now));
  }

  public void closeAll() {
    synchronized (registration) {
      closed = true;
    }

    discardMatching(_ -> true);
  }

  private Instant lastActivity(PlaybackSession playback) {
    if (playback.current instanceof PlaybackFormatAttempt.Ready(var session)
        && session.getLastAccessedAt().isAfter(playback.lastAccessedAt)) {
      return session.getLastAccessedAt();
    }

    return playback.lastAccessedAt;
  }

  @EventListener
  public void onVideoCopyOutputMismatch(@NonNull VideoCopyOutputMismatchEvent event) {
    handleJobFailure(
        new StreamSessionFailure.CopyFailed(
            event.streamSessionId(), new PlaybackSessionFailure.OutputMismatch()));
  }

  /** A copy that ran short while a source stream still has media fails as a copy does. */
  @EventListener
  public void onCopiedVariantRanShort(@NonNull CopiedVariantRanShortEvent event) {
    handleJobFailure(
        new StreamSessionFailure.CopyFailed(
            event.streamSessionId(), new PlaybackSessionFailure.OutputMismatch()));
  }

  /**
   * A copied stream without samples fails every replacement attempt the same way, so the named
   * streams end early in the next format attempt's decision (ADR 0094).
   */
  @EventListener
  public void onCopiedStreamsWithoutSamples(@NonNull CopiedStreamsWithoutSamplesEvent event) {
    handleJobFailure(
        new StreamSessionFailure.CopiedStreamsWithoutSamples(
            event.streamSessionId(),
            event.streamIndexes(),
            event.namesCopiedVideoOrMultiplexedTrack()));
  }

  private FormatAttemptReservation reserveAfterCopiedStreamsWithoutSamples(
      PlaybackSession playback, UUID failedId, Optional<FailedFormatAttempt.Output> failedOutput) {
    var exhausted = recoveryPolicy.exhaustedBy(playback.formatFailureHistory.formatAttemptsSpent());
    if (exhausted.isPresent()) {
      return failPlayback(playback, failedId, exhausted.get());
    }

    playback.pendingAttemptCause = Optional.of(DecisionReason.COPIED_AUDIO_WITHOUT_SAMPLES);
    return reserveNextFormatAttempt(
        playback, failedId, planAfterCopiedStreamsWithoutSamples(playback, failedOutput));
  }

  // The playback session holds its ready stream session, and the streaming service holds a pending
  // one from before its job starts. A pending one that it no longer holds keeps the encode choice.
  private static PlannedStreamSession planAfterCopiedStreamsWithoutSamples(
      PlaybackSession playback, Optional<FailedFormatAttempt.Output> found) {
    var next = UUID.randomUUID();
    var state = stateOf(playback);
    if (outputOfTheReadyAttempt(playback)
        .or(() -> found)
        .filter(PlaybackSessionService::isACopy)
        .isEmpty()) {
      return FormatAttemptPlanner.planAfterCopiedStreamsWithoutSamples(next, state);
    }

    return FormatAttemptPlanner.planAfterCopiedStreamsWithoutSamplesInACopy(next, state);
  }

  private static boolean isACopy(FailedFormatAttempt.Output output) {
    return switch (output) {
      case FailedFormatAttempt.Copy _, FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase _ -> true;
      case FailedFormatAttempt.DirectPlay _, FailedFormatAttempt.Encode _ -> false;
    };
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
            event.streamSessionId(), new PlaybackSessionFailure.DolbyVisionConversionFailed()));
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
    var failedId = event.streamSessionId();
    return switch (event.failure()) {
      case OUTPUT_MISMATCH ->
          new StreamSessionFailure.TranscodeFailedTerminally(
              failedId, new PlaybackSessionFailure.OutputMismatch());
      case INVALID_SPECIFICATION ->
          new StreamSessionFailure.TranscodeFailedTerminally(
              failedId, new PlaybackSessionFailure.InvalidSpecification());
      case DOLBY_VISION_CONVERSION_FAILED ->
          new StreamSessionFailure.TranscodeFailedTerminally(
              failedId, new PlaybackSessionFailure.DolbyVisionConversionFailed());
      case SEGMENT_CAP_EXCEEDED, COPIED_STREAMS_WITHOUT_SAMPLES ->
          new StreamSessionFailure.CopyFailed(
              failedId, new PlaybackSessionFailure.OutputMismatch());
      case FIRST_SEGMENT_OPENED_LATE ->
          new StreamSessionFailure.TranscodeFailedTerminally(
              failedId, new PlaybackSessionFailure.FirstSegmentOpenedLate());
    };
  }

  private void handleJobFailure(StreamSessionFailure failure) {
    var failedId = failure.streamSessionId();
    var owner = ownerOfTheFailedStreamSession(failedId);
    if (owner.isEmpty()) {
      return;
    }

    var playback = owner.get();
    try {
      if (allowsRecovery(playback)) {
        var failedStreamSession = findFailedStreamSession(playback, failedId);
        locked(playback, () -> reserveAfterJobFailure(playback, failure, failedStreamSession))
            .ifPresent(this::scheduleAfterChange);
      }
    } catch (RuntimeException exception) {
      discardAfterFailure(playback, exception);
      log.warn("Playback recovery failed for session {}", playback.id, exception);
    }
  }

  // A track switch or a recovery adds the retired owner before it removes the current one, so a
  // lookup in this order finds the owner while it moves.
  private Optional<PlaybackSession> ownerOfTheFailedStreamSession(UUID failedId) {
    return Optional.ofNullable(streamOwners.get(failedId))
        .or(() -> Optional.ofNullable(retiredStreamOwners.get(failedId)));
  }

  private Optional<FormatAttemptReservation> reserveAfterJobFailure(
      PlaybackSession playback,
      StreamSessionFailure failure,
      Optional<StreamSession> failedStreamSession) {
    var failedId = failure.streamSessionId();
    keepTheChosenEndOfTheFailedStreamSession(playback, failedId, failedStreamSession);
    if (endedNormally(failedId)) {
      return Optional.empty();
    }

    nameStreamsEndingEarly(playback, failure);
    if (holdWhileItStarts(playback, failure, failedStreamSession)
        || failPendingReplacement(playback, failure, failedStreamSession)) {
      return Optional.empty();
    }

    return reserveOrHoldBack(
        playback, failure, failedStreamSession.map(PlaybackSessionService::outputOf));
  }

  // A hardware encoder can fail before the playback session adopts the stream session whose encode
  // it runs. The failure counts at once (ADR 0100), and the encode continues in software later.
  private boolean holdWhileItStarts(
      PlaybackSession playback,
      StreamSessionFailure failure,
      Optional<StreamSession> failedStreamSession) {
    var failedId = failure.streamSessionId();
    if (!(failure instanceof StreamSessionFailure.RequestedVariantHardwareEncoderFailed)
        || !(pending(playback, failedId) || failsReplacementStarting(playback, failedId))) {
      return false;
    }

    var encode =
        failedStreamSession
            .map(PlaybackSessionService::outputOf)
            .filter(FailedFormatAttempt.Encode.class::isInstance)
            .map(FailedFormatAttempt.Encode.class::cast);
    if (encode.isEmpty()) {
      return false;
    }

    playback.formatFailureHistory.addFailedHardwareEncoder(encode.get().codecFamily());
    playback.hardwareEncoderFailedAsItStarted.add(failedId);
    return true;
  }

  private Optional<FormatAttemptReservation> continueAfterAHardwareFailureAsItStarted(
      PlaybackSession playback, StreamSession adopted) {
    var adoptedId = adopted.getSessionId();
    if (!playback.hardwareEncoderFailedAsItStarted.remove(adoptedId)) {
      return Optional.empty();
    }

    return reserveAfter(
        playback,
        new StreamSessionFailure.RequestedVariantHardwareEncoderFailed(adoptedId),
        Optional.of(outputOf(adopted)));
  }

  // A copied stream without samples ends early in every later format attempt, including when the
  // failure only fails the stream session a pending replacement starts (ADR 0094).
  private void nameStreamsEndingEarly(PlaybackSession playback, StreamSessionFailure failure) {
    var streamsWithoutSamples = streamsWithoutSamplesOf(failure);
    if (streamsWithoutSamples.isEmpty()) {
      return;
    }

    var failedId = failure.streamSessionId();
    if (failedCurrentAttempt(playback, failedId) || failsReplacementStarting(playback, failedId)) {
      playback.formatFailureHistory.addStreamsEndingEarly(streamsWithoutSamples);
    }
  }

  private static Set<Integer> streamsWithoutSamplesOf(StreamSessionFailure failure) {
    return switch (failure) {
      case StreamSessionFailure.CopiedStreamsWithoutSamples(var _, var streamIndexes, var _) ->
          streamIndexes;
      case StreamSessionFailure.ClientReportedFormatError(var _, var _),
          StreamSessionFailure.CopyFailed(var _, var _),
          StreamSessionFailure.TranscodeFailedTerminally(var _, var _),
          StreamSessionFailure.RequestedVariantHardwareEncoderFailed(var _) ->
          Set.of();
    };
  }

  private boolean failedCurrentAttempt(PlaybackSession playback, UUID failedId) {
    return isCurrentAttempt(playback, failedId) && !endedNormally(playback);
  }

  private boolean failsReplacementStarting(PlaybackSession playback, UUID failedId) {
    return owns(playback)
        && playback
            .trackSwitches
            .besideOn(failedId)
            .flatMap(OpenTrackSwitch::beside)
            .filter(beside -> !beside.failed())
            .isPresent();
  }

  private void recover(PlaybackSession playback, StreamSessionFailure failure) {
    var reservation =
        locked(playback, () -> reserveOrHoldBack(playback, failure, Optional.empty()));
    reservation.ifPresent(this::scheduleAfterChange);
  }

  private Optional<FormatAttemptReservation> reserveAfter(
      PlaybackSession playback,
      StreamSessionFailure failure,
      Optional<FailedFormatAttempt.Output> failedOutput) {
    if (isIgnored(playback, failure)) {
      return Optional.empty();
    }

    // It retires while its track switch still starts, before the return to the earlier track.
    retireTheReplacedStreamSession(playback);
    var failedId = failure.streamSessionId();
    var returning = trackSwitchReturnedBy(playback, failure);
    if (returning.isPresent()) {
      return Optional.of(reserveTheReturnToTheEarlierChoice(playback, failedId, returning.get()));
    }

    return switch (failure) {
      case StreamSessionFailure.TranscodeFailedTerminally(var _, var reason) ->
          Optional.of(failPlayback(playback, failedId, reason));
      case StreamSessionFailure.CopiedStreamsWithoutSamples(
              var _,
              var _,
              var namesCopiedVideoOrMultiplexedTrack)
          when !namesCopiedVideoOrMultiplexedTrack ->
          Optional.of(reserveAfterCopiedStreamsWithoutSamples(playback, failedId, failedOutput));
      case StreamSessionFailure.RequestedVariantHardwareEncoderFailed _ ->
          encodeOfTheCurrentAttempt(playback)
              .map(encode -> reserveSoftwareContinuation(playback, failedId, encode));
      // Every playback choice falls back from a failed copy to another format attempt, so the
      // failure that this names ends playback only when none follows.
      case StreamSessionFailure.ClientReportedFormatError _,
          StreamSessionFailure.CopyFailed _,
          StreamSessionFailure.CopiedStreamsWithoutSamples _ ->
          failedFormatAttemptOf(failure, outputOfTheReadyAttempt(playback))
              .flatMap(failed -> reserveAfterFailedFormatAttempt(playback, failedId, failed));
    };
  }

  // A switch's stream session that fails before its first media segment returns to the earlier
  // track (ADR 0106).
  private static Optional<OpenTrackSwitch> trackSwitchReturnedBy(
      PlaybackSession playback, StreamSessionFailure failure) {
    if (!returnsAStartingTrackSwitch(failure)) {
      return Optional.empty();
    }

    return startingTrackSwitchOf(playback, failure.streamSessionId());
  }

  // Streams without samples and a failed hardware encoder recover as they would after a switch's
  // first media segment.
  private static boolean returnsAStartingTrackSwitch(StreamSessionFailure failure) {
    return switch (failure) {
      case StreamSessionFailure.ClientReportedFormatError _,
          StreamSessionFailure.CopyFailed _,
          StreamSessionFailure.TranscodeFailedTerminally _ ->
          true;
      case StreamSessionFailure.CopiedStreamsWithoutSamples _,
          StreamSessionFailure.RequestedVariantHardwareEncoderFailed _ ->
          false;
    };
  }

  // The failed format attempt that a failure names, given the output of the failed stream session
  // when it was ready.
  private static Optional<FailedFormatAttempt> failedFormatAttemptOf(
      StreamSessionFailure failure, Optional<FailedFormatAttempt.Output> readyOutput) {
    return switch (failure) {
      case StreamSessionFailure.ClientReportedFormatError(var _, var reason) ->
          Optional.of(
              failedAttempt(readyOutput, new PlaybackSessionFailure.FixedFormatFailed(reason)));
      case StreamSessionFailure.CopyFailed(var _, var reason) ->
          Optional.of(failedAttempt(readyOutput, reason));
      case StreamSessionFailure.CopiedStreamsWithoutSamples(
              var _,
              var _,
              var namesCopiedVideoOrMultiplexedTrack)
          when namesCopiedVideoOrMultiplexedTrack ->
          Optional.of(
              new FailedFormatAttempt(
                  new PlaybackSessionFailure.OutputMismatch(), new FailedFormatAttempt.Copy()));
      // A terminal failure outlives playback only when a track switch held it back or retired its
      // stream session, and a track switch starts only beside a ready stream session.
      case StreamSessionFailure.TranscodeFailedTerminally(var _, var reason) ->
          readyOutput.map(output -> new FailedFormatAttempt(reason, output));
      case StreamSessionFailure.CopiedStreamsWithoutSamples _,
          StreamSessionFailure.RequestedVariantHardwareEncoderFailed _ ->
          Optional.empty();
    };
  }

  private static Optional<FailedFormatAttempt.Output> outputOfTheReadyAttempt(
      PlaybackSession playback) {
    if (playback.current instanceof PlaybackFormatAttempt.Ready(var session)) {
      return Optional.of(outputOf(session));
    }

    return Optional.empty();
  }

  private boolean isIgnored(PlaybackSession playback, StreamSessionFailure failure) {
    if (!isCurrentAttempt(playback, failure.streamSessionId()) || endedNormally(playback)) {
      return true;
    }

    return switch (failure) {
      // The worker retries a job that FFmpeg fails, so a switch's stream session that never
      // started can reach the playback session first as the client's report (ADR 0052). The
      // client's report of any other pending stream session changes nothing.
      case StreamSessionFailure.ClientReportedFormatError(var failedId, var _) ->
          playback.current instanceof PlaybackFormatAttempt.Pending
              && startingTrackSwitchOf(playback, failedId).isEmpty();
      case StreamSessionFailure.RequestedVariantHardwareEncoderFailed(var _) ->
          encodeOfTheCurrentAttempt(playback).isEmpty();
      case StreamSessionFailure.CopyFailed(var _, var _),
          StreamSessionFailure.TranscodeFailedTerminally(var _, var _),
          StreamSessionFailure.CopiedStreamsWithoutSamples(var _, var _, var _) ->
          false;
    };
  }

  // A starting switch's failure that a track switch held back stayed out of the history. It
  // recovers here once that stream session stored its first media segment.
  private Optional<FormatAttemptReservation> reserveAfterFailedFormatAttempt(
      PlaybackSession playback, UUID failedId, FailedFormatAttempt failed) {
    playback.formatFailureHistory.addFailedFormatAttempt(failed, playback.choice);
    var spent = playback.formatFailureHistory.formatAttemptsSpent();
    return switch (recoveryPolicy.after(playback.choice, failed, spent)) {
      case NextFormatAttempt.Fail(var reason) ->
          Optional.of(failPlayback(playback, failedId, reason));
      case NextFormatAttempt.Encode encode -> {
        playback.pendingAttemptCause = Optional.of(causeOf(failed));
        yield Optional.of(
            reserveNextFormatAttempt(
                playback,
                failedId,
                FormatAttemptPlanner.planAnEncodeAfterAFailure(UUID.randomUUID(), encode)));
      }
      case NextFormatAttempt.CopyOrEncode copyOrEncode -> {
        playback.pendingAttemptCause = Optional.of(causeOf(failed));
        yield Optional.of(
            reserveNextFormatAttempt(
                playback,
                failedId,
                FormatAttemptPlanner.planACopyOrEncodeAfterAFailure(
                    UUID.randomUUID(), copyOrEncode)));
      }
      case NextFormatAttempt.CopyWithDolbyVisionStrippedOrEncode stripped -> {
        playback.pendingAttemptCause = Optional.of(DecisionReason.DOLBY_VISION_COPY_FAILED);
        yield Optional.of(
            reserveNextFormatAttempt(
                playback,
                failedId,
                FormatAttemptPlanner.planACopyWithDolbyVisionStrippedOrEncodeAfterAFailure(
                    UUID.randomUUID(), stripped)));
      }
    };
  }

  /**
   * Continues the requested variant's encode on the software encoder of the same codec family in a
   * new format attempt, which the client reopens at the same position (ADR 0044). It spends no
   * format attempt, and no worker with room for it ends the playback session.
   */
  @EventListener
  public void onRequestedVariantHardwareEncoderFailed(
      @NonNull RequestedVariantHardwareEncoderFailedEvent event) {
    handleJobFailure(
        new StreamSessionFailure.RequestedVariantHardwareEncoderFailed(event.streamSessionId()));
  }

  private FormatAttemptReservation reserveSoftwareContinuation(
      PlaybackSession playback, UUID failedId, FailedFormatAttempt.Encode encode) {
    playback.formatFailureHistory.addFailedHardwareEncoder(encode.codecFamily());
    playback.pendingAttemptCause = Optional.of(DecisionReason.HARDWARE_ENCODER_FAILED);
    var continuation =
        FormatAttemptPlanner.planASoftwareContinuation(
            UUID.randomUUID(), stateOf(playback), encode);
    playback.trackSwitches.continuedInSoftware(failedId, continuation);
    return reserveNextFormatAttempt(playback, failedId, continuation);
  }

  private static Optional<FailedFormatAttempt.Encode> encodeOfTheCurrentAttempt(
      PlaybackSession playback) {
    if (playback.current instanceof PlaybackFormatAttempt.Ready(var session)
        && outputOf(session) instanceof FailedFormatAttempt.Encode encode) {
      return Optional.of(encode);
    }

    return Optional.empty();
  }

  private static DecisionReason causeOf(FailedFormatAttempt failed) {
    return switch (failed.output()) {
      case FailedFormatAttempt.DirectPlay _ -> DecisionReason.DIRECT_PLAY_FAILED;
      case FailedFormatAttempt.Copy _, FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase _ ->
          DecisionReason.COPY_FAILED;
      case FailedFormatAttempt.Encode _ -> DecisionReason.ENCODE_FAILED;
    };
  }

  // Once the player reports that playback moved from the start position in any format attempt, the
  // client seeks the replacement itself, so the replacement starts at the beginning of the media.
  private static void forgetTheStartPositionOncePlaybackMoved(PlaybackSession playback) {
    if (playback.readyAttempts.stream()
        .anyMatch(StreamSession::hasPlaybackMovedFromTheStartPosition)) {
      playback.viewerChoices = playback.viewerChoices.withoutStartPosition();
    }
  }

  // A format attempt fails before it is ready only through a worker's report about a copy, and the
  // Dolby Vision conversion failure only from a profile 7 copy on a PQ base (#651), so that report
  // names a Dolby Vision copy on an HDR base.
  private static FailedFormatAttempt failedAttempt(
      Optional<FailedFormatAttempt.Output> readyOutput, PlaybackSessionFailure reason) {
    return new FailedFormatAttempt(
        reason, readyOutput.orElseGet(() -> outputOfAPendingCopy(reason)));
  }

  private static FailedFormatAttempt.Output outputOfAPendingCopy(PlaybackSessionFailure reason) {
    if (reason instanceof PlaybackSessionFailure.DolbyVisionConversionFailed) {
      return new FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase();
    }

    return new FailedFormatAttempt.Copy();
  }

  private static FailedFormatAttempt.Output outputOf(StreamSession session) {
    if (session.getDelivery() == StreamDelivery.DIRECT_PLAY) {
      return new FailedFormatAttempt.DirectPlay();
    }

    var decision = session.getTranscodeDecision();
    if (!decision.transcodeMode().copiesVideo()) {
      return new FailedFormatAttempt.Encode(
          decision.videoCodecFamily(), decision.videoEncodeFormat());
    }

    if (keepsDolbyVisionOnAnHdrBase(decision)) {
      return new FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase();
    }

    return new FailedFormatAttempt.Copy();
  }

  // Profiles 5 and 10.0 have no compatible base, so their copy has no stripped copy to fall back
  // to.
  private static boolean keepsDolbyVisionOnAnHdrBase(TranscodeDecision decision) {
    return decision
        .videoDolbyVisionOutput()
        .filter(output -> output.profile().compatibleBase() != CompatibleBase.NONE)
        .isPresent();
  }

  private static PlaybackSessionState stateOf(PlaybackSession playback) {
    return PlaybackSessionState.builder()
        .playing(playback.choice)
        .encodeChoice(playback.encodeChoice)
        .softwareEncodeCodecFamily(playback.softwareEncodeCodecFamily)
        .command(playback.command)
        .viewerChoices(playback.viewerChoices)
        .knownMediaEnds(playback.knownMediaEnds)
        .formatFailureHistory(playback.formatFailureHistory)
        .build();
  }

  private FormatAttemptReservation reserveNextFormatAttempt(
      PlaybackSession playback, UUID failedId, PlannedStreamSession next) {
    var childId = next.streamSessionId();
    playback.choice = next.playsWhenCopying();
    playback.encodeChoice = next.playsWhenEncoding();
    playback.softwareEncodeCodecFamily = next.softwareEncodeCodecFamily();
    playback.lastAccessedAt = clock.instant();
    playback.current = new PlaybackFormatAttempt.Pending(childId);
    if (Boolean.TRUE.equals(next.spendsAFormatAttempt())) {
      playback.formatFailureHistory.spendFormatAttempt();
    }

    playback.startedFormatAttempts++;
    playback.streamIds.add(childId);
    streamOwners.remove(failedId, playback);
    streamOwners.put(childId, playback);
    return FormatAttemptReservation.builder()
        .playback(playback)
        .retiredStreamId(failedId)
        .next(Optional.of(next))
        .build();
  }

  private boolean isCurrentAttempt(PlaybackSession playback, UUID streamId) {
    return owns(playback)
        && playback.current.streamSessionId().equals(streamId)
        && !(playback.current instanceof PlaybackFormatAttempt.Failed);
  }

  // A copy that ran short after every source stream ended ends playback normally, which wins over
  // every failure in its stream session (ADR 0052).
  private static boolean endedNormally(PlaybackSession playback) {
    return playback.current instanceof PlaybackFormatAttempt.Ready(var session)
        && session.getNormalEnd().isPresent();
  }

  private boolean endedNormally(UUID reportedStreamId) {
    return streamingService
        .findSession(reportedStreamId)
        .flatMap(StreamSession::getNormalEnd)
        .isPresent();
  }

  private FormatAttemptReservation failPlayback(
      PlaybackSession playback, UUID failedId, PlaybackSessionFailure reason) {
    playback.lastAccessedAt = clock.instant();
    playback.current = new PlaybackFormatAttempt.Failed(failedId, reason);
    streamOwners.remove(failedId, playback);
    return FormatAttemptReservation.builder()
        .playback(playback)
        .retiredStreamId(failedId)
        .next(Optional.empty())
        .build();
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
    var continuationId =
        locked(
            playback,
            () ->
                work.next()
                    .map(PlannedStreamSession::streamSessionId)
                    .filter(id -> startingTrackSwitchOf(playback, id).isPresent()));
    if (continuationId.isPresent()) {
      startTheSoftwareContinuation(work, continuationId.get());
      return;
    }

    startFormatAttempt(
        work, (refusedId, rejection) -> failAsRefused(playback, refusedId, rejection));
  }

  // A switch's software continuation that cannot start returns the earlier choices, as the
  // switch's first stream session does (ADR 0106).
  private void startTheSoftwareContinuation(FormatAttemptReservation work, UUID continuationId) {
    var playback = work.playback();
    startFormatAttempt(
        work,
        (refusedId, rejection) -> {
          if (!tryToStartTheReturnFrom(playback, continuationId)) {
            failAsRefused(playback, refusedId, rejection);
          }
        },
        failure ->
            failure instanceof TranscodeException
                && tryToStartTheReturnFrom(playback, continuationId));
  }

  // The continuation's first media segment can close the switch while the continuation starts, so
  // the return finds the switch in the critical section that reserves the return.
  private boolean tryToStartTheReturnFrom(PlaybackSession playback, UUID continuationId) {
    var returned =
        locked(
            playback,
            () ->
                startingTrackSwitchOf(playback, continuationId)
                    .flatMap(trackSwitch -> returnToTheEarlierChoice(playback, trackSwitch.id())));
    returned.ifPresent(this::startFormatAttempt);
    return returned.isPresent();
  }

  private void failAsRefused(
      PlaybackSession playback, UUID refusedId, CreateStreamSessionRejection rejection) {
    failCurrent(playback, refusedId, new PlaybackSessionFailure.CreationRejected(rejection));
  }

  private void startFormatAttempt(
      FormatAttemptReservation work, BiConsumer<UUID, CreateStreamSessionRejection> whenRefused) {
    startFormatAttempt(work, whenRefused, _ -> false);
  }

  private void startFormatAttempt(
      FormatAttemptReservation work,
      BiConsumer<UUID, CreateStreamSessionRejection> whenRefused,
      Predicate<RuntimeException> whenFailed) {
    try {
      if (!allowsRecovery(work.playback())) {
        return;
      }

      streamingService.destroySession(work.retiredStreamId());
      var pendingAttempt =
          work.next().filter(attempt -> isPending(work.playback(), attempt.streamSessionId()));
      if (pendingAttempt.isEmpty()) {
        return;
      }

      var next = pendingAttempt.orElseThrow();
      var streamId = next.streamSessionId();
      var outcome = streamingService.createSession(commandFor(work.playback(), next));
      switch (outcome) {
        case Outcome.Accepted(var session) ->
            settle(work.playback(), session, next.playsWhenEncoding());
        case Outcome.Rejected(var rejections) -> {
          whenRefused.accept(streamId, rejections.getFirst());
          streamingService.destroySession(streamId);
        }
      }
    } catch (RuntimeException failure) {
      if (whenFailed.test(failure)) {
        return;
      }

      failFormatAttempt(work, failure, false);
    }
  }

  private void failFormatAttempt(
      FormatAttemptReservation work, RuntimeException failure, boolean retireOld) {
    var nextId = work.next().map(PlannedStreamSession::streamSessionId);
    nextId.ifPresent(
        id -> failCurrent(work.playback(), id, new PlaybackSessionFailure.StartupFailed()));
    var children = new HashSet<UUID>();
    nextId.ifPresent(children::add);
    if (retireOld) {
      children.add(work.retiredStreamId());
    }

    try {
      destroyChildren(children);
    } catch (RuntimeException cleanupFailure) {
      suppress(failure, cleanupFailure);
    }

    log.warn("Format attempt failed for playback session {}", work.playback().id, failure);
  }

  private void failCurrent(PlaybackSession playback, UUID childId, PlaybackSessionFailure reason) {
    boolean failed =
        locked(
            playback,
            () -> {
              if (!pending(playback, childId)) {
                return false;
              }

              playback.current = new PlaybackFormatAttempt.Failed(childId, reason);
              streamOwners.remove(childId, playback);
              return true;
            });
    if (failed) {
      changed(playback);
    }
  }

  private CreateStreamSessionCommand commandFor(
      PlaybackSession playback, PlannedStreamSession planned) {
    return commandFromTheStateOf(
        playback, state -> FormatAttemptPlanner.commandFor(planned, state));
  }

  private CreateStreamSessionCommand commandFromTheStateOf(
      PlaybackSession playback, Function<PlaybackSessionState, CreateStreamSessionCommand> plan) {
    return locked(
        playback,
        () -> {
          // The retired format attempt can take a report until it is destroyed, just before this.
          forgetTheStartPositionOncePlaybackMoved(playback);
          return plan.apply(stateOf(playback));
        });
  }

  // Find the failed stream session before the lock, because the access check can call the
  // authorization service.
  private Optional<StreamSession> findFailedStreamSession(PlaybackSession playback, UUID streamId) {
    return streamingService.accessSession(
        PlaybackRequest.builder()
            .streamSessionId(streamId)
            .identity(playback.command.identity())
            .delivery(StreamDelivery.HLS)
            .build());
  }

  // Keep the end before reserving recovery: creation can return and retire the old session while
  // the replacement still waits in the executor's queue.
  private void keepTheChosenEndOfTheFailedStreamSession(
      PlaybackSession playback, UUID failedId, Optional<StreamSession> failedStreamSession) {
    if (!isCurrentAttempt(playback, failedId)) {
      return;
    }

    failedStreamSession
        .filter(session -> playsTheChosenAudio(playback, session))
        .ifPresent(
            session -> playback.knownMediaEnds = playback.knownMediaEnds.orTheChosenEndOf(session));
  }

  // Recovery keeps the end of a failed stream session only for the audio track that it played.
  private static boolean playsTheChosenAudio(PlaybackSession playback, StreamSession session) {
    var chosenAudio = playback.viewerChoices.audioTrackPosition();
    return chosenAudio.isEmpty()
        || chosenAudio.equals(session.getMediaProbe().sessionAudioTrackPosition());
  }

  private boolean allowsRecovery(PlaybackSession playback) {
    boolean owned = locked(playback, () -> owns(playback));
    if (!owned) {
      return false;
    }

    try {
      return switch (authorityGate.decide(
          playback.command.identity(), playback.command.identity().playbackAuthority())) {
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
    destroyChildren(removeIf(playback, _ -> true));
  }

  private void discardAfterFailure(PlaybackSession playback, RuntimeException failure) {
    try {
      discard(playback);
    } catch (RuntimeException cleanupFailure) {
      suppress(failure, cleanupFailure);
    }
  }

  private void discardMatching(Predicate<PlaybackSession> condition) {
    var children = new HashSet<UUID>();
    for (var playback : List.copyOf(sessions.values())) {
      children.addAll(removeIf(playback, condition));
    }

    destroyChildren(children);
  }

  private Set<UUID> removeIf(PlaybackSession playback, Predicate<PlaybackSession> condition) {
    var removed = removeLockedIf(playback, condition);
    if (!removed.isEmpty()) {
      changed(playback);
    }

    return removed;
  }

  private Set<UUID> removeLockedIf(PlaybackSession playback, Predicate<PlaybackSession> condition) {
    return locked(
        playback,
        () -> {
          if (!owns(playback) || !condition.test(playback)) {
            return Set.of();
          }

          sessions.remove(playback.id, playback);
          playback.streamIds.forEach(id -> streamOwners.remove(id, playback));
          playback
              .retiredStreamSessions
              .keySet()
              .forEach(id -> retiredStreamOwners.remove(id, playback));
          return Set.copyOf(playback.streamIds);
        });
  }

  private void destroyChildren(Set<UUID> children) {
    RuntimeException failure = null;
    for (var id : children) {
      try {
        streamingService.destroySession(id);
      } catch (RuntimeException cleanupFailure) {
        if (failure == null) {
          failure = cleanupFailure;
          continue;
        }

        suppress(failure, cleanupFailure);
      }
    }

    if (failure != null) {
      throw failure;
    }
  }

  private static void suppress(RuntimeException failure, RuntimeException cleanupFailure) {
    if (failure != cleanupFailure) {
      failure.addSuppressed(cleanupFailure);
    }
  }

  private void settle(
      PlaybackSession playback, StreamSession session, PlayingChoice choiceWhenEncoding) {
    var settled =
        locked(
            playback,
            () -> {
              if (!pending(playback, session.getSessionId())) {
                return Settled.REFUSED;
              }

              adopt(playback, session, choiceWhenEncoding);
              return new Settled(true, continueAfterAHardwareFailureAsItStarted(playback, session));
            });
    if (!settled.adopted()) {
      streamingService.destroySession(session.getSessionId());
      return;
    }

    settled.continuation().ifPresentOrElse(this::scheduleAfterChange, () -> changed(playback));
  }

  private record Settled(boolean adopted, Optional<FormatAttemptReservation> continuation) {
    static final Settled REFUSED = new Settled(false, Optional.empty());
  }

  private void changed(PlaybackSession playback) {
    eventPublisher.publishEvent(new PlaybackSessionChangedEvent(playback.id));
  }

  /** The activity of every open playback session. Reading it keeps no playback session open. */
  public List<PlaybackSessionActivity> activity() {
    return sessions.values().stream().map(this::activityOf).flatMap(Optional::stream).toList();
  }

  /** The activity of the playback session, or empty once it ended. */
  public Optional<PlaybackSessionActivity> activity(@NonNull UUID playbackSessionId) {
    return Optional.ofNullable(sessions.get(playbackSessionId)).flatMap(this::activityOf);
  }

  private Optional<PlaybackSessionActivity> activityOf(PlaybackSession playback) {
    return locked(
        playback,
        () -> {
          if (!owns(playback)) {
            return Optional.empty();
          }

          return Optional.of(
              PlaybackSessionActivity.builder()
                  .playbackSessionId(playback.id)
                  .authority(playback.command.identity().playbackAuthority())
                  .mediaFileId(playback.command.mediaFileId())
                  .currentFormatAttempt(playback.current)
                  .decision(lastDecisionOf(playback))
                  .build());
        });
  }

  // A decision belongs to the current format attempt only while that attempt is ready.
  private static Optional<PlaybackDecision> lastDecisionOf(PlaybackSession playback) {
    if (!(playback.current instanceof PlaybackFormatAttempt.Ready)
        || playback.decisions.isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(playback.decisions.getLast());
  }

  /** A client's timeline report changed what its playback session plays. */
  @EventListener
  public void onStreamSessionTimelineReported(@NonNull StreamSessionTimelineReportedEvent event) {
    var playback = streamOwners.get(event.streamSessionId());
    if (playback != null) {
      changed(playback);
    }
  }

  /**
   * A job attempt stored a media segment of a playback session's stream session: the stream session
   * of its current format attempt or of a pending replacement.
   */
  @EventListener
  public void onMediaSegmentStored(@NonNull MediaSegmentStoredEvent event) {
    clearTheStartingSwitch(event.streamSessionId());
    announceProducedRangeMayHaveMoved(event.streamSessionId());
  }

  // A switch's new stream session stores its first media segment, so it counts as started and a
  // later failure of it no longer returns to the earlier track (ADR 0106).
  private void clearTheStartingSwitch(UUID streamSessionId) {
    var playback = streamOwners.get(streamSessionId);
    if (playback == null) {
      return;
    }

    locked(
        playback,
        () -> {
          playback.trackSwitches.storedFirstMediaSegment(streamSessionId, playback.current);
          return true;
        });
  }

  /** The requested variant of a playback session's stream session changed. */
  @EventListener
  public void onRequestedVariantChanged(@NonNull RequestedVariantChangedEvent event) {
    announceProducedRangeMayHaveMoved(event.streamSessionId());
  }

  /**
   * The client fetched an audio rendition of another track (ADR 0043): the playback details (#751)
   * show that track's audio until the client fetches another track's audio rendition.
   */
  @EventListener
  public void onFetchedAudioTrackChanged(@NonNull FetchedAudioTrackChangedEvent event) {
    var playback = streamOwners.get(event.streamSessionId());
    if (playback == null) {
      return;
    }

    var replaced = locked(playback, () -> replaceDecisionForFetchedTrack(playback, event));
    if (replaced) {
      changed(playback);
    }
  }

  // A decision that already shows the fetched track stays as it is, so fetching the same track
  // twice announces the change once.
  private boolean replaceDecisionForFetchedTrack(
      PlaybackSession playback, FetchedAudioTrackChangedEvent event) {
    if (!owns(playback)) {
      return false;
    }

    var position = positionOfDecision(playback, event.streamSessionId());
    if (position.isEmpty()) {
      return false;
    }

    var index = position.getAsInt();
    var current = playback.decisions.get(index);
    var fetched =
        readyAttemptOf(playback, event.streamSessionId())
            .flatMap(session -> current.withFetchedAudioTrack(session, event.streamIndex()));
    if (fetched.isEmpty() || fetched.get().equals(current)) {
      return false;
    }

    playback.decisions.set(index, fetched.get());
    return true;
  }

  private static OptionalInt positionOfDecision(PlaybackSession playback, UUID streamSessionId) {
    for (var position = 0; position < playback.decisions.size(); position++) {
      if (playback.decisions.get(position).streamSessionId().equals(streamSessionId)) {
        return OptionalInt.of(position);
      }
    }

    return OptionalInt.empty();
  }

  private static Optional<StreamSession> readyAttemptOf(
      PlaybackSession playback, UUID streamSessionId) {
    return playback.readyAttempts.stream()
        .filter(session -> session.getSessionId().equals(streamSessionId))
        .findFirst();
  }

  private void announceProducedRangeMayHaveMoved(UUID streamSessionId) {
    var playback = streamOwners.get(streamSessionId);
    if (playback != null) {
      eventPublisher.publishEvent(new ProducedRangeMayHaveMovedEvent(playback.id));
    }
  }

  private static void adopt(
      PlaybackSession playback, StreamSession session, PlayingChoice choiceWhenEncoding) {
    playback.current = new PlaybackFormatAttempt.Ready(session);
    playback.knownMediaEnds = playback.knownMediaEnds.withTheChosenEndOf(session);
    playback.readyAttempts.add(session);
    playback.decisions.add(
        PlaybackDecision.of(playback.startedFormatAttempts, session, playback.pendingAttemptCause));
    // A direct-play stream session sends the source as it is and holds no transcode decision.
    if (session.getDelivery() == StreamDelivery.HLS
        && !session.getTranscodeDecision().transcodeMode().copiesVideo()) {
      playback.choice = choiceWhenEncoding;
    }
  }

  private boolean isPending(PlaybackSession playback, UUID childId) {
    return locked(playback, () -> pending(playback, childId));
  }

  private boolean pending(PlaybackSession playback, UUID childId) {
    return owns(playback)
        && playback.current instanceof PlaybackFormatAttempt.Pending(var currentId)
        && currentId.equals(childId);
  }

  private boolean owns(PlaybackSession playback) {
    return sessions.get(playback.id) == playback;
  }

  private Optional<PlaybackSessionSnapshot> snapshot(PlaybackSession playback) {
    return locked(
        playback,
        () -> {
          if (!owns(playback)) {
            return Optional.empty();
          }

          playback.lastAccessedAt = clock.instant();
          return Optional.of(
              PlaybackSessionSnapshot.builder()
                  .playbackSessionId(playback.id)
                  .formatAttemptCount(playback.formatFailureHistory.formatAttemptsSpent())
                  .maximumFormatAttempts(recoveryPolicy.maximumFormatAttempts())
                  .requestedChoice(playback.requestedChoice)
                  .playbackChoice(playback.choice.playbackChoice())
                  .formatChange(playback.choice.formatChange())
                  .offeredChoices(playback.offeredChoices)
                  .imageSubtitleTracks(playback.imageSubtitleTracks)
                  .currentFormatAttempt(playback.current)
                  .decisions(List.copyOf(playback.decisions))
                  .trackSwitchFailure(playback.trackSwitches.trackSwitchFailure(playback.current))
                  .build());
        });
  }

  private <T> T locked(PlaybackSession playback, Supplier<T> action) {
    var lock = mutexes.getMutex(playback.id);
    lock.lock();
    try {
      return action.get();
    } finally {
      lock.unlock();
    }
  }
}
