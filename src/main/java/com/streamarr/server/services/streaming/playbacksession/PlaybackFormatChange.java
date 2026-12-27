package com.streamarr.server.services.streaming.playbacksession;

/**
 * Why a playback session plays another output than its requested playback choice asked for (ADR
 * 0052). Auto sets only {@link #HDR_NOT_KEPT} (ADR 0106).
 */
public enum PlaybackFormatChange {
  /** An HLS copy failed, so an encode plays. */
  COPY_FAILED,
  /** Direct play failed and the server rules out the HLS copy, so an encode plays. */
  DIRECT_PLAY_FAILED,
  /** Original could not copy the source, so its first format attempt is an encode. */
  STARTED_WITH_ENCODE,
  /**
   * A Dolby Vision copy failed, so the same copy with Dolby Vision stripped plays on the source's
   * PQ or HLG base, and the playback choice stays.
   */
  DOLBY_VISION_STRIPPED,
  /**
   * The viewer switched audio tracks in Original, and the stream session for the chosen track
   * encodes, so it plays in Auto (ADR 0052).
   */
  AUDIO_TRACK_SWITCHED,
  /**
   * The viewer switched subtitle tracks, and the server rules out direct play and the HLS copy, so
   * an encode plays.
   */
  SUBTITLE_TRACK_SWITCHED,
  /**
   * SDR plays of a source whose compatible base is PQ, HLG or none, after the viewer chose HDR in a
   * fixed quality, an earlier format attempt played PQ or HLG, or the server replaced an HDR copy
   * in Auto to meet the upload budget (ADR 0106).
   */
  HDR_NOT_KEPT
}
