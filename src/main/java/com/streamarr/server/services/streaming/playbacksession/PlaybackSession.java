package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.BurnedInSubtitle;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.DynamicRangeChoice;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.ImageSubtitleTrack;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackDecision;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import com.streamarr.server.services.streaming.decision.ViewerLimits;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import lombok.Builder;
import lombok.NonNull;

class PlaybackSession {
  private enum Status {
    // A stream request started it again. It shows no activity until its stream session starts, so
    // a refused start leaves nothing in the active-streams view.
    WAITS_FOR_ITS_STREAM_SESSION,
    SHOWS_ACTIVITY,
    // Once the service discards the playback session, every later event changes nothing.
    CLOSED
  }

  private final UUID id;
  // Empty once a stream request started the playback session again (ADR 0119): it holds no
  // capability declaration or streaming options, so it decides no other stream session.
  private final Optional<StartPlaybackSessionCommand> command;
  private final AuthenticatedIdentity identity;
  private final UUID mediaFileId;
  private final VideoQuality requestedChoice;
  private final Clock clock;
  private final FormatRecoveryPolicy recoveryPolicy;
  private final StreamSessionOwners streamOwners;
  private final StreamingService streamingService;
  private final StreamSessionRegistration firstStreamSession;
  // Every later format attempt follows the playback choice that plays now (ADR 0052).
  private PlayingChoice choice;
  // The choice that the last format attempt that began plays when it encodes, which the
  // kept-video recovery repeats.
  private PlayingChoice encodeChoice;
  private PlaybackFormatAttempt current;
  // The tracks that every later format attempt plays, and the start position where it starts
  // until playback moves from it.
  private ViewerChoices viewerChoices;
  private KnownMediaEnds knownMediaEnds = KnownMediaEnds.none();
  private Instant lastAccessedAt;

  // The current format attempt's, which a track switch keeps while that attempt plays.
  private Optional<SoftwareContinuation> softwareContinuation;
  private PendingStart pendingStart = PendingStart.none();
  private List<VideoQuality> offeredChoices = List.of();
  private List<ImageSubtitleTrack> imageSubtitleTracks = List.of();

  // Numbers each decision. It counts a track switch's format attempt (ADR 0043) and a software
  // continuation (ADR 0044), which the format-failure history does not count against the budget.
  private int startedFormatAttempts = 1;
  private FormatFailureHistory formatFailureHistory = FormatFailureHistory.none();

