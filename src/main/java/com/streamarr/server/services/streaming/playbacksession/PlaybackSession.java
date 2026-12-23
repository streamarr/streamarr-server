package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.StreamingService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.NonNull;

class PlaybackSession {
  private final PlaybackSessionOrigin origin;
  private final Clock clock;
  private final StreamSessionOwners streamOwners;
  private final StreamingService streamingService;
  private final ReentrantLock lock = new ReentrantLock();
  // The live stream sessions behind the state's ready format attempts, for readers and for what
  // each stream session finds as it plays.
  private final Map<StreamSessionRegistration, StreamSession> liveStreamSessions = new HashMap<>();
  // Volatile, because hasClosed() reads it without the lock.
  private volatile PlaybackSessionState state;
  private Instant lastAccessedAt;

  /** A playback session whose first format attempt, {@code first}, is pending. */
  @Builder
  private PlaybackSession(
      @NonNull StartPlaybackSessionCommand command,
      @NonNull VideoQuality requestedChoice,
      @NonNull ViewerChoices viewerChoices,
      @NonNull PlannedStreamSession first,
      @NonNull Clock clock,
      @NonNull FormatRecoveryPolicy recoveryPolicy,
      @NonNull StreamingService streamingService,
      @NonNull StreamSessionOwners streamOwners) {
    this.clock = clock;
    this.streamingService = streamingService;
    this.streamOwners = streamOwners;
    lastAccessedAt = clock.instant();
    origin =
        PlaybackSessionOrigin.builder()
            .playbackSessionId(command.playbackSessionId())
            .identity(command.identity())
            .mediaFileId(command.mediaFileId())
            .requestedChoice(requestedChoice)
            .firstStreamSession(first.registration())
            .command(Optional.of(command))
            .build();
    state =
        PlaybackSessionState.startingBuilder()
            .first(first)
            .viewerChoices(viewerChoices)
            .origin(origin)
            .recoveryPolicy(recoveryPolicy)
            .build();
  }

  /**
   * The playback session that a stream request started again, whose ready format attempt plays
   * {@code playing}. It offers only the original and Auto choices (ADR 0119).
   */
  @Builder(builderMethodName = "startedAgainBuilder", builderClassName = "StartedAgainBuilder")
  private PlaybackSession(
      @NonNull UUID id,
      @NonNull AuthenticatedIdentity identity,
      @NonNull StreamSession playing,
      @NonNull Clock clock,
      @NonNull FormatRecoveryPolicy recoveryPolicy,
      @NonNull StreamingService streamingService,
      @NonNull StreamSessionOwners streamOwners) {
    this.clock = clock;
    this.streamingService = streamingService;
    this.streamOwners = streamOwners;
    lastAccessedAt = clock.instant();
    origin =
        PlaybackSessionOrigin.builder()
            .playbackSessionId(id)
            .identity(identity)
            .mediaFileId(playing.getMediaFileId())
            .requestedChoice(
                playsTheSourceVideo(playing) ? VideoQuality.ORIGINAL : VideoQuality.AUTO)
            .firstStreamSession(playing.getRegistration())
            .command(Optional.empty())
            .build();
    state = PlaybackSessionState.startedAgainOn(playing.facts(), origin, recoveryPolicy);
    keepWhatCountsWith(playing);
  }

  private static boolean playsTheSourceVideo(StreamSession session) {
    return session.getDelivery() == StreamDelivery.DIRECT_PLAY
        || session.getTranscodeDecision().transcodeMode().copiesVideo();
  }

  /** Whether a stream request started the playback session again, as after a restart. */
  boolean startedAgain() {
    return origin.startedAgain();
  }

  /** Changes the playback session as {@code event} says, and names what the service does next. */
  NextStep apply(@NonNull PlaybackSessionEvent event) {
    return locked(() -> applyNow(event));
  }

  private NextStep applyNow(PlaybackSessionEvent event) {
    var transition = state.after(event);
    state = transition.state();
    if (transition.countsAsAccess()) {
      lastAccessedAt = clock.instant();
    }

    return transition.step();
  }

  /**
   * Owns its first stream session in one step with {@code publication}, which lets others find this
   * playback session. A close between the two steps would leave the owner entry behind.
   */
  void ownItsFirstStreamSessionInOneStepWith(Runnable publication) {
    runLocked(() -> {
      streamOwners.add(origin.firstStreamSession(), this);
      publication.run();
    });
  }

  // What the stream session found so far stays the same for the whole lock section.
  private <T> T locked(Supplier<T> action) {
    lock.lock();
    var before = state;
    try {
      learnWhereTheCopyRanShort();
      return action.get();
    } finally {
      streamOwners.follow(this, before, state);
      lock.unlock();
    }
  }

