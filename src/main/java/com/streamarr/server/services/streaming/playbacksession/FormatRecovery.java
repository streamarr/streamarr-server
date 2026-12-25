package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.LowerVariantEncode;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.playbacksession.FailedFormatAttempt.StreamSessionOutput;
import java.util.Optional;
import lombok.AccessLevel;
import lombok.NonNull;
import lombok.With;

/**
 * What the failures of a playback session taught it, and what follows one (ADR 0052). It sees no
 * open track switch: the playback session first decides whether a failure belongs to one.
 */
@With(AccessLevel.PRIVATE)
record FormatRecovery(@NonNull FormatRecoveryPolicy policy, @NonNull FormatFailureHistory history) {

  /** What follows a failure of the current format attempt, once the recovery {@code learned} it. */
  sealed interface Outcome {
    FormatRecovery learned();
  }

  record PlaybackEnds(@NonNull FormatRecovery learned, @NonNull PlaybackSessionFailure reason)
      implements Outcome {}

  record AnotherFormatAttempt(
      @NonNull FormatRecovery learned, @NonNull CurrentFormatAttempt.Pending next)
      implements Outcome {}

  /** The encode goes on in software, which spends no format attempt (ADR 0044). */
  record ContinueInSoftware(
      @NonNull FormatRecovery learned, @NonNull CurrentFormatAttempt.Pending next)
      implements Outcome {}

  /**
   * The copy plays without its lower variants (ADR 0086), or in place of the encode that replaced
   * it to meet the upload budget (ADR 0104). It spends no format attempt.
   */
  record CopyAlone(@NonNull FormatRecovery learned, @NonNull CurrentFormatAttempt.Pending next)
      implements Outcome {}

  static FormatRecovery beforeAnyFailure(@NonNull FormatRecoveryPolicy policy) {
    return new FormatRecovery(policy, FormatFailureHistory.none());
  }

  /** A failure enters the history as it arrives, also while a track switch holds it back. */
  FormatRecovery learning(
      @NonNull StreamSessionFailure failure, @NonNull CurrentFormatAttempt current) {
    return learning(failure, current.output(), current.choice());
  }

  private FormatRecovery learning(
      StreamSessionFailure failure, Optional<StreamSessionOutput> output, PlayingChoice playing) {
    if (failure instanceof StreamSessionFailure.NoWorkerRunsTheEncode) {
      return withHistory(history.withTheCopyOverTheUploadBudget());
    }

    var learned = learningTheStreamsEndingEarlyOf(failure);
    return failure
        .failedFormatAttempt(output)
        .map(failed -> learned.learning(failed, playing))
        .orElse(learned);
  }

  private FormatRecovery learning(FailedFormatAttempt failed, PlayingChoice playing) {
    return withHistory(history.withFailedFormatAttempt(failed, playing));
  }

  /**
   * A copied stream without samples ends early in every later format attempt, including when the
   * failure only fails a stream session that starts beside what plays (ADR 0094).
   */
  FormatRecovery learningTheStreamsEndingEarlyOf(@NonNull StreamSessionFailure failure) {
    return withHistory(history.withStreamsEndingEarly(failure.streamsWithoutSamples()));
  }

  /**
   * A switch's stream session that fails so returns playback to the earlier track and rules out no
   * format (ADR 0106). After an encode that had replaced a copy, each later copy plays over the
   * upload budget, so the viewer can repeat the switch (ADR 0104).
   */
  FormatRecovery learningFromAFailedSwitch(@NonNull Optional<StreamSessionOutput> output) {
    return FailedFormatAttempt.Encode.in(output)
        .filter(FailedFormatAttempt.Encode::replacedACopy)
        .map(_ -> withHistory(history.withTheCopyOverTheUploadBudget()))
        .orElse(this);
  }

  FormatRecovery withoutTheHardwareEncoderOf(@NonNull String codecFamily) {
    return withHistory(history.withFailedHardwareEncoder(codecFamily));
  }

