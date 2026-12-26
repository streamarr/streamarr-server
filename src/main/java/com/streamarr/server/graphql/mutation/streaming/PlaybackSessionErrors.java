package com.streamarr.server.graphql.mutation.streaming;

import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.graphql.mutation.InputPath;
import com.streamarr.server.graphql.mutation.MutationError;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionFailure;
import com.streamarr.server.services.streaming.playbacksession.SwitchedTrack;
import java.util.List;

/** Maps why a stream session or a playback session failed to the error that its viewer reads. */
public final class PlaybackSessionErrors {

  private static final String MEDIA_FILE_GONE =
      "This video's file is no longer on the server. Go back to your library. If the video is still there, open it again.";
  private static final String AUDIO_TRACK_SWITCH_FAILED =
      "The audio track can't change now. Keep the current audio track, or try again later.";
  private static final String SUBTITLE_TRACK_SWITCH_FAILED =
      "The subtitle track can't change now. Keep watching, or try again later.";
  private static final String STREAM_URL_TOO_LONG =
      "This video can't stream: its stream address is longer than the server accepts. Ask the"
          + " server's admin to raise the server's request header size limit.";

  private PlaybackSessionErrors() {}

  public static MutationError ofRefusal(CreateStreamSessionRejection rejection) {
    return switch (rejection) {
      case CreateStreamSessionRejection.TranscodeCapacityUnavailable _ ->
          new CreateStreamSessionError.TranscodeCapacityUnavailableError(
              "The server can't start this video right now. Try again in a few minutes.");
      case CreateStreamSessionRejection.MediaFileNotFound _ ->
          mediaFileNotFound(InputPath.of("mediaFileId"));
      case CreateStreamSessionRejection.ProbeNotReady() ->
          new CreateStreamSessionError.MediaFileProbeNotReadyError(
              "The server is still preparing this video. Try again in a few minutes.");
      case CreateStreamSessionRejection.ProbeFailed(var reason) -> probeFailureError(reason);
      case CreateStreamSessionRejection.FrameRateUnknown() ->
          new CreateStreamSessionError.MediaFileFrameRateUnknownError(
              "This video needs converting, but the server can't find its frame rate. Ask your server admin to check the file.");
      case CreateStreamSessionRejection.InvalidPictureSize() ->
          new CreateStreamSessionError.InvalidMediaFileError(
              "This video file has no usable picture size. Ask your server admin to check the file.");
      case CreateStreamSessionRejection.NoEligibleVideoFormat() ->
          new CreateStreamSessionError.NoEligibleVideoFormatError(
              "The server can't find a video format this device can play. Try another device.");
      case CreateStreamSessionRejection.NoMediaSegments() ->
          new CreateStreamSessionError.InvalidMediaFileError(
              "This video file has no playable length. Ask your server admin to check the file.");
      case CreateStreamSessionRejection.StartPositionOutOfRange() ->
          new CreateStreamSessionError.StartPositionOutOfRangeError(
              "This video can't start at that point. Play it from the beginning instead.",
              InputPath.of("startPositionSeconds"));
      case CreateStreamSessionRejection.StreamUrlTooLong() ->
          new PlaybackSessionError.PlaybackStartupFailedError(STREAM_URL_TOO_LONG);
    };
  }

  private static CreateStreamSessionError probeFailureError(ProbeError reason) {
    return switch (reason) {
      case INVALID_MEDIA ->
          new CreateStreamSessionError.InvalidMediaFileError(
              "The server can't read this video file. Ask your server admin to check the file.");
      case RESULT_TOO_LARGE ->
          new CreateStreamSessionError.InvalidMediaFileError(
              "This video file has more tracks or metadata than the server can read. Ask your server admin to check the file.");
      case NO_VIDEO_STREAM ->
          new CreateStreamSessionError.MediaFileHasNoVideoError(
              "This file has no video to play. Ask your server admin to check the file.");
    };
  }

  public static MutationError ofFailure(PlaybackSessionFailure failure) {
    return switch (failure) {
      case PlaybackSessionFailure.OutputMismatch() ->
          new PlaybackSessionError.PlaybackOutputMismatchError(
              "This video can't play in this format. Set Quality to Auto and try again. If Quality is already Auto, ask your server admin to check the file.");
      case PlaybackSessionFailure.InvalidSpecification() ->
          new PlaybackSessionError.PlaybackInvalidSpecificationError(
              "This video can't be played right now. Ask your server admin to check the server logs.");
      case PlaybackSessionFailure.FirstSegmentOpenedLate() ->
          new PlaybackSessionError.PlaybackInvalidSpecificationError(
              "This video can't be played from this point. Try another point, or ask your server admin to check the server logs.");
      case PlaybackSessionFailure.DolbyVisionConversionFailed() ->
          new PlaybackSessionError.PlaybackOutputMismatchError(
              "This video's Dolby Vision can't be converted for this device. Set Quality to Auto and try again. If Quality is already Auto, ask your server admin to check the file.");
      case PlaybackSessionFailure.FixedFormatFailed(var reason) ->
          new PlaybackSessionError.PlaybackFormatRejectedError(
              "This device can't play the quality you chose. Set Quality to Auto and try again.",
              reason);
      case PlaybackSessionFailure.AttemptsExhausted() ->
          new PlaybackSessionError.PlaybackFormatAttemptsExhaustedError(
              "This video didn't start on this device. Try again later, or try another device.");
      case PlaybackSessionFailure.CreationRejected(var rejection) -> ofRefusal(rejection);
      case PlaybackSessionFailure.StartupFailed() ->
          new PlaybackSessionError.PlaybackStartupFailedError(
              "The server couldn't start this video. Try again in a few minutes.");
      case PlaybackSessionFailure.EndedByServerAdmin() ->
          new PlaybackSessionError.PlaybackEndedByServerAdminError(
              "A server admin ended this stream.");
    };
  }

  public static CreateStreamSessionError.MediaFileNotFoundError mediaFileNotFound(
      List<String> inputPath) {
    return new CreateStreamSessionError.MediaFileNotFoundError(MEDIA_FILE_GONE, inputPath);
  }

  public static String trackSwitchFailedMessage(SwitchedTrack track) {
    return switch (track) {
      case AUDIO -> AUDIO_TRACK_SWITCH_FAILED;
      case SUBTITLE -> SUBTITLE_TRACK_SWITCH_FAILED;
    };
  }
}
