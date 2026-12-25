package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.LowerVariantEncode;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import com.streamarr.server.services.streaming.playbacksession.PlannedStreamSession.BudgetUse;
import java.util.Optional;

/** Plans each stream session of a playback session, with one entry point for each reason. */
final class FormatAttemptPlanner {
  // Only the first format attempt may play the file directly (ADR 0045, ADR 0052).
  private static final VideoFormatConstraint WIDEST_AFTER_THE_FIRST_FORMAT_ATTEMPT =
      VideoFormatConstraint.COPY_OR_ENCODE;

  private FormatAttemptPlanner() {}

  /**
   * The first format attempt of a playback session, on the {@code requested} quality. Only it may
   * direct-play: picking Original again starts a new playback session (ADR 0045, ADR 0052).
   */
  static PlannedStreamSession planTheFirstFormatAttempt(
      StreamSessionRegistration registration, VideoQuality requested) {
    var playing = PlayingChoice.requested(requested);
    return PlannedStreamSession.builder()
        .registration(registration)
        .widestVideoFormatConstraint(VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE)
        .softwareContinuation(Optional.empty())
        .playsWhenCopying(playing)
        .playsWhenEncoding(inAutoWhenOriginal(playing, PlaybackFormatChange.STARTED_WITH_ENCODE))
        .budgetUse(BudgetUse.SPENDS_A_FORMAT_ATTEMPT)
        .build();
  }

  /**
   * The command that starts {@code planned} on what the playback session holds as it starts. A
   * failure that arrived after the plan still narrows what the command may do to the video.
   */
  static CreateStreamSessionCommand commandFor(
      PlannedStreamSession planned, FormatAttemptBasis basis) {
    var command = basis.command();
    var viewerChoices = basis.chosenMedia().choices();
    var ends = basis.chosenMedia().ends();
    var history = basis.formatFailureHistory();
    return CreateStreamSessionCommand.builder()
        .registration(planned.registration())
        .playbackSessionId(command.playbackSessionId())
        .mediaFileId(command.mediaFileId())
        .identity(command.identity())
        .options(command.options().toBuilder().quality(basis.playing().playbackChoice()).build())
        .capabilityDeclaration(command.capabilityDeclaration())
        .networkRoute(command.networkRoute())
        .videoFormatConstraint(
            planned.widestVideoFormatConstraint().narrowerOf(history.videoFormatConstraint()))
        .softwareContinuation(planned.softwareContinuation())
        .uploadBudgetCause(planned.uploadBudgetCause())
        .copyPlaysOverTheUploadBudget(history.copyPlaysOverTheUploadBudget())
        .failedLowerVariant(planned.failedLowerVariant())
        .excludedEncodeCodecFamilies(history.excludedEncodeCodecFamilies())
        .excludedEncodeFormats(history.excludedEncodeFormats())
        .excludedHardwareEncodeCodecFamilies(history.excludedHardwareEncodeCodecFamilies())
        .streamsEndingEarly(history.streamsEndingEarly())
        .startPosition(viewerChoices.startPosition())
        .fixedMediaEnd(ends.chosenEnd())
        .foundMediaEnd(ends.foundEnd())
        .audioTrackPosition(viewerChoices.audioTrackPosition())
        .chosenRendition(viewerChoices.chosenRendition())
        .subtitleTrackChoice(viewerChoices.subtitleTrackChoice())
        .build();
  }

  /**
   * The command that starts {@code planned} beside the current stream session on the viewer's
   * choice of {@code track}, at the viewer's position. A new audio track chooses its own end.
   */
  static CreateStreamSessionCommand commandForATrackSwitchBeside(
      PlannedStreamSession planned, FormatAttemptBasis basis, ChosenTrack track) {
    var switched = basis.chosenMedia().choosing(track);
    return commandFor(planned, basis.toBuilder().chosenMedia(switched).build());
  }

  /**
   * The format attempt that the recovery policy chose after a failed one. It spends one (ADR 0052).
   * A failed software continuation ends, and the history keeps its codec family off hardware
   * encoders (ADR 0100).
   */
  static PlannedStreamSession planAfterAFailure(
      StreamSessionRegistration registration, NextFormatAttempt.Another next) {
    return PlannedStreamSession.builder()
        .registration(registration)
        .widestVideoFormatConstraint(WIDEST_AFTER_THE_FIRST_FORMAT_ATTEMPT)
        .softwareContinuation(Optional.empty())
        .playsWhenCopying(next.whenCopying())
        .playsWhenEncoding(next.whenEncoding())
        .budgetUse(BudgetUse.SPENDS_A_FORMAT_ATTEMPT)
        .build();
  }

  /**
   * The format attempt that replaces one with copied streams without samples. It keeps what the
   * current format attempt may do and plays, without direct play, and spends a format attempt.
   */
  static PlannedStreamSession planAfterCopiedStreamsWithoutSamples(
      StreamSessionRegistration registration, CurrentFormatAttempt current) {
    return afterCopiedStreamsWithoutSamples(registration, current)
        .playsWhenEncoding(current.encodeChoice())
        .build();
  }

  /**
   * The format attempt that replaces a copy with copied streams without samples. Original that
   * reaches an encode names the failed copy, as every recovery from a failed copy does (ADR 0052).
   */
  static PlannedStreamSession planAfterCopiedStreamsWithoutSamplesInACopy(
      StreamSessionRegistration registration, CurrentFormatAttempt current) {
    return afterCopiedStreamsWithoutSamples(registration, current)
        .playsWhenEncoding(encodeChoiceAfterAFailedCopy(current))
        .build();
  }

