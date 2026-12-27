package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.PlaybackLock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.NonNull;

class PlaybackSession {
  private final PlaybackSessionOrigin origin;
  private final Clock clock;
  private final StreamSessionOwners streamOwners;
  private final ReentrantLock lock = new ReentrantLock();
  // The live stream sessions behind the state's ready format attempts, for readers and for what
  // each stream session finds as it plays.
  private final Map<StreamSessionRegistration, StreamSession> liveStreamSessions = new HashMap<>();
  private PlaybackSessionState state;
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
      @NonNull StreamSessionOwners streamOwners) {
    this.clock = clock;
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
      @NonNull StreamSessionOwners streamOwners) {
    this.clock = clock;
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

  /** The viewer asks for another track. A refusal tells what plays in the same step. */
  NextStep request(@NonNull TrackSwitchRequest request) {
    return locked(() -> applyNow(new PlaybackSessionEvent.TrackSwitchRequested(request, shown())));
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
   * Enters itself in {@code sessions} and as the owner of its first stream session in one step. A
   * close between the two would leave the owner entry behind. When another playback session holds
   * the ID, it enters nothing and returns that one.
   */
  Optional<PlaybackSession> registerOrFindHolder(
      @NonNull ConcurrentMap<UUID, PlaybackSession> sessions) {
    return locked(() -> {
      var holder = Optional.ofNullable(sessions.putIfAbsent(id(), this));
      if (holder.isEmpty()) {
        streamOwners.add(origin.firstStreamSession(), this);
      }

      return holder;
    });
  }

  private <T> T locked(Supplier<T> action) {
    var holding = PlaybackLock.PLAYBACK_SESSION.beforeTaking(lock);
    lock.lock();
    try {
      return holding.call(() -> withTheFindingsOfItsStreamSessions(action));
    } finally {
      lock.unlock();
    }
  }

  // What the stream sessions found so far stays the same for the whole lock section.
  private <T> T withTheFindingsOfItsStreamSessions(Supplier<T> action) {
    var before = state;
    try {
      applyNow(
          new PlaybackSessionEvent.StreamSessionFindings(
              whereTheCurrentCopyRanShort(), hasPlaybackMovedFromTheStartPosition()));
      return action.get();
    } finally {
      streamOwners.follow(this, before, state);
    }
  }

  private Optional<ShortCopy> whereTheCurrentCopyRanShort() {
    return state
        .playing()
        .map(playing -> liveStreamSessions.get(playing.registration()))
        .flatMap(StreamSession::getShortCopy);
  }

  // The retired format attempt can take a report until it ends, just before the next one starts.
  private boolean hasPlaybackMovedFromTheStartPosition() {
    return state.readyAttempts().stream()
        .map(ready -> liveStreamSessions.get(ready.registration()))
        .anyMatch(StreamSession::hasPlaybackMovedFromTheStartPosition);
  }

  /**
   * The streaming service started {@code session}. Whether that is {@code stillRegistered} is read
   * under the lock that a sweep takes too, so a sweep ends it before this event or after it.
   */
  NextStep started(@NonNull StreamSession session, @NonNull BooleanSupplier stillRegistered) {
    return locked(() -> {
      var registered =
          !state.startsBesideWhatPlays(session.getRegistration()) || stillRegistered.getAsBoolean();
      var step =
          applyNow(
              new PlaybackSessionEvent.StreamSessionStarted(
                  session.facts(), registered, newRegistration()));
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
   * now, or empty when nothing waits for it any more.
   */
  Optional<CreateStreamSessionCommand> commandFor(StreamSessionRegistration registration) {
    return locked(() -> state.commandFor(registration));
  }

  // Reads and marks in one locked step, with the snapshot that the answer carries. A failure
  // between two steps could return the viewer to the earlier track after the call reported success
  // (ADR 0106).
  Outcome<PlaybackSessionSnapshot, TrackSwitchError> takeAnswerTo(TrackSwitchId id) {
    return locked(() -> {
      var answer = answerTo(id);
      markAnswered(id);
      return answer;
    });
  }

  private Outcome<PlaybackSessionSnapshot, TrackSwitchError> answerTo(TrackSwitchId id) {
    return state
        .failureOf(id)
        .<Outcome<PlaybackSessionSnapshot, TrackSwitchError>>map(Outcome::rejected)
        .orElseGet(() -> Outcome.accepted(readSnapshot()));
  }

  private void markAnswered(TrackSwitchId id) {
    applyNow(new PlaybackSessionEvent.TrackSwitchAnswered(id));
  }

  /** What the playback session plays now. Reading it counts as the client's access. */
  Optional<PlaybackSessionSnapshot> snapshot() {
    return locked(() -> isClosed() ? Optional.empty() : Optional.of(readSnapshot()));
  }

  /**
   * What a report about the format attempt on {@code streamSessionId} holds, or empty once the
   * playback session closed. Reading it counts as the client's access.
   */
  Optional<ReportablePlayback> reportable(@NonNull UUID streamSessionId) {
    return locked(() -> {
      if (isClosed()) {
        return Optional.empty();
      }

      lastAccessedAt = clock.instant();
      return Optional.of(reportablePlayback(state.decidedPlaybackOf(streamSessionId)));
    });
  }

  private ReportablePlayback reportablePlayback(Optional<DecidedPlayback> decided) {
    return ReportablePlayback.builder()
        .mediaFileId(origin.mediaFileId())
        .decided(decided)
        .capabilityDeclaration(
            origin.command().map(StartPlaybackSessionCommand::capabilityDeclaration))
        .build();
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

  private static StreamSessionRegistration newRegistration() {
    return StreamSessionRegistration.forNewStreamSession();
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