  /**
   * The failure of a retired stream session starts no format attempt. One that returns a switch's
   * stream session before its first segment rules out no format (ADR 0106).
   */
  FormatRecovery learningTheLateFailure(
      @NonNull StreamSessionFailure failure, @NonNull RetiredStreamSession late) {
    if (late.startingTrackSwitch() && failure.returnsAStartingTrackSwitch()) {
      return learningFromAFailedSwitch(Optional.of(late.output()));
    }

    var learned = learning(failure, Optional.of(late.output()), late.playing());
    return failure instanceof StreamSessionFailure.RequestedVariantHardwareEncoderFailed
            && late.output() instanceof FailedFormatAttempt.Encode encode
        ? learned.withoutTheHardwareEncoderOf(encode.codecFamily())
        : learned;
  }

  /**
   * What follows {@code failure} of {@code current}. Call it only for a failure that playback does
   * not ignore. The streaming service {@code found} what a pending stream session plays, and {@code
   * next} registers the one that can follow.
   */
  Outcome after(
      @NonNull StreamSessionFailure failure,
      @NonNull CurrentFormatAttempt current,
      @NonNull Optional<StreamSessionOutput> found,
      @NonNull StreamSessionRegistration next) {
    var learned = learning(failure, current);
    return switch (failure) {
      case StreamSessionFailure.TranscodeFailedTerminally(var _, var reason) ->
          learned.afterATerminalFailure(reason, current, found, next);
      case StreamSessionFailure.CopiedStreamsWithoutSamples(
              var _,
              var _,
              var namesCopiedVideoOrMultiplexedTrack)
          when !namesCopiedVideoOrMultiplexedTrack ->
          learned.afterCopiedStreamsWithoutSamples(current, found, next);
      case StreamSessionFailure.RequestedVariantHardwareEncoderFailed _ ->
          learned.continuingInSoftware(current, next);
      case StreamSessionFailure.LowerVariantFailed(var _, var encode) ->
          learned.playingTheCopyAlone(current, encode, next);
      case StreamSessionFailure.NoWorkerRunsTheEncode _ ->
          learned.playingTheReplacedCopy(current, next);
      // Every playback choice falls back from a failed copy to another format attempt, so the
      // failure that this names ends playback only when none follows.
      case StreamSessionFailure.ClientReportedFormatError _,
          StreamSessionFailure.CopyFailed _,
          StreamSessionFailure.CopiedStreamsWithoutSamples _ ->
          learned.after(failure.failedFormatAttempt(current.output()).orElseThrow(), current, next);
    };
  }

  /**
   * What follows when {@code current}, which continues an encode in software, did not start. It
   * gives its format attempt back. Nothing follows an 8-bit SDR encode, which has no range to give
   * up (ADR 0100), unless it replaced a copy (ADR 0104).
   */
  Optional<Outcome> afterTheFailedContinuationOf(
      @NonNull CurrentFormatAttempt.Pending current,
      @NonNull PlaybackSessionFailure reason,
      @NonNull StreamSessionRegistration next) {
    var uploadBudgetCause = current.planned().uploadBudgetCause();
    return current
        .softwareContinuation()
        .map(encode ->
            new FailedFormatAttempt.Encode(
                encode.codecFamily(), encode.format(), uploadBudgetCause))
        .filter(encode -> encode.replacedACopy() || !encode.format().equals(EncodeFormat.SDR_8_BIT))
        .map(FailedFormatAttempt.EncodeWithoutSoftwareContinuation::new)
        .map(output -> new FailedFormatAttempt(reason, output))
        .map(failed ->
            givingBackWhatWasSpentOn(current.planned())
                .learning(failed, current.choice())
                .after(failed, current, next))
        .map(outcome -> namingTheFailedContinuation(outcome, reason));
  }

  private static Outcome namingTheFailedContinuation(
      Outcome outcome, PlaybackSessionFailure reason) {
    return switch (outcome) {
      case AnotherFormatAttempt(var learned, var next) ->
          new AnotherFormatAttempt(
              learned, next.toBuilder().failedContinuation(Optional.of(reason)).build());
      case PlaybackEnds _, ContinueInSoftware _, CopyAlone _ -> outcome;
    };
  }

