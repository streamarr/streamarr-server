package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.ImageSubtitleTrack;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.VideoQuality;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import lombok.Builder;

@Builder
class PlaybackSession {
  final UUID id;
  final StartPlaybackSessionCommand command;
  final VideoQuality requestedChoice;
  private final Clock clock;
  private final FormatRecoveryPolicy recoveryPolicy;
  private final StreamSessionOwners streamOwners;
  // Every later format attempt follows the playback choice that plays now (ADR 0052).
  PlayingChoice choice;
  // The choice that the last format attempt that began plays when it encodes, which the
  // kept-video recovery repeats.
  PlayingChoice encodeChoice;
  PlaybackFormatAttempt current;
  // The tracks that every later format attempt plays, and the start position where it starts
  // until playback moves from it.
  ViewerChoices viewerChoices;
  @Builder.Default KnownMediaEnds knownMediaEnds = KnownMediaEnds.none();
  Instant lastAccessedAt;

  @Builder.Default Optional<String> softwareEncodeCodecFamily = Optional.empty();
  @Builder.Default List<VideoQuality> offeredChoices = List.of();
  @Builder.Default List<ImageSubtitleTrack> imageSubtitleTracks = List.of();
  // Numbers each decision. It counts a track switch's format attempt (ADR 0043) and a software
  // continuation (ADR 0044), which the format-failure history does not count against the budget.
  @Builder.Default int startedFormatAttempts = 1;
  final FormatFailureHistory formatFailureHistory = new FormatFailureHistory();

  final Set<UUID> streamIds = new HashSet<>();
  // Each stream session that a track switch replaced while it played. A failure report reaches the
  // playback session through it until the playback session closes.
  final Map<UUID, RetiredStreamSession> retiredStreamSessions = new HashMap<>();
  // A retired format attempt can still take a timeline report until its stream session ends.
  final List<StreamSession> readyAttempts = new ArrayList<>();
  final List<PlaybackDecision> decisions = new ArrayList<>();
  // The reason that the format attempt before the pending one gives it: its failure, or a track
  // switch that its player could not make in direct play.
  @Builder.Default Optional<DecisionReason> pendingAttemptCause = Optional.empty();
  final OpenTrackSwitches trackSwitches = new OpenTrackSwitches();
  // Each starting stream session whose hardware encoder failed before the playback session adopted
  // it. Its encode continues in software once the playback session adopts it (ADR 0100).
  final Set<UUID> hardwareEncoderFailedAsItStarted = new HashSet<>();
  // Once the service discards the playback session, every later event changes nothing.
  boolean closed;
  private final ReentrantLock lock = new ReentrantLock();

  <T> T locked(Supplier<T> action) {
    lock.lock();
    try {
      return action.get();
    } finally {
      lock.unlock();
    }
  }

  /**
   * The streaming service started the pending format attempt's stream session, which becomes
   * current. False when another format attempt or the close replaced it meanwhile.
   */
  Settled streamSessionStarted(StreamSession session, PlayingChoice choiceWhenEncoding) {
    return locked(
        () -> {
          if (!pending(session.getSessionId())) {
            return Settled.REFUSED;
          }

          adopt(session, choiceWhenEncoding);
          return new Settled(true, continueAfterAHardwareFailureAsItStarted(session));
        });
  }

  record Settled(boolean adopted, Optional<FormatAttemptReservation> continuation) {
    static final Settled REFUSED = new Settled(false, Optional.empty());
  }

  /** The streaming service refused the pending format attempt's stream session. */
  boolean streamSessionRefused(UUID streamSessionId, CreateStreamSessionRejection rejection) {
    return locked(
        () ->
            failWhilePending(
                streamSessionId, new PlaybackSessionFailure.CreationRejected(rejection)));
  }

  /** The pending format attempt's stream session failed to start. */
  boolean streamSessionFailedToStart(UUID streamSessionId) {
    return locked(
        () -> failWhilePending(streamSessionId, new PlaybackSessionFailure.StartupFailed()));
  }