  private final Set<StreamSessionRegistration> streamSessions = new HashSet<>();
  // Each stream session that a track switch replaced while it played. A failure report reaches the
  // playback session through it until the playback session closes.
  private final Map<StreamSessionRegistration, RetiredStreamSession> retiredStreamSessions =
      new HashMap<>();
  // A retired format attempt can still take a timeline report until its stream session ends.
  private final List<StreamSession> readyAttempts = new ArrayList<>();
  private final List<PlaybackDecision> decisions = new ArrayList<>();
  private UnplayedDecisions unplayedDecisions = UnplayedDecisions.none();
  private final OpenTrackSwitches trackSwitches = new OpenTrackSwitches();
  // Volatile, because hasClosed() reads it without the lock.
  private volatile Status status = Status.SHOWS_ACTIVITY;
  private final ReentrantLock lock = new ReentrantLock();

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
    this.id = command.playbackSessionId();
    this.command = Optional.of(command);
    this.identity = command.identity();
    this.mediaFileId = command.mediaFileId();
    this.requestedChoice = requestedChoice;
    this.viewerChoices = viewerChoices;
    this.clock = clock;
    this.recoveryPolicy = recoveryPolicy;
    this.streamingService = streamingService;
    this.streamOwners = streamOwners;
    firstStreamSession = first.registration();
    choice = first.playsWhenCopying();
    encodeChoice = first.playsWhenEncoding();
    softwareContinuation = first.softwareContinuation();
    current = new PlaybackFormatAttempt.Pending(first.registration());
    lastAccessedAt = clock.instant();
    streamSessions.add(first.registration());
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
    this.id = id;
    this.command = Optional.empty();
    this.identity = identity;
    this.mediaFileId = playing.getMediaFileId();
    this.requestedChoice = playsTheSourceVideo(playing) ? VideoQuality.ORIGINAL : VideoQuality.AUTO;
    this.viewerChoices =
        ViewerChoices.startingOn(
            new SubtitleTrackChoice.LanguagePreferences(), playing.getStartPosition());
    this.clock = clock;
    this.recoveryPolicy = recoveryPolicy;
    this.streamingService = streamingService;
    this.streamOwners = streamOwners;
    firstStreamSession = playing.getRegistration();
    choice = PlayingChoice.requested(requestedChoice);
    encodeChoice = choice;
    softwareContinuation = Optional.empty();
    lastAccessedAt = clock.instant();
    streamSessions.add(playing.getRegistration());
    offeredChoices = List.of(VideoQuality.ORIGINAL, VideoQuality.AUTO);
    imageSubtitleTracks = ImageSubtitleTrack.allOf(playing.getMediaProbe());
    status = Status.WAITS_FOR_ITS_STREAM_SESSION;
    adopt(playing, choice);
  }

  private static boolean playsTheSourceVideo(StreamSession session) {
    return session.getDelivery() == StreamDelivery.DIRECT_PLAY
        || session.getTranscodeDecision().transcodeMode().copiesVideo();
  }

  /** Whether a stream request started the playback session again, as after a restart. */
  boolean startedAgain() {
    return command.isEmpty();
  }

  /**
   * Shows the activity of a playback session started again once its stream session started. One
   * that closed meanwhile stays closed.
   */
  void streamSessionStartedAgain() {
    runLocked(() -> {
      if (status == Status.WAITS_FOR_ITS_STREAM_SESSION) {
        status = Status.SHOWS_ACTIVITY;
      }
    });
  }

  /**
   * Owns its first stream session in one step with {@code publication}, which lets others find this
   * playback session. A close between the two steps would leave the owner entry behind.
   */
  void ownItsFirstStreamSessionInOneStepWith(Runnable publication) {
    runLocked(() -> {
      streamOwners.add(firstStreamSession, this);
      publication.run();
    });
  }

  private <T> T locked(Supplier<T> action) {
    lock.lock();
    try {
      return action.get();
    } finally {
      lock.unlock();
    }
  }

  private void runLocked(Runnable action) {
    lock.lock();
    try {
      action.run();
    } finally {
      lock.unlock();
    }
  }

  /**
   * The streaming service started the pending format attempt's stream session, which becomes
   * current unless another format attempt or the close replaced it meanwhile.
   */
  Settled streamSessionStarted(StreamSession session, PlayingChoice choiceWhenEncoding) {
    return locked(() -> {
      offerWhatTheSourceHolds(session);
      if (!pending(session.getRegistration())) {
        return Settled.REFUSED;
      }

      // Admission can lose the padding that made the switch playable. Only this pending
      // attempt may refuse the switch and return to the earlier choice.
      var audioSwitch =
          startingTrackSwitchOf(session.getRegistration())
              .filter(change -> change.track() instanceof ChosenTrack.Audio);
      if (session.isFinishedResume() && audioSwitch.isPresent()) {
        var earlier = refuse(audioSwitch.get().id(), new ReplacementFailure.AudioTrackEnded());
        return new Settled(false, earlier);
      }

      adopt(session, choiceWhenEncoding);
      return new Settled(true, continueAfterAHardwareFailureAsItStarted(session));
    });
  }

  record Settled(boolean adopted, Optional<FormatAttemptReservation> continuation) {
    static final Settled REFUSED = new Settled(false, Optional.empty());
  }

  // Every format attempt plays the same source to the same declaration, so the first stream session
  // fixes the offered choices and the image subtitle tracks, even when a recovery replaced it.
  private void offerWhatTheSourceHolds(StreamSession session) {
    if (!session.getRegistration().equals(firstStreamSession)) {
      return;
    }

    offeredChoices =
        QualityLadderService.offeredChoicesFor(
            session.getMediaProbe(), command.orElseThrow().capabilityDeclaration());
    imageSubtitleTracks = ImageSubtitleTrack.allOf(session.getMediaProbe());
  }

  /** The streaming service refused the pending format attempt's stream session. */
  boolean streamSessionRefused(
      StreamSessionRegistration registration, CreateStreamSessionRejection rejection) {
    return locked(() -> failWhilePending(registration, failureThatEnds(rejection)));
  }

  // The client plays the format that the refused continuation before this format attempt gave up,
  // so the client's declaration is not why playback ends (ADR 0100).
  private PlaybackSessionFailure failureThatEnds(CreateStreamSessionRejection rejection) {
    var refusal = new PlaybackSessionFailure.CreationRejected(rejection);
    if (!(rejection instanceof CreateStreamSessionRejection.NoEligibleVideoFormat)) {
      return refusal;
    }

    return pendingStart.failedContinuation().orElse(refusal);
  }

  /**
   * The streaming service refused the pending format attempt while it continues a PQ, HLG or 10-bit
   * SDR encode in software: the continuation, or a recovery or return after it. That encode failed
   * as after a format error during it (ADR 0100). Empty for any other format attempt.
   */
  Optional<FormatAttemptReservation> softwareContinuationRefused(
      StreamSessionRegistration registration, CreateStreamSessionRejection rejection) {
    return locked(() ->
        reserveAfterTheFailedContinuation(
            registration, new PlaybackSessionFailure.CreationRejected(rejection)));
  }

  /**
   * The job of the pending format attempt failed to start while it continues a PQ, HLG or 10-bit
   * SDR encode in software. That encode failed as when the streaming service refuses such a format
   * attempt (ADR 0100). Empty for any other format attempt.
   */
  Optional<FormatAttemptReservation> softwareContinuationFailedToStart(
      StreamSessionRegistration registration) {
    return locked(() ->
        reserveAfterTheFailedContinuation(
            registration, new PlaybackSessionFailure.StartupFailed()));
  }

  // An 8-bit SDR encode has no range to give up, so its failed continuation ends playback. The
  // failed format attempt never started, so the next one takes its number and its format attempt.
  private Optional<FormatAttemptReservation> reserveAfterTheFailedContinuation(
      StreamSessionRegistration failedRegistration, PlaybackSessionFailure failure) {
    var continuation =
        softwareContinuation.filter(encode -> !encode.format().equals(EncodeFormat.SDR_8_BIT));
    if (continuation.isEmpty() || !pending(failedRegistration)) {
      return Optional.empty();
    }

    startedFormatAttempts--;
    if (pendingStart.budgetUse() == PlannedStreamSession.BudgetUse.SPENDS_A_FORMAT_ATTEMPT) {
      formatFailureHistory = formatFailureHistory.withAFormatAttemptGivenBack();
    }

    var failedEncode =
        new FailedFormatAttempt.EncodeWithoutSoftwareContinuation(
            new FailedFormatAttempt.Encode(
                continuation.get().codecFamily(), continuation.get().format()));
    var reservation =
        reserveAfterFailedFormatAttempt(
            failedRegistration, new FailedFormatAttempt(failure, failedEncode));
    if (reservation.flatMap(FormatAttemptReservation::next).isPresent()) {
      pendingStart = pendingStart.afterTheFailedContinuation(failure);
    }

    return reservation;
  }

  /** The pending format attempt's stream session failed to start. */
  boolean streamSessionFailedToStart(StreamSessionRegistration registration) {
    return locked(() -> failWhilePending(registration, new PlaybackSessionFailure.StartupFailed()));
  }

  private boolean failWhilePending(
      StreamSessionRegistration registration, PlaybackSessionFailure reason) {
    if (!pending(registration)) {
      return false;
    }

    current = new PlaybackFormatAttempt.Failed(registration, reason);
    streamOwners.remove(registration, this);
    return true;
  }

  boolean isPending(StreamSessionRegistration registration) {
    return locked(() -> pending(registration));
  }

  private boolean pending(StreamSessionRegistration registration) {
    return !isClosed()
        && current instanceof PlaybackFormatAttempt.Pending(var currentRegistration)
        && currentRegistration.equals(registration);
  }

  private void adopt(StreamSession session, PlayingChoice choiceWhenEncoding) {
    current = new PlaybackFormatAttempt.Ready(session);
    knownMediaEnds = knownMediaEnds.withTheChosenEndOf(session);
    keepAdmittedRendition(session);
    readyAttempts.add(session);
    decisions.add(PlaybackDecision.of(startedFormatAttempts, session, pendingStart.cause()));
    // A direct-play stream session sends the source as it is and holds no transcode decision.
    if (session.getDelivery() == StreamDelivery.HLS
        && !session.getTranscodeDecision().transcodeMode().copiesVideo()) {
      choice = choiceWhenEncoding;
    }

    takeBackTheHdrNotKeptThatNeverPlayed();
    pendingStart = pendingStart.afterTheAdoption();
    // The format change stays until the playback session ends (ADR 0106), so a later encode keeps
    // it even where it plays PQ or HLG again.
    if (choice.formatChange().isEmpty() && playsSdrWhereHdrWasKept()) {
      choice =
          new PlayingChoice(
              choice.playbackChoice(), Optional.of(PlaybackFormatChange.HDR_NOT_KEPT));
      encodeChoice = choice;
    }
  }

  // A replacement can pad its default with an encode different from the original rendition.
  // Remember the delivery it actually started, including for rollback before its first segment.
  private void keepAdmittedRendition(@NonNull StreamSession session) {
    if (session.getDelivery() != StreamDelivery.HLS
        || !(session.getTranscodeDecision().audioDelivery()
            instanceof SessionAudioDelivery.Renditions group)
        || !playsTheChosenAudio(session)) {
      return;
    }

    var audio = group.defaultTrackDecision();
    if (audio.mode() != AudioMode.TRANSCODE) {
      return;
    }

    var encoded = Optional.of(new AudioRendition(group.defaultTrackStreamIndex(), audio));
    startingTrackSwitchOf(session.getRegistration())
        .filter(change -> viewerChoices.chooses(change.track()))
        .ifPresent(change -> trackSwitches.replace(change.withAdmittedRendition(encoded)));
    viewerChoices = viewerChoices.toBuilder().chosenRendition(encoded).build();
    knownMediaEnds = knownMediaEnds.forTheEncodedRendition(session);
  }

  // A failed switch names no format change (ADR 0106), so the format attempt after it takes back
  // the HDR_NOT_KEPT that the switch's unplayed SDR named, unless it plays SDR as well.
  private void takeBackTheHdrNotKeptThatNeverPlayed() {
    if (!pendingStart.hdrNotKeptNeverPlayed() || playsSdrWhereHdrWasKept()) {
      return;
    }

    choice = choice.withoutHdrNotKept();
    encodeChoice = encodeChoice.withoutHdrNotKept();
  }

  // The adopted format attempt plays SDR of a source whose base is PQ, HLG or none, although the
  // viewer chose HDR in a fixed quality or an earlier format attempt played PQ or HLG (ADR 0106).
  private boolean playsSdrWhereHdrWasKept() {
    var video = decisions.getLast().video();
    if (video.output().videoRange() != VideoRange.SDR
        || video.source().videoRange() == VideoRange.SDR) {
      return false;
    }

    return viewerChoseHdr() || anEarlierFormatAttemptPlayedHdr();
  }

  private boolean viewerChoseHdr() {
    return command
        .map(started -> ViewerLimits.of(started.options()))
        .flatMap(ViewerLimits::dynamicRangeChoice)
        .filter(DynamicRangeChoice.HDR::equals)
        .isPresent();
  }

  private boolean anEarlierFormatAttemptPlayedHdr() {
    return IntStream.range(0, decisions.size() - 1)
        .filter(position -> !unplayedDecisions.contains(position))
        .anyMatch(
            position -> decisions.get(position).video().output().videoRange() != VideoRange.SDR);
  }

  /** The command that starts {@code planned} on what the playback session holds now. */
  CreateStreamSessionCommand commandFor(PlannedStreamSession planned) {
    return locked(() -> {
      // The retired format attempt can take a report until it is destroyed, just before this.
      forgetTheStartPositionOncePlaybackMoved();
      return FormatAttemptPlanner.commandFor(planned, stateOf());
    });
  }

  // Once the player reports that playback moved from the start position in any format attempt, the
  // client seeks the replacement itself, so the replacement starts at the beginning of the media.
  private void forgetTheStartPositionOncePlaybackMoved() {
    if (readyAttempts.stream().anyMatch(StreamSession::hasPlaybackMovedFromTheStartPosition)) {
      viewerChoices = viewerChoices.withoutStartPosition();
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
    return locked(() -> endReplacement(id, session));
  }

  /** The stream session of switch {@code id} beside the replaced one did not start. */
  EndedReplacement.Abandoned replacementFailed(TrackSwitchId id, ReplacementFailure failure) {
    return locked(() -> abandon(id, failure));
  }

  /** The streaming service refused the stream session of switch {@code id} after its encode. */
  Optional<FormatAttemptReservation> trackSwitchRefused(
      TrackSwitchId id, CreateStreamSessionRejection rejection) {
    return locked(() -> refuse(id, new ReplacementFailure.StreamSessionRefused(rejection)));
  }

  // A software continuation's first media segment can close its switch while the continuation
  // starts, so the return finds the switch in the critical section that reserves the return.
  Optional<FormatAttemptReservation> trackSwitchFailedToStart(
      StreamSessionRegistration failedRegistration) {
    return locked(() -> returnToTheEarlierChoice(failedRegistration));
  }

  /** Whether a switch in its {@code Starting} stage plans stream session {@code registration}. */
  boolean startsATrackSwitch(StreamSessionRegistration registration) {
    return locked(() -> startingTrackSwitchOf(registration).isPresent());
  }

  /** The call of switch {@code id} read its answer. */
  void answered(TrackSwitchId id) {
    runLocked(() -> trackSwitches.answered(id, current));
  }

  /** A switch whose stream session stored its first media segment keeps its track (ADR 0106). */
  void firstMediaSegmentStored(StreamSessionRegistration registration) {
    runLocked(() -> trackSwitches.storedFirstMediaSegment(registration, current));
  }

  /** The command that starts the stream session of switch {@code id} beside the current one. */
  CreateStreamSessionCommand commandBeside(TrackSwitchId id) {
    return locked(() -> {
      // The retired format attempt can take a report until it is destroyed, just before this.
      forgetTheStartPositionOncePlaybackMoved();
      var trackSwitch = trackSwitches.find(id).orElseThrow();
      return FormatAttemptPlanner.commandForATrackSwitchBeside(
          trackSwitch.planned(), stateOf(), trackSwitch.track());
    });
  }

  // The encode ends even when the switch returned to the earlier choice before its start, because
  // the switch's stream session replaced that encode as the current format attempt.
  FormatAttemptReservation formatAttemptOf(TrackSwitchId id) {
    return locked(() -> {
      var trackSwitch = trackSwitches.find(id).orElseThrow();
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
      if (returnsToTheEarlierChoiceWithoutTheTrack(trackSwitches.find(id).orElseThrow())) {
        return Outcome.rejected(new ReplacementFailure.TrackNotServed());
      }

      return answer(id);
    });
  }

  // The answer and the snapshot that it carries come from one critical section, so a return to
  // the earlier choice cannot fall between them (ADR 0106).
  Outcome<PlaybackSessionSnapshot, ReplacementFailure> answerOf(TrackSwitchId id) {
    return locked(() -> answer(id));
  }

  /** The snapshot as the answer of a track switch, or the close when the service discarded it. */
  Outcome<PlaybackSessionSnapshot, ReplacementFailure> currentSnapshot() {
    return locked(this::snapshotAsAnAnswer);
  }

  /** What the playback session plays now. Reading it counts as the client's access. */
  Optional<PlaybackSessionSnapshot> snapshot() {
    return locked(this::snapshotWhileOpen);
  }

  /** Subscription deliveries leave the viewer's last access time alone. */
  Optional<PlaybackSessionSnapshot> observedState() {
    return locked(() -> isClosed() ? Optional.empty() : Optional.of(currentState()));
  }

  OptionalInt chosenAudioFor(StreamSession session) {
    return locked(() -> {
      if (!isClosed()
          && current instanceof PlaybackFormatAttempt.Ready(var playing)
          && playing == session) {
        return viewerChoices.audioTrackPosition();
      }

      return OptionalInt.empty();
    });
  }

  UUID id() {
    return id;
  }

  AuthenticatedIdentity identity() {
    return identity;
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
    return status == Status.CLOSED;
  }

  boolean playsToNormalEnd(StreamSessionRegistration registration) {
    return locked(() -> isCurrentAttempt(registration) && endedNormally());
  }

  /**
   * What the current format attempt plays, or empty once the playback session closed or while a
   * stream request starts it again.
   */
  Optional<PlaybackSessionActivity> activity() {
    return locked(() -> {
      if (status != Status.SHOWS_ACTIVITY) {
        return Optional.empty();
      }

      return Optional.of(
          PlaybackSessionActivity.builder()
              .playbackSessionId(id)
              .authority(identity.playbackAuthority())
              .mediaFileId(mediaFileId)
              .currentFormatAttempt(current)
              .decision(lastDecision())
              .build());
    });
  }

  // A decision belongs to the current format attempt only while that attempt is ready.
  private Optional<PlaybackDecision> lastDecision() {
    if (!(current instanceof PlaybackFormatAttempt.Ready) || decisions.isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(decisions.getLast());
  }

  /**
   * The client fetched the audio rendition at {@code streamIndex} of {@code registration}. True
   * when the decision of that stream session changed to show it.
   */
  boolean fetchedAudioTrackChanged(StreamSessionRegistration registration, int streamIndex) {
    return locked(() -> replaceDecisionForFetchedTrack(registration, streamIndex));
  }

  // A decision that already shows the fetched track stays as it is, so fetching the same track
  // twice announces the change once.
  private boolean replaceDecisionForFetchedTrack(
      StreamSessionRegistration registration, int streamIndex) {
    if (isClosed()) {
      return false;
    }

    var position = positionOfDecision(registration);
    if (position.isEmpty()) {
      return false;
    }

    var index = position.getAsInt();
    var decision = decisions.get(index);
    var fetched =
        readyAttemptOf(registration)
            .flatMap(session -> decision.withFetchedAudioTrack(session, streamIndex));
    if (fetched.isEmpty() || fetched.get().equals(decision)) {
      return false;
    }

    decisions.set(index, fetched.get());
    return true;
  }

  private OptionalInt positionOfDecision(StreamSessionRegistration registration) {
    for (var position = 0; position < decisions.size(); position++) {
      if (decisions.get(position).streamSessionId().equals(registration.streamSessionId())) {
        return OptionalInt.of(position);
      }
    }

    return OptionalInt.empty();
  }

  private Optional<StreamSession> readyAttemptOf(StreamSessionRegistration registration) {
    return readyAttempts.stream()
        .filter(session -> session.getRegistration().equals(registration))
        .findFirst();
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
      if (removed.isEmpty() || !current.registration().equals(ending)) {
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
      if (!streamSessions.contains(started)) {
        return Set.of();
      }

      return closeNow();
    });
  }

  /** Closes the playback session while it plays one of {@code mediaFileIds}. */
  Set<StreamSessionRegistration> closeIfItPlaysOneOf(Set<UUID> mediaFileIds) {
    return locked(() -> {
      if (!mediaFileIds.contains(mediaFileId)) {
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

    status = Status.CLOSED;
    streamSessions.forEach(registration -> streamOwners.remove(registration, this));
    retiredStreamSessions
        .keySet()
        .forEach(registration -> streamOwners.removeRetired(registration, this));
    return Set.copyOf(streamSessions);
  }

  private Instant lastActivity() {
    if (current instanceof PlaybackFormatAttempt.Ready(var session)
        && session.getLastAccessedAt().isAfter(lastAccessedAt)) {
      return session.getLastAccessedAt();
    }

    return lastAccessedAt;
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
            .flatMap(failure -> reserveOrHoldBack(failure, Optional.empty())));
  }

  // A client names a stream session by its identifier. The playback session starts each of its
  // stream sessions once, so an identifier belongs to one registration here.
  private Optional<StreamSessionRegistration> registrationOf(UUID streamSessionId) {
    return streamSessions.stream()
        .filter(registration -> registration.streamSessionId().equals(streamSessionId))
        .findFirst();
  }

  /**
   * A worker reported that a stream session failed. {@code reported} holds what the streaming
   * service held for that stream session before this lock section.
   */
  Optional<FormatAttemptReservation> workerReportedAFailure(
      StreamSessionFailure failure, ReportedStreamSession reported) {
    return locked(() -> reserveAfterJobFailure(failure, reported));
  }

  private Optional<FormatAttemptReservation> reserveAfterJobFailure(
      StreamSessionFailure failure, ReportedStreamSession reported) {
    var failedRegistration = failure.registration();
    keepTheChosenEndOfTheFailedStreamSession(failedRegistration, reported.session());
    if (reported.endedNormally()) {
      return Optional.empty();
    }

    nameStreamsEndingEarly(failure);
    if (holdWhileItStarts(failure, reported.session())
        || failPendingReplacement(failure, reported.session())) {
      return Optional.empty();
    }

    return reserveOrHoldBack(failure, reported.session().map(PlaybackSession::outputOf));
  }

  // A hardware encoder can fail before the playback session adopts the stream session whose encode
  // it runs. The failure counts at once (ADR 0100), and the encode continues in software later.
  private boolean holdWhileItStarts(
      StreamSessionFailure failure, Optional<StreamSession> failedStreamSession) {
    var failedRegistration = failure.registration();
    if (!(failure instanceof StreamSessionFailure.RequestedVariantHardwareEncoderFailed)
        || !(pending(failedRegistration) || failsReplacementStarting(failedRegistration))) {
      return false;
    }

    var encode =
        failedStreamSession
            .map(PlaybackSession::outputOf)
            .filter(FailedFormatAttempt.Encode.class::isInstance)
            .map(FailedFormatAttempt.Encode.class::cast);
    if (encode.isEmpty()) {
      return false;
    }

    formatFailureHistory =
        formatFailureHistory.withFailedHardwareEncoder(encode.get().codecFamily());
    pendingStart = pendingStart.withTheFailedHardwareEncoderOf(failedRegistration);
    return true;
  }

  private Optional<FormatAttemptReservation> continueAfterAHardwareFailureAsItStarted(
      StreamSession adopted) {
    var registration = adopted.getRegistration();
    if (!pendingStart.hardwareEncoderFailedIn(registration)) {
      return Optional.empty();
    }

    pendingStart = pendingStart.withoutTheFailedHardwareEncoderOf(registration);
    return reserveAfter(
        new StreamSessionFailure.RequestedVariantHardwareEncoderFailed(registration),
        Optional.of(outputOf(adopted)));
  }

  // Keep the end before reserving recovery: creation can return and retire the old session while
  // the replacement still waits in the executor's queue.
  private void keepTheChosenEndOfTheFailedStreamSession(
      StreamSessionRegistration failedRegistration, Optional<StreamSession> failedStreamSession) {
    if (!isCurrentAttempt(failedRegistration)) {
      return;
    }

    failedStreamSession
        .filter(this::playsTheChosenAudio)
        .ifPresent(session -> knownMediaEnds = knownMediaEnds.orTheChosenEndOf(session));
  }

  // Recovery keeps the end of a failed stream session only for the audio track that it played.
  private boolean playsTheChosenAudio(StreamSession session) {
    var chosenAudio = viewerChoices.audioTrackPosition();
    return chosenAudio.isEmpty()
        || chosenAudio.equals(session.getMediaProbe().sessionAudioTrackPosition());
  }

  // A copied stream without samples ends early in every later format attempt, including when the
  // failure only fails the stream session a pending replacement starts (ADR 0094).
  private void nameStreamsEndingEarly(StreamSessionFailure failure) {
    var streamsWithoutSamples = streamsWithoutSamplesOf(failure);
    if (streamsWithoutSamples.isEmpty()) {
      return;
    }

    var failedRegistration = failure.registration();
    if (failedCurrentAttempt(failedRegistration) || failsReplacementStarting(failedRegistration)) {
      formatFailureHistory = formatFailureHistory.withStreamsEndingEarly(streamsWithoutSamples);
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

  private boolean failedCurrentAttempt(StreamSessionRegistration failedRegistration) {
    return isCurrentAttempt(failedRegistration) && !endedNormally();
  }

  private boolean failsReplacementStarting(StreamSessionRegistration failedRegistration) {
    return !isClosed()
        && trackSwitches
            .besideOn(failedRegistration)
            .flatMap(OpenTrackSwitch::beside)
            .filter(beside -> !beside.failed())
            .isPresent();
  }

  // A worker failure of the stream session that a replacement starts fails only the replacement,
  // because the replaced stream session still plays.
  private boolean failPendingReplacement(
      StreamSessionFailure failure, Optional<StreamSession> failedStreamSession) {
    var pending = trackSwitches.besideOn(failure.registration());
    if (pending.isEmpty()) {
      return false;
    }

    if (!isIgnoredWhileItStarts(failure, failedStreamSession)) {
      trackSwitches.replace(pending.get().failedBeside());
    }

    return true;
  }

  // A copy uses no hardware encoder, so the worker's report that one failed changes nothing, for
  // the stream session that a replacement starts as for the current one.
  private static boolean isIgnoredWhileItStarts(
      StreamSessionFailure failure, Optional<StreamSession> starting) {
    return failure instanceof StreamSessionFailure.RequestedVariantHardwareEncoderFailed
        && starting
            .map(PlaybackSession::outputOf)
            .filter(FailedFormatAttempt.Encode.class::isInstance)
            .isEmpty();
  }

  // A failure that the playback session ignores outside a replacement changes nothing during one,
  // so the replacement does not hold that failure back.
  private Optional<FormatAttemptReservation> reserveOrHoldBack(
      StreamSessionFailure failure,
      Optional<FailedFormatAttempt.StreamSessionOutput> failedOutput) {
    var retired = Optional.ofNullable(retiredStreamSessions.get(failure.registration()));
    if (retired.isPresent()) {
      learnTheLateFailure(retired.get(), failure);
      return Optional.empty();
    }

    learnTheFailedFormatAttempt(failure);
    if (isIgnored(failure) || deferToReplacement(failure)) {
      return Optional.empty();
    }

    return reserveAfter(failure, failedOutput);
  }

  // A failure enters the history as it arrives, also while a track switch replaces its stream
  // session. A switch's stream session that returns to the earlier track changed no format (ADR
  // 0106).
  private void learnTheFailedFormatAttempt(StreamSessionFailure failure) {
    if (isIgnored(failure) || trackSwitchReturnedBy(failure).isPresent()) {
      return;
    }

    failedFormatAttemptOf(failure, outputOfTheReadyAttempt())
        .ifPresent(failed -> learn(failed, choice));
  }

  // The failure of a retired stream session enters the history and starts no format attempt. A
  // failure that returns a switch's stream session before its first segment adds none (ADR 0106).
  private void learnTheLateFailure(RetiredStreamSession retired, StreamSessionFailure failure) {
    formatFailureHistory =
        formatFailureHistory.withStreamsEndingEarly(streamsWithoutSamplesOf(failure));
    if (failure instanceof StreamSessionFailure.RequestedVariantHardwareEncoderFailed
        && retired.output() instanceof FailedFormatAttempt.Encode encode) {
      formatFailureHistory = formatFailureHistory.withFailedHardwareEncoder(encode.codecFamily());
    }

    if (retired.startingTrackSwitch() && returnsAStartingTrackSwitch(failure)) {
      return;
    }

    failedFormatAttemptOf(failure, Optional.of(retired.output()))
        .ifPresent(failed -> learn(failed, retired.playing()));
  }

  private void learn(FailedFormatAttempt failed, PlayingChoice playing) {
    formatFailureHistory = formatFailureHistory.withFailedFormatAttempt(failed, playing);
  }

  // The stream session that a track switch or a recovery replaces is still current.
  private void retireTheReplacedStreamSession() {
    if (current instanceof PlaybackFormatAttempt.Ready(var replaced)) {
      retire(replaced);
    }
  }

  // A stream session that a track switch or a recovery replaced can still report a failure, which
  // enters the history unless the stream session found its normal end (ADR 0107).
  private void retire(StreamSession replaced) {
    if (replaced.getNormalEnd().isPresent()) {
      return;
    }

    var replacedRegistration = replaced.getRegistration();
    retiredStreamSessions.put(
        replacedRegistration,
        RetiredStreamSession.builder()
            .output(outputOf(replaced))
            .playing(choice)
            .startingTrackSwitch(startingTrackSwitchOf(replacedRegistration).isPresent())
            .build());
    streamOwners.addRetired(replacedRegistration, this);
  }

  // A format failure of the replaced stream session during a replacement waits for it, because
  // the replacement's stream session already starts and may leave the failed output.
  private boolean deferToReplacement(StreamSessionFailure failure) {
    var pending = trackSwitches.beside();
    if (pending.isEmpty() || !isCurrentAttempt(failure.registration())) {
      return false;
    }

    trackSwitches.replace(pending.get().holdingBack(failure));
    return true;
  }

  private Optional<FormatAttemptReservation> reserveAfter(
      StreamSessionFailure failure,
      Optional<FailedFormatAttempt.StreamSessionOutput> failedOutput) {
    if (isIgnored(failure)) {
      return Optional.empty();
    }

    // Without the declaration, only a terminal failure, which no format attempt follows, changes a
    // playback session started again. The client's own recovery starts a new one (ADR 0119).
    if (startedAgain() && !(failure instanceof StreamSessionFailure.TranscodeFailedTerminally)) {
      return Optional.empty();
    }

    // It retires while its track switch still starts, before the return to the earlier track.
    retireTheReplacedStreamSession();
    var failedRegistration = failure.registration();
    var returning = trackSwitchReturnedBy(failure);
    if (returning.isPresent()) {
      return Optional.of(reserveTheReturnToTheEarlierChoice(failedRegistration, returning.get()));
    }

    return switch (failure) {
      case StreamSessionFailure.TranscodeFailedTerminally(var _, var reason) ->
          Optional.of(failPlayback(failedRegistration, reason));
      case StreamSessionFailure.CopiedStreamsWithoutSamples(
              var _,
              var _,
              var namesCopiedVideoOrMultiplexedTrack)
          when !namesCopiedVideoOrMultiplexedTrack ->
          Optional.of(reserveAfterCopiedStreamsWithoutSamples(failedRegistration, failedOutput));
      case StreamSessionFailure.RequestedVariantHardwareEncoderFailed _ ->
          encodeOfTheCurrentAttempt()
              .map(encode -> reserveSoftwareContinuation(failedRegistration, encode));
      // Every playback choice falls back from a failed copy to another format attempt, so the
      // failure that this names ends playback only when none follows.
      case StreamSessionFailure.ClientReportedFormatError _,
          StreamSessionFailure.CopyFailed _,
          StreamSessionFailure.CopiedStreamsWithoutSamples _ ->
          failedFormatAttemptOf(failure, outputOfTheReadyAttempt())
              .flatMap(failed -> reserveAfterFailedFormatAttempt(failedRegistration, failed));
    };
  }

  // A switch's stream session that fails before its first media segment returns to the earlier
  // track (ADR 0106).
  private Optional<OpenTrackSwitch> trackSwitchReturnedBy(StreamSessionFailure failure) {
    if (!returnsAStartingTrackSwitch(failure)) {
      return Optional.empty();
    }

    return startingTrackSwitchOf(failure.registration());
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
      StreamSessionFailure failure, Optional<FailedFormatAttempt.StreamSessionOutput> readyOutput) {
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

  private Optional<FailedFormatAttempt.StreamSessionOutput> outputOfTheReadyAttempt() {
    if (current instanceof PlaybackFormatAttempt.Ready(var session)) {
      return Optional.of(outputOf(session));
    }

    return Optional.empty();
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
          current instanceof PlaybackFormatAttempt.Pending
              && startingTrackSwitchOf(failedRegistration).isEmpty();
      case StreamSessionFailure.RequestedVariantHardwareEncoderFailed(var _) ->
          encodeOfTheCurrentAttempt().isEmpty();
      case StreamSessionFailure.CopyFailed(var _, var _),
          StreamSessionFailure.TranscodeFailedTerminally(var _, var _),
          StreamSessionFailure.CopiedStreamsWithoutSamples(var _, var _, var _) ->
          false;
    };
  }

  // A starting switch's failure that a track switch held back stayed out of the history. It
  // recovers here once that stream session stored its first media segment.
  private Optional<FormatAttemptReservation> reserveAfterFailedFormatAttempt(
      StreamSessionRegistration failedRegistration, FailedFormatAttempt failed) {
    learn(failed, choice);
    var spent = formatFailureHistory.formatAttemptsSpent();
    return switch (recoveryPolicy.after(choice, failed, spent)) {
      case NextFormatAttempt.Fail(var reason) ->
          Optional.of(failPlayback(failedRegistration, reason));
      case NextFormatAttempt.Encode encode ->
          Optional.of(
              reserveTheRecoveryOf(
                  failedRegistration,
                  FormatAttemptPlanner.planAnEncodeAfterAFailure(
                      StreamSessionRegistration.forNewStreamSession(), encode),
                  causeOf(failed)));
      case NextFormatAttempt.CopyOrEncode copyOrEncode ->
          Optional.of(
              reserveTheRecoveryOf(
                  failedRegistration,
                  FormatAttemptPlanner.planACopyOrEncodeAfterAFailure(
                      StreamSessionRegistration.forNewStreamSession(), copyOrEncode),
                  causeOf(failed)));
      case NextFormatAttempt.CopyWithDolbyVisionStrippedOrEncode stripped ->
          Optional.of(
              reserveTheRecoveryOf(
                  failedRegistration,
                  FormatAttemptPlanner.planACopyWithDolbyVisionStrippedOrEncodeAfterAFailure(
                      StreamSessionRegistration.forNewStreamSession(), stripped),
                  DecisionReason.DOLBY_VISION_COPY_FAILED));
    };
  }

  private FormatAttemptReservation reserveAfterCopiedStreamsWithoutSamples(
      StreamSessionRegistration failedRegistration,
      Optional<FailedFormatAttempt.StreamSessionOutput> failedOutput) {
    var exhausted = recoveryPolicy.exhaustedBy(formatFailureHistory.formatAttemptsSpent());
    if (exhausted.isPresent()) {
      return failPlayback(failedRegistration, exhausted.get());
    }

    return reserveTheRecoveryOf(
        failedRegistration,
        planAfterCopiedStreamsWithoutSamples(failedOutput),
        DecisionReason.COPIED_AUDIO_WITHOUT_SAMPLES);
  }

  // The playback session holds its ready stream session, and the streaming service holds a pending
  // one from before its job starts. A pending one that it no longer holds keeps the encode choice.
  private PlannedStreamSession planAfterCopiedStreamsWithoutSamples(
      Optional<FailedFormatAttempt.StreamSessionOutput> found) {
    var next = StreamSessionRegistration.forNewStreamSession();
    var state = stateOf();
    if (outputOfTheReadyAttempt().or(() -> found).filter(PlaybackSession::isACopy).isEmpty()) {
      return FormatAttemptPlanner.planAfterCopiedStreamsWithoutSamples(next, state);
    }

    return FormatAttemptPlanner.planAfterCopiedStreamsWithoutSamplesInACopy(next, state);
  }

  private static boolean isACopy(FailedFormatAttempt.StreamSessionOutput output) {
    return switch (output) {
      case FailedFormatAttempt.Copy _, FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase _ -> true;
      case FailedFormatAttempt.DirectPlay _, FailedFormatAttempt.Encode _ -> false;
    };
  }

  private FormatAttemptReservation reserveSoftwareContinuation(
      StreamSessionRegistration failedRegistration, FailedFormatAttempt.Encode encode) {
    formatFailureHistory = formatFailureHistory.withFailedHardwareEncoder(encode.codecFamily());
    var continuation =
        FormatAttemptPlanner.planASoftwareContinuation(
            StreamSessionRegistration.forNewStreamSession(), stateOf(), encode);
    trackSwitches.continuedInSoftware(failedRegistration, continuation);
    return reserveTheRecoveryOf(
        failedRegistration, continuation, DecisionReason.HARDWARE_ENCODER_FAILED);
  }

  // Only a recovery takes the place of a switch's return. The return itself and a new switch
  // reserve their format attempts through reserveNextFormatAttempt.
  private FormatAttemptReservation reserveTheRecoveryOf(
      StreamSessionRegistration failedRegistration,
      PlannedStreamSession recovery,
      DecisionReason cause) {
    trackSwitches.recovered(failedRegistration, recovery.registration(), viewerChoices);
    return reserveNextFormatAttempt(failedRegistration, recovery, Optional.of(cause));
  }

  private Optional<FailedFormatAttempt.Encode> encodeOfTheCurrentAttempt() {
    if (current instanceof PlaybackFormatAttempt.Ready(var session)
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
      case FailedFormatAttempt.Encode _, FailedFormatAttempt.EncodeWithoutSoftwareContinuation _ ->
          DecisionReason.ENCODE_FAILED;
    };
  }

  // A format attempt fails before it is ready only through a worker's report about a copy, and the
  // Dolby Vision conversion failure only from a profile 7 copy on a PQ base (#651), so that report
  // names a Dolby Vision copy on an HDR base.
  private static FailedFormatAttempt failedAttempt(
      Optional<FailedFormatAttempt.StreamSessionOutput> readyOutput,
      PlaybackSessionFailure reason) {
    return new FailedFormatAttempt(
        reason, readyOutput.orElseGet(() -> outputOfAPendingCopy(reason)));
  }

  private static FailedFormatAttempt.StreamSessionOutput outputOfAPendingCopy(
      PlaybackSessionFailure reason) {
    if (reason instanceof PlaybackSessionFailure.DolbyVisionConversionFailed) {
      return new FailedFormatAttempt.DolbyVisionCopyOnAnHdrBase();
    }

    return new FailedFormatAttempt.Copy();
  }

  private static FailedFormatAttempt.StreamSessionOutput outputOf(StreamSession session) {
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

  // A track switch's format attempt in place of the stream session that ended, which starts at the
  // viewer's position that the viewer's choices hold.
  private FormatAttemptReservation reserveAtTheViewersPosition(
      StreamSessionRegistration endedRegistration, PlannedStreamSession planned) {
    return reserveNextFormatAttempt(endedRegistration, planned, Optional.empty());
  }

  private FormatAttemptReservation reserveTheEarlierTrack(
      StreamSessionRegistration endedRegistration, OpenTrackSwitch trackSwitch) {
    returnToTheEarlierTrack(trackSwitch);
    pendingStart =
        pendingStart.withHdrNotKeptNeverPlayed(namedHdrNotKeptSinceItOpened(trackSwitch));
    unplayedDecisions =
        unplayedDecisions.withThoseSince(trackSwitch.earlierDecisionCount(), decisions.size());
    startLaterFormatAttemptsAt(trackSwitch.track().position());
    return reserveAtTheViewersPosition(
        endedRegistration,
        FormatAttemptPlanner.planTheReturnToTheEarlierTrack(
            StreamSessionRegistration.forNewStreamSession(), stateOf(), trackSwitch.track()));
  }

  private boolean namedHdrNotKeptSinceItOpened(OpenTrackSwitch trackSwitch) {
    var hdrNotKept = Optional.of(PlaybackFormatChange.HDR_NOT_KEPT);
    return choice.formatChange().equals(hdrNotKept)
        && !trackSwitch.earlierFormatChange().equals(hdrNotKept);
  }

  private FormatAttemptReservation reserveTheReturnToTheEarlierChoice(
      StreamSessionRegistration failedRegistration, OpenTrackSwitch trackSwitch) {
    var returned = reserveTheEarlierTrack(failedRegistration, trackSwitch);
    trackSwitches.replace(
        trackSwitch.returnedTo(
            returned.next().map(PlannedStreamSession::registration).orElseThrow()));
    return returned;
  }

  private Optional<OpenTrackSwitch> startingTrackSwitchOf(StreamSessionRegistration registration) {
    return trackSwitches.startingOn(registration);
  }

  // A failed switch puts back only the track that it switched, and only while the viewer still
  // chooses that track.
  private void returnToTheEarlierTrack(OpenTrackSwitch trackSwitch) {
    var earlier = trackSwitch.earlierChoicesInPlaceOf(viewerChoices);
    if (earlier.isEmpty()) {
      return;
    }

    viewerChoices = earlier.get();
    knownMediaEnds = trackSwitch.earlierEndsInPlaceOf(knownMediaEnds);
  }

  private void startLaterFormatAttemptsAt(Duration position) {
    viewerChoices = viewerChoices.startingAt(position);
    forgetWhatEarlierFormatAttemptsReported();
  }

  // The viewer is at the start position, whatever the earlier format attempts reported.
  private void forgetWhatEarlierFormatAttemptsReported() {
    readyAttempts.clear();
  }

  private PlaybackSessionState stateOf() {
    return PlaybackSessionState.builder()
        .playing(choice)
        .encodeChoice(encodeChoice)
        .softwareContinuation(softwareContinuation)
        .command(command.orElseThrow())
        .viewerChoices(viewerChoices)
        .knownMediaEnds(knownMediaEnds)
        .formatFailureHistory(formatFailureHistory)
        .build();
  }

  private FormatAttemptReservation reserveNextFormatAttempt(
      StreamSessionRegistration failedRegistration,
      PlannedStreamSession next,
      Optional<DecisionReason> cause) {
    var registration = next.registration();
    choice = next.playsWhenCopying();
    encodeChoice = next.playsWhenEncoding();
    softwareContinuation = next.softwareContinuation();
    lastAccessedAt = clock.instant();
    current = new PlaybackFormatAttempt.Pending(registration);
    pendingStart = pendingStart.followedBy(next, cause);
    if (next.budgetUse() == PlannedStreamSession.BudgetUse.SPENDS_A_FORMAT_ATTEMPT) {
      formatFailureHistory = formatFailureHistory.withASpentFormatAttempt();
    }

    startedFormatAttempts++;
    streamSessions.add(registration);
    streamOwners.remove(failedRegistration, this);
    streamOwners.add(registration, this);
    return FormatAttemptReservation.builder()
        .playback(this)
        .retired(failedRegistration)
        .next(Optional.of(next))
        .trackSwitch(Optional.empty())
        .build();
  }

  private boolean isCurrentAttempt(StreamSessionRegistration registration) {
    return !isClosed()
        && current.registration().equals(registration)
        && !(current instanceof PlaybackFormatAttempt.Failed);
  }

  // A copy that ran short after every source stream ended ends playback normally, which wins over
  // every failure in its stream session (ADR 0052).
  private boolean endedNormally() {
    return current instanceof PlaybackFormatAttempt.Ready(var session)
        && session.getNormalEnd().isPresent();
  }

  private FormatAttemptReservation failPlayback(
      StreamSessionRegistration failedRegistration, PlaybackSessionFailure reason) {
    lastAccessedAt = clock.instant();
    current = new PlaybackFormatAttempt.Failed(failedRegistration, reason);
    streamOwners.remove(failedRegistration, this);
    return FormatAttemptReservation.builder()
        .playback(this)
        .retired(failedRegistration)
        .next(Optional.empty())
        .trackSwitch(Optional.empty())
        .build();
  }

  // One replacement at a time: a switch that finds another one starting changes nothing.
  private Outcome<TrackSwitch, SubtitleTrackSwitchRejection> reserveSubtitleTrackSwitch(
      UUID streamSessionId, ChosenTrack.Subtitle track) {
    var replacing = playbackReplacing(streamSessionId);
    if (replacing.isPresent()) {
      return Outcome.rejected(
          new SubtitleTrackSwitchRejection.StreamSessionReplaced(replacing.get()));
    }

    if (trackSwitches.beside().isPresent()
        || isClosed()
        || !(current instanceof PlaybackFormatAttempt.Ready(var session))) {
      return Outcome.accepted(new TrackSwitch.Unchanged());
    }

    if (burnsInWithoutTheDeclaration()) {
      return Outcome.accepted(new TrackSwitch.NewPlaybackSessionNeeded());
    }

    if (plays(session, track.choice())) {
      viewerChoices = viewerChoices.withSubtitleTrack(track.choice());
      return Outcome.accepted(new TrackSwitch.Unchanged());
    }

    return Outcome.accepted(reserveTrackSwitch(session, track));
  }

  // A switch that names a replaced stream session is refused, or the client would take the answer
  // for success and lose the viewer's choice. Playback that closed or failed answers as it is.
  private Optional<PlaybackSessionSnapshot> playbackReplacing(UUID streamSessionId) {
    if (current instanceof PlaybackFormatAttempt.Failed
        || current.streamSessionId().equals(streamSessionId)) {
      return Optional.empty();
    }

    return snapshotWhileOpen();
  }

  // An encode holds a transcode slot that its replacement, an encode too, needs. A worker with one
  // slot would refuse that replacement every time, so the encode ends before it starts.
  private TrackSwitch reserveTrackSwitch(StreamSession replaced, ChosenTrack track) {
    if (startedAgain()) {
      return new TrackSwitch.NewPlaybackSessionNeeded();
    }

    knownMediaEnds = knownMediaEnds.withEndsFoundBy(replaced);
    if (!(outputOf(replaced) instanceof FailedFormatAttempt.Encode)) {
      return new TrackSwitch.StartsBeside(reserveReplacement(replaced, track));
    }

    retire(replaced);
    var opened = openedOnTheEarlierChoices(track);
    keepChosenTrack(track);
    var planned =
        FormatAttemptPlanner.planATrackSwitchAfterTheEncode(
            StreamSessionRegistration.forNewStreamSession(), stateOf(), track);
    reserveAtTheViewersPosition(replaced.getRegistration(), planned);
    var trackSwitch =
        opened
            .replaced(replaced.getRegistration())
            .planned(planned)
            .stage(new OpenTrackSwitch.Starting())
            .build();
    trackSwitches.open(trackSwitch, current);
    return new TrackSwitch.StartsAfter(trackSwitch.id());
  }

  // A switch keeps the choices that it found, which return when it fails as it starts.
  private OpenTrackSwitch.OpenTrackSwitchBuilder openedOnTheEarlierChoices(ChosenTrack track) {
    return OpenTrackSwitch.builder()
        .id(TrackSwitchId.random())
        .track(track)
        .earlierChoices(viewerChoices)
        .earlierEnds(knownMediaEnds)
        .earlierFormatChange(choice.formatChange())
        .earlierDecisionCount(decisions.size());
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
          SubtitleTrackChoice.forcedImageTrack(probe, session.getSubtitleModeAfterOff());
      case SubtitleTrackChoice.LanguagePreferences _
          when session.getStartingSubtitleRendition().isPresent() ->
          Optional.<StreamInfo>empty();
      case SubtitleTrackChoice.LanguagePreferences _ ->
          SubtitleTrackChoice.forcedImageTrack(probe, session.getSubtitleMode());
    };
  }

  // The client's subtitle layer draws its formats itself, so the server burns in no such track
  // (ADR 0097).
  private Optional<BurnedInSubtitle> burnedInBy(Optional<StreamInfo> track) {
    return command.flatMap(
        started -> track.flatMap(started.capabilityDeclaration()::burnedInSubtitleOf));
  }

  // The declaration decides which image track a stream session burns in, so a playback session
  // started again answers a switch only for a source without one (ADR 0119).
  private boolean burnsInWithoutTheDeclaration() {
    return startedAgain() && !imageSubtitleTracks.isEmpty();
  }

  // The player shows and hides a text rendition itself, so a choice that the stream session
  // already plays changes only the track that later format attempts start on.
  private boolean plays(StreamSession session, SubtitleTrackChoice choice) {
    return switch (choice) {
      case SubtitleTrackChoice.Off _ ->
          session
              .getBurnedInSubtitle()
              .equals(
                  burnedInBy(
                      subtitleTrackFor(session, choice, viewerChoices.audioTrackPosition())));
      case SubtitleTrackChoice.AtPosition(var position) -> playsTrackAt(session, position);
      case SubtitleTrackChoice.LanguagePreferences _ -> false;
    };
  }

  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> answer(TrackSwitchId id) {
    return switch (trackSwitches.find(id).orElseThrow().stage()) {
      case OpenTrackSwitch.Returned(var returnRegistration) ->
          Outcome.rejected(failureAfterReturningTo(returnRegistration));
      case OpenTrackSwitch.Refused(var rejection, var _) ->
          Outcome.rejected(failureThatEndedPlayback().orElse(rejection));
      case OpenTrackSwitch.Abandoned(var failure) ->
          Outcome.rejected(failureThatEndedPlayback().orElse(failure));
      case OpenTrackSwitch.StartingBeside _,
          OpenTrackSwitch.Starting _,
          OpenTrackSwitch.Started _,
          OpenTrackSwitch.GaveWayToTheRecovery _ ->
          snapshotAsAnAnswer();
    };
  }

  // A switch whose replacement failed to start still fails. It carries playback's failure only
  // when the earlier choice that its own return started failed too and ended playback.
  private ReplacementFailure failureAfterReturningTo(StreamSessionRegistration earlier) {
    return switch (current) {
      case PlaybackFormatAttempt.Failed(var failedRegistration, var reason)
          when failedRegistration.equals(earlier) ->
          new ReplacementFailure.PlaybackSessionFailed(reason);
      case PlaybackFormatAttempt.Failed _,
          PlaybackFormatAttempt.Ready _,
          PlaybackFormatAttempt.Pending _ ->
          new ReplacementFailure.StreamSessionFailed();
    };
  }

  // The refusal decides the switch's answer even after a failure returned the earlier track.
  private Optional<FormatAttemptReservation> refuse(
      TrackSwitchId id, ReplacementFailure.Refusal rejection) {
    var trackSwitch = trackSwitches.find(id).orElseThrow();
    trackSwitches.replace(trackSwitch.refused(rejection));
    var refusedRegistration = trackSwitch.planned().registration();
    if (!pending(refusedRegistration)) {
      return Optional.empty();
    }

    return Optional.of(reserveTheEarlierTrack(refusedRegistration, trackSwitch));
  }

  // A switch's new stream session that failed before storing its first media segment returns
  // playback to the earlier track at the viewer's position, spending no format attempt (ADR 0106).
  private Optional<FormatAttemptReservation> returnToTheEarlierChoice(
      StreamSessionRegistration failedRegistration) {
    if (!isCurrentAttempt(failedRegistration) || endedNormally()) {
      return Optional.empty();
    }

    return startingTrackSwitchOf(failedRegistration)
        .map(trackSwitch -> reserveTheReturnToTheEarlierChoice(failedRegistration, trackSwitch));
  }

  // The stored extraction can change after its tracks were listed, so the new stream session may
  // lack the track that the viewer named. The encode has ended, so that stream session plays on,
  // and later format attempts keep the earlier choice unless the viewer chose since.
  private boolean returnsToTheEarlierChoiceWithoutTheTrack(OpenTrackSwitch trackSwitch) {
    if (isClosed()
        || !(current instanceof PlaybackFormatAttempt.Ready(var session))
        || !trackSwitch.formatAttemptRegistration().equals(Optional.of(session.getRegistration()))
        || serves(session, trackSwitch.track())) {
      return false;
    }

    returnToTheEarlierTrack(trackSwitch);
    return true;
  }

  private Outcome<TrackSwitch, AudioTrackSwitchRejection> reserveAudioTrackSwitch(
      UUID streamSessionId,
      SwitchPlaybackAudioTrackCommand.Selection selection,
      Duration position) {
    var replacing = playbackReplacing(streamSessionId);
    if (replacing.isPresent()) {
      return Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionReplaced(replacing.get()));
    }

    if (trackSwitches.beside().isPresent()
        || isClosed()
        || !(current instanceof PlaybackFormatAttempt.Ready(var session))) {
      return Outcome.accepted(new TrackSwitch.Unchanged());
    }

    if (burnsInWithoutTheDeclaration()) {
      return Outcome.accepted(new TrackSwitch.NewPlaybackSessionNeeded());
    }

    return switch (selection) {
      case SwitchPlaybackAudioTrackCommand.AtPosition(var trackPosition) ->
          reserveAudioTrackAtPosition(session, new ChosenTrack.Audio(trackPosition, position));
      case SwitchPlaybackAudioTrackCommand.Rendition(var name) ->
          reserveNamedAudioRendition(session, name, position);
    };
  }

  private Outcome<TrackSwitch, AudioTrackSwitchRejection> reserveNamedAudioRendition(
      StreamSession session, String name, Duration position) {
    var named = session.audioRenditionNamed(name);
    if (named.isEmpty()) {
      return Outcome.rejected(new AudioTrackSwitchRejection.AudioRenditionNotFound());
    }

    var track = new ChosenTrack.Audio(named.get().trackPosition(), position);
    return reserveAudioRenditionSwitch(
        session, track, named.map(SessionAudioDelivery.NamedAudioRendition::rendition));
  }

  private Outcome<TrackSwitch, AudioTrackSwitchRejection> reserveAudioTrackAtPosition(
      StreamSession session, ChosenTrack.Audio track) {
    var trackPosition = track.trackPosition();
    if (trackPosition < 0 || trackPosition >= session.getMediaProbe().audioStreams().size()) {
      return Outcome.rejected(new AudioTrackSwitchRejection.AudioTrackNotInFile());
    }

    return switch (session.getDelivery()) {
      case DIRECT_PLAY -> reserveDirectPlayAudioSwitch(session, track);
      case HLS -> reserveHlsAudioSwitch(session, track);
    };
  }

  private Outcome<TrackSwitch, AudioTrackSwitchRejection> reserveDirectPlayAudioSwitch(
      StreamSession session, ChosenTrack.Audio track) {
    if (session.getDirectPlayAudioTrackPosition().equals(OptionalInt.of(track.trackPosition()))) {
      return Outcome.accepted(new TrackSwitch.Unchanged());
    }

    return Outcome.accepted(reserveTrackSwitch(session, track));
  }

  private Outcome<TrackSwitch, AudioTrackSwitchRejection> reserveHlsAudioSwitch(
      StreamSession session, ChosenTrack.Audio track) {
    if (session.getReplacementAudioTracks().stream()
        .noneMatch(candidate -> candidate.position() == track.trackPosition())) {
      return reserveAudioRenditionSwitch(session, track, Optional.empty());
    }

    return reserveHlsAudioReplacement(
        session,
        track,
        subtitleTrackFor(
            session, viewerChoices.subtitleTrackChoice(), OptionalInt.of(track.trackPosition())));
  }

  // The player switches renditions itself unless the forced image track burned into the video
  // changes.
  private Outcome<TrackSwitch, AudioTrackSwitchRejection> reserveAudioRenditionSwitch(
      StreamSession session, ChosenTrack.Audio track, Optional<AudioRendition> named) {
    var chosenAudio = OptionalInt.of(track.trackPosition());
    var subtitle = subtitleTrackFor(session, viewerChoices.subtitleTrackChoice(), chosenAudio);
    if (session.getBurnedInSubtitle().equals(burnedInBy(subtitle))) {
      var alreadyChosen = viewerChoices.audioTrackPosition().equals(chosenAudio);
      keepRenditionAudioTrack(session, track.trackPosition(), named);
      return Outcome.accepted(
          alreadyChosen ? new TrackSwitch.Unchanged() : new TrackSwitch.AudioSelectionChanged());
    }

    return reserveHlsAudioReplacement(session, track, subtitle);
  }

  private Outcome<TrackSwitch, AudioTrackSwitchRejection> reserveHlsAudioReplacement(
      StreamSession session, ChosenTrack.Audio track, Optional<StreamInfo> subtitle) {
    if (startedAgain()) {
      return Outcome.accepted(new TrackSwitch.NewPlaybackSessionNeeded());
    }

    if (audioReplacementEnded(session, track, subtitle)) {
      return Outcome.rejected(new AudioTrackSwitchRejection.AudioTrackEnded());
    }

    return Outcome.accepted(reserveTrackSwitch(session, track));
  }

  // The new track chooses its own end. A copied track can shorten it only when the viewer has
  // reached its last sample, and then only at the end of that sample's segment (ADR 0064).
  private boolean audioReplacementEnded(
      StreamSession session, ChosenTrack.Audio track, Optional<StreamInfo> subtitle) {
    var source = session.getMediaProbe().withSessionAudioTrackAt(track.trackPosition());
    var ends = knownMediaEnds.withEndsFoundBy(session);
    var position = track.position();
    if (position.compareTo(source.mediaEnd()) >= 0 || ends.sourceEndedAtOrBefore(position)) {
      return true;
    }

    if (source.probedSessionAudioEnd().filter(end -> position.compareTo(end) >= 0).isEmpty()) {
      return false;
    }

    var state = stateOf().toBuilder().knownMediaEnds(ends).build();
    var plan =
        FormatAttemptPlanner.planATrackSwitchBeside(
            StreamSessionRegistration.forNewStreamSession(), state, track);
    var replacement = FormatAttemptPlanner.commandForATrackSwitchBeside(plan, state, track);
    return streamingService
        .copiedAudioEnd(replacement, source, subtitle)
        .filter(end -> position.compareTo(end) >= 0)
        .isPresent();
  }

  // A confirmed encode keeps padding the playlist even if the next worker multiplexes the audio.
  // Confirming the same rendition by position keeps its admitted delivery too.
  private void keepRenditionAudioTrack(
      StreamSession playing, int trackPosition, Optional<AudioRendition> named) {
    var selected = viewerChoices.audioTrackPosition();
    var previous =
        selected.isPresent() ? selected : playing.getMediaProbe().sessionAudioTrackPosition();
    var rendition =
        previous.equals(OptionalInt.of(trackPosition))
            ? named.or(viewerChoices::chosenRendition)
            : named;
    var encoded = rendition.filter(track -> track.decision().mode() == AudioMode.TRANSCODE);
    viewerChoices = viewerChoices.withAudioTrack(trackPosition);
    if (encoded.isPresent()) {
      viewerChoices = viewerChoices.toBuilder().chosenRendition(encoded).build();
      knownMediaEnds = knownMediaEnds.forTheEncodedRendition(playing);
    } else {
      knownMediaEnds = knownMediaEnds.forTheRenditionAudioTrack(playing, trackPosition);
    }
  }

  // The replaced stream session stays the current format attempt until the replacement completes,
  // so the reaper and a closing client act on it as on any other.
  private TrackSwitchId reserveReplacement(StreamSession replaced, ChosenTrack track) {
    var planned =
        FormatAttemptPlanner.planATrackSwitchBeside(
            StreamSessionRegistration.forNewStreamSession(), stateOf(), track);
    var trackSwitch =
        openedOnTheEarlierChoices(track)
            .replaced(replaced.getRegistration())
            .planned(planned)
            .stage(
                OpenTrackSwitch.StartingBeside.builder()
                    .replacedOutput(outputOf(replaced))
                    .heldBackFailure(Optional.empty())
                    .streamSessionStatus(OpenTrackSwitch.StreamSessionStatus.STARTING)
                    .build())
            .build();
    streamSessions.add(planned.registration());
    streamOwners.add(planned.registration(), this);
    trackSwitches.open(trackSwitch, current);
    return trackSwitch.id();
  }

  // Ending the replacement shares one critical section with adopting its stream session, or with
  // reserving the recovery that it held back, so no worker failure or second switch can fall
  // between them.
  private EndedReplacement endReplacement(TrackSwitchId id, StreamSession session) {
    var taken = takeReplacement(id);
    if (taken.isEmpty()) {
      return new EndedReplacement.Abandoned(session.getRegistration(), Optional.empty());
    }

    // A copy can find where every source stream ended after the switch reserved its replacement.
    if (current instanceof PlaybackFormatAttempt.Ready(var playing)) {
      knownMediaEnds = knownMediaEnds.withEndsFoundBy(playing);
    }

    var trackSwitch = taken.get();
    var failure = failureOf(trackSwitch, session);
    if (failure.isPresent()) {
      forgetStream(session.getRegistration());
      return endWithoutCompleting(trackSwitch, failure.get());
    }

    var track = trackSwitch.track();
    keepChosenTrack(track);
    pendingStart = pendingStart.followedBy(trackSwitch.planned(), causeOf(track));
    startedFormatAttempts++;
    lastAccessedAt = clock.instant();
    retireTheReplacedStreamSession();
    streamOwners.remove(trackSwitch.replaced(), this);
    encodeChoice = trackSwitch.planned().playsWhenEncoding();
    trackSwitches.replace(trackSwitch.completed());
    adopt(session, encodeChoice);
    return new EndedReplacement.Completed(
        trackSwitch.replaced(), continueAfterAHardwareFailureAsItStarted(session));
  }

  private EndedReplacement.Abandoned endWithoutCompleting(
      OpenTrackSwitch trackSwitch, ReplacementFailure failure) {
    var beside = trackSwitch.beside().orElseThrow();
    var abandoned = trackSwitch.abandoned(failure);
    trackSwitches.replace(abandoned);
    var registration = trackSwitch.planned().registration();
    if (beside.heldBackFailure().isEmpty()) {
      return new EndedReplacement.Abandoned(registration, Optional.empty());
    }

    // Recovery can play the chosen track in another format unless that track already ended.
    // In that case keep the refusal and play the earlier track at the viewer's position.
    var ended = failure instanceof ReplacementFailure.AudioTrackEnded;
    if (ended) {
      startLaterFormatAttemptsAt(trackSwitch.track().position());
    } else {
      keepChosenTrack(trackSwitch.track());
    }

    var recovery =
        reserveAfter(beside.heldBackFailure().get(), Optional.of(beside.replacedOutput()));
    if (recovery.isPresent() && !ended) {
      trackSwitches.replace(abandoned.gaveWayToTheRecovery());
    }

    return new EndedReplacement.Abandoned(registration, recovery);
  }

  // A worker failure takes precedence over an ended audio track, a missing subtitle track or
  // a repeated output that already failed.
  private Optional<ReplacementFailure> failureOf(
      OpenTrackSwitch trackSwitch, StreamSession replacement) {
    var beside = trackSwitch.beside().orElseThrow();
    if (beside.failed() || hasEnded(replacement)) {
      return Optional.of(new ReplacementFailure.StreamSessionFailed());
    }

    if (trackSwitch.track() instanceof ChosenTrack.Audio(_, var position, _)
        && !(beside.replacedOutput() instanceof FailedFormatAttempt.DirectPlay())
        && (replacement.isFinishedResume() || knownMediaEnds.sourceEndedAtOrBefore(position))) {
      return Optional.of(new ReplacementFailure.AudioTrackEnded());
    }

    if (!serves(replacement, trackSwitch.track())) {
      return Optional.of(new ReplacementFailure.TrackNotServed());
    }

    if (repeatsTheFailedOutput(beside, replacement)) {
      return Optional.of(new ReplacementFailure.StreamSessionFailed());
    }

    return Optional.empty();
  }

  // A sweep can end a stream session that went idle before its switch completed. The sweep removes
  // it under this playback session's lock, so it ends before this check or after the switch.
  private boolean hasEnded(StreamSession replacement) {
    return streamingService.findSession(replacement.getRegistration()).isEmpty();
  }

  // A failure of the replaced stream session that the replacement held back fails the replacement
  // too only when it plays the same output: the same delivery, kind of copy, or encode.
  private static boolean repeatsTheFailedOutput(
      OpenTrackSwitch.StartingBeside beside, StreamSession replacement) {
    return beside.heldBackFailure().isPresent()
        && outputOf(replacement).equals(beside.replacedOutput());
  }

  private boolean serves(StreamSession replacement, ChosenTrack track) {
    return switch (track) {
      case ChosenTrack.Subtitle(SubtitleTrackChoice.AtPosition(var trackPosition), var _) ->
          playsTrackAt(replacement, trackPosition);
      case ChosenTrack.Audio _, ChosenTrack.Subtitle _ -> true;
    };
  }

  // An image track plays drawn into the video, or in the client's subtitle layer while the video
  // carries no other track. A text track plays as a rendition of an HLS stream session that draws
  // no other track over it.
  private boolean playsTrackAt(StreamSession session, int trackPosition) {
    var imageTrack = session.getMediaProbe().burnedInSubtitleAt(trackPosition);
    if (imageTrack.isPresent()) {
      return burnedInBy(session.getMediaProbe().subtitleTrackAt(trackPosition))
          .equals(session.getBurnedInSubtitle());
    }

    return session.getDelivery() != StreamDelivery.DIRECT_PLAY
        && session.getBurnedInSubtitle().isEmpty()
        && session.servesSubtitleTrackAt(trackPosition);
  }

  private void keepChosenTrack(ChosenTrack track) {
    switch (track) {
      case ChosenTrack.Audio(var trackPosition, var position, _) -> {
        viewerChoices = viewerChoices.withAudioTrack(trackPosition, position);
        knownMediaEnds = knownMediaEnds.forAnotherAudioTrack();
      }
      case ChosenTrack.Subtitle(var subtitleChoice, var position) ->
          viewerChoices = viewerChoices.withSubtitleTrack(subtitleChoice, position);
    }

    forgetWhatEarlierFormatAttemptsReported();
  }

  // Why the replaced stream session could not play the track itself, which only direct play
  // names. Direct play draws no text track; an encode names an image track's reason itself.
  private Optional<DecisionReason> causeOf(ChosenTrack track) {
    return switch (track) {
      case ChosenTrack.Audio _ ->
          Optional.of(DecisionReason.DIRECT_PLAY_AUDIO_TRACK_NOT_SELECTABLE)
              .filter(_ -> playsTheSourceDirectly());
      case ChosenTrack.Subtitle(SubtitleTrackChoice.AtPosition(var trackPosition), var _)
          when playsTheSourceDirectly() && isTextTrackAt(trackPosition) ->
          Optional.of(DecisionReason.DIRECT_PLAY_SUBTITLE_TRACK_NOT_DRAWN);
      case ChosenTrack.Subtitle _ -> Optional.empty();
    };
  }

  private boolean isTextTrackAt(int trackPosition) {
    return current instanceof PlaybackFormatAttempt.Ready(var session)
        && session.getMediaProbe().burnedInSubtitleAt(trackPosition).isEmpty();
  }

  private boolean playsTheSourceDirectly() {
    return current instanceof PlaybackFormatAttempt.Ready(var session)
        && session.getDelivery() == StreamDelivery.DIRECT_PLAY;
  }

  private Optional<OpenTrackSwitch> takeReplacement(TrackSwitchId id) {
    if (isClosed()) {
      return Optional.empty();
    }

    return trackSwitches.find(id).filter(trackSwitch -> trackSwitch.beside().isPresent());
  }

  private EndedReplacement.Abandoned abandon(TrackSwitchId id, ReplacementFailure failure) {
    var trackSwitch = trackSwitches.find(id).orElseThrow();
    var registration = trackSwitch.planned().registration();
    forgetStream(registration);
    var taken = takeReplacement(id);
    if (taken.isEmpty()) {
      trackSwitches.replace(trackSwitch.abandoned(failure));
      return new EndedReplacement.Abandoned(registration, Optional.empty());
    }

    return endWithoutCompleting(taken.get(), failure);
  }

  private void forgetStream(StreamSessionRegistration registration) {
    streamSessions.remove(registration);
    pendingStart = pendingStart.withoutTheFailedHardwareEncoderOf(registration);
    streamOwners.remove(registration, this);
  }

  private Outcome<PlaybackSessionSnapshot, ReplacementFailure> snapshotAsAnAnswer() {
    var ended = failureThatEndedPlayback();
    if (ended.isPresent()) {
      return Outcome.rejected(ended.get());
    }

    return snapshotWhileOpen()
        .<Outcome<PlaybackSessionSnapshot, ReplacementFailure>>map(Outcome::accepted)
        .orElseGet(() -> Outcome.rejected(new ReplacementFailure.PlaybackSessionClosed()));
  }

  private Optional<ReplacementFailure> failureThatEndedPlayback() {
    if (!isClosed() && current instanceof PlaybackFormatAttempt.Failed(var _, var reason)) {
      return Optional.of(new ReplacementFailure.PlaybackSessionFailed(reason));
    }

    return Optional.empty();
  }

  private Optional<PlaybackSessionSnapshot> snapshotWhileOpen() {
    if (isClosed()) {
      return Optional.empty();
    }

    lastAccessedAt = clock.instant();
    return Optional.of(currentState());
  }

  private PlaybackSessionSnapshot currentState() {
    return PlaybackSessionSnapshot.builder()
        .playbackSessionId(id)
        .formatAttemptCount(formatFailureHistory.formatAttemptsSpent())
        .maximumFormatAttempts(recoveryPolicy.maximumFormatAttempts())
        .requestedChoice(requestedChoice)
        .playbackChoice(choice.playbackChoice())
        .formatChange(choice.formatChange())
        .offeredChoices(offeredChoices)
        .imageSubtitleTracks(imageSubtitleTracks)
        .chosenAudioTrackPosition(
            current instanceof PlaybackFormatAttempt.Ready
                ? viewerChoices.audioTrackPosition()
                : OptionalInt.empty())
        .currentFormatAttempt(current)
        .decisions(List.copyOf(decisions))
        .trackSwitchFailure(trackSwitches.trackSwitchFailure(current))
        .build();
  }
}
