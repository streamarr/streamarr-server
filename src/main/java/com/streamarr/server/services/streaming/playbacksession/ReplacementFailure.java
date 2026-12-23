package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.services.streaming.CreateStreamSessionRejection;

/** Why a track switch did not complete. Each switch names it in a rejection of its own. */
sealed interface ReplacementFailure {
  record PlaybackSessionClosed() implements ReplacementFailure {}

  /** The switch named a stream session that no longer plays. */
  record StreamSessionReplaced() implements ReplacementFailure {}

  record AudioTrackNotInFile() implements ReplacementFailure {}

  record AudioRenditionNotFound() implements ReplacementFailure {}

  record StreamSessionFailed() implements ReplacementFailure {}

  sealed interface Refusal extends ReplacementFailure {}

  record StreamSessionRefused(CreateStreamSessionRejection rejection) implements Refusal {}

  record AudioTrackEnded() implements Refusal {}

  record TrackNotServed() implements ReplacementFailure {}

  record PlaybackSessionFailed(PlaybackSessionFailure failure) implements ReplacementFailure {}
}