  private void runLocked(Runnable action) {
    locked(() -> {
      action.run();
      return null;
    });
  }

  private void learnWhereTheCopyRanShort() {
    if (!(state.current() instanceof CurrentFormatAttempt.Ready ready)) {
      return;
    }

    var found = liveStreamSessions.get(ready.registration()).getShortCopy();
    if (!found.equals(ready.shortCopy())) {
      state = state.with(ready.knowing(found));
    }
  }

  /**
   * The streaming service started {@code session}. Whether that is {@code stillRegistered} is read
   * under the lock that a sweep takes too, so a sweep ends it before this event or after it.
   */
  NextStep started(@NonNull StreamSession session, @NonNull BooleanSupplier stillRegistered) {
    return locked(() -> {
      var step =
          applyNow(
              new PlaybackSessionEvent.StreamSessionStarted(
                  session.facts(), stillRegistered.getAsBoolean(), aNewStreamSession()));
      keepWhatCountsWith(session);
      return step;
    });
  }

  private void keepWhatCountsWith(StreamSession started) {
    liveStreamSessions.put(started.getRegistration(), started);
    liveStreamSessions.keySet().retainAll(state.streamSessionsWhoseFindingsCount());
  }

  /** The command that starts {@code first}, also after a stop that came before it. */
  CreateStreamSessionCommand commandFor(PlannedStreamSession first) {
    return locked(() -> FormatAttemptPlanner.commandFor(first, state.basis()));
  }

  /**
   * The command that starts stream session {@code registration} on what the playback session holds
   * now, or empty when no format attempt waits for it any more.
   */
  Optional<CreateStreamSessionCommand> commandFor(StreamSessionRegistration registration) {
    return locked(() -> {
      // The retired format attempt can take a report until it is destroyed, just before this.
      forgetTheStartPositionOncePlaybackMoved();
      return state.commandFor(registration);
    });
  }

  // Once the player reports that playback moved from the start position in any format attempt, the
  // client seeks the replacement itself, so the replacement starts at the beginning of the media.
  private void forgetTheStartPositionOncePlaybackMoved() {
    var moved =
        state.readyAttempts().stream()
            .map(ready -> liveStreamSessions.get(ready.registration()))
            .anyMatch(StreamSession::hasPlaybackMovedFromTheStartPosition);
    if (moved) {
      state = state.with(state.viewerChoices().withoutStartPosition());
    }
  }

  /**
   * The viewer's switch to the subtitle track {@code track} while {@code streamSessionId} plays. It
   * changes nothing while another switch starts beside the current stream session.
   */
  Outcome<TrackSwitch, SubtitleTrackSwitchRejection> switchSubtitleTrack(
      UUID streamSessionId, ChosenTrack.Subtitle track) {
    return locked(() -> reserveSubtitleTrackSwitch(streamSessionId, track));
  }

  /** Resolves the viewer's choice and reserves the switch while the same stream session plays. */
  Outcome<TrackSwitch, AudioTrackSwitchRejection> switchAudioTrack(
      UUID streamSessionId,
      SwitchPlaybackAudioTrackCommand.Selection selection,
      Duration position) {
    return locked(() -> reserveAudioTrackSwitch(streamSessionId, selection, position));
  }

  /** The call of switch {@code id} ended, also when it threw before it read an answer. */
  void answered(TrackSwitchId id) {
    runLocked(() -> markAsAnswered(id));
  }

  private void markAsAnswered(TrackSwitchId id) {
    state = state.with(state.trackSwitches().answered(id, state.current()));
  }

  /** The command that starts the stream session of switch {@code id} beside the current one. */
  CreateStreamSessionCommand commandBeside(TrackSwitchId id) {
    return locked(() -> {
      // The retired format attempt can take a report until it is destroyed, just before this.
      forgetTheStartPositionOncePlaybackMoved();
      var trackSwitch = state.trackSwitches().find(id).orElseThrow();
      return FormatAttemptPlanner.commandForATrackSwitchBeside(
          trackSwitch.planned(), state.basis(), trackSwitch.track());
    });
  }

  // The encode ends even when the switch returned to the earlier choice before its start, because
  // the switch's stream session replaced that encode as the current format attempt.
  NextStep.Retirement encodeReplacedBy(TrackSwitchId id) {
    return locked(() -> {
      var trackSwitch = state.trackSwitches().find(id).orElseThrow();
      return new NextStep.Retirement(
          trackSwitch.replaced(),
          Optional.of(trackSwitch.planned().registration()),
          NextStep.Place.IN_THE_CALL);
    });
  }