  private static PlayingChoice encodeChoiceAfterAFailedCopy(CurrentFormatAttempt current) {
    if (current.choice().playbackChoice() != VideoQuality.ORIGINAL) {
      return current.encodeChoice();
    }

    return new PlayingChoice(VideoQuality.AUTO, Optional.of(PlaybackFormatChange.COPY_FAILED));
  }

  private static PlannedStreamSession.PlannedStreamSessionBuilder afterCopiedStreamsWithoutSamples(
      StreamSessionRegistration registration, CurrentFormatAttempt current) {
    return PlannedStreamSession.builder()
        .registration(registration)
        .widestVideoFormatConstraint(WIDEST_AFTER_THE_FIRST_FORMAT_ATTEMPT)
        .softwareContinuation(current.softwareContinuation())
        .playsWhenCopying(current.choice())
        .budgetUse(BudgetUse.SPENDS_A_FORMAT_ATTEMPT);
  }

  /**
   * The stream session of a switch to {@code track}, in place of the current one or beside it, or
   * of the return to the track before it. It keeps what the current one may do and plays, without
   * direct play, and spends no format attempt (ADR 0043, ADR 0106).
   */
  static PlannedStreamSession planForATrackSwitch(
      StreamSessionRegistration registration, FormatAttemptBasis basis, ChosenTrack track) {
    return PlannedStreamSession.builder()
        .registration(registration)
        .widestVideoFormatConstraint(WIDEST_AFTER_THE_FIRST_FORMAT_ATTEMPT)
        .softwareContinuation(basis.softwareContinuation())
        .playsWhenCopying(basis.playing())
        .playsWhenEncoding(encodeChoiceAfter(basis.playing(), track))
        .budgetUse(BudgetUse.SPENDS_NO_FORMAT_ATTEMPT)
        .build();
  }

  private static PlayingChoice encodeChoiceAfter(PlayingChoice playing, ChosenTrack track) {
    return switch (track) {
      case ChosenTrack.Audio _ ->
          inAutoWhenOriginal(playing, PlaybackFormatChange.AUDIO_TRACK_SWITCHED);
      case ChosenTrack.Subtitle _ ->
          inAutoWhenOriginal(playing, PlaybackFormatChange.SUBTITLE_TRACK_SWITCHED);
    };
  }

  // Original that reaches an encode plays it in Auto, named by the format change (ADR 0052). Auto
  // and a quality tier play an encode as they are.
  private static PlayingChoice inAutoWhenOriginal(
      PlayingChoice playing, PlaybackFormatChange change) {
    if (playing.playbackChoice() != VideoQuality.ORIGINAL) {
      return playing;
    }

    return new PlayingChoice(VideoQuality.AUTO, Optional.of(change));
  }

  /**
   * The copy of {@code current} alone, after the {@code failed} lower variant beside it. It keeps
   * what the current stream session may do and plays, continues no encode, and spends no format
   * attempt (ADR 0086).
   */
  static PlannedStreamSession planTheCopyAlone(
      StreamSessionRegistration registration,
      CurrentFormatAttempt current,
      LowerVariantEncode failed) {
    return PlannedStreamSession.builder()
        .registration(registration)
        .widestVideoFormatConstraint(WIDEST_AFTER_THE_FIRST_FORMAT_ATTEMPT)
        .softwareContinuation(Optional.empty())
        .failedLowerVariant(Optional.of(failed))
        .playsWhenCopying(current.choice())
        .playsWhenEncoding(current.encodeChoice())
        .budgetUse(BudgetUse.SPENDS_NO_FORMAT_ATTEMPT)
        .build();
  }

  /**
   * The copy that {@code current} replaced to meet the upload budget. It keeps what {@code current}
   * plays, continues no encode, and takes over its format attempt (ADR 0104).
   */
  static PlannedStreamSession planTheReplacedCopy(
      StreamSessionRegistration registration, CurrentFormatAttempt current) {
    return PlannedStreamSession.builder()
        .registration(registration)
        .widestVideoFormatConstraint(WIDEST_AFTER_THE_FIRST_FORMAT_ATTEMPT)
        .softwareContinuation(Optional.empty())
        .playsWhenCopying(current.choice())
        .playsWhenEncoding(current.encodeChoice())
        .budgetUse(BudgetUse.SPENDS_NO_FORMAT_ATTEMPT)
        .build();
  }

  /**
   * The encode that continues {@code failed} on a software encoder of its codec family after its
   * hardware encoder failed. It spends no format attempt (ADR 0044).
   */
  static PlannedStreamSession planASoftwareContinuation(
      StreamSessionRegistration registration,
      CurrentFormatAttempt current,
      FailedFormatAttempt.Encode failed) {
    return PlannedStreamSession.builder()
        .registration(registration)
        .widestVideoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
        .softwareContinuation(
            Optional.of(new SoftwareContinuation(failed.codecFamily(), failed.format())))
        .uploadBudgetCause(failed.uploadBudgetCause())
        .playsWhenCopying(current.choice())
        .playsWhenEncoding(current.choice())
        .budgetUse(BudgetUse.SPENDS_NO_FORMAT_ATTEMPT)
        .build();
  }
}
