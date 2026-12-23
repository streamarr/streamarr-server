package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionState.Status;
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

  /**
   * Shows the activity of a playback session started again once its stream session started. One
   * that closed meanwhile stays closed.
   */
  void streamSessionStartedAgain() {
    runLocked(() -> {
      if (state.status() == Status.WAITS_FOR_ITS_STREAM_SESSION) {
        state = state.toBuilder().status(Status.SHOWS_ACTIVITY).build();
      }
    });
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
   * The streaming service started the pending format attempt's stream session, which becomes
   * current unless another format attempt or the close replaced it meanwhile.
   */
  Settled streamSessionStarted(StreamSession session) {
    return locked(() -> {
      var started = session.facts();
      var continuation = becoming(state.afterTheStartOf(started, aNewStreamSession()));
      keepWhatCountsWith(session);
      return new Settled(state.readyAttempts().contains(started), continuation);
    });
  }

  record Settled(boolean adopted, Optional<FormatAttemptReservation> continuation) {}

  /** The streaming service refused the pending format attempt's stream session. */
  boolean streamSessionRefused(
      StreamSessionRegistration registration, CreateStreamSessionRejection rejection) {
    return locked(() -> failWhilePending(registration, state.failureThatEnds(rejection)));
  }

  /**
   * The streaming service refused the pending format attempt while it continues a PQ, HLG or 10-bit
   * SDR encode in software: the continuation, or a recovery or return after it. That encode failed
   * as after a format error during it (ADR 0100). Empty for any other format attempt.
   */
  Optional<FormatAttemptReservation> softwareContinuationRefused(
      StreamSessionRegistration registration, CreateStreamSessionRejection rejection) {
    return softwareContinuationFailed(
        registration, new PlaybackSessionFailure.CreationRejected(rejection));
  }

  /**
   * The job of the pending format attempt failed to start while it continues a PQ, HLG or 10-bit
   * SDR encode in software. That encode failed as when the streaming service refuses such a format
   * attempt (ADR 0100). Empty for any other format attempt.
   */
  Optional<FormatAttemptReservation> softwareContinuationFailedToStart(
      StreamSessionRegistration registration) {
    return softwareContinuationFailed(registration, new PlaybackSessionFailure.StartupFailed());
  }

  private Optional<FormatAttemptReservation> softwareContinuationFailed(
      StreamSessionRegistration registration, PlaybackSessionFailure failure) {
    return locked(() ->
        becoming(
            state.afterTheFailedSoftwareContinuation(registration, failure, aNewStreamSession())));
  }

  /** The pending format attempt's stream session failed to start. */
  boolean streamSessionFailedToStart(StreamSessionRegistration registration) {
    return locked(() -> failWhilePending(registration, new PlaybackSessionFailure.StartupFailed()));
  }

  // Nothing played since the format attempt was planned, so the retention counts from then.
  private boolean failWhilePending(
      StreamSessionRegistration registration, PlaybackSessionFailure reason) {
    if (!pending(registration)) {
      return false;
    }

    state = state.failing(reason);
    return true;
  }

  boolean isPending(StreamSessionRegistration registration) {
    return locked(() -> pending(registration));
  }

  private boolean pending(StreamSessionRegistration registration) {
    return state.pendingOn(registration).isPresent();
  }

  private void keepWhatCountsWith(StreamSession started) {
    liveStreamSessions.put(started.getRegistration(), started);
    liveStreamSessions.keySet().retainAll(state.streamSessionsWhoseFindingsCount());
  }

  /** The command that starts {@code planned} on what the playback session holds now. */
  CreateStreamSessionCommand commandFor(PlannedStreamSession planned) {
    return locked(() -> {
      // The retired format attempt can take a report until it is destroyed, just before this.
      forgetTheStartPositionOncePlaybackMoved();
      return FormatAttemptPlanner.commandFor(planned, state.basis());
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

  /**
   * The streaming service started the stream session of switch {@code id} beside the replaced one.
   * The switch completes, or ends without completing.
   */
  EndedReplacement replacementStarted(TrackSwitchId id, StreamSession session) {
    return locked(() -> {
      var trackSwitch = state.trackSwitches().find(id).filter(_ -> !isClosed());
      if (trackSwitch.flatMap(OpenTrackSwitch::beside).isEmpty()) {
        return new EndedReplacement.Abandoned(session.getRegistration(), Optional.empty());
      }

      return endReplacement(trackSwitch.get(), session);
    });
  }

  /** The stream session of switch {@code id} beside the replaced one did not start. */
  EndedReplacement.Abandoned replacementFailed(TrackSwitchId id, ReplacementFailure failure) {
    return locked(
        () -> endWithoutCompleting(state.trackSwitches().find(id).orElseThrow(), failure));
  }

  /** The streaming service refused the stream session of switch {@code id} after its encode. */
  Optional<FormatAttemptReservation> trackSwitchRefused(
      TrackSwitchId id, CreateStreamSessionRejection rejection) {
    return locked(() -> {
      var refused = state.trackSwitches().find(id).orElseThrow();
      var refusal = new ReplacementFailure.StreamSessionRefused(rejection);
      return becoming(state.refusing(refused, refusal, aNewStreamSession()));
    });
  }

  // A software continuation's first media segment can close its switch while the continuation
  // starts, so the return finds the switch in the critical section that reserves the return.
  Optional<FormatAttemptReservation> trackSwitchFailedToStart(
      StreamSessionRegistration failedRegistration) {
    return locked(() ->
        becoming(state.returningAfterTheFailedStartOf(failedRegistration, aNewStreamSession())));
  }

  /** Whether a switch in its {@code Starting} stage plans stream session {@code registration}. */
  boolean startsATrackSwitch(StreamSessionRegistration registration) {
    return locked(() -> state.trackSwitches().startingOn(registration).isPresent());
  }

  /** The call of switch {@code id} read its answer. */
  void answered(TrackSwitchId id) {
    runLocked(() -> state = state.with(state.trackSwitches().answered(id, state.current())));
  }

  /** A switch whose stream session stored its first media segment keeps its track (ADR 0106). */
  void firstMediaSegmentStored(StreamSessionRegistration registration) {
    runLocked(() ->
        state =
            state.with(
                state.trackSwitches().afterTheFirstMediaSegmentOf(registration, state.current())));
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
  FormatAttemptReservation formatAttemptOf(TrackSwitchId id) {
    return locked(() -> {
      var trackSwitch = state.trackSwitches().find(id).orElseThrow();
      return FormatAttemptReservation.builder()
          .playback(this)
          .retired(trackSwitch.replaced())
          .next(Optional.of(trackSwitch.planned()))
          .trackSwitch(Optional.of(id))
          .build();
    });
  }

  /** The answer of switch {@code id} after its encode ended and its stream session started. */
  Outcome<PlaybackSessionSnapshot, ReplacementFailure> answerAfterTheEncode(TrackSwitchId id) {
    return locked(() -> {
      var trackSwitch = state.trackSwitches().find(id).orElseThrow();
      if (state.playsWithoutTheTrackOf(trackSwitch)) {
        state = state.withTheEarlierTrackOf(trackSwitch);
        return Outcome.rejected(new ReplacementFailure.TrackNotServed());
      }

      return answerUnless(state.failureOf(trackSwitch));
    });
  }

  // The answer and the snapshot that it carries come from one critical section, so a return to
  // the earlier choice cannot fall between them (ADR 0106).
  Outcome<PlaybackSessionSnapshot, ReplacementFailure> answerOf(TrackSwitchId id) {
    return locked(
        () -> answerUnless(state.failureOf(state.trackSwitches().find(id).orElseThrow())));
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

  boolean playsToNormalEnd(StreamSessionRegistration registration) {
    return locked(() -> state.playsToNormalEnd(registration));
  }

  /**
   * What the current format attempt plays, or empty once the playback session closed or while a
   * stream request starts it again.
   */
  Optional<PlaybackSessionActivity> activity() {
    return locked(() -> state.activity(shown()));
  }

  /**
   * The client fetched the audio rendition at {@code streamIndex} of {@code registration}. True
   * when the decision of that stream session changed to show it.
   */
  boolean fetchedAudioTrackChanged(StreamSessionRegistration registration, int streamIndex) {
    return locked(() -> {
      var before = state.decisions();
      state = state.showingTheFetchedAudioTrack(registration, streamIndex);
      return !state.decisions().equals(before);
    });
  }

  /** Closes the playback session and names every stream session to end, or none once it closed. */
  Set<StreamSessionRegistration> close() {
    return locked(this::closeNow);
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
        return new RemovalOutcome(removed, Set.of());
      }

      return new RemovalOutcome(removed, closeNow());
    });
  }

  /** {@code streamsToEnd} names every stream session of the closed playback session. */
  record RemovalOutcome(
      Optional<StreamSession> removed, Set<StreamSessionRegistration> streamsToEnd) {}

  /**
   * Closes the playback session when it started {@code started}, also after a later format attempt
   * replaced it. The playback session of a later start of the same stream session stays open.
   */
  Set<StreamSessionRegistration> closeIfItStarted(StreamSessionRegistration started) {
    return locked(() -> {
      if (!state.streamSessions().contains(started)) {
        return Set.of();
      }

      return closeNow();
    });
  }

  /** Closes the playback session while it plays one of {@code mediaFileIds}. */
  Set<StreamSessionRegistration> closeIfItPlaysOneOf(Set<UUID> mediaFileIds) {
    return locked(() -> {
      if (!mediaFileIds.contains(origin.mediaFileId())) {
        return Set.of();
      }

      return closeNow();
    });
  }

  /**
   * Closes the playback session when nothing accessed it within {@code retention} of {@code now}.
   */
  Set<StreamSessionRegistration> closeIfInactive(Instant now, Duration retention) {
    return locked(() -> {
      if (!lastActivity().plus(retention).isBefore(now)) {
        return Set.of();
      }

      return closeNow();
    });
  }

  private Set<StreamSessionRegistration> closeNow() {
    if (isClosed()) {
      return Set.of();
    }

    state = state.toBuilder().status(Status.CLOSED).build();
    return state.streamSessions();
  }

  private Instant lastActivity() {
    if (!(state.current() instanceof CurrentFormatAttempt.Ready playing)) {
      return lastAccessedAt;
    }

    var reported = liveStreamSessions.get(playing.registration()).getLastAccessedAt();
    return reported.isAfter(lastAccessedAt) ? reported : lastAccessedAt;
  }

  /**
   * The client reported that its player could not play the format of {@code streamSessionId}. A
   * stream session that the playback session never started changes nothing.
   */
  Optional<FormatAttemptReservation> clientReportedAFormatError(
      UUID streamSessionId, PlaybackFormatFailure reason) {
    return locked(() ->
        registrationOf(streamSessionId)
            .map(failed -> new StreamSessionFailure.ClientReportedFormatError(failed, reason))
            .flatMap(failure ->
                becoming(
                    state.recoveringOrHoldingBack(
                        failure, Optional.empty(), aNewStreamSession()))));
  }

  // A client names a stream session by its identifier. The playback session starts each of its
  // stream sessions once, so an identifier belongs to one registration here.
  private Optional<StreamSessionRegistration> registrationOf(UUID streamSessionId) {
    return state.streamSessions().stream()
        .filter(registration -> registration.streamSessionId().equals(streamSessionId))
        .findFirst();
  }

  /**
   * A worker reported that a stream session failed. {@code reported} holds what the streaming
   * service held for that stream session before this lock section.
   */
  Optional<FormatAttemptReservation> workerReportedAFailure(
      StreamSessionFailure failure, ReportedStreamSession reported) {
    return locked(
        () -> becoming(state.afterAWorkersReport(failure, reported, aNewStreamSession())));
  }

  private static StreamSessionRegistration aNewStreamSession() {
    return StreamSessionRegistration.forNewStreamSession();
  }

  // A format attempt in place of another, or playback that failed, leaves the service work. It
  // counts as the client's access, so the retention starts again.
  private Optional<FormatAttemptReservation> becoming(PlaybackSessionState next) {
    var before = state.current();
    state = next;
    var failed = state.current() instanceof CurrentFormatAttempt.Failed;
    if (before.registration().equals(state.current().registration())
        && (!failed || before instanceof CurrentFormatAttempt.Failed)) {
      return Optional.empty();
    }

    lastAccessedAt = clock.instant();
    return Optional.of(
        FormatAttemptReservation.builder()
            .playback(this)
            .retired(before.registration())
            .next(state.awaited())
            .trackSwitch(Optional.empty())
            .build());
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

  // Ending the replacement shares one critical section with adopting its stream session, or with
  // reserving the recovery that it held back, so no worker failure or second switch can fall
  // between them.
  private EndedReplacement endReplacement(OpenTrackSwitch trackSwitch, StreamSession session) {
    // A copy can find where every source stream ended after the switch opened.
    state = state.knowingTheEndThatTheCopyFound();
    var started = session.facts();
    var failure = whyItCannotComplete(trackSwitch, started);
    if (failure.isPresent()) {
      return endWithoutCompleting(trackSwitch, failure.get());
    }

    lastAccessedAt = clock.instant();
    state = state.completing(trackSwitch, started);
    keepWhatCountsWith(session);
    var continuation =
        trackSwitch
            .beside()
            .filter(OpenTrackSwitch.StartingBeside::hardwareEncoderFailed)
            .flatMap(
                _ -> becoming(state.continuingInSoftwareAsItStarted(started, aNewStreamSession())));
    return new EndedReplacement.Completed(trackSwitch.replaced(), continuation);
  }

  private EndedReplacement.Abandoned endWithoutCompleting(
      OpenTrackSwitch trackSwitch, ReplacementFailure failure) {
    return new EndedReplacement.Abandoned(
        trackSwitch.planned().registration(),
        becoming(state.abandoning(trackSwitch, failure, aNewStreamSession())));
  }

  // A sweep can end a stream session that went idle before its switch completed. The sweep removes
  // it under this playback session's lock, so it ends before this check or after the switch.
  private Optional<ReplacementFailure> whyItCannotComplete(
      OpenTrackSwitch trackSwitch, StreamSessionFacts started) {
    if (streamingService.findSession(started.registration()).isEmpty()) {
      return Optional.of(new ReplacementFailure.StreamSessionFailed());
    }

    return state.whyItCannotComplete(trackSwitch, started);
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
