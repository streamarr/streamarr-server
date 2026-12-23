package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import lombok.NonNull;

/** Why a playback session refused the viewer's switch to another audio track. */
public sealed interface AudioTrackSwitchRejection {

  record PlaybackSessionClosed() implements AudioTrackSwitchRejection {}

  record AudioTrackNotInFile() implements AudioTrackSwitchRejection {}

  /**
   * The switch named a stream session that no longer plays, so {@code playbackSession} is current.
   */
  record StreamSessionReplaced(@NonNull PlaybackSessionSnapshot playbackSession)
      implements AudioTrackSwitchRejection {}

  record AudioRenditionNotFound() implements AudioTrackSwitchRejection {}

  /** The replacement audio track's media end is at or before the viewer's position (ADR 0043). */
  record AudioTrackEnded() implements AudioTrackSwitchRejection {}

  /**
   * The stream session for the chosen track failed before it played, so the earlier one goes on, or
   * one on the earlier audio track plays in its place when the old one encoded and so ended first.
   */
  record StreamSessionFailed() implements AudioTrackSwitchRejection {}

  /**
   * The switch's stream session and the earlier track's both failed to start, so playback ended.
   */
  record PlaybackSessionFailed(@NonNull PlaybackSessionFailure failure)
      implements AudioTrackSwitchRejection {}

  /**
   * The stream session for the chosen track did not start. The earlier one goes on, or after an
   * encode a stream session for the earlier track starts at the viewer's position.
   */
  record StreamSessionRefused(@NonNull CreateStreamSessionRejection rejection)
      implements AudioTrackSwitchRejection {}
}
