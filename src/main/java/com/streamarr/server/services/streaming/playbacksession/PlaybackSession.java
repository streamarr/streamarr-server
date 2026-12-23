package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.ShortCopy;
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

  /** The viewer asks for another track. A refusal tells what plays in the same step. */
  NextStep request(@NonNull TrackSwitchRequest request) {
    return locked(() -> {
      var asked =
          request instanceof TrackSwitchRequest.Audio audio
              ? knowingWhereTheCopiedAudioEnds(audio)
              : request;
      return applyNow(new PlaybackSessionEvent.TrackSwitchRequested(asked, shown()));
    });
  }

  private TrackSwitchRequest knowingWhereTheCopiedAudioEnds(TrackSwitchRequest.Audio request) {
    var end =
        state.copiedAudioEndQueryFor(request).flatMap(query -> query.askedOf(streamingService));
    return request.toBuilder().copiedAudioEnd(end).build();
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
    locked(() -> {
      streamOwners.add(origin.firstStreamSession(), this);
      publication.run();
      return null;
    });
  }

  // What the stream sessions found so far stays the same for the whole lock section.
  private <T> T locked(Supplier<T> action) {
    lock.lock();
    var before = state;
    try {
      applyNow(
          new PlaybackSessionEvent.StreamSessionsFound(
              whereTheCurrentCopyRanShort(), hasPlaybackMovedFromTheStartPosition()));
      return action.get();
    } finally {
      streamOwners.follow(this, before, state);
      lock.unlock();
    }
  }

  private Optional<ShortCopy> whereTheCurrentCopyRanShort() {
    return state
        .playing()
        .map(playing -> liveStreamSessions.get(playing.registration()))
        .flatMap(StreamSession::getShortCopy);
  }

  // The retired format attempt can take a report until it is destroyed, just before the next one
  // starts.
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
          state.trackSwitchBesideOn(session.getRegistration()).isEmpty()
              || stillRegistered.getAsBoolean();
      var step =
          applyNow(
              new PlaybackSessionEvent.StreamSessionStarted(
                  session.facts(), registered, aNewStreamSession()));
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

  // The answer, the snapshot that it carries and the mark that its call read it come from one
  // critical section, so no return to the earlier choice falls between them (ADR 0106).
  Outcome<PlaybackSessionSnapshot, TrackSwitchError> answerTo(TrackSwitchId id) {
    return locked(() -> {
      var answer =
          state
              .failureOf(id)
              .<Outcome<PlaybackSessionSnapshot, TrackSwitchError>>map(Outcome::rejected)
              .orElseGet(() -> Outcome.accepted(readSnapshot()));
      applyNow(new PlaybackSessionEvent.TrackSwitchAnswered(id));
      return answer;
    });
  }

  /** What the playback session plays now. Reading it counts as the client's access. */
  Optional<PlaybackSessionSnapshot> snapshot() {
    return locked(() -> isClosed() ? Optional.empty() : Optional.of(readSnapshot()));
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
