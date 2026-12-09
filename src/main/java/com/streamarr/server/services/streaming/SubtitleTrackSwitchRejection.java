package com.streamarr.server.services.streaming;

import lombok.NonNull;

/** Why a playback session refused the viewer's switch to a subtitle track. */
public sealed interface SubtitleTrackSwitchRejection {

  record PlaybackSessionClosed() implements SubtitleTrackSwitchRejection {}

  /**
   * The media file's stored subtitle extraction holds no text track with the chosen number. The old
   * stream session goes on, or a new one without the track plays when the old one encoded.
   */
  record SubtitleTrackNotExtracted() implements SubtitleTrackSwitchRejection {}

  /** The stream session for the chosen track failed before it played, so the old one goes on. */
  record StreamSessionFailed() implements SubtitleTrackSwitchRejection {}

  /**
   * The stream session for the chosen track was refused. The old one goes on, or one on the earlier
   * subtitle choice plays in its place when the old one encoded and so ended first.
   */
  record StreamSessionRefused(@NonNull CreateStreamSessionRejection rejection)
      implements SubtitleTrackSwitchRejection {}
}
