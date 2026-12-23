package com.streamarr.server.services.streaming.playbacksession;

/** What a track switch does to the playback session, decided under its lock. */
sealed interface TrackSwitch {
  record Unchanged() implements TrackSwitch {}

  /** The viewer chose an audio rendition in the current stream session. */
  record AudioSelectionChanged() implements TrackSwitch {}

  /** The switch's stream session starts beside the stream session that it replaces. */
  record StartsBeside(TrackSwitchId id) implements TrackSwitch {}

  /** The replaced stream session ends, and the switch's stream session starts in its place. */
  record StartsAfter(TrackSwitchId id) implements TrackSwitch {}

  /**
   * A playback session that a stream request started again decides no stream session for the
   * switch, so the client starts a new playback session (ADR 0119).
   */
  record NewPlaybackSessionNeeded() implements TrackSwitch {}
}
