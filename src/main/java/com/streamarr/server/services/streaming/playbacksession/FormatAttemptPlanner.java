package com.streamarr.server.services.streaming.playbacksession;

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
      PlannedStreamSession planned, PlaybackSessionState state) {
    var command = state.command();
    var viewerChoices = state.viewerChoices();
    var history = state.formatFailureHistory();
    return CreateStreamSessionCommand.builder()
        .registration(planned.registration())
        .playbackSessionId(command.playbackSessionId())
        .mediaFileId(command.mediaFileId())
        .identity(command.identity())
        .options(command.options().toBuilder().quality(state.playing().playbackChoice()).build())
        .capabilityDeclaration(command.capabilityDeclaration())
        .videoFormatConstraint(
            planned.widestVideoFormatConstraint().narrowerOf(history.videoFormatConstraint()))
        .softwareContinuation(planned.softwareContinuation())
        .excludedEncodeCodecFamilies(history.excludedEncodeCodecFamilies())
        .excludedEncodeFormats(history.excludedEncodeFormats())
        .excludedHardwareEncodeCodecFamilies(history.excludedHardwareEncodeCodecFamilies())
        .streamsEndingEarly(history.streamsEndingEarly())
        .startPosition(viewerChoices.startPosition())
        .fixedMediaEnd(state.knownMediaEnds().chosenEnd())
        .foundMediaEnd(state.knownMediaEnds().foundEnd())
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
      PlannedStreamSession planned, PlaybackSessionState state, ChosenTrack track) {
    var switched =
        switch (track) {
          case ChosenTrack.Audio(var trackPosition, var position, _) ->
              state.toBuilder()
                  .viewerChoices(state.viewerChoices().withAudioTrack(trackPosition, position))
                  .knownMediaEnds(state.knownMediaEnds().forAnotherAudioTrack());
          case ChosenTrack.Subtitle(var choice, var position) ->
              state.toBuilder()
                  .viewerChoices(state.viewerChoices().withSubtitleTrack(choice, position));
        };
    return commandFor(planned, switched.build());
  }

  /** The encode that the recovery policy chose after a failed format attempt. */
  static PlannedStreamSession planAnEncodeAfterAFailure(
      StreamSessionRegistration registration, NextFormatAttempt.Encode next) {
    return afterAFailure(registration)
        .playsWhenCopying(next.choice())
        .playsWhenEncoding(next.choice())
        .build();
  }

  /** The copy or encode that the recovery policy chose after a failed direct play. */
  static PlannedStreamSession planACopyOrEncodeAfterAFailure(
      StreamSessionRegistration registration, NextFormatAttempt.CopyOrEncode next) {
    return afterAFailure(registration)
        .playsWhenCopying(next.whenCopying())
        .playsWhenEncoding(next.whenEncoding())
        .build();
  }

  /** The copy with Dolby Vision stripped, or the encode, after a failed Dolby Vision copy. */
  static PlannedStreamSession planACopyWithDolbyVisionStrippedOrEncodeAfterAFailure(
      StreamSessionRegistration registration,
      NextFormatAttempt.CopyWithDolbyVisionStrippedOrEncode next) {
    return afterAFailure(registration)
        .playsWhenCopying(next.whenCopying())
        .playsWhenEncoding(next.whenEncoding())
        .build();
  }

  // A format attempt after a failure spends one (ADR 0052). The failed software continuation ends,
  // and the history keeps its codec family off hardware encoders (ADR 0100).
  private static PlannedStreamSession.PlannedStreamSessionBuilder afterAFailure(
      StreamSessionRegistration registration) {
    return PlannedStreamSession.builder()
        .registration(registration)
        .widestVideoFormatConstraint(WIDEST_AFTER_THE_FIRST_FORMAT_ATTEMPT)
        .softwareContinuation(Optional.empty())
        .budgetUse(BudgetUse.SPENDS_A_FORMAT_ATTEMPT);
  }

  /**
   * The format attempt that replaces one with copied streams without samples. It keeps what the
   * current format attempt may do and plays, without direct play, and spends a format attempt.
   */
  static PlannedStreamSession planAfterCopiedStreamsWithoutSamples(
      StreamSessionRegistration registration, PlaybackSessionState state) {
    return afterCopiedStreamsWithoutSamples(registration, state)
        .playsWhenEncoding(state.encodeChoice())
        .build();
  }

  /**
   * The format attempt that replaces a copy with copied streams without samples. Original that
   * reaches an encode names the failed copy, as every recovery from a failed copy does (ADR 0052).
   */
  static PlannedStreamSession planAfterCopiedStreamsWithoutSamplesInACopy(
      StreamSessionRegistration registration, PlaybackSessionState state) {
    return afterCopiedStreamsWithoutSamples(registration, state)
        .playsWhenEncoding(encodeChoiceAfterAFailedCopy(state))
        .build();
  }

  private static PlayingChoice encodeChoiceAfterAFailedCopy(PlaybackSessionState state) {
    if (state.playing().playbackChoice() != VideoQuality.ORIGINAL) {
      return state.encodeChoice();
    }

    return new PlayingChoice(VideoQuality.AUTO, Optional.of(PlaybackFormatChange.COPY_FAILED));
  }

  private static PlannedStreamSession.PlannedStreamSessionBuilder afterCopiedStreamsWithoutSamples(
      StreamSessionRegistration registration, PlaybackSessionState state) {
    return PlannedStreamSession.builder()
        .registration(registration)
        .widestVideoFormatConstraint(WIDEST_AFTER_THE_FIRST_FORMAT_ATTEMPT)
        .softwareContinuation(state.softwareContinuation())
        .playsWhenCopying(state.playing())
        .budgetUse(BudgetUse.SPENDS_A_FORMAT_ATTEMPT);
  }

  /**
   * The format attempt of a switch to {@code track} whose encode ended to make room. It keeps what
   * the encode may do and plays, and spends no format attempt (ADR 0043).
   */
  static PlannedStreamSession planATrackSwitchAfterTheEncode(
      StreamSessionRegistration registration, PlaybackSessionState state, ChosenTrack track) {
    return inPlaceOfTheCurrentStreamSession(registration, state, track);
  }

  /**
   * The format attempt on the earlier track after the stream session of a switch to {@code track}
   * failed as it started (ADR 0106). It keeps what the failed one may do, and spends none.
   */
  static PlannedStreamSession planTheReturnToTheEarlierTrack(
      StreamSessionRegistration registration, PlaybackSessionState state, ChosenTrack track) {
    return inPlaceOfTheCurrentStreamSession(registration, state, track);
  }

  private static PlannedStreamSession inPlaceOfTheCurrentStreamSession(
      StreamSessionRegistration registration, PlaybackSessionState state, ChosenTrack track) {
    return PlannedStreamSession.builder()
        .registration(registration)
        .widestVideoFormatConstraint(WIDEST_AFTER_THE_FIRST_FORMAT_ATTEMPT)
        .softwareContinuation(state.softwareContinuation())
        .playsWhenCopying(state.playing())
        .playsWhenEncoding(encodeChoiceAfter(state.playing(), track))
        .budgetUse(BudgetUse.SPENDS_NO_FORMAT_ATTEMPT)
        .build();
  }

  /**
   * The stream session that a track switch starts beside the current one, which plays on until it
   * completes. It never direct-plays, and it spends no format attempt (ADR 0043).
   */
  static PlannedStreamSession planATrackSwitchBeside(
      StreamSessionRegistration registration, PlaybackSessionState state, ChosenTrack track) {
    return PlannedStreamSession.builder()
        .registration(registration)
        .widestVideoFormatConstraint(WIDEST_AFTER_THE_FIRST_FORMAT_ATTEMPT)
        .softwareContinuation(state.softwareContinuation())
        .playsWhenCopying(state.playing())
        .playsWhenEncoding(encodeChoiceAfter(state.playing(), track))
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
   * The encode that continues {@code failed} on a software encoder of its codec family after its
   * hardware encoder failed. It spends no format attempt (ADR 0044).
   */
  static PlannedStreamSession planASoftwareContinuation(
      StreamSessionRegistration registration,
      PlaybackSessionState state,
      FailedFormatAttempt.Encode failed) {
    return PlannedStreamSession.builder()
        .registration(registration)
        .widestVideoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
        .softwareContinuation(
            Optional.of(new SoftwareContinuation(failed.codecFamily(), failed.format())))
        .playsWhenCopying(state.playing())
        .playsWhenEncoding(state.playing())
        .budgetUse(BudgetUse.SPENDS_NO_FORMAT_ATTEMPT)
        .build();
  }
}
