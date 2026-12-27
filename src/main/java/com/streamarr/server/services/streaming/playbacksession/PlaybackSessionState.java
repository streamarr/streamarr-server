package com.streamarr.server.services.streaming.playbacksession;

import static java.util.stream.Collectors.toUnmodifiableSet;

import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.LowerVariantEncode;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.playbacksession.FailedFormatAttempt.StreamSessionOutput;
import com.streamarr.server.services.streaming.playbacksession.NextStep.Announcement;
import com.streamarr.server.services.streaming.playbacksession.NextStep.EndStreamSessions;
import com.streamarr.server.services.streaming.playbacksession.NextStep.Place;
import com.streamarr.server.services.streaming.playbacksession.NextStep.Retirement;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionEvent.NotStarted;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionEvent.StreamSessionNotStarted;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionEvent.StreamSessionStarted;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionEvent.TrackSwitchRequested;
import com.streamarr.server.services.streaming.playbacksession.StreamSessionRole.StartsBeside;
import com.streamarr.server.services.streaming.playbacksession.StreamSessionRole.Unknown;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.NonNull;
import lombok.With;

/** All that a playback session knows at one moment. Every change makes another state. */
@Builder(toBuilder = true)
@With(AccessLevel.PRIVATE)
record PlaybackSessionState(
    @NonNull PlaybackSessionOrigin origin,
    @NonNull FormatRecovery formatRecovery,
    @NonNull Status status,
    @NonNull CurrentFormatAttempt current,
    @NonNull ChosenMedia chosenMedia,
    @NonNull SourceOffer offer,
    @NonNull FormatAttemptDecisions decisions,
    @NonNull OpenTrackSwitches trackSwitches,
    // A retired format attempt can still take a timeline report until its stream session ends.
    @NonNull List<StreamSessionFacts> readyAttempts,
    // Every stream session that a close ends.
    @NonNull Set<StreamSessionRegistration> streamSessions,
    // Each stream session that a track switch or a recovery replaced while it played. A failure
    // report reaches the playback session through it until the playback session closes.
    @NonNull Map<StreamSessionRegistration, RetiredStreamSession> retired) {

  enum Status {
    // A stream request started it again. It shows no activity until its stream session starts, so
    // a refused start leaves nothing in the active-streams view.
    WAITS_FOR_ITS_STREAM_SESSION,
    SHOWS_ACTIVITY,
    // The service discards the playback session. Nothing starts after that, and only what a late
    // failure or a switch's own events tell still counts.
    CLOSED
  }

  PlaybackSessionState {
    readyAttempts = List.copyOf(readyAttempts);
    streamSessions = Set.copyOf(streamSessions);
    retired = Map.copyOf(retired);
    requireRule(
        status != Status.WAITS_FOR_ITS_STREAM_SESSION || origin.startedAgain(),
        "Only a playback session that started again waits for its stream session");
    requireRule(
        !origin.startedAgain() || !(current instanceof CurrentFormatAttempt.Pending),
        "A playback session that started again plans no stream session");
    requireRule(
        streamSessions.contains(current.registration()),
        "A close ends the current format attempt's stream session too");
    requireRule(
        current instanceof CurrentFormatAttempt.Failed
            || !retired.containsKey(current.registration()),
        "A stream session that plays is not retired");
    requireRule(
        trackSwitches.beside().stream()
            .allMatch(change ->
                current instanceof CurrentFormatAttempt.Ready
                    && change.replaced().equals(current.registration())),
        "A switch starts beside the stream session that plays");
  }

  private static void requireRule(boolean holds, String rule) {
    if (!holds) {
      throw new IllegalArgumentException(rule);
    }
  }

  /**
   * The first state of a playback session whose first format attempt, {@code first}, is pending.
   */
  @Builder(builderMethodName = "startingBuilder", builderClassName = "StartingBuilder")
  private static PlaybackSessionState startingOn(
      @NonNull PlannedStreamSession first,
      @NonNull ViewerChoices viewerChoices,
      @NonNull PlaybackSessionOrigin origin,
      @NonNull FormatRecoveryPolicy recoveryPolicy) {
    return beforeAnyEvent(origin, recoveryPolicy)
        .status(Status.SHOWS_ACTIVITY)
        .current(CurrentFormatAttempt.Pending.of(first, Optional.empty()))
        .chosenMedia(ChosenMedia.startingOn(viewerChoices))
        .build();
  }

  /**
   * The state after a stream request started the playback session again on {@code playing}. It
   * offers only the original and Auto choices (ADR 0119).
   */
  static PlaybackSessionState startedAgainOn(
      @NonNull StreamSessionFacts playing,
      @NonNull PlaybackSessionOrigin origin,
      @NonNull FormatRecoveryPolicy recoveryPolicy) {
    var planned =
        FormatAttemptPlanner.planTheFirstFormatAttempt(
            playing.registration(), origin.requestedChoice());
    return beforeAnyEvent(origin, recoveryPolicy)
        .status(Status.WAITS_FOR_ITS_STREAM_SESSION)
        .current(CurrentFormatAttempt.Ready.playing(playing, planned))
        .chosenMedia(
            ChosenMedia.startingOn(
                ViewerChoices.startingOn(
                    new SubtitleTrackChoice.LanguagePreferences(), playing.startPosition())))
        .offer(
            SourceOffer.of(List.of(VideoQuality.ORIGINAL, VideoQuality.AUTO), playing.mediaProbe()))
        .build()
        .withReadyAttempt(playing, Optional.empty());
  }

  // What no event changed yet. The factories add what the playback session starts on.
  private static PlaybackSessionStateBuilder beforeAnyEvent(
      PlaybackSessionOrigin origin, FormatRecoveryPolicy recoveryPolicy) {
    return builder()
        .origin(origin)
        .formatRecovery(FormatRecovery.beforeAnyFailure(recoveryPolicy))
        .offer(SourceOffer.unknown())
        .decisions(FormatAttemptDecisions.ofTheFirstFormatAttempt())
        .trackSwitches(OpenTrackSwitches.none())
        .readyAttempts(List.of())
        .streamSessions(Set.of(origin.firstStreamSession()))
        .retired(Map.of());
  }

  /**
   * The state after {@code event}, and what the service does next. {@link PlaybackSession} keeps
   * the four conditions of a close. The service closes a start without the subtitle track that the
   * viewer named.
   */
  Transition after(@NonNull PlaybackSessionEvent event) {
    return switch (event) {
      case TrackSwitchRequested _,
          PlaybackSessionEvent.AudioTrackFetched _,
          PlaybackSessionEvent.Closed _
          when isClosed() ->
          Transition.quiet(this);
      // A client stop that came before the stream session was registered found nothing to end.
      case PlaybackSessionEvent.StartedAgain() when isClosed() ->
          Transition.endingQuietly(this, origin.firstStreamSession());
      case PlaybackSessionEvent.StreamSessionFindings(var shortCopy, var playbackMoved) ->
          Transition.quiet(knowing(shortCopy, playbackMoved));
      case StreamSessionStarted started -> afterTheStart(started);
      case StreamSessionNotStarted notStarted -> afterNoStart(notStarted);
      case PlaybackSessionEvent.FormatErrorReported reported ->
          recoveringLater(afterAFormatErrorIn(reported));
      case PlaybackSessionEvent.WorkerReportedFailure(var failure, var reported, var next) ->
          recoveringLater(afterAWorkersReport(failure, reported, next));
      case TrackSwitchRequested requested -> afterTheRequest(requested);
      case PlaybackSessionEvent.TrackSwitchAnswered(var id) ->
          Transition.quiet(withTrackSwitches(trackSwitches.answered(id, current)));
      case PlaybackSessionEvent.MediaSegmentStored(var registration) ->
          Transition.quiet(
              withTrackSwitches(trackSwitches.afterAMediaSegmentOf(registration, current)));
      case PlaybackSessionEvent.AudioTrackFetched(var registration, var streamIndex) ->
          showingTheFetchedAudioTrack(registration, streamIndex);
      case PlaybackSessionEvent.ShortCopyEndedNormally(var registration) ->
          roleOf(registration) instanceof CurrentFormatAttempt.Ready playing
                  && playing.endedNormally()
              ? Transition.announcing(this)
              : Transition.quiet(this);
      case PlaybackSessionEvent.StartedAgain() ->
          status == Status.WAITS_FOR_ITS_STREAM_SESSION
              ? Transition.announcing(withStatus(Status.SHOWS_ACTIVITY))
              : Transition.quiet(this);
      case PlaybackSessionEvent.Closed() ->
          Transition.ending(withStatus(Status.CLOSED), streamSessions, Announcement.BEFORE_THE_END);
    };
  }

  private PlaybackSessionState knowing(Optional<ShortCopy> shortCopy, boolean playbackMoved) {
    var known = knowing(shortCopy);
    return playbackMoved ? known.withChosenMedia(chosenMedia.withoutStartPosition()) : known;
  }

  private PlaybackSessionState knowing(Optional<ShortCopy> shortCopy) {
    return current instanceof CurrentFormatAttempt.Ready playing
            && !playing.shortCopy().equals(shortCopy)
        ? withCurrent(playing.knowing(shortCopy))
        : this;
  }

  boolean isClosed() {
    return status == Status.CLOSED;
  }

  /** The stream session of the current format attempt once that is ready. */
  Optional<StreamSessionFacts> playing() {
    if (current instanceof CurrentFormatAttempt.Ready ready) {
      return Optional.of(ready.streamSession());
    }

    return Optional.empty();
  }

  // The stream session that the current format attempt waits for.
  private Optional<PlannedStreamSession> awaited() {
    if (current instanceof CurrentFormatAttempt.Pending pending) {
      return Optional.of(pending.planned());
    }

    return Optional.empty();
  }

  /** The stream sessions that find something as they play which changes a later decision. */
  Set<StreamSessionRegistration> streamSessionsWhoseFindingsCount() {
    return Stream.concat(readyAttempts.stream(), playing().stream())
        .map(StreamSessionFacts::registration)
        .collect(toUnmodifiableSet());
  }

  /** The stream sessions whose events reach the playback session: what plays and what starts. */
  Set<StreamSessionRegistration> followed() {
    if (isClosed()) {
      return Set.of();
    }

    var followed = new HashSet<StreamSessionRegistration>();
    if (!(current instanceof CurrentFormatAttempt.Failed)) {
      followed.add(current.registration());
    }

    trackSwitches.beside().map(beside -> beside.planned().registration()).ifPresent(followed::add);
    return followed;
  }

  /** The replaced stream sessions whose late failures still reach the playback session. */
  Set<StreamSessionRegistration> followedForAFailure() {
    return isClosed() ? Set.of() : retired.keySet();
  }

  boolean startsBesideWhatPlays(StreamSessionRegistration registration) {
    return roleOf(registration) instanceof StartsBeside;
  }

  // The next one takes the place of the current format attempt. A stream session that played until
  // then retires, unless it found its normal end (ADR 0107).
  private PlaybackSessionState replacingCurrentWith(CurrentFormatAttempt next) {
    var replacing = withCurrent(next);
    if (!(current instanceof CurrentFormatAttempt.Ready replaced) || replaced.endedNormally()) {
      return replacing;
    }

    var withTheReplaced = new HashMap<>(retired);
    withTheReplaced.put(
        replaced.registration(),
        RetiredStreamSession.builder()
            .streamSession(replaced.streamSession())
            .playing(replaced.choice())
            .startingTrackSwitch(startingTrackSwitch().isPresent())
            .build());
    return replacing.withRetired(withTheReplaced);
  }

  private Transition afterTheStart(StreamSessionStarted event) {
    var started = event.streamSession();
    return switch (roleOf(started.registration())) {
      case StartsBeside beside -> completingOrEnding(beside, event);
      case CurrentFormatAttempt.Pending pending ->
          withSourceOfferOf(started).afterTheStartOf(pending, event);
      case CurrentFormatAttempt.Ready _, RetiredStreamSession _, Unknown _ ->
          Transition.endingQuietly(withSourceOfferOf(started), started.registration());
    };
  }

  // A ready format attempt that failed is retired too, and only that matters to its later events.
  // After a close nothing plays or starts. The failure of a retired stream session still counts,
  // because the call of a switch can ask for its command later.
  private StreamSessionRole roleOf(StreamSessionRegistration registration) {
    var earlier =
        Optional.<StreamSessionRole>ofNullable(retired.get(registration)).orElse(new Unknown());
    if (isClosed()) {
      return earlier;
    }

    var beside = trackSwitches.besideOn(registration);
    if (beside.isPresent() && current instanceof CurrentFormatAttempt.Ready playing) {
      return new StartsBeside(beside.get(), playing);
    }

    return current instanceof StreamSessionRole role && current.registration().equals(registration)
        ? role
        : earlier;
  }

  private Transition afterTheStartOf(
      CurrentFormatAttempt.Pending pending, StreamSessionStarted event) {
    var started = event.streamSession();
    // Admission can lose the padding that made the switch playable. Only this pending
    // attempt may refuse the switch and return to the earlier choice.
    var ended =
        startingTrackSwitch()
            .filter(change -> change.track() instanceof ChosenTrack.Audio)
            .filter(_ -> started.startsAtOrPastMediaEnd());
    if (ended.isPresent()) {
      var refused = ended.get().refused(new TrackSwitchError.AudioTrackEnded());
      return returningInTheCall(refused, event.next());
    }

    var adopted = adopting(started, pending).revertingIfTrackMissing(started);
    var continued = adopted.continuingAsItStarted(pending, event);
    return retiringFor(continued, Place.ON_THE_EXECUTOR, Transition::announcing);
  }

  // The switch whose stream session is the current format attempt and stored no media segment yet.
  private Optional<OpenTrackSwitch> startingTrackSwitch() {
    return trackSwitches.startingOn(current.registration());
  }

  private Transition completingOrEnding(StartsBeside beside, StreamSessionStarted event) {
    // A copy can find where every source stream ended after the switch opened.
    var now = knowingTheEndThatTheCopyFound();
    var started = event.streamSession();
    var failure =
        event.stillRegistered()
            ? trackSwitchingFrom(beside.playing()).whyItCannotComplete(beside, started)
            : Optional.<TrackSwitchError>of(new TrackSwitchError.StreamSessionFailed());
    if (failure.isPresent()) {
      return now.endingWithoutCompleting(beside, failure.get(), event.next());
    }

    var completed = now.completing(beside, started);
    var continued = completed.continuingAsItCompleted(beside.stage(), event);
    var step =
        EndStreamSessions.builder()
            .registrations(Set.of(beside.trackSwitch().replaced()))
            .announcement(Announcement.AFTER_THE_END)
            .retirement(completed.retirementIn(continued, Place.ON_THE_EXECUTOR))
            .build();
    return Transition.to(continued, step).countingAsAccess();
  }

  // The switch's stream session can hold the transcode slot that the recovery of what plays needs,
  // so it ends first.
  private Transition endingWithoutCompleting(
      StartsBeside beside, TrackSwitchError failure, StreamSessionRegistration next) {
    var abandoned = abandoning(beside, failure, next);
    var recovery = retirementIn(abandoned, Place.ON_THE_EXECUTOR);
    var step =
        EndStreamSessions.builder()
            .registrations(Set.of(beside.trackSwitch().planned().registration()))
            .announcement(recovery.isPresent() ? Announcement.AFTER_THE_END : Announcement.NONE)
            .retirement(recovery)
            .build();
    var ended = Transition.to(abandoned, step);
    return recovery.isPresent() ? ended.countingAsAccess() : ended;
  }

  private Transition afterNoStart(StreamSessionNotStarted event) {
    var registration = event.registration();
    return switch (roleOf(registration)) {
      case StartsBeside beside ->
          endingWithoutCompleting(beside, TrackSwitchError.after(event.cause()), event.next());
      case CurrentFormatAttempt.Pending pending -> afterNoStartOf(pending, event);
      case CurrentFormatAttempt.Ready _, RetiredStreamSession _, Unknown _ ->
          Transition.endingQuietly(tellingTheSwitchThatWaits(event), registration);
    };
  }

  // Its switch can still wait after a failure returned the earlier track, or after a close.
  private PlaybackSessionState tellingTheSwitchThatWaits(StreamSessionNotStarted event) {
    var beside = trackSwitches.besideOn(event.registration());
    if (beside.isPresent()) {
      return givingUp(beside.get(), TrackSwitchError.after(event.cause()));
    }

    return trackSwitches.refusedBy(event).map(this::withTrackSwitch).orElse(this);
  }

  // A switch's stream session returns to the earlier track (ADR 0106), and a software encode of PQ,
  // HLG or 10-bit SDR gives up its format (ADR 0100). One that continues an encode in place of a
  // copy gives way to that copy, also in a switch (ADR 0104).
  private Transition afterNoStartOf(
      CurrentFormatAttempt.Pending pending, StreamSessionNotStarted event) {
    var refused = trackSwitches.refusedBy(event);
    if (refused.isPresent()) {
      return returningInTheCall(refused.get(), event.next());
    }

    if (event.cause() instanceof NotStarted.ServerFailed) {
      return endingPlaybackAfter(pending, event);
    }

    var starting = startingTrackSwitch();
    if (starting.isPresent() && pending.planned().uploadBudgetCause().isEmpty()) {
      return returningInTheCall(starting.get().returnedTo(event.next()), event.next());
    }

    return retiringFor(
        formatRecovery
            .afterTheFailedContinuationOf(pending, event.cause().failure(), event.next())
            .map(withDecisions(decisions.givingOneBack())::applyingOutcome)
            .orElse(this),
        Place.ON_THE_EXECUTOR,
        _ -> endingPlaybackAfter(pending, event));
  }

  private Transition endingPlaybackAfter(
      CurrentFormatAttempt.Pending pending, StreamSessionNotStarted event) {
    return Transition.ending(
        failing(pending.whyPlaybackEndsAfter(event.cause())),
        Set.of(event.registration()),
        Announcement.BEFORE_THE_END);
  }

  // The stored extraction can change after its tracks were listed, so a switch's stream session or
  // a recovery of it can lack the named track. It plays on, and later format attempts keep the
  // earlier choice. No message takes back a switch that answered, so that one keeps its track.
  private PlaybackSessionState revertingIfTrackMissing(StreamSessionFacts started) {
    return trackSwitches
        .waitingForATrackThatIsNotIn(origin.mediaPlayedBy(started), chosenMedia.choices())
        .map(trackSwitch ->
            withChosenMedia(chosenMedia.withTheEarlierTrackOf(trackSwitch))
                .withTrackSwitch(trackSwitch.withoutItsTrack()))
        .orElse(this);
  }

  // The first stream session fixes the offer, even when a recovery replaced it.
  private PlaybackSessionState withSourceOfferOf(StreamSessionFacts started) {
    if (!started.registration().equals(origin.firstStreamSession())) {
      return this;
    }

    var choices =
        QualityLadderService.offeredChoicesFor(
            started.mediaProbe(), origin.command().orElseThrow().capabilityDeclaration());
    return withOffer(SourceOffer.of(choices, started.mediaProbe()));
  }

  // A worker reported the failure while the switch's stream session started, and that failure does
  // not fail the switch.
  private PlaybackSessionState continuingAsItCompleted(
      OpenTrackSwitch.StartingBeside stage, StreamSessionStarted event) {
    var failedLowerVariant = stage.failedLowerVariant();
    if (failedLowerVariant.isPresent()) {
      return playingTheCopyAloneAsItStarted(failedLowerVariant.get(), event);
    }

    return stage.hardwareEncoderFailed() ? continuingInSoftwareAsItStarted(event) : this;
  }

  // As for a switch, but the playback session waited for the stream session.
  private PlaybackSessionState continuingAsItStarted(
      CurrentFormatAttempt.Pending pending, StreamSessionStarted event) {
    var failedLowerVariant = pending.failedLowerVariant();
    if (failedLowerVariant.isPresent()) {
      return playingTheCopyAloneAsItStarted(failedLowerVariant.get(), event);
    }

    return pending.hardwareEncoderFailed() ? continuingInSoftwareAsItStarted(event) : this;
  }

  // A lower variant of the stream session failed before the playback session adopted it.
  private PlaybackSessionState playingTheCopyAloneAsItStarted(
      LowerVariantEncode failed, StreamSessionStarted event) {
    return recovering(
        new StreamSessionFailure.LowerVariantFailed(current.registration(), failed),
        Optional.empty(),
        event.next());
  }

  // The hardware encoder of the stream session failed before the playback session adopted it.
  private PlaybackSessionState continuingInSoftwareAsItStarted(StreamSessionStarted event) {
    return recovering(
        new StreamSessionFailure.RequestedVariantHardwareEncoderFailed(current.registration()),
        Optional.empty(),
        event.next());
  }

  // The call waits for the earlier track, because the answer names a failure of that too.
  private Transition returningInTheCall(OpenTrackSwitch ended, StreamSessionRegistration next) {
    return Transition.retiring(
        returningToTheEarlierTrackOf(ended, next),
        new Retirement(current.registration(), Optional.of(next), Place.IN_THE_CALL));
  }

  // The stream session that the switch started beside what plays takes its place.
  private PlaybackSessionState completing(StartsBeside beside, StreamSessionFacts started) {
    var trackSwitch = beside.trackSwitch();
    var track = trackSwitch.track();
    var cause = origin.mediaPlayedBy(beside.playing().streamSession()).whyDirectPlayLacks(track);
    return choosing(track)
        .withDecisions(decisions.startingAnother())
        .withTrackSwitch(trackSwitch.completed())
        .adopting(started, CurrentFormatAttempt.Pending.of(trackSwitch.planned(), cause));
  }

  // The switch ended beside what plays without completing. What plays recovers from the failure
  // that it held back for the switch.
  private PlaybackSessionState abandoning(
      StartsBeside beside, TrackSwitchError failure, StreamSessionRegistration next) {
    var trackSwitch = beside.trackSwitch();
    var abandoned = givingUp(trackSwitch, failure);
    var heldBack = beside.stage().heldBackFailure();
    if (heldBack.isEmpty()) {
      return abandoned;
    }

    // Recovery can play the chosen track in another format unless that track already ended or the
    // stored extraction lost it. In that case keep the refusal and play the earlier track at the
    // viewer's position.
    if (failure instanceof TrackSwitchError.AudioTrackEnded
        || failure instanceof TrackSwitchError.TrackNotServed) {
      return abandoned
          .startingLaterFormatAttemptsAt(trackSwitch.track().position())
          .recovering(heldBack.get(), Optional.empty(), next);
    }

    var recovered =
        abandoned.choosing(trackSwitch.track()).recovering(heldBack.get(), Optional.empty(), next);
    if (recovered.current.equals(current)) {
      return recovered;
    }

    return recovered.withTrackSwitches(recovered.trackSwitches.without(trackSwitch.id()));
  }

  private PlaybackSessionState givingUp(OpenTrackSwitch trackSwitch, TrackSwitchError failure) {
    return withoutStreamSession(trackSwitch.planned().registration())
        .withTrackSwitch(trackSwitch.abandoned(failure));
  }

  private PlaybackSessionState adopting(
      StreamSessionFacts started, CurrentFormatAttempt.Pending start) {
    var adopted = withReadyAttempt(started, start.cause());
    var ready = CurrentFormatAttempt.Ready.playing(started, start.planned());
    return adopted.replacingCurrentWith(adopted.namedByItsRange(ready, start));
  }

  // A switch remembers the delivery that its stream session actually started, for a return to the
  // earlier track before its first segment.
  private PlaybackSessionState withReadyAttempt(
      StreamSessionFacts adopted, Optional<DecisionReason> cause) {
    var admitted = chosenMedia.admittedBy(adopted);
    var switches =
        trackSwitches
            .startingOn(adopted.registration())
            .filter(change -> chosenMedia.choices().chooses(change.track()))
            .map(change -> change.withAdmittedRendition(admitted.choices().chosenRendition()))
            .map(trackSwitches::replacing)
            .orElse(trackSwitches);
    return toBuilder()
        .readyAttempts(Stream.concat(readyAttempts.stream(), Stream.of(adopted)).toList())
        .decisions(decisions.adding(adopted, cause))
        .chosenMedia(admitted)
        .trackSwitches(switches)
        .build();
  }

  // PQ or HLG that plays takes HDR_NOT_KEPT back (ADR 0106), and none plays when a failure replaces
  // it at once or when it starts at its media end. A format attempt after a failed switch whose SDR
  // never played takes it back too, and names it with its own cause when it plays SDR as well.
  private CurrentFormatAttempt.Ready namedByItsRange(
      CurrentFormatAttempt.Ready adopted, CurrentFormatAttempt.Pending start) {
    var hdrPlays =
        decisions.playsHdr()
            && !start.isReplacedOnceAdopted()
            && !adopted.streamSession().startsAtOrPastMediaEnd();
    var played = hdrPlays || start.hdrNotKeptNeverPlayed() ? adopted.withoutHdrNotKept() : adopted;
    return decisions.playsSdrWhereHdrWasKept(origin.viewerChoseHdr())
        ? played.namingHdrNotKept()
        : played;
  }

  // The next format attempt takes the current one's place and waits for its stream session.
  private PlaybackSessionState awaiting(CurrentFormatAttempt.Pending next) {
    var waiting = withStreamSession(next.registration()).replacingCurrentWith(next);
    return waiting.withDecisions(waiting.decisions.startingAnother());
  }

  /**
   * The command that starts {@code registration}, or empty when neither the current format attempt
   * nor a switch beside it waits for that stream session. A switch waits also after a close.
   */
  Optional<CreateStreamSessionCommand> commandFor(@NonNull StreamSessionRegistration registration) {
    return trackSwitches
        .besideOn(registration)
        .map(beside ->
            FormatAttemptPlanner.commandForATrackSwitchBeside(
                beside.planned(), basis(), beside.track()))
        .or(() ->
            roleOf(registration) instanceof CurrentFormatAttempt.Pending pending
                ? Optional.of(FormatAttemptPlanner.commandFor(pending.planned(), basis()))
                : Optional.empty());
  }

  // A copy that ran short after every source stream ended ends playback normally, which wins over
  // every failure in its stream session (ADR 0052).
  private boolean endedNormally() {
    return current instanceof CurrentFormatAttempt.Ready playing && playing.endedNormally();
  }

  // No call waits for a recovery.
  private Transition recoveringLater(PlaybackSessionState changed) {
    return retiringFor(changed, Place.ON_THE_EXECUTOR, Transition::quiet);
  }

  // What the service does {@code otherwise} when the current stream session does not retire.
  private Transition retiringFor(
      PlaybackSessionState changed,
      Place place,
      Function<PlaybackSessionState, Transition> otherwise) {
    return retirementIn(changed, place)
        .map(retirement -> Transition.retiring(changed, retirement))
        .orElseGet(() -> otherwise.apply(changed));
  }

  // The current format attempt's stream session retires once another one takes its place, or once
  // its failure ends playback.
  private Optional<Retirement> retirementIn(PlaybackSessionState changed, Place place) {
    var failed = changed.current instanceof CurrentFormatAttempt.Failed;
    if (current.registration().equals(changed.current.registration())
        && (!failed || current instanceof CurrentFormatAttempt.Failed)) {
      return Optional.empty();
    }

    var successor = changed.awaited().map(PlannedStreamSession::registration);
    return Optional.of(new Retirement(current.registration(), successor, place));
  }

  private PlaybackSessionState afterAFormatErrorIn(
      PlaybackSessionEvent.FormatErrorReported reported) {
    return registrationOf(reported.streamSessionId())
        .map(
            failed -> new StreamSessionFailure.ClientReportedFormatError(failed, reported.reason()))
        .map(failure -> afterAClientsReport(failure, reported))
        .orElse(this);
  }

  // Without a known variant, the failure counts as the first-listed copy's. The server knows none
  // before the first media request, or once the stream session ended.
  private PlaybackSessionState afterAClientsReport(
      StreamSessionFailure.ClientReportedFormatError failure,
      PlaybackSessionEvent.FormatErrorReported reported) {
    var encode =
        factsOf(failure.registration())
            .flatMap(session -> reported.playedVariant().flatMap(session::lowerVariantEncodeOf));
    if (encode.isPresent()) {
      return afterAFailedLowerVariant(encode.get(), failure, reported.next());
    }

    return afterAFailureOf(failure, Optional.empty(), reported.next());
  }

  // A client names a stream session by its identifier. The playback session starts each of its
  // stream sessions once, so an identifier belongs to one registration here.
  Optional<StreamSessionRegistration> registrationOf(UUID streamSessionId) {
    return streamSessions.stream()
        .filter(registration -> registration.streamSessionId().equals(streamSessionId))
        .findFirst();
  }

  private PlaybackSessionState afterAWorkersReport(
      StreamSessionFailure failure,
      ReportedStreamSession reported,
      StreamSessionRegistration next) {
    var learned = keepingTheChosenEndOf(failure.registration(), reported.streamSession());
    if (reported.endedNormally()) {
      return learned;
    }

    var encode = learned.lowerVariantThatFailed(failure, reported);
    if (encode.isPresent()) {
      return learned.afterAFailedLowerVariant(encode.get(), failure, next);
    }

    var output =
        reported
            .streamSession()
            .or(() -> factsOf(failure.registration()))
            .map(StreamSessionOutput::of);
    return learned.afterAFailureOf(failure.in(output), output, next);
  }

  // The copy's own job attempts would name the same copied streams without samples, so that failure
  // is never a lower variant's alone.
  private Optional<LowerVariantEncode> lowerVariantThatFailed(
      StreamSessionFailure failure, ReportedStreamSession reported) {
    if (failure instanceof StreamSessionFailure.CopiedStreamsWithoutSamples) {
      return Optional.empty();
    }

    var session =
        waitsForTheStartOf(failure.registration())
            ? reported.streamSession()
            : factsOf(failure.registration());
    return session.flatMap(facts -> facts.lowerVariantEncodeOf(reported.failedVariant()));
  }

  // A worker can fail a job before the playback session adopts the stream session. Only the
  // streaming service knows until then what that stream session lists.
  private boolean waitsForTheStartOf(StreamSessionRegistration registration) {
    return switch (roleOf(registration)) {
      case CurrentFormatAttempt.Pending _, StartsBeside _ -> true;
      case CurrentFormatAttempt.Ready _, RetiredStreamSession _, Unknown _ -> false;
    };
  }

  // What the playback session holds of a stream session, also once another one replaced it.
  private Optional<StreamSessionFacts> factsOf(StreamSessionRegistration registration) {
    return switch (roleOf(registration)) {
      case CurrentFormatAttempt.Ready playing -> Optional.of(playing.streamSession());
      case RetiredStreamSession retiredOne -> Optional.of(retiredOne.streamSession());
      case CurrentFormatAttempt.Pending _, StartsBeside _, Unknown _ -> Optional.empty();
    };
  }

  // No software encoder continues a lower variant, but its hardware encoder still failed for its
  // codec family (ADR 0086).
  private PlaybackSessionState afterAFailedLowerVariant(
      LowerVariantEncode encode, StreamSessionFailure failure, StreamSessionRegistration next) {
    var learned =
        failure instanceof StreamSessionFailure.RequestedVariantHardwareEncoderFailed
            ? withoutTheHardwareEncoderOf(encode.codecProfile().codecFamilyName())
            : this;
    return learned.afterAFailureOf(
        new StreamSessionFailure.LowerVariantFailed(failure.registration(), encode),
        Optional.empty(),
        next);
  }

  // Keep the end before reserving recovery: creation can return and retire the old session while
  // the replacement still waits in the executor's queue.
  private PlaybackSessionState keepingTheChosenEndOf(
      StreamSessionRegistration failedRegistration, Optional<StreamSessionFacts> failed) {
    return failed
        .filter(_ -> roleOf(failedRegistration) instanceof CurrentFormatAttempt)
        .map(session -> withChosenMedia(chosenMedia.keepingTheEndOf(session)))
        .orElse(this);
  }

  // The streaming service {@code found} what the stream session played, also before the playback
  // session adopted it. The failure of a hardware encoder counts at once. What follows it, or a
  // failed lower variant, waits for the start, which tells what the source offers (ADR 0100).
  private PlaybackSessionState afterAFailureOf(
      StreamSessionFailure failure,
      Optional<StreamSessionOutput> found,
      StreamSessionRegistration next) {
    return switch (roleOf(failure.registration())) {
      case StartsBeside beside -> afterAFailureBeside(beside, failure, found);
      case CurrentFormatAttempt.Pending pending
          when failure instanceof StreamSessionFailure.RequestedVariantHardwareEncoderFailed ->
          FailedFormatAttempt.Encode.in(found)
              .map(this::withoutTheHardwareEncoderOf)
              .map(learned ->
                  learned.withCurrent(pending.toBuilder().hardwareEncoderFailed(true).build()))
              .orElse(this);
      case CurrentFormatAttempt.Pending pending
          when failure instanceof StreamSessionFailure.LowerVariantFailed(var _, var encode) ->
          withCurrent(pending.toBuilder().failedLowerVariant(Optional.of(encode)).build());
      case CurrentFormatAttempt.Pending _, CurrentFormatAttempt.Ready _ ->
          recoveringOrHoldingBack(failure, found, next);
      case RetiredStreamSession late ->
          withFormatRecovery(formatRecovery.learningTheLateFailure(failure, late));
      case Unknown _ -> this;
    };
  }

  // The replaced stream session still plays, so the failure fails only the switch. A failed
  // hardware encoder or lower variant leaves the switch to complete.
  private PlaybackSessionState afterAFailureBeside(
      StartsBeside beside, StreamSessionFailure failure, Optional<StreamSessionOutput> found) {
    if (beside.stage().failed()) {
      return this;
    }

    var trackSwitch = beside.trackSwitch();
    return switch (failure) {
      // The next segment request reports the missing worker again.
      case StreamSessionFailure.ClientReportedFormatError _,
          StreamSessionFailure.NoWorkerRunsTheEncode _ ->
          this;
      case StreamSessionFailure.RequestedVariantHardwareEncoderFailed _ ->
          FailedFormatAttempt.Encode.in(found)
              .map(this::withoutTheHardwareEncoderOf)
              .map(learned -> learned.withTrackSwitch(trackSwitch.withAFailedHardwareEncoder()))
              .orElse(this);
      case StreamSessionFailure.LowerVariantFailed(var _, var encode) ->
          withTrackSwitch(trackSwitch.in(beside.stage().withAFailedLowerVariant(encode)));
      case StreamSessionFailure.CopyFailed _, StreamSessionFailure.TranscodeFailedTerminally _ ->
          withFormatRecovery(formatRecovery.learningFromAFailedSwitch(found))
              .withTrackSwitch(trackSwitch.failedBeside());
      case StreamSessionFailure.CopiedStreamsWithoutSamples _ ->
          withFormatRecovery(formatRecovery.learningTheStreamsEndingEarlyOf(failure))
              .withTrackSwitch(trackSwitch.failedBeside());
    };
  }

  private PlaybackSessionState withoutTheHardwareEncoderOf(FailedFormatAttempt.Encode encode) {
    return withoutTheHardwareEncoderOf(encode.codecFamily());
  }

  private PlaybackSessionState withoutTheHardwareEncoderOf(String codecFamily) {
    return withFormatRecovery(formatRecovery.withoutTheHardwareEncoderOf(codecFamily));
  }

  // A failure of the current format attempt waits while a track switch starts beside it. That
  // switch's stream session already starts and may leave the failed output.
  private PlaybackSessionState recoveringOrHoldingBack(
      StreamSessionFailure failure,
      Optional<StreamSessionOutput> found,
      StreamSessionRegistration next) {
    // What the playback session ignores outside a switch changes nothing during one either.
    if (isIgnored(failure)) {
      return this;
    }

    // A switch's stream session that returns to the earlier track changed no format (ADR 0106).
    var learned =
        withFormatRecovery(
            trackSwitchReturnedBy(failure).isPresent()
                ? formatRecovery.learningFromAFailedSwitch(current.output().or(() -> found))
                : formatRecovery.learning(failure, current));
    var beside = trackSwitches.beside();
    return beside.isPresent()
        ? learned.withTrackSwitch(beside.get().holdingBack(failure))
        : learned.recovering(failure, found, next);
  }

  private boolean isIgnored(StreamSessionFailure failure) {
    if (endedNormally()) {
      return true;
    }

    return switch (failure) {
      // The worker retries a job that FFmpeg fails, so a switch's stream session that never
      // started can reach the playback session first as the client's report (ADR 0052). The
      // client's report of any other pending stream session changes nothing.
      case StreamSessionFailure.ClientReportedFormatError _ ->
          current instanceof CurrentFormatAttempt.Pending && startingTrackSwitch().isEmpty();
      case StreamSessionFailure.RequestedVariantHardwareEncoderFailed _ ->
          FailedFormatAttempt.Encode.in(current.output()).isEmpty();
      case StreamSessionFailure.CopyFailed _,
          StreamSessionFailure.TranscodeFailedTerminally _,
          StreamSessionFailure.CopiedStreamsWithoutSamples _,
          StreamSessionFailure.LowerVariantFailed _,
          StreamSessionFailure.NoWorkerRunsTheEncode _ ->
          false;
    };
  }

  // The state after a failure of the current format attempt, which no switch holds back.
  private PlaybackSessionState recovering(
      StreamSessionFailure failure,
      Optional<StreamSessionOutput> output,
      StreamSessionRegistration next) {
    if (isIgnored(failure)) {
      return this;
    }

    // Without the declaration, only a terminal failure of the copy or the encode, which no format
    // attempt follows, changes a playback session started again. The client's own recovery starts a
    // new one (ADR 0119).
    if (origin.startedAgain()
        && !(failure instanceof StreamSessionFailure.TranscodeFailedTerminally)) {
      return this;
    }

    var returning = trackSwitchReturnedBy(failure);
    if (returning.isPresent()) {
      return returningToTheEarlierTrackOf(returning.get().returnedTo(next), next);
    }

    return applyingOutcome(formatRecovery.after(failure, current, output, next));
  }

  private PlaybackSessionState applyingOutcome(FormatRecovery.Outcome outcome) {
    var learned = withFormatRecovery(outcome.learned());
    return switch (outcome) {
      case FormatRecovery.PlaybackEnds(_, var reason) -> learned.failing(reason);
      case FormatRecovery.AnotherFormatAttempt(_, var next) -> learned.recoveringWith(next);
      case FormatRecovery.ContinueInSoftware(_, var next) ->
          learned.recoveringWith(next).continuingASwitchOn(current.registration(), next);
      case FormatRecovery.CopyAlone(_, var next) ->
          learned.recoveringWith(next).continuingASwitchOn(current.registration(), next);
    };
  }

  // The failed stream session retires as its starting switch's before that switch moves on.
  private PlaybackSessionState continuingASwitchOn(
      StreamSessionRegistration failed, CurrentFormatAttempt.Pending continuation) {
    return withTrackSwitches(trackSwitches.continuedOn(failed, continuation.planned()));
  }

  // A switch's stream session that fails before its first media segment returns to the earlier
  // track (ADR 0106).
  private Optional<OpenTrackSwitch> trackSwitchReturnedBy(StreamSessionFailure failure) {
    return startingTrackSwitch().filter(_ -> failure.returnsAStartingTrackSwitch());
  }

  private PlaybackSessionState failing(PlaybackSessionFailure reason) {
    return replacingCurrentWith(
        new CurrentFormatAttempt.Failed(current.registration(), reason, current.choice()));
  }

  // Only a recovery takes the place of a switch's return. The return itself and a new switch
  // wait for their format attempts through awaiting.
  private PlaybackSessionState recoveringWith(CurrentFormatAttempt.Pending next) {
    return withTrackSwitches(
            trackSwitches.recovered(
                current.registration(), next.registration(), chosenMedia.choices()))
        .awaiting(next);
  }

  // The next stream session plays the track before the switch at the viewer's position. {@code
  // ended} replaces the switch last, so its stream session retires as a starting switch's.
  private PlaybackSessionState returningToTheEarlierTrackOf(
      OpenTrackSwitch ended, StreamSessionRegistration next) {
    var track = ended.track();
    var earlier =
        withChosenMedia(chosenMedia.withTheEarlierTrackOf(ended))
            .withDecisions(decisions.restoringHdrPlayedFrom(ended.earlierDecisions()))
            .startingLaterFormatAttemptsAt(track.position());
    var planned = FormatAttemptPlanner.planForATrackSwitch(next, earlier.basis(), track);
    var start =
        CurrentFormatAttempt.Pending.of(planned, Optional.empty()).toBuilder()
            .hdrNotKeptNeverPlayed(namedHdrNotKeptSinceItOpened(ended))
            .build();
    return earlier.awaiting(start).withTrackSwitch(ended);
  }

  private boolean namedHdrNotKeptSinceItOpened(OpenTrackSwitch trackSwitch) {
    var hdrNotKept = Optional.of(PlaybackFormatChange.HDR_NOT_KEPT);
    return current.choice().formatChange().equals(hdrNotKept)
        && !trackSwitch.earlierFormatChange().equals(hdrNotKept);
  }

  private Transition afterTheRequest(PlaybackSessionEvent.TrackSwitchRequested requested) {
    var request = requested.request();
    var id = request.id();
    if (namesAnotherStreamSession(request.streamSessionId())) {
      var replaced = new TrackSwitchError.StreamSessionReplaced(snapshot(requested.shown()));
      return refusingAtOnce(id, replaced).countingAsAccess();
    }

    // One track switch at a time starts beside what plays.
    if (trackSwitches.beside().isPresent()
        || !(current instanceof CurrentFormatAttempt.Ready playing)) {
      return Transition.quiet(this);
    }

    return switch (trackSwitchingFrom(playing).to(request)) {
      case TrackSwitching.Refused(var failure) -> refusingAtOnce(id, failure);
      case TrackSwitching.PlaysAlready(var media) -> playingOn(media);
      case TrackSwitching.LooksUp(var audio, var query) -> Transition.lookingUp(this, audio, query);
      case TrackSwitching.NeedsAStreamSession(var track) -> starting(requested, track);
    };
  }

  private TrackSwitching trackSwitchingFrom(CurrentFormatAttempt.Ready playing) {
    return TrackSwitching.builder()
        .origin(origin)
        .playing(playing)
        .chosenMedia(chosenMedia)
        .formatFailureHistory(formatRecovery.history())
        .build();
  }

  private Transition playingOn(ChosenMedia media) {
    var before = chosenMedia.choices().audioTrackPosition();
    return media.choices().audioTrackPosition().equals(before)
        ? Transition.quiet(withChosenMedia(media))
        : Transition.announcing(withChosenMedia(media));
  }

  // A switch that names another stream session is refused, or the client would take the answer for
  // success and lose the viewer's choice. Playback that failed answers as it is.
  private boolean namesAnotherStreamSession(UUID streamSessionId) {
    return !(current instanceof CurrentFormatAttempt.Failed)
        && !current.registration().streamSessionId().equals(streamSessionId);
  }

  private Transition refusingAtOnce(TrackSwitchId id, TrackSwitchError failure) {
    return Transition.quiet(withTrackSwitches(trackSwitches.refusingAtOnce(id, failure)));
  }

  // An encode ends before its replacement starts, also when the switch returned to the earlier
  // track before that. The call waits for both, because its answer depends on them.
  private Transition starting(
      PlaybackSessionEvent.TrackSwitchRequested requested, ChosenTrack track) {
    return retiringFor(
        opening(requested, track),
        Place.IN_THE_CALL,
        opened -> Transition.startingBeside(opened, requested.request().next()));
  }

  // A copy can find where every source stream ended while it plays (ADR 0107).
  private PlaybackSessionState knowingTheEndThatTheCopyFound() {
    if (current instanceof CurrentFormatAttempt.Ready playing) {
      return withChosenMedia(chosenMedia.withTheEndFoundBy(playing.shortCopy()));
    }

    return this;
  }

  // A worker with one transcode slot refuses an encode beside another, so an encode ends before its
  // replacement, also one that only writes a lower variant beside a copy.
  private PlaybackSessionState opening(
      PlaybackSessionEvent.TrackSwitchRequested requested, ChosenTrack track) {
    var next = requested.request().next();
    var output = StreamSessionOutput.of(playing().orElseThrow());
    var before = knowingTheEndThatTheCopyFound();
    var opened = before.openedOnTheEarlierChoices(requested.request().id(), track);
    if (output instanceof FailedFormatAttempt.Encode || requested.lowerVariantRuns()) {
      return before.choosing(track).startingAfterTheEncode(opened, track, next);
    }

    return before.startingBeside(
        opened
            .planned(FormatAttemptPlanner.planForATrackSwitch(next, before.basis(), track))
            .stage(OpenTrackSwitch.StartingBeside.starting())
            .build());
  }

  // A switch keeps the choices that it found, which return when it fails as it starts.
  private OpenTrackSwitch.OpenTrackSwitchBuilder openedOnTheEarlierChoices(
      TrackSwitchId id, ChosenTrack track) {
    return OpenTrackSwitch.builder()
        .id(id)
        .track(track)
        .earlierChoices(chosenMedia.choices())
        .earlierEnds(chosenMedia.ends())
        .earlierFormatChange(current.choice().formatChange())
        .earlierDecisions(decisions)
        .replaced(current.registration());
  }

  private PlaybackSessionState startingAfterTheEncode(
      OpenTrackSwitch.OpenTrackSwitchBuilder opened,
      ChosenTrack track,
      StreamSessionRegistration next) {
    var planned = FormatAttemptPlanner.planForATrackSwitch(next, basis(), track);
    var waiting = awaiting(CurrentFormatAttempt.Pending.of(planned, Optional.empty()));
    var trackSwitch = opened.planned(planned).stage(new OpenTrackSwitch.Starting()).build();
    return waiting.withTrackSwitches(waiting.trackSwitches.opening(trackSwitch, waiting.current));
  }

  // The replaced stream session stays the current format attempt until the replacement completes,
  // so the reaper and a closing client act on it as on any other.
  private PlaybackSessionState startingBeside(OpenTrackSwitch trackSwitch) {
    return withStreamSession(trackSwitch.planned().registration())
        .withTrackSwitches(trackSwitches.opening(trackSwitch, current));
  }

  private PlaybackSessionState choosing(ChosenTrack track) {
    return playingLater(chosenMedia.choosing(track));
  }

  private PlaybackSessionState startingLaterFormatAttemptsAt(Duration position) {
    return playingLater(chosenMedia.startingAt(position));
  }

  // The viewer is at the start position, whatever the earlier format attempts reported.
  private PlaybackSessionState playingLater(ChosenMedia media) {
    return withChosenMedia(media).withReadyAttempts(List.of());
  }

  private PlaybackSessionState withStreamSession(StreamSessionRegistration started) {
    var withIt = new HashSet<>(streamSessions);
    withIt.add(started);
    return withStreamSessions(withIt);
  }

  private PlaybackSessionState withTrackSwitch(OpenTrackSwitch changed) {
    return withTrackSwitches(trackSwitches.replacing(changed));
  }

  private PlaybackSessionState withoutStreamSession(StreamSessionRegistration ended) {
    var withoutIt = new HashSet<>(streamSessions);
    withoutIt.remove(ended);
    return withStreamSessions(withoutIt);
  }

  /** What readers of the playback session get, with the current format attempt as {@code shown}. */
  PlaybackSessionSnapshot snapshot(@NonNull PlaybackFormatAttempt shown) {
    return PlaybackSessionSnapshot.builder()
        .playbackSessionId(origin.playbackSessionId())
        .formatAttemptCount(formatRecovery.history().formatAttemptsSpent())
        .maximumFormatAttempts(formatRecovery.policy().maximumFormatAttempts())
        .requestedChoice(origin.requestedChoice())
        .playbackChoice(current.choice().playbackChoice())
        .formatChange(current.choice().formatChange())
        .formatChangeCause(current.choice().formatChangeCause())
        .offeredChoices(offer.choices())
        .imageSubtitleTracks(offer.imageSubtitleTracks())
        .chosenAudioTrackPosition(chosenAudio())
        .currentFormatAttempt(shown)
        .decisions(decisions.inOrder())
        .trackSwitchFailure(trackSwitches.trackSwitchFailure(current))
        .build();
  }

  /** The audio track that the viewer chose while a format attempt is ready to play it. */
  OptionalInt chosenAudio() {
    return playing().isPresent() ? chosenMedia.choices().audioTrackPosition() : OptionalInt.empty();
  }

  /**
   * What the current format attempt plays, or empty once the playback session closed or while a
   * stream request starts it again.
   */
  Optional<PlaybackSessionActivity> activity(@NonNull PlaybackFormatAttempt shown) {
    if (status != Status.SHOWS_ACTIVITY) {
      return Optional.empty();
    }

    return Optional.of(
        PlaybackSessionActivity.builder()
            .playbackSessionId(origin.playbackSessionId())
            .authority(origin.identity().playbackAuthority())
            .mediaFileId(origin.mediaFileId())
            .currentFormatAttempt(shown)
            .decision(playing().flatMap(session -> decisions.of(session.streamSessionId())))
            .build());
  }

  private Transition showingTheFetchedAudioTrack(
      StreamSessionRegistration registration, int streamIndex) {
    var shown =
        readyAttempts.stream()
            .filter(session -> session.registration().equals(registration))
            .findFirst()
            .map(session -> decisions.showingTheFetchedAudioTrack(session, streamIndex))
            .orElse(decisions);
    return shown.equals(decisions)
        ? Transition.quiet(this)
        : Transition.announcing(withDecisions(shown));
  }

  /** Why switch {@code id} failed, or empty when what plays now is its answer. */
  Optional<TrackSwitchError> failureOf(@NonNull TrackSwitchId id) {
    return trackSwitches.failureOf(id, current, whatEndedPlayback());
  }

  private Optional<TrackSwitchError> whatEndedPlayback() {
    if (isClosed()) {
      return Optional.of(new TrackSwitchError.PlaybackSessionClosed());
    }

    if (current instanceof CurrentFormatAttempt.Failed(_, var reason, _)) {
      return Optional.of(new TrackSwitchError.PlaybackSessionFailed(reason));
    }

    return Optional.empty();
  }

  // What the next format attempt starts from.
  FormatAttemptBasis basis() {
    return FormatAttemptBasis.on(origin, current)
        .chosenMedia(chosenMedia)
        .formatFailureHistory(formatRecovery.history())
        .build();
  }
}
