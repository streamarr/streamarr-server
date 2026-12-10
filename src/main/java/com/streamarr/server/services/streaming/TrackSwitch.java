package com.streamarr.server.services.streaming;

/** What a track switch does to the playback session, decided under its lock. */
sealed interface TrackSwitch {
  record Unchanged() implements TrackSwitch {}

  /** The switch's stream session starts beside the stream session that it replaces. */
  record StartsBeside(TrackSwitchId id) implements TrackSwitch {}

  /**
   * The replaced stream session ends, and {@code replacement} starts the switch's stream session as
   * the next format attempt.
   */
  record StartsAfter(TrackSwitchId id, FormatAttemptReservation replacement)
      implements TrackSwitch {}
}
