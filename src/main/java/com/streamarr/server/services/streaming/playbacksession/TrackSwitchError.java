package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionEvent.NotStarted;
import lombok.NonNull;

/** Why a track switch did not complete. Each switch names it in a rejection of its own. */
sealed interface TrackSwitchError {
  record PlaybackSessionClosed() implements TrackSwitchError {}

  /** The switch named a stream session that no longer played. {@code playing} did then. */
  record StreamSessionReplaced(@NonNull PlaybackSessionSnapshot playing)
      implements TrackSwitchError {}

  record AudioTrackNotInFile() implements TrackSwitchError {}

  record AudioRenditionNotFound() implements TrackSwitchError {}

  record StreamSessionFailed() implements TrackSwitchError {}

  sealed interface Refusal extends TrackSwitchError {}

  record StreamSessionRefused(@NonNull CreateStreamSessionRejection rejection) implements Refusal {}

  record AudioTrackEnded() implements Refusal {}

  record TrackNotServed() implements TrackSwitchError {}

  record PlaybackSessionFailed(@NonNull PlaybackSessionFailure failure)
      implements TrackSwitchError {}

  /** Why a switch fails when its stream session did not start. */
  static TrackSwitchError after(@NonNull NotStarted cause) {
    return switch (cause) {
      case NotStarted.Refused(var rejection) -> new StreamSessionRefused(rejection);
      case NotStarted.FailedToStart(), NotStarted.ServerFailed() -> new StreamSessionFailed();
    };
  }
}
