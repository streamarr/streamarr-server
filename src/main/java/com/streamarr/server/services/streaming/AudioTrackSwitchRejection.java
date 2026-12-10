package com.streamarr.server.services.streaming;

import lombok.NonNull;

/** Why a playback session refused the viewer's switch to another audio track. */
public sealed interface AudioTrackSwitchRejection {

  record PlaybackSessionClosed() implements AudioTrackSwitchRejection {}

  record AudioTrackNotInFile() implements AudioTrackSwitchRejection {}

  /** The replacement audio track's media end is at or before the viewer's position (ADR 0043). */
  record AudioTrackEnded() implements AudioTrackSwitchRejection {}

  /**
   * The stream session for the chosen track failed before it played, so direct play goes on, or one
   * on the earlier audio track plays in its place when the old one encoded and so ended first.
   */
  record StreamSessionFailed() implements AudioTrackSwitchRejection {}

  /**
   * The switch's stream session and the earlier track's both failed to start, so playback ended.
   */
  record PlaybackSessionFailed(@NonNull PlaybackSessionFailure failure)
      implements AudioTrackSwitchRejection {}

  /** The stream session for the chosen track did not start, so direct play goes on. */
  record StreamSessionRefused(@NonNull CreateStreamSessionRejection rejection)
      implements AudioTrackSwitchRejection {}
}