  private boolean failWhilePending(UUID childId, PlaybackSessionFailure reason) {
    if (!pending(childId)) {
      return false;
    }

    current = new PlaybackFormatAttempt.Failed(childId, reason);
    streamOwners.remove(childId, this);
    return true;
  }

  boolean isPending(UUID childId) {
    return locked(() -> pending(childId));
  }

  boolean pending(UUID childId) {
    return !closed
        && current instanceof PlaybackFormatAttempt.Pending(var currentId)
        && currentId.equals(childId);
  }

  void adopt(StreamSession session, PlayingChoice choiceWhenEncoding) {
    current = new PlaybackFormatAttempt.Ready(session);
    knownMediaEnds = knownMediaEnds.withTheChosenEndOf(session);
    readyAttempts.add(session);
    decisions.add(PlaybackDecision.of(startedFormatAttempts, session, pendingAttemptCause));
    // A direct-play stream session sends the source as it is and holds no transcode decision.
    if (session.getDelivery() == StreamDelivery.HLS
        && !session.getTranscodeDecision().transcodeMode().copiesVideo()) {
      choice = choiceWhenEncoding;
    }
  }

  /** The command that starts {@code planned} on what the playback session holds now. */
  CreateStreamSessionCommand commandFor(PlannedStreamSession planned) {
    return locked(
        () -> {
          // The retired format attempt can take a report until it is destroyed, just before this.
          forgetTheStartPositionOncePlaybackMoved();
          return FormatAttemptPlanner.commandFor(planned, stateOf());
        });
  }

  // Once the player reports that playback moved from the start position in any format attempt, the
  // client seeks the replacement itself, so the replacement starts at the beginning of the media.
  void forgetTheStartPositionOncePlaybackMoved() {
    if (readyAttempts.stream().anyMatch(StreamSession::hasPlaybackMovedFromTheStartPosition)) {
      viewerChoices = viewerChoices.withoutStartPosition();
    }
  }

