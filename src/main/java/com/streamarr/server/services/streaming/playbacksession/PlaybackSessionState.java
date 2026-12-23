package com.streamarr.server.services.streaming.playbacksession;

import static java.util.stream.Collectors.toUnmodifiableSet;

import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.DynamicRangeChoice;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.ViewerLimits;
import com.streamarr.server.services.streaming.playbacksession.FailedFormatAttempt.StreamSessionOutput;
import com.streamarr.server.services.streaming.playbacksession.NextStep.Announcement;
import com.streamarr.server.services.streaming.playbacksession.NextStep.Place;
import com.streamarr.server.services.streaming.playbacksession.NextStep.Retirement;
import com.streamarr.server.services.streaming.playbacksession.NextStep.StopStreamSessions;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionEvent.NotStarted;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionEvent.StreamSessionNotStarted;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionEvent.StreamSessionStarted;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionEvent.TrackSwitchRequested;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;

/** All that a playback session knows at one moment. Every change makes another state. */
@Builder(toBuilder = true)
record PlaybackSessionState(
    @NonNull PlaybackSessionOrigin origin,
    @NonNull FormatRecoveryPolicy recoveryPolicy,
    @NonNull Status status,
    @NonNull CurrentFormatAttempt current,
    // The tracks that every later format attempt plays, and the start position where it starts
    // until playback moves from it.
    @NonNull ViewerChoices viewerChoices,
    @NonNull KnownMediaEnds knownMediaEnds,
    @NonNull SourceOffer offer,
    @NonNull FormatFailureHistory formatFailureHistory,
    @NonNull FormatAttemptDecisions decisions,
    @NonNull OpenTrackSwitches trackSwitches,
    // A retired format attempt can still take a timeline report until its stream session ends.
    @NonNull List<StreamSessionFacts> readyAttempts,
    // Every stream session that a close ends.
    @NonNull Set<StreamSessionRegistration> streamSessions,
    // Each stream session that a track switch or a recovery replaced while it played. A failure
    // report reaches the playback session through it until the playback session closes.
    @NonNull Map<StreamSessionRegistration, RetiredStreamSession> retired) {

  // Events can change the question while the service looks it up. After that the switch starts, and
  // its stream session tells whether the audio ended.
  private static final int MOST_LOOK_UPS = 2;

  enum Status {
    // A stream request started it again. It shows no activity until its stream session starts, so
    // a refused start leaves nothing in the active-streams view.
    WAITS_FOR_ITS_STREAM_SESSION,
    SHOWS_ACTIVITY,
    // Once the service discards the playback session, every later event changes nothing.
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
        startsBesideWhatPlays(trackSwitches, current),
        "A switch starts beside the stream session that plays");
  }

  private static void requireRule(boolean holds, String rule) {
    if (!holds) {
      throw new IllegalArgumentException(rule);
    }
  }

  private static boolean startsBesideWhatPlays(
      OpenTrackSwitches trackSwitches, CurrentFormatAttempt current) {
    return trackSwitches
        .beside()
        .map(OpenTrackSwitch::replaced)
        .filter(replaced ->
            !(current instanceof CurrentFormatAttempt.Ready)
                || !replaced.equals(current.registration()))
        .isEmpty();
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
        .viewerChoices(viewerChoices)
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
        .viewerChoices(
            ViewerChoices.startingOn(
                new SubtitleTrackChoice.LanguagePreferences(), playing.startPosition()))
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
        .recoveryPolicy(recoveryPolicy)
        .knownMediaEnds(KnownMediaEnds.none())
        .offer(SourceOffer.unknown())
        .formatFailureHistory(FormatFailureHistory.none())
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
    if (isClosed()) {
      return afterTheClose(event);
    }

    return switch (event) {
      case PlaybackSessionEvent.StreamSessionsFound(var shortCopy, var playbackMoved) ->
          Transition.quiet(knowing(shortCopy, playbackMoved));
      case StreamSessionStarted started -> afterTheStart(started);
      case StreamSessionNotStarted notStarted -> afterNoStart(notStarted);
      case PlaybackSessionEvent.FormatErrorReported(var streamSessionId, var reason, var next) ->
          recoveringLater(afterAFormatErrorIn(streamSessionId, reason, next));
      case PlaybackSessionEvent.WorkerReportedFailure(var failure, var reported, var next) ->
          recoveringLater(afterAWorkersReport(failure, reported, next));
      case TrackSwitchRequested(var request, var shown) -> afterTheRequest(request, shown);
      case PlaybackSessionEvent.TrackSwitchAnswered(var id) ->
          Transition.quiet(with(trackSwitches.answered(id, current)));
      case PlaybackSessionEvent.FirstMediaSegmentStored(var registration) ->
          Transition.quiet(with(trackSwitches.afterTheFirstMediaSegmentOf(registration, current)));
      case PlaybackSessionEvent.AudioTrackFetched(var registration, var streamIndex) ->
          showingTheFetchedAudioTrack(registration, streamIndex);
      case PlaybackSessionEvent.ShortCopyEndedNormally(var registration) ->
          playsToNormalEnd(registration) ? Transition.announcing(this) : Transition.quiet(this);
      case PlaybackSessionEvent.StartedAgain() ->
          status == Status.WAITS_FOR_ITS_STREAM_SESSION
              ? Transition.announcing(toBuilder().status(Status.SHOWS_ACTIVITY).build())
              : Transition.quiet(this);
      case PlaybackSessionEvent.Closed() ->
          Transition.stopping(
              toBuilder().status(Status.CLOSED).build(),
              streamSessions,
              Announcement.BEFORE_THE_STOPS);
    };
  }

  // The service discards the playback session. A stream session that starts now ends at once, and a
  // switch keeps why its own did not start.
  private Transition afterTheClose(PlaybackSessionEvent event) {
    return switch (event) {
      case StreamSessionStarted(var started, _, _) ->
          Transition.stoppingQuietly(this, started.registration());
      case StreamSessionNotStarted(var registration, var cause, _) ->
          Transition.stoppingQuietly(
              with(trackSwitches.afterNoStartOf(registration, cause)), registration);
      // A client stop that came before the stream session was registered found nothing to end.
      case PlaybackSessionEvent.StartedAgain() ->
          Transition.stoppingQuietly(this, origin.firstStreamSession());
      case PlaybackSessionEvent.StreamSessionsFound _,
          PlaybackSessionEvent.FormatErrorReported _,
          PlaybackSessionEvent.WorkerReportedFailure _,
          TrackSwitchRequested _,
          PlaybackSessionEvent.TrackSwitchAnswered _,
          PlaybackSessionEvent.FirstMediaSegmentStored _,
          PlaybackSessionEvent.AudioTrackFetched _,
          PlaybackSessionEvent.ShortCopyEndedNormally _,
          PlaybackSessionEvent.Closed _ ->
          Transition.quiet(this);
    };
  }

  // Once the player reports that playback moved from the start position in any format attempt, the
  // client seeks the replacement itself, so the replacement starts at the beginning of the media.
  private PlaybackSessionState knowing(Optional<ShortCopy> shortCopy, boolean playbackMoved) {
    var known = knowing(shortCopy);
    return playbackMoved && viewerChoices.startPosition().isPresent()
        ? known.with(viewerChoices.withoutStartPosition())
        : known;
  }

  private PlaybackSessionState knowing(Optional<ShortCopy> shortCopy) {
    return current instanceof CurrentFormatAttempt.Ready playing
            && !playing.shortCopy().equals(shortCopy)
        ? with(playing.knowing(shortCopy))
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

  // The next one takes the place of the current format attempt. A stream session that played until
  // then retires, unless it found its normal end (ADR 0107).
  private PlaybackSessionState followedBy(CurrentFormatAttempt next) {
    if (!(current instanceof CurrentFormatAttempt.Ready replaced) || replaced.endedNormally()) {
      return toBuilder().current(next).build();
    }

    var withTheReplaced = new HashMap<>(retired);
    withTheReplaced.put(
        replaced.registration(),
        RetiredStreamSession.builder()
            .output(StreamSessionOutput.of(replaced.streamSession()))
            .playing(replaced.choice())
            .startingTrackSwitch(trackSwitches.startingOn(replaced.registration()).isPresent())
            .build());
    return toBuilder().current(next).retired(withTheReplaced).build();
  }

  private Transition afterTheStart(StreamSessionStarted event) {
    var started = event.streamSession();
    var beside = trackSwitches.besideOn(started.registration());
    if (beside.isPresent()) {
      return completingOrEnding(beside.get(), event);
    }

    var offered = offeringWhatTheSourceOf(started);
    return pendingOn(started.registration())
        .map(pending -> offered.afterTheStartOf(pending, event))
        .orElseGet(() -> Transition.stoppingQuietly(offered, started.registration()));
  }

  /** The switch that waits beside what plays for stream session {@code registration} to start. */
  Optional<OpenTrackSwitch> trackSwitchBesideOn(StreamSessionRegistration registration) {
    return trackSwitches.besideOn(registration).filter(_ -> !isClosed());
  }

  private Transition afterTheStartOf(
      CurrentFormatAttempt.Pending pending, StreamSessionStarted event) {
    var started = event.streamSession();
    // Admission can lose the padding that made the switch playable. Only this pending
    // attempt may refuse the switch and return to the earlier choice.
    var ended =
        trackSwitches
            .startingOn(started.registration())
            .filter(change -> change.track() instanceof ChosenTrack.Audio)
            .filter(_ -> started.isFinishedResume());
    if (ended.isPresent()) {
      return refusing(ended.get(), new TrackSwitchError.AudioTrackEnded(), event.next());
    }

    var adopted = adopting(started, pending).keepingWhatItServes(started);
    if (!pending.hardwareEncoderFailed()) {
      return Transition.announcing(adopted);
    }

    var continued = adopted.continuingInSoftwareAsItStarted(started, event.next());
    return retirementIn(continued, Place.ON_THE_EXECUTOR)
        .map(retirement -> Transition.retiring(continued, retirement))
        .orElseGet(() -> Transition.announcing(continued));
  }

  private Transition completingOrEnding(OpenTrackSwitch trackSwitch, StreamSessionStarted event) {
    // A copy can find where every source stream ended after the switch opened.
    var now = knowingTheEndThatTheCopyFound();
    var started = event.streamSession();
    var failure =
        event.stillRegistered()
            ? now.whyItCannotComplete(trackSwitch, started)
            : Optional.<TrackSwitchError>of(new TrackSwitchError.StreamSessionFailed());
    if (failure.isPresent()) {
      return now.endingWithoutCompleting(trackSwitch, failure.get(), event.next());
    }

    var completed = now.completing(trackSwitch, started);
    var continued =
        trackSwitch.beside().orElseThrow().hardwareEncoderFailed()
            ? completed.continuingInSoftwareAsItStarted(started, event.next())
            : completed;
    var step =
        StopStreamSessions.builder()
            .registrations(Set.of(trackSwitch.replaced()))
            .announcement(Announcement.AFTER_THE_STOPS)
            .retirement(completed.retirementIn(continued, Place.ON_THE_EXECUTOR))
            .build();
    return Transition.to(continued, step).countingAsAccess();
  }

  // The switch's stream session can hold the transcode slot that the recovery of what plays needs,
  // so it ends first.
  private Transition endingWithoutCompleting(
      OpenTrackSwitch trackSwitch, TrackSwitchError failure, StreamSessionRegistration next) {
    var abandoned = abandoning(trackSwitch, failure, next);
    var recovery = retirementIn(abandoned, Place.ON_THE_EXECUTOR);
    var step =
        StopStreamSessions.builder()
            .registrations(Set.of(trackSwitch.planned().registration()))
            .announcement(recovery.isPresent() ? Announcement.AFTER_THE_STOPS : Announcement.NONE)
            .retirement(recovery)
            .build();
    var ended = Transition.to(abandoned, step);
    return recovery.isPresent() ? ended.countingAsAccess() : ended;
  }

  private Transition afterNoStart(StreamSessionNotStarted event) {
    var registration = event.registration();
    var beside = trackSwitches.besideOn(registration);
    if (beside.isPresent()) {
      var failure = TrackSwitchError.after(event.cause());
      return endingWithoutCompleting(beside.get(), failure, event.next());
    }

    // The refusal of a switch's stream session after its encode ended belongs to that switch.
    var refused = trackSwitches.waitingFor(registration);
    if (event.cause() instanceof NotStarted.Refused(var rejection) && refused.isPresent()) {
      var refusal = new TrackSwitchError.StreamSessionRefused(rejection);
      return refusing(refused.get(), refusal, event.next());
    }

    if (pendingOn(registration).isEmpty()) {
      return Transition.stoppingQuietly(this, registration);
    }

    return switch (event.cause()) {
      case NotStarted.ServerFailed() -> endingPlaybackAfter(event);
      case NotStarted.Refused _, NotStarted.FailedToStart _ -> recoveringFromNoStart(event);
    };
  }

  // A switch's stream session returns to the earlier track (ADR 0106), and a software encode of PQ,
  // HLG or 10-bit SDR gives up its format (ADR 0100).
  private Transition recoveringFromNoStart(StreamSessionNotStarted event) {
    var registration = event.registration();
    var returned = returningAfterTheFailedStartOf(registration, event.next());
    var inTheCall = retirementIn(returned, Place.IN_THE_CALL);
    if (inTheCall.isPresent()) {
      return Transition.retiring(returned, inTheCall.get());
    }

    var recovered =
        afterTheFailedSoftwareContinuation(registration, whyItFails(event.cause()), event.next());
    return retirementIn(recovered, Place.ON_THE_EXECUTOR)
        .map(retirement -> Transition.retiring(recovered, retirement))
        .orElseGet(() -> endingPlaybackAfter(event));
  }

  private Transition endingPlaybackAfter(StreamSessionNotStarted event) {
    return Transition.stopping(
        failing(whyPlaybackEnds(event.cause())),
        Set.of(event.registration()),
        Announcement.BEFORE_THE_STOPS);
  }

  private static PlaybackSessionFailure whyItFails(NotStarted cause) {
    return switch (cause) {
      case NotStarted.Refused(var rejection) ->
          new PlaybackSessionFailure.CreationRejected(rejection);
      case NotStarted.FailedToStart(), NotStarted.ServerFailed() ->
          new PlaybackSessionFailure.StartupFailed();
    };
  }

  // The stored extraction can change after its tracks were listed, so a switch's stream session or
  // a recovery of it can lack the named track. It plays on, and later format attempts keep the
  // earlier choice. No message takes back a switch that answered, so that one keeps its track.
  private PlaybackSessionState keepingWhatItServes(StreamSessionFacts started) {
    return trackSwitches
        .waitingForATrackThatIsNotIn(mediaPlayedBy(started), viewerChoices)
        .map(trackSwitch ->
            withTheEarlierTrackOf(trackSwitch)
                .with(trackSwitches.replacing(trackSwitch.withoutItsTrack())))
        .orElse(this);
  }

  // The first stream session fixes the offer, even when a recovery replaced it.
  private PlaybackSessionState offeringWhatTheSourceOf(StreamSessionFacts started) {
    if (!started.registration().equals(origin.firstStreamSession())) {
      return this;
    }

    var choices =
        QualityLadderService.offeredChoicesFor(
            started.mediaProbe(), origin.command().orElseThrow().capabilityDeclaration());
    return toBuilder().offer(SourceOffer.of(choices, started.mediaProbe())).build();
  }

  // The hardware encoder of the stream session failed before the playback session adopted it.
  private PlaybackSessionState continuingInSoftwareAsItStarted(
      StreamSessionFacts started, StreamSessionRegistration next) {
    return recovering(
        new StreamSessionFailure.RequestedVariantHardwareEncoderFailed(started.registration()),
        Optional.of(StreamSessionOutput.of(started)),
        next);
  }

  // The refusal decides the switch's answer even after a failure returned the earlier track. The
  // call waits for the earlier track, because the answer names a failure of that too.
  private Transition refusing(
      OpenTrackSwitch trackSwitch,
      TrackSwitchError.Refusal refusal,
      StreamSessionRegistration next) {
    var registration = trackSwitch.planned().registration();
    var refused = with(trackSwitches.replacing(trackSwitch.refused(refusal)));
    if (pendingOn(registration).isEmpty()) {
      return Transition.stoppingQuietly(refused, registration);
    }

    return Transition.retiring(
        refused.playingTheEarlierTrackOf(trackSwitch, next),
        new Retirement(registration, Optional.of(next), Place.IN_THE_CALL));
  }

  // The client plays the format that the refused continuation before this format attempt gave up,
  // so the client's declaration is not why playback ends (ADR 0100).
  private PlaybackSessionFailure whyPlaybackEnds(NotStarted cause) {
    var failure = whyItFails(cause);
    if (!(cause instanceof NotStarted.Refused(CreateStreamSessionRejection.NoEligibleVideoFormat _))
        || !(current instanceof CurrentFormatAttempt.Pending pending)) {
      return failure;
    }

    return pending.failedContinuation().orElse(failure);
  }

  // The pending format attempt continues an encode in software. An 8-bit SDR encode has no range to
  // give up, so nothing follows it (ADR 0100).
  private PlaybackSessionState afterTheFailedSoftwareContinuation(
      StreamSessionRegistration registration,
      PlaybackSessionFailure failure,
      StreamSessionRegistration next) {
    var continuation =
        pendingOn(registration)
            .flatMap(CurrentFormatAttempt.Pending::softwareContinuation)
            .filter(encode -> !encode.format().equals(EncodeFormat.SDR_8_BIT));
    if (continuation.isEmpty()) {
      return this;
    }

    var failedEncode =
        new FailedFormatAttempt.EncodeWithoutSoftwareContinuation(
            new FailedFormatAttempt.Encode(
                continuation.get().codecFamily(), continuation.get().format()));
    var recovering =
        givingTheFormatAttemptBack()
            .recoveringFrom(new FailedFormatAttempt(failure, failedEncode), next);
    if (!(recovering.current instanceof CurrentFormatAttempt.Pending recovery)) {
      return recovering;
    }

    return recovering.with(recovery.toBuilder().failedContinuation(Optional.of(failure)).build());
  }

  // The failed format attempt never started, so the next one takes its number and its format
  // attempt.
  private PlaybackSessionState givingTheFormatAttemptBack() {
    var givenBack = with(decisions.givingOneBack());
    if (awaited().filter(PlannedStreamSession::spendsAFormatAttempt).isEmpty()) {
      return givenBack;
    }

    return givenBack.with(formatFailureHistory.withAFormatAttemptGivenBack());
  }

  // The stream session that the switch started beside what plays takes its place.
  private PlaybackSessionState completing(OpenTrackSwitch trackSwitch, StreamSessionFacts started) {
    var track = trackSwitch.track();
    var cause = playing().flatMap(playing -> mediaPlayedBy(playing).whyDirectPlayLacks(track));
    return choosing(track)
        .with(decisions.startingAnother())
        .with(trackSwitches.replacing(trackSwitch.completed()))
        .adopting(started, CurrentFormatAttempt.Pending.of(trackSwitch.planned(), cause));
  }

  // The switch ended beside what plays without completing. What plays recovers from the failure
  // that it held back for the switch.
  private PlaybackSessionState abandoning(
      OpenTrackSwitch trackSwitch, TrackSwitchError failure, StreamSessionRegistration next) {
    var abandoned =
        withoutStreamSession(trackSwitch.planned().registration())
            .with(trackSwitches.replacing(trackSwitch.abandoned(failure)));
    var beside = trackSwitch.beside();
    var heldBack = beside.flatMap(OpenTrackSwitch.StartingBeside::heldBackFailure);
    if (heldBack.isEmpty()) {
      return abandoned;
    }

    var output = beside.map(OpenTrackSwitch.StartingBeside::replacedOutput);
    // Recovery can play the chosen track in another format unless that track already ended or the
    // stored extraction lost it. In that case keep the refusal and play the earlier track at the
    // viewer's position.
    if (failure instanceof TrackSwitchError.AudioTrackEnded
        || failure instanceof TrackSwitchError.TrackNotServed) {
      return abandoned
          .startingLaterFormatAttemptsAt(trackSwitch.track().position())
          .recovering(heldBack.get(), output, next);
    }

    var recovered =
        abandoned.choosing(trackSwitch.track()).recovering(heldBack.get(), output, next);
    if (recovered.current.equals(current)) {
      return recovered;
    }

    return recovered.with(recovered.trackSwitches.replacing(trackSwitch.gaveWayToTheRecovery()));
  }

  private PlaybackSessionState adopting(
      StreamSessionFacts started, CurrentFormatAttempt.Pending start) {
    var adopted = withReadyAttempt(started, start.cause());
    var ready = CurrentFormatAttempt.Ready.playing(started, start.planned());
    return adopted.followedBy(adopted.namedByItsRange(ready, start));
  }

  private PlaybackSessionState withReadyAttempt(
      StreamSessionFacts adopted, Optional<DecisionReason> cause) {
    return toBuilder()
        .readyAttempts(Stream.concat(readyAttempts.stream(), Stream.of(adopted)).toList())
        .decisions(decisions.adding(adopted, cause))
        .knownMediaEnds(knownMediaEnds.withTheChosenEndOf(adopted))
        .build()
        .keepingTheAdmittedRenditionOf(adopted);
  }

  // A replacement can pad its default with an encode different from the original rendition.
  // Remember the delivery it actually started, including for rollback before its first segment.
  private PlaybackSessionState keepingTheAdmittedRenditionOf(StreamSessionFacts adopted) {
    var encoded = encodedDefaultRenditionOf(adopted);
    if (encoded.isEmpty() || !playsTheChosenAudio(adopted)) {
      return this;
    }

    var switches =
        trackSwitches
            .startingOn(adopted.registration())
            .filter(change -> viewerChoices.chooses(change.track()))
            .map(change -> trackSwitches.replacing(change.withAdmittedRendition(encoded)))
            .orElse(trackSwitches);
    return toBuilder()
        .trackSwitches(switches)
        .viewerChoices(viewerChoices.toBuilder().chosenRendition(encoded).build())
        .knownMediaEnds(knownMediaEnds.forTheEncodedRendition(adopted))
        .build();
  }

  private static Optional<AudioRendition> encodedDefaultRenditionOf(StreamSessionFacts adopted) {
    return adopted
        .audioRenditions()
        .map(group ->
            new AudioRendition(group.defaultTrackStreamIndex(), group.defaultTrackDecision()))
        .filter(rendition -> rendition.decision().mode() == AudioMode.TRANSCODE);
  }

  // Recovery keeps the end of a failed stream session only for the audio track that it played.
  private boolean playsTheChosenAudio(StreamSessionFacts streamSession) {
    var chosenAudio = viewerChoices.audioTrackPosition();
    return chosenAudio.isEmpty()
        || chosenAudio.equals(streamSession.mediaProbe().sessionAudioTrackPosition());
  }

  // A failed switch names no format change (ADR 0106), so the format attempt after it takes back
  // the HDR_NOT_KEPT that the switch's unplayed SDR named, unless it plays SDR as well.
  private CurrentFormatAttempt.Ready namedByItsRange(
      CurrentFormatAttempt.Ready adopted, CurrentFormatAttempt.Pending start) {
    if (playsSdrWhereHdrWasKept()) {
      return adopted.namingHdrNotKept();
    }

    return start.hdrNotKeptNeverPlayed() ? adopted.withoutHdrNotKept() : adopted;
  }

  // The adopted format attempt plays SDR of a source whose base is PQ, HLG or none, although the
  // viewer chose HDR in a fixed quality or an earlier format attempt played PQ or HLG (ADR 0106).
  private boolean playsSdrWhereHdrWasKept() {
    var video = decisions.inOrder().getLast().video();
    if (video.output().videoRange() != VideoRange.SDR
        || video.source().videoRange() == VideoRange.SDR) {
      return false;
    }

    return viewerChoseHdr() || decisions.anEarlierFormatAttemptPlayedHdr();
  }

  private boolean viewerChoseHdr() {
    return origin
        .command()
        .map(started -> ViewerLimits.of(started.options()))
        .flatMap(ViewerLimits::dynamicRangeChoice)
        .filter(DynamicRangeChoice.HDR::equals)
        .isPresent();
  }

  // The next format attempt takes the current one's place and waits for its stream session.
  private PlaybackSessionState awaiting(CurrentFormatAttempt.Pending next) {
    var waiting = withStreamSession(next.registration()).followedBy(next);
    var counted = waiting.with(waiting.decisions.startingAnother());
    if (!next.planned().spendsAFormatAttempt()) {
      return counted;
    }

    return counted.with(counted.formatFailureHistory.withASpentFormatAttempt());
  }

  // The pending format attempt while it waits for that stream session.
  private Optional<CurrentFormatAttempt.Pending> pendingOn(StreamSessionRegistration registration) {
    if (current instanceof CurrentFormatAttempt.Pending pending
        && pending.registration().equals(registration)) {
      return Optional.of(pending);
    }

    return Optional.empty();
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
            pendingOn(registration)
                .filter(_ -> !isClosed())
                .map(pending -> FormatAttemptPlanner.commandFor(pending.planned(), basis())));
  }

  private boolean isCurrentAttempt(StreamSessionRegistration registration) {
    return current.registration().equals(registration)
        && !(current instanceof CurrentFormatAttempt.Failed);
  }

  // A copy that ran short after every source stream ended ends playback normally, which wins over
  // every failure in its stream session (ADR 0052).
  private boolean endedNormally() {
    return current instanceof CurrentFormatAttempt.Ready playing && playing.endedNormally();
  }

  private boolean playsToNormalEnd(StreamSessionRegistration registration) {
    return isCurrentAttempt(registration) && endedNormally();
  }

  // No call waits for a recovery.
  private Transition recoveringLater(PlaybackSessionState changed) {
    return retirementIn(changed, Place.ON_THE_EXECUTOR)
        .map(retirement -> Transition.retiring(changed, retirement))
        .orElseGet(() -> Transition.quiet(changed));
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
      UUID streamSessionId, PlaybackFormatFailure reason, StreamSessionRegistration next) {
    return registrationOf(streamSessionId)
        .map(failed -> new StreamSessionFailure.ClientReportedFormatError(failed, reason))
        .map(failure -> recoveringOrHoldingBack(failure, Optional.empty(), next))
        .orElse(this);
  }

  // A client names a stream session by its identifier. The playback session starts each of its
  // stream sessions once, so an identifier belongs to one registration here.
  private Optional<StreamSessionRegistration> registrationOf(UUID streamSessionId) {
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

    return learned
        .namingStreamsEndingEarly(failure)
        .afterAFailureOf(failure, reported.streamSession().map(StreamSessionOutput::of), next);
  }

  // Keep the end before reserving recovery: creation can return and retire the old session while
  // the replacement still waits in the executor's queue.
  private PlaybackSessionState keepingTheChosenEndOf(
      StreamSessionRegistration failedRegistration, Optional<StreamSessionFacts> failed) {
    return failed
        .filter(_ -> isCurrentAttempt(failedRegistration))
        .filter(this::playsTheChosenAudio)
        .map(session -> with(knownMediaEnds.orTheChosenEndOf(session)))
        .orElse(this);
  }

  // A copied stream without samples ends early in every later format attempt, including when the
  // failure only fails the stream session a pending replacement starts (ADR 0094).
  private PlaybackSessionState namingStreamsEndingEarly(StreamSessionFailure failure) {
    var registration = failure.registration();
    var plays = isCurrentAttempt(registration) && !endedNormally();
    if (!plays && !startsBeside(registration)) {
      return this;
    }

    return with(formatFailureHistory.withStreamsEndingEarly(failure.streamsWithoutSamples()));
  }

  private boolean startsBeside(StreamSessionRegistration registration) {
    return trackSwitches
        .besideOn(registration)
        .flatMap(OpenTrackSwitch::beside)
        .filter(beside -> !beside.failed())
        .isPresent();
  }

  private PlaybackSessionState afterAFailureOf(
      StreamSessionFailure failure,
      Optional<StreamSessionOutput> output,
      StreamSessionRegistration next) {
    var failedRegistration = failure.registration();
    var encode = encodeIn(output);
    if (failure instanceof StreamSessionFailure.RequestedVariantHardwareEncoderFailed
        && encode.isPresent()
        && (pendingOn(failedRegistration).isPresent() || startsBeside(failedRegistration))) {
      return continuingInSoftwareOnceItStarted(failedRegistration, encode.get());
    }

    var beside = trackSwitches.besideOn(failedRegistration);
    if (beside.isEmpty()) {
      return recoveringOrHoldingBack(failure, output, next);
    }

    // The replaced stream session still plays, so the failure fails only the switch.
    return isIgnoredWhileItStarts(failure, output)
        ? this
        : with(trackSwitches.replacing(beside.get().failedBeside()));
  }

  // A copy uses no hardware encoder, so the worker's report that one failed changes nothing, for
  // the stream session that a switch starts as for the current one.
  private static boolean isIgnoredWhileItStarts(
      StreamSessionFailure failure, Optional<StreamSessionOutput> starting) {
    return failure instanceof StreamSessionFailure.RequestedVariantHardwareEncoderFailed
        && encodeIn(starting).isEmpty();
  }

  // A hardware encoder can fail before the playback session adopts the stream session whose encode
  // it runs. The failure counts at once (ADR 0100), and the encode continues in software later.
  private PlaybackSessionState continuingInSoftwareOnceItStarted(
      StreamSessionRegistration failedRegistration, FailedFormatAttempt.Encode encode) {
    var learned = with(formatFailureHistory.withFailedHardwareEncoder(encode.codecFamily()));
    var beside = trackSwitches.besideOn(failedRegistration);
    if (beside.isPresent()) {
      return learned.with(trackSwitches.replacing(beside.get().withAFailedHardwareEncoder()));
    }

    return pendingOn(failedRegistration)
        .map(pending -> pending.toBuilder().hardwareEncoderFailed(true).build())
        .map(learned::with)
        .orElse(learned);
  }

  // A failure of the stream session that plays, or of a retired one. It waits while a track switch
  // starts beside what plays.
  private PlaybackSessionState recoveringOrHoldingBack(
      StreamSessionFailure failure,
      Optional<StreamSessionOutput> output,
      StreamSessionRegistration next) {
    var late = Optional.ofNullable(retired.get(failure.registration()));
    if (late.isPresent()) {
      return learningTheLateFailure(late.get(), failure);
    }

    // What the playback session ignores outside a switch changes nothing during one either.
    if (isIgnored(failure)) {
      return this;
    }

    var learned = learningTheFailedFormatAttempt(failure);
    var beside = trackSwitches.beside();
    if (beside.isEmpty()) {
      return learned.recovering(failure, output, next);
    }

    // The switch's stream session already starts and may leave the failed output.
    return learned.with(trackSwitches.replacing(beside.get().holdingBack(failure)));
  }

  // The failure of a retired stream session enters the history and starts no format attempt. A
  // failure that returns a switch's stream session before its first segment adds none (ADR 0106).
  private PlaybackSessionState learningTheLateFailure(
      RetiredStreamSession late, StreamSessionFailure failure) {
    var history = formatFailureHistory.withStreamsEndingEarly(failure.streamsWithoutSamples());
    if (failure instanceof StreamSessionFailure.RequestedVariantHardwareEncoderFailed
        && late.output() instanceof FailedFormatAttempt.Encode encode) {
      history = history.withFailedHardwareEncoder(encode.codecFamily());
    }

    var learned = with(history);
    if (late.startingTrackSwitch() && failure.returnsAStartingTrackSwitch()) {
      return learned;
    }

    return failure
        .failedFormatAttempt(Optional.of(late.output()))
        .map(failed -> learned.learning(failed, late.playing()))
        .orElse(learned);
  }

  // A failure enters the history as it arrives, also while a track switch replaces its stream
  // session. A switch's stream session that returns to the earlier track changed no format (ADR
  // 0106).
  private PlaybackSessionState learningTheFailedFormatAttempt(StreamSessionFailure failure) {
    if (trackSwitchReturnedBy(failure).isPresent()) {
      return this;
    }

    return failure
        .failedFormatAttempt(outputOfTheReadyAttempt())
        .map(failed -> learning(failed, current.choice()))
        .orElse(this);
  }

  private PlaybackSessionState learning(FailedFormatAttempt failed, PlayingChoice playing) {
    return with(formatFailureHistory.withFailedFormatAttempt(failed, playing));
  }

  private Optional<StreamSessionOutput> outputOfTheReadyAttempt() {
    return playing().map(StreamSessionOutput::of);
  }

  private boolean isIgnored(StreamSessionFailure failure) {
    if (!isCurrentAttempt(failure.registration()) || endedNormally()) {
      return true;
    }

    return switch (failure) {
      // The worker retries a job that FFmpeg fails, so a switch's stream session that never
      // started can reach the playback session first as the client's report (ADR 0052). The
      // client's report of any other pending stream session changes nothing.
      case StreamSessionFailure.ClientReportedFormatError(var failedRegistration, var _) ->
          current instanceof CurrentFormatAttempt.Pending
              && trackSwitches.startingOn(failedRegistration).isEmpty();
      case StreamSessionFailure.RequestedVariantHardwareEncoderFailed _ ->
          encodeOfTheReadyAttempt().isEmpty();
      case StreamSessionFailure.CopyFailed _,
          StreamSessionFailure.TranscodeFailedTerminally _,
          StreamSessionFailure.CopiedStreamsWithoutSamples _ ->
          false;
    };
  }

  private Optional<FailedFormatAttempt.Encode> encodeOfTheReadyAttempt() {
    return encodeIn(outputOfTheReadyAttempt());
  }

  private static Optional<FailedFormatAttempt.Encode> encodeIn(
      Optional<StreamSessionOutput> output) {
    return output
        .filter(FailedFormatAttempt.Encode.class::isInstance)
        .map(FailedFormatAttempt.Encode.class::cast);
  }

  // The state after a failure of the current format attempt, which no switch holds back.
  private PlaybackSessionState recovering(
      StreamSessionFailure failure,
      Optional<StreamSessionOutput> output,
      StreamSessionRegistration next) {
    if (isIgnored(failure)) {
      return this;
    }

    // Without the declaration, only a terminal failure, which no format attempt follows, changes a
    // playback session started again. The client's own recovery starts a new one (ADR 0119).
    if (origin.startedAgain()
        && !(failure instanceof StreamSessionFailure.TranscodeFailedTerminally)) {
      return this;
    }

    var returning = trackSwitchReturnedBy(failure);
    if (returning.isPresent()) {
      return returningToTheEarlierChoiceOf(returning.get(), next);
    }

    return switch (failure) {
      case StreamSessionFailure.TranscodeFailedTerminally(var _, var reason) -> failing(reason);
      case StreamSessionFailure.CopiedStreamsWithoutSamples(
              var _,
              var _,
              var namesCopiedVideoOrMultiplexedTrack)
          when !namesCopiedVideoOrMultiplexedTrack ->
          recoveringFromCopiedStreamsWithoutSamples(output, next);
      case StreamSessionFailure.RequestedVariantHardwareEncoderFailed _ ->
          encodeOfTheReadyAttempt().map(encode -> continuingInSoftware(encode, next)).orElse(this);
      // Every playback choice falls back from a failed copy to another format attempt, so the
      // failure that this names ends playback only when none follows.
      case StreamSessionFailure.ClientReportedFormatError _,
          StreamSessionFailure.CopyFailed _,
          StreamSessionFailure.CopiedStreamsWithoutSamples _ ->
          failure
              .failedFormatAttempt(outputOfTheReadyAttempt())
              .map(failed -> recoveringFrom(failed, next))
              .orElse(this);
    };
  }

  // A switch's stream session that fails before its first media segment returns to the earlier
  // track (ADR 0106).
  private Optional<OpenTrackSwitch> trackSwitchReturnedBy(StreamSessionFailure failure) {
    return trackSwitches
        .startingOn(failure.registration())
        .filter(_ -> failure.returnsAStartingTrackSwitch());
  }

  private PlaybackSessionState failing(PlaybackSessionFailure reason) {
    return followedBy(
        new CurrentFormatAttempt.Failed(current.registration(), reason, current.choice()));
  }

  // What the recovery policy lets follow the failure. A starting switch's failure that a track
  // switch held back enters the history here, once its stream session stored its first segment.
  private PlaybackSessionState recoveringFrom(
      FailedFormatAttempt failed, StreamSessionRegistration next) {
    var learned = learning(failed, current.choice());
    var spent = learned.formatFailureHistory.formatAttemptsSpent();
    return switch (recoveryPolicy.after(current.choice(), failed, spent)) {
      case NextFormatAttempt.Fail(var reason) -> learned.failing(reason);
      case NextFormatAttempt.Encode encode ->
          learned.recoveringWith(
              FormatAttemptPlanner.planAnEncodeAfterAFailure(next, encode),
              failed.causeOfTheNext());
      case NextFormatAttempt.CopyOrEncode copyOrEncode ->
          learned.recoveringWith(
              FormatAttemptPlanner.planACopyOrEncodeAfterAFailure(next, copyOrEncode),
              failed.causeOfTheNext());
      case NextFormatAttempt.CopyWithDolbyVisionStrippedOrEncode stripped ->
          learned.recoveringWith(
              FormatAttemptPlanner.planACopyWithDolbyVisionStrippedOrEncodeAfterAFailure(
                  next, stripped),
              DecisionReason.DOLBY_VISION_COPY_FAILED);
    };
  }

  // The playback session holds its ready stream session, and the streaming service holds a pending
  // one from before its job starts. A pending one that it no longer holds keeps the encode choice.
  private PlaybackSessionState recoveringFromCopiedStreamsWithoutSamples(
      Optional<StreamSessionOutput> found, StreamSessionRegistration next) {
    var exhausted = recoveryPolicy.exhaustedBy(formatFailureHistory.formatAttemptsSpent());
    if (exhausted.isPresent()) {
      return failing(exhausted.get());
    }

    var output = outputOfTheReadyAttempt().or(() -> found);
    var recovery =
        output.filter(StreamSessionOutput::isACopy).isPresent()
            ? FormatAttemptPlanner.planAfterCopiedStreamsWithoutSamplesInACopy(next, basis())
            : FormatAttemptPlanner.planAfterCopiedStreamsWithoutSamples(next, basis());
    return recoveringWith(recovery, DecisionReason.COPIED_AUDIO_WITHOUT_SAMPLES);
  }

  private PlaybackSessionState continuingInSoftware(
      FailedFormatAttempt.Encode encode, StreamSessionRegistration next) {
    var learned = with(formatFailureHistory.withFailedHardwareEncoder(encode.codecFamily()));
    var continuation =
        FormatAttemptPlanner.planASoftwareContinuation(next, learned.basis(), encode);
    var waiting = learned.recoveringWith(continuation, DecisionReason.HARDWARE_ENCODER_FAILED);
    // The failed stream session retires as its starting switch's before that switch moves on.
    return waiting.with(
        waiting.trackSwitches.continuedInSoftware(current.registration(), continuation));
  }

  // Only a recovery takes the place of a switch's return. The return itself and a new switch
  // wait for their format attempts through awaiting.
  private PlaybackSessionState recoveringWith(PlannedStreamSession recovery, DecisionReason cause) {
    var next =
        CurrentFormatAttempt.Pending.of(recovery, Optional.of(cause)).toBuilder()
            .hdrNotKeptNeverPlayed(waitsAfterHdrNotKeptThatNeverPlayed())
            .build();
    return with(trackSwitches.recovered(
            current.registration(), recovery.registration(), viewerChoices))
        .awaiting(next);
  }

  // A recovery of a start that failed keeps what only an adoption settles.
  private boolean waitsAfterHdrNotKeptThatNeverPlayed() {
    return current instanceof CurrentFormatAttempt.Pending pending
        && pending.hdrNotKeptNeverPlayed();
  }

  // A software continuation's first media segment can close its switch while the continuation
  // starts, so only a switch that still starts returns to the earlier track (ADR 0106).
  private PlaybackSessionState returningAfterTheFailedStartOf(
      StreamSessionRegistration failed, StreamSessionRegistration next) {
    return trackSwitches
        .startingOn(failed)
        .filter(_ -> isCurrentAttempt(failed) && !endedNormally())
        .map(trackSwitch -> returningToTheEarlierChoiceOf(trackSwitch, next))
        .orElse(this);
  }

  private PlaybackSessionState returningToTheEarlierChoiceOf(
      OpenTrackSwitch trackSwitch, StreamSessionRegistration next) {
    var returned = playingTheEarlierTrackOf(trackSwitch, next);
    return returned.with(returned.trackSwitches.replacing(trackSwitch.returnedTo(next)));
  }

  // The next stream session plays the track before the switch at the viewer's position.
  private PlaybackSessionState playingTheEarlierTrackOf(
      OpenTrackSwitch trackSwitch, StreamSessionRegistration next) {
    var track = trackSwitch.track();
    var earlier =
        withTheEarlierTrackOf(trackSwitch)
            .with(decisions.unplayedSince(trackSwitch.earlierDecisionCount()))
            .startingLaterFormatAttemptsAt(track.position());
    var planned = FormatAttemptPlanner.planTheReturnToTheEarlierTrack(next, earlier.basis(), track);
    return earlier.awaiting(
        CurrentFormatAttempt.Pending.of(planned, Optional.empty()).toBuilder()
            .hdrNotKeptNeverPlayed(namedHdrNotKeptSinceItOpened(trackSwitch))
            .build());
  }

  private boolean namedHdrNotKeptSinceItOpened(OpenTrackSwitch trackSwitch) {
    var hdrNotKept = Optional.of(PlaybackFormatChange.HDR_NOT_KEPT);
    return current.choice().formatChange().equals(hdrNotKept)
        && !trackSwitch.earlierFormatChange().equals(hdrNotKept);
  }

  private Transition afterTheRequest(TrackSwitchRequest request, PlaybackFormatAttempt shown) {
    if (namesAReplacedStreamSession(request.streamSessionId())) {
      var replaced = new TrackSwitchError.StreamSessionReplaced(snapshot(shown));
      return refusingAtOnce(request.id(), replaced).countingAsAccess();
    }

    return switch (request) {
      case TrackSwitchRequest.Audio audio -> afterTheRequest(audio);
      case TrackSwitchRequest.Subtitle subtitle -> afterTheRequest(subtitle);
    };
  }

  private Transition afterTheRequest(TrackSwitchRequest.Audio request) {
    var id = request.id();
    return switch (needOf(request.selection(), request.position())) {
      case AudioTrackNeed.Refused(var failure) -> refusingAtOnce(id, failure);
      case AudioTrackNeed.Nothing() -> Transition.quiet(this);
      case AudioTrackNeed.AnotherPlaybackSession() -> needingAnotherPlaybackSession(id);
      case AudioTrackNeed.AnotherRendition rendition -> choosingTheRendition(rendition);
      case AudioTrackNeed.AnotherStreamSession need when endedAtOrBefore(need.track()) ->
          refusingAtOnce(id, new TrackSwitchError.AudioTrackEnded());
      case AudioTrackNeed.AnotherStreamSession need -> startingUnlessItsCopyEnded(need, request);
    };
  }

  private Transition afterTheRequest(TrackSwitchRequest.Subtitle request) {
    var id = request.id();
    var choice = request.track().choice();
    if (acceptsNoTrackSwitch()) {
      return Transition.quiet(this);
    }

    if (burnsInWithoutTheDeclaration()) {
      return needingAnotherPlaybackSession(id);
    }

    if (showsAlready(choice)) {
      return Transition.quiet(with(viewerChoices.withSubtitleTrack(choice)));
    }

    if (origin.startedAgain()) {
      return needingAnotherPlaybackSession(id);
    }

    return starting(id, request.track(), request.next());
  }

  // A switch that names a replaced stream session is refused, or the client would take the answer
  // for success and lose the viewer's choice. Playback that failed answers as it is.
  private boolean namesAReplacedStreamSession(UUID streamSessionId) {
    return !(current instanceof CurrentFormatAttempt.Failed)
        && !current.registration().streamSessionId().equals(streamSessionId);
  }

  private Transition refusingAtOnce(TrackSwitchId id, TrackSwitchError failure) {
    return Transition.quiet(with(trackSwitches.refusingAtOnce(id, failure)));
  }

  // A playback session that a stream request started again decides no stream session for the
  // switch, so the client starts a new playback session (ADR 0119).
  private Transition needingAnotherPlaybackSession(TrackSwitchId id) {
    return refusingAtOnce(id, new TrackSwitchError.PlaybackSessionClosed());
  }

  private Transition choosingTheRendition(AudioTrackNeed.AnotherRendition rendition) {
    var chosen = choosing(rendition);
    var before = viewerChoices.audioTrackPosition();
    return chosen.viewerChoices.audioTrackPosition().equals(before)
        ? Transition.quiet(chosen)
        : Transition.announcing(chosen);
  }

  // An encode ends before its replacement starts, also when the switch returned to the earlier
  // track before that. The call waits for both, because its answer depends on them.
  private Transition starting(TrackSwitchId id, ChosenTrack track, StreamSessionRegistration next) {
    var opened = opening(id, track, next);
    return retirementIn(opened, Place.IN_THE_CALL)
        .map(encode -> Transition.retiring(opened, encode))
        .orElseGet(() -> Transition.startingBeside(opened, next));
  }

  // One track switch at a time starts beside what plays.
  private boolean acceptsNoTrackSwitch() {
    return trackSwitches.beside().isPresent() || playing().isEmpty();
  }

  // The declaration decides which image track a stream session burns in, so a playback session
  // started again answers a switch only for a source without one (ADR 0119).
  private boolean burnsInWithoutTheDeclaration() {
    return origin.startedAgain() && !offer.imageSubtitleTracks().isEmpty();
  }

  private boolean showsAlready(SubtitleTrackChoice choice) {
    return playing()
        .filter(playing -> mediaPlayedBy(playing).shows(choice, viewerChoices.audioTrackPosition()))
        .isPresent();
  }

  private AudioTrackNeed needOf(
      SwitchPlaybackAudioTrackCommand.Selection selection, Duration position) {
    if (acceptsNoTrackSwitch()) {
      return new AudioTrackNeed.Nothing();
    }

    if (burnsInWithoutTheDeclaration()) {
      return new AudioTrackNeed.AnotherPlaybackSession();
    }

    var tracks = mediaPlayedBy(playing().orElseThrow());
    var need = tracks.needOf(selection, position, viewerChoices.subtitleTrackChoice());
    if (origin.startedAgain() && need instanceof AudioTrackNeed.AnotherStreamSession) {
      return new AudioTrackNeed.AnotherPlaybackSession();
    }

    return need;
  }

  // The source has nothing left to play of the track at the viewer's position.
  private boolean endedAtOrBefore(ChosenTrack.Audio track) {
    return sourceOfAnHlsReplacementFor(track)
        .filter(source ->
            track.position().compareTo(source.mediaEnd()) >= 0
                || knowingTheEndThatTheCopyFound()
                    .knownMediaEnds
                    .sourceEndedAtOrBefore(track.position()))
        .isPresent();
  }

  // The new track chooses its own end. A copied track can shorten it only when the viewer has
  // reached its last sample, and then only at the end of that sample's segment (ADR 0064).
  private Transition startingUnlessItsCopyEnded(
      AudioTrackNeed.AnotherStreamSession need, TrackSwitchRequest.Audio request) {
    var track = need.track();
    var query = copiedAudioEndQueryFor(need, request.next());
    var answer = query.flatMap(request::answerTo);
    if (query.isPresent() && answer.isEmpty() && request.lookedUp().size() < MOST_LOOK_UPS) {
      return Transition.lookingUp(this, request, query.get());
    }

    var ended = answer.flatMap(CopiedAudioEnd::end);
    if (ended.filter(end -> track.position().compareTo(end) >= 0).isPresent()) {
      return refusingAtOnce(request.id(), new TrackSwitchError.AudioTrackEnded());
    }

    return starting(request.id(), track, request.next());
  }

  private Optional<CopiedAudioEndQuery> copiedAudioEndQueryFor(
      AudioTrackNeed.AnotherStreamSession need, StreamSessionRegistration next) {
    var position = need.track().position();
    return sourceOfAnHlsReplacementFor(need.track())
        .filter(source ->
            source.probedSessionAudioEnd().filter(end -> position.compareTo(end) >= 0).isPresent())
        .map(source ->
            new CopiedAudioEndQuery(commandBeside(need.track(), next), source, need.subtitle()));
  }

  private CreateStreamSessionCommand commandBeside(
      ChosenTrack.Audio track, StreamSessionRegistration next) {
    var basis = knowingTheEndThatTheCopyFound().basis();
    var planned = FormatAttemptPlanner.planATrackSwitchBeside(next, basis, track);
    return FormatAttemptPlanner.commandForATrackSwitchBeside(planned, basis, track);
  }

  // What direct play lacks starts whatever its end, because only HLS chooses an end.
  private Optional<MediaProbe> sourceOfAnHlsReplacementFor(ChosenTrack.Audio track) {
    return playing()
        .filter(playing -> playing.delivery() instanceof StreamSessionFacts.Hls)
        .map(playing -> playing.mediaProbe().withSessionAudioTrackAt(track.trackPosition()));
  }

  // A copy can find where every source stream ended while it plays (ADR 0107).
  private PlaybackSessionState knowingTheEndThatTheCopyFound() {
    if (current instanceof CurrentFormatAttempt.Ready playing) {
      return with(knownMediaEnds.withTheEndFoundBy(playing.shortCopy()));
    }

    return this;
  }

  // The player plays another audio rendition. A confirmed encode keeps padding the playlist even if
  // the next worker multiplexes the audio.
  private PlaybackSessionState choosing(AudioTrackNeed.AnotherRendition rendition) {
    var playing = playing().orElseThrow();
    var trackPosition = rendition.track().trackPosition();
    var chosen = viewerChoices.withAudioTrack(trackPosition);
    var encoded =
        renditionToKeep(rendition, playing)
            .filter(kept -> kept.decision().mode() == AudioMode.TRANSCODE);
    if (encoded.isEmpty()) {
      return with(chosen).with(knownMediaEnds.forTheRenditionAudioTrack(playing, trackPosition));
    }

    return with(chosen.toBuilder().chosenRendition(encoded).build())
        .with(knownMediaEnds.forTheEncodedRendition(playing));
  }

  // Confirming the same rendition by position keeps its admitted delivery too.
  private Optional<AudioRendition> renditionToKeep(
      AudioTrackNeed.AnotherRendition rendition, StreamSessionFacts playing) {
    var selected = viewerChoices.audioTrackPosition();
    var previous =
        selected.isPresent() ? selected : playing.mediaProbe().sessionAudioTrackPosition();
    if (!previous.equals(OptionalInt.of(rendition.track().trackPosition()))) {
      return rendition.named();
    }

    return rendition.named().or(viewerChoices::chosenRendition);
  }

  // A worker with one transcode slot refuses an encode beside another, so an encode ends before its
  // replacement.
  private PlaybackSessionState opening(
      TrackSwitchId id, ChosenTrack track, StreamSessionRegistration next) {
    var output = StreamSessionOutput.of(playing().orElseThrow());
    var before = knowingTheEndThatTheCopyFound();
    var opened = before.openedOnTheEarlierChoices(id, track);
    if (output instanceof FailedFormatAttempt.Encode) {
      return before.choosing(track).startingAfterTheEncode(opened, track, next);
    }

    return before.startingBeside(
        opened
            .planned(FormatAttemptPlanner.planATrackSwitchBeside(next, before.basis(), track))
            .stage(OpenTrackSwitch.StartingBeside.of(output))
            .build());
  }

  // A switch keeps the choices that it found, which return when it fails as it starts.
  private OpenTrackSwitch.OpenTrackSwitchBuilder openedOnTheEarlierChoices(
      TrackSwitchId id, ChosenTrack track) {
    return OpenTrackSwitch.builder()
        .id(id)
        .track(track)
        .earlierChoices(viewerChoices)
        .earlierEnds(knownMediaEnds)
        .earlierFormatChange(current.choice().formatChange())
        .earlierDecisionCount(decisions.inOrder().size())
        .replaced(current.registration());
  }

  private PlaybackSessionState startingAfterTheEncode(
      OpenTrackSwitch.OpenTrackSwitchBuilder opened,
      ChosenTrack track,
      StreamSessionRegistration next) {
    var planned = FormatAttemptPlanner.planATrackSwitchAfterTheEncode(next, basis(), track);
    var waiting = awaiting(CurrentFormatAttempt.Pending.of(planned, Optional.empty()));
    var trackSwitch = opened.planned(planned).stage(new OpenTrackSwitch.Starting()).build();
    return waiting.with(waiting.trackSwitches.opening(trackSwitch, waiting.current));
  }

  // The replaced stream session stays the current format attempt until the replacement completes,
  // so the reaper and a closing client act on it as on any other.
  private PlaybackSessionState startingBeside(OpenTrackSwitch trackSwitch) {
    return withStreamSession(trackSwitch.planned().registration())
        .with(trackSwitches.opening(trackSwitch, current));
  }

  // Every later format attempt plays the track from the viewer's position.
  private PlaybackSessionState choosing(ChosenTrack track) {
    var chosen =
        switch (track) {
          case ChosenTrack.Audio(var trackPosition, var position, _) ->
              with(viewerChoices.withAudioTrack(trackPosition, position))
                  .with(knownMediaEnds.forAnotherAudioTrack());
          case ChosenTrack.Subtitle(var choice, var position) ->
              with(viewerChoices.withSubtitleTrack(choice, position));
        };
    return chosen.forgettingWhatEarlierFormatAttemptsReported();
  }

  private PlaybackSessionState startingLaterFormatAttemptsAt(Duration position) {
    return with(viewerChoices.startingAt(position)).forgettingWhatEarlierFormatAttemptsReported();
  }

  // The viewer is at the start position, whatever the earlier format attempts reported.
  private PlaybackSessionState forgettingWhatEarlierFormatAttemptsReported() {
    return toBuilder().readyAttempts(List.of()).build();
  }

  // A worker failure takes precedence over an ended audio track, a missing subtitle track or a
  // repeated output that already failed.
  private Optional<TrackSwitchError> whyItCannotComplete(
      OpenTrackSwitch trackSwitch, StreamSessionFacts started) {
    var beside = trackSwitch.beside().orElseThrow();
    if (beside.failed()) {
      return Optional.of(new TrackSwitchError.StreamSessionFailed());
    }

    if (trackSwitch.track() instanceof ChosenTrack.Audio(_, var position, _)
        && !(beside.replacedOutput() instanceof FailedFormatAttempt.DirectPlay())
        && (started.isFinishedResume() || knownMediaEnds.sourceEndedAtOrBefore(position))) {
      return Optional.of(new TrackSwitchError.AudioTrackEnded());
    }

    if (!mediaPlayedBy(started).includes(trackSwitch.track())) {
      return Optional.of(new TrackSwitchError.TrackNotServed());
    }

    if (beside.repeatsTheFailedOutput(StreamSessionOutput.of(started))) {
      return Optional.of(new TrackSwitchError.StreamSessionFailed());
    }

    return Optional.empty();
  }

  // The tracks that the stream session plays to the playback session's client.
  private PlayedMedia mediaPlayedBy(StreamSessionFacts streamSession) {
    return new PlayedMedia(
        streamSession, origin.command().map(StartPlaybackSessionCommand::capabilityDeclaration));
  }

  private PlaybackSessionState withStreamSession(StreamSessionRegistration started) {
    var withIt = new HashSet<>(streamSessions);
    withIt.add(started);
    return toBuilder().streamSessions(withIt).build();
  }

  private PlaybackSessionState withoutStreamSession(StreamSessionRegistration ended) {
    var withoutIt = new HashSet<>(streamSessions);
    withoutIt.remove(ended);
    return toBuilder().streamSessions(withoutIt).build();
  }

  private PlaybackSessionState with(CurrentFormatAttempt changed) {
    return toBuilder().current(changed).build();
  }

  private PlaybackSessionState with(ViewerChoices changed) {
    return toBuilder().viewerChoices(changed).build();
  }

  private PlaybackSessionState with(KnownMediaEnds changed) {
    return toBuilder().knownMediaEnds(changed).build();
  }

  private PlaybackSessionState with(FormatFailureHistory changed) {
    return toBuilder().formatFailureHistory(changed).build();
  }

  private PlaybackSessionState with(FormatAttemptDecisions changed) {
    return toBuilder().decisions(changed).build();
  }

  private PlaybackSessionState with(OpenTrackSwitches changed) {
    return toBuilder().trackSwitches(changed).build();
  }

  /** What readers of the playback session get, with the current format attempt as {@code shown}. */
  PlaybackSessionSnapshot snapshot(@NonNull PlaybackFormatAttempt shown) {
    return PlaybackSessionSnapshot.builder()
        .playbackSessionId(origin.playbackSessionId())
        .formatAttemptCount(formatFailureHistory.formatAttemptsSpent())
        .maximumFormatAttempts(recoveryPolicy.maximumFormatAttempts())
        .requestedChoice(origin.requestedChoice())
        .playbackChoice(current.choice().playbackChoice())
        .formatChange(current.choice().formatChange())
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
    return playing().isPresent() ? viewerChoices.audioTrackPosition() : OptionalInt.empty();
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

  // The decision of the stream session shows the fetched track from now on. Fetching the same track
  // twice changes nothing more.
  private Transition showingTheFetchedAudioTrack(
      StreamSessionRegistration registration, int streamIndex) {
    var decision = decisions.of(registration.streamSessionId());
    return readyAttempts.stream()
        .filter(session -> session.registration().equals(registration))
        .findFirst()
        .flatMap(
            session -> decision.flatMap(shown -> shown.withFetchedAudioTrack(session, streamIndex)))
        .map(decisions::replacing)
        .filter(shown -> !shown.equals(decisions))
        .map(shown -> Transition.announcing(with(shown)))
        .orElseGet(() -> Transition.quiet(this));
  }

  /** Why switch {@code id} failed, or empty when what plays now is its answer. */
  Optional<TrackSwitchError> failureOf(@NonNull TrackSwitchId id) {
    var refused = Optional.ofNullable(trackSwitches.refusedAtOnce().get(id));
    if (refused.isPresent()) {
      return refused;
    }

    return trackSwitches.find(id).map(this::failureOf).orElseGet(this::whatEndedPlayback);
  }

  private Optional<TrackSwitchError> failureOf(OpenTrackSwitch trackSwitch) {
    return switch (trackSwitch.stage()) {
      case OpenTrackSwitch.Returned(var returnRegistration) ->
          Optional.of(failureAfterReturningTo(returnRegistration));
      case OpenTrackSwitch.Refused(var rejection, var _) ->
          failureThatEndedPlayback().or(() -> Optional.of(rejection));
      case OpenTrackSwitch.Abandoned(var failure) ->
          failureThatEndedPlayback().or(() -> Optional.of(failure));
      case OpenTrackSwitch.Starting _, OpenTrackSwitch.Started _ when trackSwitch.trackMissing() ->
          whatEndedPlayback().or(() -> Optional.of(new TrackSwitchError.TrackNotServed()));
      case OpenTrackSwitch.StartingBeside _,
          OpenTrackSwitch.Starting _,
          OpenTrackSwitch.Started _,
          OpenTrackSwitch.GaveWayToTheRecovery _ ->
          whatEndedPlayback();
    };
  }

  // A switch whose replacement failed to start still fails. It carries playback's failure only
  // when the earlier choice that its own return started failed too and ended playback.
  private TrackSwitchError failureAfterReturningTo(StreamSessionRegistration earlier) {
    if (current instanceof CurrentFormatAttempt.Failed(var failedRegistration, var reason, var _)
        && failedRegistration.equals(earlier)) {
      return new TrackSwitchError.PlaybackSessionFailed(reason);
    }

    return new TrackSwitchError.StreamSessionFailed();
  }

  private Optional<TrackSwitchError> whatEndedPlayback() {
    if (isClosed()) {
      return Optional.of(new TrackSwitchError.PlaybackSessionClosed());
    }

    return failureThatEndedPlayback();
  }

  private Optional<TrackSwitchError> failureThatEndedPlayback() {
    if (!isClosed() && current instanceof CurrentFormatAttempt.Failed(var _, var reason, var _)) {
      return Optional.of(new TrackSwitchError.PlaybackSessionFailed(reason));
    }

    return Optional.empty();
  }

  /**
   * A failed switch puts back only the track that it switched, and only while the viewer still
   * chooses that track.
   */
  private PlaybackSessionState withTheEarlierTrackOf(OpenTrackSwitch trackSwitch) {
    return trackSwitch
        .earlierChoicesInPlaceOf(viewerChoices)
        .map(earlier -> with(earlier).with(trackSwitch.earlierEndsInPlaceOf(knownMediaEnds)))
        .orElse(this);
  }

  // What the next format attempt starts from.
  FormatAttemptBasis basis() {
    return FormatAttemptBasis.builder()
        .command(origin.command().orElseThrow())
        .playing(current.choice())
        .encodeChoice(current.encodeChoice())
        .softwareContinuation(current.softwareContinuation())
        .viewerChoices(viewerChoices)
        .knownMediaEnds(knownMediaEnds)
        .formatFailureHistory(formatFailureHistory)
        .build();
  }
}
