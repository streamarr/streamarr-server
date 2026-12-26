package com.streamarr.server.graphql.mutation.streaming;

import com.streamarr.server.graphql.mutation.InputMutationError;
import com.streamarr.server.graphql.mutation.MutationError;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatFailure;
import java.util.List;
import lombok.NonNull;

public sealed interface PlaybackSessionError extends MutationError {

  record PlaybackSessionClosedError(String message) implements PlaybackSessionError {}

  record PlaybackOutputMismatchError(String message) implements PlaybackSessionError {}

  record PlaybackInvalidSpecificationError(String message) implements PlaybackSessionError {}

  record PlaybackFormatRejectedError(String message, PlaybackFormatFailure reason)
      implements PlaybackSessionError {}

  record PlaybackFormatAttemptsExhaustedError(String message) implements PlaybackSessionError {}

  record PlaybackStartupFailedError(String message) implements PlaybackSessionError {}

  record PlaybackEndedByServerAdminError(String message) implements PlaybackSessionError {}

  record AudioRenditionNotFoundError(@NonNull String message, @NonNull List<String> inputPath)
      implements PlaybackSessionError, InputMutationError {}

  record AudioTrackNotInFileError(String message, List<String> inputPath)
      implements PlaybackSessionError, InputMutationError {}

  record AudioTrackEndedError(String message, List<String> inputPath)
      implements PlaybackSessionError, InputMutationError {}

  record SubtitleTrackNotExtractedError(String message, List<String> inputPath)
      implements PlaybackSessionError, InputMutationError {}

  record StreamSessionReplacedError(@NonNull String message, @NonNull List<String> inputPath)
      implements PlaybackSessionError, InputMutationError {}

  record PlaybackSessionIdInUseError(String message, List<String> inputPath)
      implements PlaybackSessionError, InputMutationError {}
}