  // The answer, the snapshot that it carries and the mark that its call read it come from one
  // critical section, so no return to the earlier choice falls between them (ADR 0106).
  Outcome<PlaybackSessionSnapshot, ReplacementFailure> answerOf(TrackSwitchId id) {
    return locked(() -> {
      var answer = answerUnless(state.failureOf(state.trackSwitches().find(id).orElseThrow()));
      markAsAnswered(id);
      return answer;
    });
  }

  /** The snapshot as the answer of a track switch, or the close when the service discarded it. */
  Outcome<PlaybackSessionSnapshot, ReplacementFailure> currentSnapshot() {
    return locked(() -> answerUnless(state.whatEndedPlayback()));
  }

  /** What the playback session plays now. Reading it counts as the client's access. */
  Optional<PlaybackSessionSnapshot> snapshot() {
    return locked(this::snapshotWhileOpen);
  }

  /** Subscription deliveries leave the viewer's last access time alone. */
  Optional<PlaybackSessionSnapshot> observedState() {
    return locked(() -> isClosed() ? Optional.empty() : Optional.of(state.snapshot(shown())));
  }

  OptionalInt chosenAudioFor(StreamSession session) {
    return locked(() -> {
      if (isClosed() || !state.current().registration().equals(session.getRegistration())) {
        return OptionalInt.empty();
      }

      return state.chosenAudio();
    });
  }

  UUID id() {
    return origin.playbackSessionId();
  }

  AuthenticatedIdentity identity() {
    return origin.identity();
  }

  // Waits for an end in progress, which first removes the stream session and then closes.
  boolean isOpen() {
    return locked(() -> !isClosed());
  }

  /**
   * Whether the playback session has closed, without waiting for its lock. A track switch keeps
   * that lock while it waits for the workers.
   */
  boolean hasClosed() {
    return isClosed();
  }

  private boolean isClosed() {
    return state.isClosed();
  }

  /**
   * What the current format attempt plays, or empty once the playback session closed or while a
   * stream request starts it again.
   */
  Optional<PlaybackSessionActivity> activity() {
    return locked(() -> state.activity(shown()));
  }

  /**
   * Runs {@code removal} of the stream session {@code ending}, and closes the playback session in
   * the same step when that took the stream session of its current format attempt. The playback
   * session of a later start of the same stream session stays open.
   */
  RemovalOutcome closeInOneStepWith(
      StreamSessionRegistration ending, Supplier<Optional<StreamSession>> removal) {
    return locked(() -> {
      var removed = removal.get();
      if (removed.isEmpty() || !state.current().registration().equals(ending)) {
        return new RemovalOutcome(removed, new NextStep.DoNothing());
      }

      return new RemovalOutcome(removed, applyNow(new PlaybackSessionEvent.Closed()));
    });
  }

  record RemovalOutcome(Optional<StreamSession> removed, NextStep nextStep) {}

  /**
   * Closes the playback session when it started {@code started}, also after a later format attempt
   * replaced it. The playback session of a later start of the same stream session stays open.
   */
  NextStep closeIfItStarted(StreamSessionRegistration started) {
    return locked(() -> {
      if (!state.streamSessions().contains(started)) {
        return new NextStep.DoNothing();
      }

      return applyNow(new PlaybackSessionEvent.Closed());
    });
  }

  /** Closes the playback session while it plays one of {@code mediaFileIds}. */
  NextStep closeIfItPlaysOneOf(Set<UUID> mediaFileIds) {
    if (!mediaFileIds.contains(origin.mediaFileId())) {
      return new NextStep.DoNothing();
    }

    return apply(new PlaybackSessionEvent.Closed());
  }

  /**
   * Closes the playback session when nothing accessed it within {@code retention} of {@code now}.
   */
  NextStep closeIfInactive(Instant now, Duration retention) {
    return locked(() -> {
      if (!lastActivity().plus(retention).isBefore(now)) {
        return new NextStep.DoNothing();
      }

      return applyNow(new PlaybackSessionEvent.Closed());
    });
  }

  private Instant lastActivity() {
    if (!(state.current() instanceof CurrentFormatAttempt.Ready playing)) {
      return lastAccessedAt;
    }

    var reported = liveStreamSessions.get(playing.registration()).getLastAccessedAt();
    return reported.isAfter(lastAccessedAt) ? reported : lastAccessedAt;
  }

  private static StreamSessionRegistration aNewStreamSession() {
    return StreamSessionRegistration.forNewStreamSession();
  }

