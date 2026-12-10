package com.streamarr.server.services.streaming;

/** What a track switch does to the playback session, decided under its lock. */
sealed interface TrackSwitch {
  record Unchanged() implements TrackSwitch {}

  /** The replacement starts beside the stream session that it replaces, which plays on. */
  record StartsBeside(PendingReplacement pending) implements TrackSwitch {}

  /**
   * The replaced stream session ends, and the replacement starts as the next format attempt. The
   * {@code earlier} choice returns when the replacement does not play the track.
   */
  record StartsAfter(FormatAttemptReservation replacement, ChosenTrack track, TrackChoice earlier)
      implements TrackSwitch {}
}
