package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.VideoQuality;
import java.util.Optional;
import java.util.UUID;
import lombok.NonNull;

/** Plans each stream session of a playback session, with one entry point for each reason. */
final class FormatAttemptPlanner {
  private FormatAttemptPlanner() {}

  /**
   * The first format attempt of a playback session, on the {@code requested} quality. Only it may
   * direct-play: picking Original again starts a new playback session (ADR 0045, ADR 0052).
   */
  static PlannedStreamSession planTheFirstFormatAttempt(
      @NonNull UUID streamSessionId, @NonNull VideoQuality requested) {
    var playing = PlayingChoice.requested(requested);
    return PlannedStreamSession.builder()
        .streamSessionId(streamSessionId)
        .videoFormatConstraint(VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE)
        .softwareEncodeCodecFamily(Optional.empty())
        .playsWhenCopying(playing)
        .playsWhenEncoding(inAutoWhenOriginal(playing, PlaybackFormatChange.STARTED_WITH_ENCODE))
        .spendsAFormatAttempt(true)
        .build();
  }

  /** The command that starts {@code planned} on what the playback session holds as it starts. */
  static CreateStreamSessionCommand commandFor(
      @NonNull PlannedStreamSession planned, @NonNull PlaybackSessionState state) {
    var command = state.command();
    var viewerChoices = state.viewerChoices();
    var history = state.formatFailureHistory();
    return CreateStreamSessionCommand.builder()
        .streamSessionId(planned.streamSessionId())
        .mediaFileId(command.mediaFileId())
        .identity(command.identity())
        .options(command.options().toBuilder().quality(state.playing().playbackChoice()).build())
        .capabilityDeclaration(command.capabilityDeclaration())
        .videoFormatConstraint(planned.videoFormatConstraint())
        .softwareEncodeCodecFamily(planned.softwareEncodeCodecFamily())
        .excludedEncodeCodecFamilies(history.excludedEncodeCodecFamilies())
        .excludedEncodeFormats(history.excludedEncodeFormats())
        .streamsEndingEarly(history.streamsEndingEarly())
        .startPosition(viewerChoices.startPosition())
        .fixedMediaEnd(state.knownMediaEnds().chosenEnd())
        .audioTrackPosition(viewerChoices.audioTrackPosition())
        .subtitleTrackChoice(viewerChoices.subtitleTrackChoice())
        .build();
  }

