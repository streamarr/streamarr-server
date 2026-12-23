package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.DynamicRangeChoice;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.decision.ViewerLimits;
import com.streamarr.server.services.streaming.playbacksession.FailedFormatAttempt.StreamSessionOutput;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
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

  /**
   * {@code next} takes the place of the current format attempt. A stream session that played until
   * then retires, unless it found its normal end (ADR 0107).
   */
  PlaybackSessionState followedBy(@NonNull CurrentFormatAttempt next) {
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

  /**
   * The stream session that the format attempt {@code start} waited for plays it. Its copy ran
   * short already where {@code shortCopy} says so.
   */
  PlaybackSessionState adopting(
      @NonNull StreamSessionFacts started,
      @NonNull Optional<ShortCopy> shortCopy,
      @NonNull CurrentFormatAttempt.Pending start) {
    var adopted = withReadyAttempt(started, start.cause());
    var ready = CurrentFormatAttempt.Ready.playing(started, start.planned()).knowing(shortCopy);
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

  /** Recovery keeps the end of a failed stream session only for the audio track that it played. */
  boolean playsTheChosenAudio(@NonNull StreamSessionFacts streamSession) {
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

  /** {@code next} takes the current format attempt's place and waits for its stream session. */
  PlaybackSessionState awaiting(@NonNull CurrentFormatAttempt.Pending next) {
    var waiting = withStreamSession(next.registration()).followedBy(next);
    var counted = waiting.with(waiting.decisions.startingAnother());
    if (next.planned().budgetUse() == PlannedStreamSession.BudgetUse.SPENDS_NO_FORMAT_ATTEMPT) {
      return counted;
    }

    return counted.with(counted.formatFailureHistory.withASpentFormatAttempt());
  }

  /** Whether a track switch changes nothing now. One at a time starts beside what plays. */
  boolean acceptsNoTrackSwitch() {
    return trackSwitches.beside().isPresent() || isClosed() || playing().isEmpty();
  }

  /**
   * The declaration decides which image track a stream session burns in, so a playback session
   * started again answers a switch only for a source without one (ADR 0119).
   */
  boolean burnsInWithoutTheDeclaration() {
    return origin.startedAgain() && !offer.imageSubtitleTracks().isEmpty();
  }

  /** Whether the ready stream session shows {@code choice} without another one. */
  boolean showsAlready(@NonNull SubtitleTrackChoice choice) {
    return playing()
        .filter(playing -> mediaPlayedBy(playing).shows(choice, viewerChoices.audioTrackPosition()))
        .isPresent();
  }

  /** What the viewer's {@code selection} of an audio track at {@code position} needs. */
  AudioTrackNeed needOf(
      @NonNull SwitchPlaybackAudioTrackCommand.Selection selection, @NonNull Duration position) {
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

  /** Whether the source has nothing left to play of {@code track} at the viewer's position. */
  boolean endedAtOrBefore(@NonNull ChosenTrack.Audio track) {
    return sourceOfAnHlsReplacementFor(track)
        .filter(source ->
            track.position().compareTo(source.mediaEnd()) >= 0
                || knowingTheEndThatTheCopyFound()
                    .knownMediaEnds
                    .sourceEndedAtOrBefore(track.position()))
        .isPresent();
  }

  /**
   * The new track chooses its own end. A copied track can shorten it only when the viewer has
   * reached its last sample, and then only at the end of that sample's segment (ADR 0064).
   */
  Optional<CopiedAudioEndQuery> copiedAudioEndQueryFor(
      @NonNull AudioTrackNeed.AnotherStreamSession need, @NonNull StreamSessionRegistration next) {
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

  /** A copy can find where every source stream ended while it plays (ADR 0107). */
  PlaybackSessionState knowingTheEndThatTheCopyFound() {
    if (current instanceof CurrentFormatAttempt.Ready playing) {
      return with(knownMediaEnds.withTheEndFoundBy(playing.shortCopy()));
    }

    return this;
  }

  /**
   * The player plays another audio rendition. A confirmed encode keeps padding the playlist even if
   * the next worker multiplexes the audio.
   */
  PlaybackSessionState choosing(@NonNull AudioTrackNeed.AnotherRendition rendition) {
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

  /**
   * Switch {@code id} to {@code track} starts the stream session {@code next}. A worker with one
   * transcode slot refuses an encode beside another, so an encode ends before its replacement.
   */
  PlaybackSessionState opening(
      @NonNull TrackSwitchId id,
      @NonNull ChosenTrack track,
      @NonNull StreamSessionRegistration next) {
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

  /** Every later format attempt plays {@code track} from the viewer's position. */
  PlaybackSessionState choosing(@NonNull ChosenTrack track) {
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

  PlaybackSessionState startingLaterFormatAttemptsAt(@NonNull Duration position) {
    return with(viewerChoices.startingAt(position)).forgettingWhatEarlierFormatAttemptsReported();
  }

  // The viewer is at the start position, whatever the earlier format attempts reported.
  private PlaybackSessionState forgettingWhatEarlierFormatAttemptsReported() {
    return toBuilder().readyAttempts(List.of()).build();
  }

  /**
   * Why {@code started} cannot complete {@code trackSwitch}. A worker failure takes precedence over
   * an ended audio track, a missing subtitle track or a repeated output that already failed.
   */
  Optional<ReplacementFailure> whyItCannotComplete(
      @NonNull OpenTrackSwitch trackSwitch, @NonNull StreamSessionFacts started) {
    var beside = trackSwitch.beside().orElseThrow();
    if (beside.failed()) {
      return Optional.of(new ReplacementFailure.StreamSessionFailed());
    }

    if (trackSwitch.track() instanceof ChosenTrack.Audio(_, var position, _)
        && !(beside.replacedOutput() instanceof FailedFormatAttempt.DirectPlay())
        && (started.isFinishedResume() || knownMediaEnds.sourceEndedAtOrBefore(position))) {
      return Optional.of(new ReplacementFailure.AudioTrackEnded());
    }

    if (!mediaPlayedBy(started).includes(trackSwitch.track())) {
      return Optional.of(new ReplacementFailure.TrackNotServed());
    }

    if (beside.repeatsTheFailedOutput(StreamSessionOutput.of(started))) {
      return Optional.of(new ReplacementFailure.StreamSessionFailed());
    }

    return Optional.empty();
  }

  /** The tracks that {@code streamSession} plays to the playback session's client. */
  PlayedMedia mediaPlayedBy(@NonNull StreamSessionFacts streamSession) {
    return new PlayedMedia(
        streamSession, origin.command().map(StartPlaybackSessionCommand::capabilityDeclaration));
  }

  PlaybackSessionState withStreamSession(@NonNull StreamSessionRegistration started) {
    var withIt = new HashSet<>(streamSessions);
    withIt.add(started);
    return toBuilder().streamSessions(withIt).build();
  }

  PlaybackSessionState withoutStreamSession(@NonNull StreamSessionRegistration ended) {
    var withoutIt = new HashSet<>(streamSessions);
    withoutIt.remove(ended);
    return toBuilder().streamSessions(withoutIt).build();
  }

  PlaybackSessionState with(@NonNull CurrentFormatAttempt changed) {
    return toBuilder().current(changed).build();
  }

  PlaybackSessionState with(@NonNull ViewerChoices changed) {
    return toBuilder().viewerChoices(changed).build();
  }

  PlaybackSessionState with(@NonNull KnownMediaEnds changed) {
    return toBuilder().knownMediaEnds(changed).build();
  }

  PlaybackSessionState with(@NonNull FormatFailureHistory changed) {
    return toBuilder().formatFailureHistory(changed).build();
  }

  PlaybackSessionState with(@NonNull FormatAttemptDecisions changed) {
    return toBuilder().decisions(changed).build();
  }

  PlaybackSessionState with(@NonNull OpenTrackSwitches changed) {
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

  /**
   * The client fetched the audio rendition at {@code streamIndex} of {@code registration}, which
   * its decision shows from now on. Fetching the same track twice changes nothing more.
   */
  PlaybackSessionState showingTheFetchedAudioTrack(
      @NonNull StreamSessionRegistration registration, int streamIndex) {
    if (isClosed()) {
      return this;
    }

    var decision = decisions.of(registration.streamSessionId());
    return readyAttempts.stream()
        .filter(session -> session.registration().equals(registration))
        .findFirst()
        .flatMap(
            session -> decision.flatMap(shown -> shown.withFetchedAudioTrack(session, streamIndex)))
        .map(fetched -> with(decisions.replacing(fetched)))
        .orElse(this);
  }

  /** Why {@code trackSwitch} failed, or empty when what plays now is its answer. */
  Optional<ReplacementFailure> failureOf(@NonNull OpenTrackSwitch trackSwitch) {
    return switch (trackSwitch.stage()) {
      case OpenTrackSwitch.Returned(var returnRegistration) ->
          Optional.of(failureAfterReturningTo(returnRegistration));
      case OpenTrackSwitch.Refused(var rejection, var _) ->
          failureThatEndedPlayback().or(() -> Optional.of(rejection));
      case OpenTrackSwitch.Abandoned(var failure) ->
          failureThatEndedPlayback().or(() -> Optional.of(failure));
      case OpenTrackSwitch.StartingBeside _,
          OpenTrackSwitch.Starting _,
          OpenTrackSwitch.Started _,
          OpenTrackSwitch.GaveWayToTheRecovery _ ->
          whatEndedPlayback();
    };
  }

  // A switch whose replacement failed to start still fails. It carries playback's failure only
  // when the earlier choice that its own return started failed too and ended playback.
  private ReplacementFailure failureAfterReturningTo(StreamSessionRegistration earlier) {
    if (current instanceof CurrentFormatAttempt.Failed(var failedRegistration, var reason, var _)
        && failedRegistration.equals(earlier)) {
      return new ReplacementFailure.PlaybackSessionFailed(reason);
    }

    return new ReplacementFailure.StreamSessionFailed();
  }

  /** Why nothing plays any more, or empty while the playback session plays or starts to. */
  Optional<ReplacementFailure> whatEndedPlayback() {
    if (isClosed()) {
      return Optional.of(new ReplacementFailure.PlaybackSessionClosed());
    }

    return failureThatEndedPlayback();
  }

  private Optional<ReplacementFailure> failureThatEndedPlayback() {
    if (!isClosed() && current instanceof CurrentFormatAttempt.Failed(var _, var reason, var _)) {
      return Optional.of(new ReplacementFailure.PlaybackSessionFailed(reason));
    }

    return Optional.empty();
  }

  /**
   * The stored extraction can change after its tracks were listed, so the stream session of {@code
   * trackSwitch} may lack the track that the viewer named, although it plays.
   */
  boolean playsWithoutTheTrackOf(@NonNull OpenTrackSwitch trackSwitch) {
    return !isClosed()
        && playing()
            .filter(playing ->
                trackSwitch.formatAttemptRegistration().equals(Optional.of(playing.registration())))
            .filter(playing -> !mediaPlayedBy(playing).includes(trackSwitch.track()))
            .isPresent();
  }

  /**
   * A failed switch puts back only the track that it switched, and only while the viewer still
   * chooses that track.
   */
  PlaybackSessionState withTheEarlierTrackOf(@NonNull OpenTrackSwitch trackSwitch) {
    return trackSwitch
        .earlierChoicesInPlaceOf(viewerChoices)
        .map(earlier -> with(earlier).with(trackSwitch.earlierEndsInPlaceOf(knownMediaEnds)))
        .orElse(this);
  }

  /** What the next format attempt starts from. */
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