  private Outcome<TrackSwitch, SubtitleTrackSwitchRejection> reserveSubtitleTrackSwitch(
      UUID streamSessionId, ChosenTrack.Subtitle track) {
    var replacing = playbackReplacing(streamSessionId);
    if (replacing.isPresent()) {
      return Outcome.rejected(
          new SubtitleTrackSwitchRejection.StreamSessionReplaced(replacing.get()));
    }

    if (state.acceptsNoTrackSwitch()) {
      return Outcome.accepted(new TrackSwitch.Unchanged());
    }

    if (state.burnsInWithoutTheDeclaration()) {
      return Outcome.accepted(new TrackSwitch.NewPlaybackSessionNeeded());
    }

    if (state.showsAlready(track.choice())) {
      state = state.with(state.viewerChoices().withSubtitleTrack(track.choice()));
      return Outcome.accepted(new TrackSwitch.Unchanged());
    }

    if (startedAgain()) {
      return Outcome.accepted(new TrackSwitch.NewPlaybackSessionNeeded());
    }

    return Outcome.accepted(openTrackSwitch(track));
  }

  // A switch that names a replaced stream session is refused, or the client would take the answer
  // for success and lose the viewer's choice. Playback that closed or failed answers as it is.
  private Optional<PlaybackSessionSnapshot> playbackReplacing(UUID streamSessionId) {
    if (state.current() instanceof CurrentFormatAttempt.Failed
        || state.current().registration().streamSessionId().equals(streamSessionId)) {
      return Optional.empty();
    }

    return snapshotWhileOpen();
  }

  private TrackSwitch openTrackSwitch(ChosenTrack track) {
    var id = TrackSwitchId.random();
    state = state.opening(id, track, aNewStreamSession());
    if (state.trackSwitches().beside().isPresent()) {
      return new TrackSwitch.StartsBeside(id);
    }

    lastAccessedAt = clock.instant();
    return new TrackSwitch.StartsAfter(id);
  }

  private Outcome<TrackSwitch, AudioTrackSwitchRejection> reserveAudioTrackSwitch(
      UUID streamSessionId,
      SwitchPlaybackAudioTrackCommand.Selection selection,
      Duration position) {
    var replacing = playbackReplacing(streamSessionId);
    if (replacing.isPresent()) {
      return Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionReplaced(replacing.get()));
    }

    return switch (state.needOf(selection, position)) {
      case AudioTrackNeed.Refused(var rejection) -> Outcome.rejected(rejection);
      case AudioTrackNeed.Nothing() -> Outcome.accepted(new TrackSwitch.Unchanged());
      case AudioTrackNeed.AnotherPlaybackSession() ->
          Outcome.accepted(new TrackSwitch.NewPlaybackSessionNeeded());
      case AudioTrackNeed.AnotherRendition rendition ->
          Outcome.accepted(selectAudioRendition(rendition));
      case AudioTrackNeed.AnotherStreamSession need when hasEnded(need) ->
          Outcome.rejected(new AudioTrackSwitchRejection.AudioTrackEnded());
      case AudioTrackNeed.AnotherStreamSession(var track, _) ->
          Outcome.accepted(openTrackSwitch(track));
    };
  }

  private TrackSwitch selectAudioRendition(AudioTrackNeed.AnotherRendition rendition) {
    var before = state.viewerChoices().audioTrackPosition();
    state = state.choosing(rendition);
    if (state.viewerChoices().audioTrackPosition().equals(before)) {
      return new TrackSwitch.Unchanged();
    }

    return new TrackSwitch.AudioSelectionChanged();
  }

  private boolean hasEnded(AudioTrackNeed.AnotherStreamSession need) {
    var track = need.track();
    return state.endedAtOrBefore(track)
        || state
            .copiedAudioEndQueryFor(need, aNewStreamSession())
            .flatMap(query -> query.askedOf(streamingService))
            .filter(end -> track.position().compareTo(end) >= 0)
            .isPresent();
  }

  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> answerUnless(
      Optional<ReplacementFailure> failure) {
    return failure
        .<Outcome<PlaybackSessionSnapshot, ReplacementFailure>>map(Outcome::rejected)
        .orElseGet(() -> Outcome.accepted(readSnapshot()));
  }

  private Optional<PlaybackSessionSnapshot> snapshotWhileOpen() {
    if (isClosed()) {
      return Optional.empty();
    }

    return Optional.of(readSnapshot());
  }

  private PlaybackSessionSnapshot readSnapshot() {
    lastAccessedAt = clock.instant();
    return state.snapshot(shown());
  }

  // Readers get the live stream session, of which the playback session itself holds the facts.
  private PlaybackFormatAttempt shown() {
    return switch (state.current()) {
      case CurrentFormatAttempt.Pending pending ->
          new PlaybackFormatAttempt.Pending(pending.registration());
      case CurrentFormatAttempt.Ready playing ->
          new PlaybackFormatAttempt.Ready(liveStreamSessions.get(playing.registration()));
      case CurrentFormatAttempt.Failed(var registration, var reason, _) ->
          new PlaybackFormatAttempt.Failed(registration, reason);
    };
  }
}
