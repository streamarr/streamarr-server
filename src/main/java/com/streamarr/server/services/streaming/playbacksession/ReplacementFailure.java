package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.services.streaming.CreateStreamSessionRejection;

/** Why a replacement did not complete. Each switch names it in a rejection of its own. */
sealed interface ReplacementFailure {
  record PlaybackSessionClosed() implements ReplacementFailure {}

  record StreamSessionFailed() implements ReplacementFailure {}

  sealed interface Refusal extends ReplacementFailure {}

  record StreamSessionRefused(CreateStreamSessionRejection rejection) implements Refusal {}

  record AudioTrackEnded() implements Refusal {}

  record TrackNotServed() implements ReplacementFailure {}

  record PlaybackSessionFailed(PlaybackSessionFailure failure) implements ReplacementFailure {}
}