  // Another encode would fail the same way, but the copy that the encode replaced can still play.
  private Outcome afterATerminalFailure(
      PlaybackSessionFailure reason,
      CurrentFormatAttempt current,
      Optional<StreamSessionOutput> found,
      StreamSessionRegistration next) {
    return current
        .output()
        .or(() -> found)
        .map(output -> new FailedFormatAttempt(reason, output))
        .filter(FailedFormatAttempt::replacedACopy)
        .map(failed -> learning(failed, current.choice()).after(failed, current, next))
        .orElseGet(() -> new PlaybackEnds(this, reason));
  }

  private FormatRecovery givingBackWhatWasSpentOn(PlannedStreamSession planned) {
    return planned.spendsAFormatAttempt()
        ? withHistory(history.withAFormatAttemptGivenBack())
        : this;
  }

  private Outcome after(
      FailedFormatAttempt failed, CurrentFormatAttempt current, StreamSessionRegistration next) {
    if (failed.replacedACopy()) {
      return playingTheReplacedCopy(current, next);
    }

    var spent = history.formatAttemptsSpent();
    return switch (policy.after(current.choice(), failed, spent)) {
      case NextFormatAttempt.Fail(var reason) -> new PlaybackEnds(this, reason);
      case NextFormatAttempt.Another another ->
          another(
              current,
              FormatAttemptPlanner.planAfterAFailure(next, another),
              another.causeAfter(failed));
    };
  }

  // The playback session holds its ready stream session, and the streaming service holds a pending
  // one from before its job starts. A pending one that it no longer holds keeps the encode choice.
  private Outcome afterCopiedStreamsWithoutSamples(
      CurrentFormatAttempt current,
      Optional<StreamSessionOutput> found,
      StreamSessionRegistration next) {
    var exhausted = policy.exhaustedBy(history.formatAttemptsSpent());
    if (exhausted.isPresent()) {
      return new PlaybackEnds(this, exhausted.get());
    }

    var output = current.output().or(() -> found);
    var planned =
        output.filter(StreamSessionOutput::isACopy).isPresent()
            ? FormatAttemptPlanner.planAfterCopiedStreamsWithoutSamplesInACopy(next, current)
            : FormatAttemptPlanner.planAfterCopiedStreamsWithoutSamples(next, current);
    return another(current, planned, DecisionReason.COPIED_AUDIO_WITHOUT_SAMPLES);
  }

  private Outcome continuingInSoftware(
      CurrentFormatAttempt current, StreamSessionRegistration next) {
    var encode = FailedFormatAttempt.Encode.in(current.output()).orElseThrow();
    var planned = FormatAttemptPlanner.planASoftwareContinuation(next, current, encode);
    return new ContinueInSoftware(
        withoutTheHardwareEncoderOf(encode.codecFamily()),
        pendingAfter(current, planned, DecisionReason.HARDWARE_ENCODER_FAILED));
  }

  private Outcome playingTheCopyAlone(
      CurrentFormatAttempt current, LowerVariantEncode failed, StreamSessionRegistration next) {
    var planned = FormatAttemptPlanner.planTheCopyAlone(next, current, failed);
    return new CopyAlone(this, pendingAfter(current, planned, DecisionReason.LOWER_VARIANT_FAILED));
  }

  // The history already lets each later copy play over the budget (ADR 0104).
  private Outcome playingTheReplacedCopy(
      CurrentFormatAttempt current, StreamSessionRegistration next) {
    var planned = FormatAttemptPlanner.planTheReplacedCopy(next, current);
    return new CopyAlone(this, pendingAfter(current, planned, DecisionReason.ENCODE_FAILED));
  }

  private Outcome another(
      CurrentFormatAttempt failed, PlannedStreamSession planned, DecisionReason cause) {
    return new AnotherFormatAttempt(
        withHistory(history.withASpentFormatAttempt()), pendingAfter(failed, planned, cause));
  }

  // A recovery of a start that failed keeps what only an adoption settles.
  private static CurrentFormatAttempt.Pending pendingAfter(
      CurrentFormatAttempt failed, PlannedStreamSession planned, DecisionReason cause) {
    var hdrNotKeptNeverPlayed =
        failed instanceof CurrentFormatAttempt.Pending start && start.hdrNotKeptNeverPlayed();
    return CurrentFormatAttempt.Pending.of(planned, Optional.of(cause)).toBuilder()
        .hdrNotKeptNeverPlayed(hdrNotKeptNeverPlayed)
        .build();
  }
}
