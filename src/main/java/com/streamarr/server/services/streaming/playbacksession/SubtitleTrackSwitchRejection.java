package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import lombok.NonNull;

/** Why a playback session refused the viewer's switch to a subtitle track. */
public sealed interface SubtitleTrackSwitchRejection {

  record PlaybackSessionClosed() implements SubtitleTrackSwitchRejection {}

  /**
   * The switch named a stream session that no longer plays, so {@code playbackSession} is current.
   */
  record StreamSessionReplaced(@NonNull PlaybackSessionSnapshot playbackSession)
      implements SubtitleTrackSwitchRejection {}

  /**
   * The media file holds no image track at the chosen position, and its stored subtitle extraction
   * no text track there. The old stream session goes on, or a new one without the track plays when
   * the old one encoded.
   */
  record SubtitleTrackNotExtracted() implements SubtitleTrackSwitchRejection {}

  /**
   * The stream session for the chosen track failed before it played, so the old one goes on, or one
   * on the earlier subtitle choice plays in its place when the old one encoded and so ended first.
   */
  record StreamSessionFailed() implements SubtitleTrackSwitchRejection {}

  /**
   * The switch's stream session and the earlier choice's both failed to start, so playback ended.
   */
  record PlaybackSessionFailed(@NonNull PlaybackSessionFailure failure)
      implements SubtitleTrackSwitchRejection {}

  /**
   * The stream session for the chosen track was refused. The old one goes on, or one on the earlier
   * subtitle choice plays in its place when the old one encoded and so ended first.
   */
  record StreamSessionRefused(@NonNull CreateStreamSessionRejection rejection)
      implements SubtitleTrackSwitchRejection {}
}