  /**
   * The command that starts {@code planned} beside the current stream session on the viewer's
   * choice of {@code track}, at the viewer's position. A new audio track fixes only the found end.
   */
  static CreateStreamSessionCommand commandForATrackSwitchBeside(
      @NonNull PlannedStreamSession planned,
      @NonNull PlaybackSessionState state,
      @NonNull ChosenTrack track) {
    var switched =
        switch (track) {
          case ChosenTrack.Audio(var trackPosition, var position) ->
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
      @NonNull UUID streamSessionId, @NonNull NextFormatAttempt.Encode next) {
    return afterAFailure(streamSessionId, VideoFormatConstraint.ENCODE_ONLY)
        .playsWhenCopying(next.choice())
        .playsWhenEncoding(next.choice())
        .build();
  }

  /** The copy or encode that the recovery policy chose after a failed direct play. */
  static PlannedStreamSession planACopyOrEncodeAfterAFailure(
      @NonNull UUID streamSessionId, @NonNull NextFormatAttempt.CopyOrEncode next) {
    return afterAFailure(streamSessionId, VideoFormatConstraint.COPY_OR_ENCODE)
        .playsWhenCopying(next.whenCopying())
        .playsWhenEncoding(next.whenEncoding())
        .build();
  }

  /** The copy with Dolby Vision stripped, or the encode, after a failed Dolby Vision copy. */
  static PlannedStreamSession planACopyWithDolbyVisionStrippedOrEncodeAfterAFailure(
      @NonNull UUID streamSessionId,
      @NonNull NextFormatAttempt.CopyWithDolbyVisionStrippedOrEncode next) {
    return afterAFailure(
            streamSessionId, VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE)
        .playsWhenCopying(next.whenCopying())
        .playsWhenEncoding(next.whenEncoding())
        .build();
  }

  // A format attempt after a failure spends one (ADR 0052). It drops the software-only codec
  // family of the failed one, which epic streamarr/streamarr-server#1102 corrects.
  private static PlannedStreamSession.PlannedStreamSessionBuilder afterAFailure(
      UUID streamSessionId, VideoFormatConstraint constraint) {
    return PlannedStreamSession.builder()
        .streamSessionId(streamSessionId)
        .videoFormatConstraint(constraint)
        .softwareEncodeCodecFamily(Optional.empty())
        .spendsAFormatAttempt(true);
  }

  /**
   * The format attempt that replaces one with copied streams without samples. It keeps what the
   * current format attempt may do and plays, without direct play, and spends a format attempt.
   */
  static PlannedStreamSession planAfterCopiedStreamsWithoutSamples(
      @NonNull UUID streamSessionId, @NonNull PlaybackSessionState state) {
    return PlannedStreamSession.builder()
        .streamSessionId(streamSessionId)
        .videoFormatConstraint(state.videoFormatConstraint().withoutDirectPlay())
        .softwareEncodeCodecFamily(state.softwareEncodeCodecFamily())
        .playsWhenCopying(state.playing())
        .playsWhenEncoding(state.encodeChoice())
        .spendsAFormatAttempt(true)
        .build();
  }

  /**
   * The format attempt of a switch to {@code track} whose encode ended to make room. It keeps what
   * the encode may do and plays, and spends no format attempt (ADR 0043).
   */
  static PlannedStreamSession planATrackSwitchAfterTheEncode(
      @NonNull UUID streamSessionId,
      @NonNull PlaybackSessionState state,
      @NonNull ChosenTrack track) {
    return inPlaceOfTheCurrentStreamSession(streamSessionId, state, track);
  }

  /**
   * The format attempt on the earlier track after the stream session of a switch to {@code track}
   * failed as it started (ADR 0106). It keeps what the failed one may do, and spends none.
   */
  static PlannedStreamSession planTheReturnToTheEarlierTrack(
      @NonNull UUID streamSessionId,
      @NonNull PlaybackSessionState state,
      @NonNull ChosenTrack track) {
    return inPlaceOfTheCurrentStreamSession(streamSessionId, state, track);
  }

  private static PlannedStreamSession inPlaceOfTheCurrentStreamSession(
      UUID streamSessionId, PlaybackSessionState state, ChosenTrack track) {
    return PlannedStreamSession.builder()
        .streamSessionId(streamSessionId)
        .videoFormatConstraint(state.videoFormatConstraint())
        .softwareEncodeCodecFamily(state.softwareEncodeCodecFamily())
        .playsWhenCopying(state.playing())
        .playsWhenEncoding(encodeChoiceAfter(state.playing(), track))
        .spendsAFormatAttempt(false)
        .build();
  }

  /**
   * The stream session that a track switch starts beside the current one, which plays on until it
   * completes. It never direct-plays, and it spends no format attempt (ADR 0043).
   */
  static PlannedStreamSession planATrackSwitchBeside(
      @NonNull UUID streamSessionId,
      @NonNull PlaybackSessionState state,
      @NonNull ChosenTrack track) {
    return PlannedStreamSession.builder()
        .streamSessionId(streamSessionId)
        .videoFormatConstraint(state.videoFormatConstraint().withoutDirectPlay())
        .softwareEncodeCodecFamily(state.softwareEncodeCodecFamily())
        .playsWhenCopying(state.playing())
        .playsWhenEncoding(encodeChoiceAfter(state.playing(), track))
        .spendsAFormatAttempt(false)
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
      @NonNull UUID streamSessionId,
      @NonNull PlaybackSessionState state,
      @NonNull FailedFormatAttempt.Encode failed) {
    return PlannedStreamSession.builder()
        .streamSessionId(streamSessionId)
        .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
        .softwareEncodeCodecFamily(Optional.of(failed.codecFamily()))
        .playsWhenCopying(state.playing())
        .playsWhenEncoding(state.playing())
        .spendsAFormatAttempt(false)
        .build();
  }
}