  /** The client reported that its player could not play the format of a stream session. */
  Optional<FormatAttemptReservation> clientReportedAFormatError(
      StreamSessionFailure.ClientReportedFormatError failure) {
    return locked(() -> reserveOrHoldBack(failure, Optional.empty()));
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
    var failedId = failure.streamSessionId();
    keepTheChosenEndOfTheFailedStreamSession(failedId, reported.session());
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
    var failedId = failure.streamSessionId();
    if (!(failure instanceof StreamSessionFailure.RequestedVariantHardwareEncoderFailed)
        || !(pending(failedId) || failsReplacementStarting(failedId))) {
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

    formatFailureHistory.addFailedHardwareEncoder(encode.get().codecFamily());
    hardwareEncoderFailedAsItStarted.add(failedId);
    return true;
  }

  Optional<FormatAttemptReservation> continueAfterAHardwareFailureAsItStarted(
      StreamSession adopted) {
    var adoptedId = adopted.getSessionId();
    if (!hardwareEncoderFailedAsItStarted.remove(adoptedId)) {
      return Optional.empty();
    }

    return reserveAfter(
        new StreamSessionFailure.RequestedVariantHardwareEncoderFailed(adoptedId),
        Optional.of(outputOf(adopted)));
  }

  // Keep the end before reserving recovery: creation can return and retire the old session while
  // the replacement still waits in the executor's queue.
  private void keepTheChosenEndOfTheFailedStreamSession(
      UUID failedId, Optional<StreamSession> failedStreamSession) {
    if (!isCurrentAttempt(failedId)) {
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

    var failedId = failure.streamSessionId();
    if (failedCurrentAttempt(failedId) || failsReplacementStarting(failedId)) {
      formatFailureHistory.addStreamsEndingEarly(streamsWithoutSamples);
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

  private boolean failedCurrentAttempt(UUID failedId) {
    return isCurrentAttempt(failedId) && !endedNormally();
  }

  private boolean failsReplacementStarting(UUID failedId) {
    return !closed
        && trackSwitches
            .besideOn(failedId)
            .flatMap(OpenTrackSwitch::beside)
            .filter(beside -> !beside.failed())
            .isPresent();
  }

  // A worker failure of the stream session that a replacement starts fails only the replacement,
  // because the replaced stream session still plays.
  private boolean failPendingReplacement(
      StreamSessionFailure failure, Optional<StreamSession> failedStreamSession) {
    var pending = trackSwitches.besideOn(failure.streamSessionId());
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
      StreamSessionFailure failure, Optional<FailedFormatAttempt.Output> failedOutput) {
    var retired = Optional.ofNullable(retiredStreamSessions.get(failure.streamSessionId()));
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
        .ifPresent(failed -> formatFailureHistory.addFailedFormatAttempt(failed, choice));
  }

  // The failure of a retired stream session enters the history and starts no format attempt. A
  // failure that returns a switch's stream session before its first segment adds none (ADR 0106).
  private void learnTheLateFailure(RetiredStreamSession retired, StreamSessionFailure failure) {
    var history = formatFailureHistory;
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

  // The stream session that a track switch or a recovery replaces is still current.
  void retireTheReplacedStreamSession() {
    if (current instanceof PlaybackFormatAttempt.Ready(var replaced)) {
      retire(replaced);
    }
  }

  // A stream session that a track switch or a recovery replaced can still report a failure, which
  // enters the history unless the stream session found its normal end (ADR 0107).
  void retire(StreamSession replaced) {
    if (replaced.getNormalEnd().isPresent()) {
      return;
    }

    var replacedId = replaced.getSessionId();
    retiredStreamSessions.put(
        replacedId,
        RetiredStreamSession.builder()
            .output(outputOf(replaced))
            .playing(choice)
            .startingTrackSwitch(startingTrackSwitchOf(replacedId).isPresent())
            .build());
    streamOwners.addRetired(replacedId, this);
  }

  // A format failure of the replaced stream session during a replacement waits for it, because
  // the replacement's stream session already starts and may leave the failed output.
  private boolean deferToReplacement(StreamSessionFailure failure) {
    var pending = trackSwitches.beside();
    if (pending.isEmpty() || !isCurrentAttempt(failure.streamSessionId())) {
      return false;
    }

    trackSwitches.replace(pending.get().holdingBack(failure));
    return true;
  }

  Optional<FormatAttemptReservation> reserveAfter(
      StreamSessionFailure failure, Optional<FailedFormatAttempt.Output> failedOutput) {
    if (isIgnored(failure)) {
      return Optional.empty();
    }

    // It retires while its track switch still starts, before the return to the earlier track.
    retireTheReplacedStreamSession();
    var failedId = failure.streamSessionId();
    var returning = trackSwitchReturnedBy(failure);
    if (returning.isPresent()) {
      return Optional.of(reserveTheReturnToTheEarlierChoice(failedId, returning.get()));
    }

    return switch (failure) {
      case StreamSessionFailure.TranscodeFailedTerminally(var _, var reason) ->
          Optional.of(failPlayback(failedId, reason));
      case StreamSessionFailure.CopiedStreamsWithoutSamples(
              var _,
              var _,
              var namesCopiedVideoOrMultiplexedTrack)
          when !namesCopiedVideoOrMultiplexedTrack ->
          Optional.of(reserveAfterCopiedStreamsWithoutSamples(failedId, failedOutput));
      case StreamSessionFailure.RequestedVariantHardwareEncoderFailed _ ->
          encodeOfTheCurrentAttempt().map(encode -> reserveSoftwareContinuation(failedId, encode));
      // Every playback choice falls back from a failed copy to another format attempt, so the
      // failure that this names ends playback only when none follows.
      case StreamSessionFailure.ClientReportedFormatError _,
          StreamSessionFailure.CopyFailed _,
          StreamSessionFailure.CopiedStreamsWithoutSamples _ ->
          failedFormatAttemptOf(failure, outputOfTheReadyAttempt())
              .flatMap(failed -> reserveAfterFailedFormatAttempt(failedId, failed));
    };
  }

  // A switch's stream session that fails before its first media segment returns to the earlier
  // track (ADR 0106).
  private Optional<OpenTrackSwitch> trackSwitchReturnedBy(StreamSessionFailure failure) {
    if (!returnsAStartingTrackSwitch(failure)) {
      return Optional.empty();
    }

    return startingTrackSwitchOf(failure.streamSessionId());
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

  private Optional<FailedFormatAttempt.Output> outputOfTheReadyAttempt() {
    if (current instanceof PlaybackFormatAttempt.Ready(var session)) {
      return Optional.of(outputOf(session));
    }

    return Optional.empty();
  }

  private boolean isIgnored(StreamSessionFailure failure) {
    if (!isCurrentAttempt(failure.streamSessionId()) || endedNormally()) {
      return true;
    }

    return switch (failure) {
      // The worker retries a job that FFmpeg fails, so a switch's stream session that never
      // started can reach the playback session first as the client's report (ADR 0052). The
      // client's report of any other pending stream session changes nothing.
      case StreamSessionFailure.ClientReportedFormatError(var failedId, var _) ->
          current instanceof PlaybackFormatAttempt.Pending
              && startingTrackSwitchOf(failedId).isEmpty();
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
      UUID failedId, FailedFormatAttempt failed) {
    formatFailureHistory.addFailedFormatAttempt(failed, choice);
    var spent = formatFailureHistory.formatAttemptsSpent();
    return switch (recoveryPolicy.after(choice, failed, spent)) {
      case NextFormatAttempt.Fail(var reason) -> Optional.of(failPlayback(failedId, reason));
      case NextFormatAttempt.Encode encode -> {
        pendingAttemptCause = Optional.of(causeOf(failed));
        yield Optional.of(
            reserveNextFormatAttempt(
                failedId,
                FormatAttemptPlanner.planAnEncodeAfterAFailure(UUID.randomUUID(), encode)));
      }
      case NextFormatAttempt.CopyOrEncode copyOrEncode -> {
        pendingAttemptCause = Optional.of(causeOf(failed));
        yield Optional.of(
            reserveNextFormatAttempt(
                failedId,
                FormatAttemptPlanner.planACopyOrEncodeAfterAFailure(
                    UUID.randomUUID(), copyOrEncode)));
      }
      case NextFormatAttempt.CopyWithDolbyVisionStrippedOrEncode stripped -> {
        pendingAttemptCause = Optional.of(DecisionReason.DOLBY_VISION_COPY_FAILED);
        yield Optional.of(
            reserveNextFormatAttempt(
                failedId,
                FormatAttemptPlanner.planACopyWithDolbyVisionStrippedOrEncodeAfterAFailure(
                    UUID.randomUUID(), stripped)));
      }
    };
  }

  private FormatAttemptReservation reserveAfterCopiedStreamsWithoutSamples(
      UUID failedId, Optional<FailedFormatAttempt.Output> failedOutput) {
    var exhausted = recoveryPolicy.exhaustedBy(formatFailureHistory.formatAttemptsSpent());
    if (exhausted.isPresent()) {
      return failPlayback(failedId, exhausted.get());
    }

    pendingAttemptCause = Optional.of(DecisionReason.COPIED_AUDIO_WITHOUT_SAMPLES);
    return reserveNextFormatAttempt(failedId, planAfterCopiedStreamsWithoutSamples(failedOutput));
  }

  // The playback session holds its ready stream session, and the streaming service holds a pending
  // one from before its job starts. A pending one that it no longer holds keeps the encode choice.
  private PlannedStreamSession planAfterCopiedStreamsWithoutSamples(
      Optional<FailedFormatAttempt.Output> found) {
    var next = UUID.randomUUID();
    var state = stateOf();
    if (outputOfTheReadyAttempt().or(() -> found).filter(PlaybackSession::isACopy).isEmpty()) {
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

  private FormatAttemptReservation reserveSoftwareContinuation(
      UUID failedId, FailedFormatAttempt.Encode encode) {
    formatFailureHistory.addFailedHardwareEncoder(encode.codecFamily());
    pendingAttemptCause = Optional.of(DecisionReason.HARDWARE_ENCODER_FAILED);
    var continuation =
        FormatAttemptPlanner.planASoftwareContinuation(UUID.randomUUID(), stateOf(), encode);
    trackSwitches.continuedInSoftware(failedId, continuation);
    return reserveNextFormatAttempt(failedId, continuation);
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
      case FailedFormatAttempt.Encode _ -> DecisionReason.ENCODE_FAILED;
    };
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

  static FailedFormatAttempt.Output outputOf(StreamSession session) {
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
  FormatAttemptReservation reserveAtTheViewersPosition(UUID endedId, PlannedStreamSession planned) {
    pendingAttemptCause = Optional.empty();
    return reserveNextFormatAttempt(endedId, planned);
  }

  FormatAttemptReservation reserveTheEarlierTrack(UUID endedId, OpenTrackSwitch trackSwitch) {
    returnToTheEarlierTrack(trackSwitch);
    startLaterFormatAttemptsAt(trackSwitch.track().position());
    return reserveAtTheViewersPosition(
        endedId,
        FormatAttemptPlanner.planTheReturnToTheEarlierTrack(
            UUID.randomUUID(), stateOf(), trackSwitch.track()));
  }

  FormatAttemptReservation reserveTheReturnToTheEarlierChoice(
      UUID failedId, OpenTrackSwitch trackSwitch) {
    var returned = reserveTheEarlierTrack(failedId, trackSwitch);
    trackSwitches.replace(
        trackSwitch.returnedTo(
            returned.next().map(PlannedStreamSession::streamSessionId).orElseThrow()));
    return returned;
  }

  Optional<OpenTrackSwitch> startingTrackSwitchOf(UUID streamId) {
    return trackSwitches.startingOn(streamId);
  }

  // A failed switch puts back only the track that it switched, and only while the viewer still
  // chooses that track.
  void returnToTheEarlierTrack(OpenTrackSwitch trackSwitch) {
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
  void forgetWhatEarlierFormatAttemptsReported() {
    readyAttempts.clear();
  }

  PlaybackSessionState stateOf() {
    return PlaybackSessionState.builder()
        .playing(choice)
        .encodeChoice(encodeChoice)
        .softwareEncodeCodecFamily(softwareEncodeCodecFamily)
        .command(command)
        .viewerChoices(viewerChoices)
        .knownMediaEnds(knownMediaEnds)
        .formatFailureHistory(formatFailureHistory)
        .build();
  }

  private FormatAttemptReservation reserveNextFormatAttempt(
      UUID failedId, PlannedStreamSession next) {
    var childId = next.streamSessionId();
    choice = next.playsWhenCopying();
    encodeChoice = next.playsWhenEncoding();
    softwareEncodeCodecFamily = next.softwareEncodeCodecFamily();
    lastAccessedAt = clock.instant();
    current = new PlaybackFormatAttempt.Pending(childId);
    if (Boolean.TRUE.equals(next.spendsAFormatAttempt())) {
      formatFailureHistory.spendFormatAttempt();
    }

    startedFormatAttempts++;
    streamIds.add(childId);
    streamOwners.remove(failedId, this);
    streamOwners.add(childId, this);
    return FormatAttemptReservation.builder()
        .playback(this)
        .retiredStreamId(failedId)
        .next(Optional.of(next))
        .build();
  }

  boolean isCurrentAttempt(UUID streamId) {
    return !closed
        && current.streamSessionId().equals(streamId)
        && !(current instanceof PlaybackFormatAttempt.Failed);
  }

  // A copy that ran short after every source stream ended ends playback normally, which wins over
  // every failure in its stream session (ADR 0052).
  boolean endedNormally() {
    return current instanceof PlaybackFormatAttempt.Ready(var session)
        && session.getNormalEnd().isPresent();
  }

  private FormatAttemptReservation failPlayback(UUID failedId, PlaybackSessionFailure reason) {
    lastAccessedAt = clock.instant();
    current = new PlaybackFormatAttempt.Failed(failedId, reason);
    streamOwners.remove(failedId, this);
    return FormatAttemptReservation.builder()
        .playback(this)
        .retiredStreamId(failedId)
        .next(Optional.empty())
        .build();
  }
}
