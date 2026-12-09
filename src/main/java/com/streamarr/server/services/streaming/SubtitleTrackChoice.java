package com.streamarr.server.services.streaming;

/**
 * The viewer's subtitle choice that a stream session and every format attempt after it play: the
 * Profile's preferences choose, no track plays, or the track at a position among every subtitle
 * track of the file, counting from 0.
 */
public sealed interface SubtitleTrackChoice {

  /** The Profile's subtitle languages choose the starting track (ADR 0096). */
  record LanguagePreferences() implements SubtitleTrackChoice {}

  /** No subtitle track starts, whatever the Profile's subtitle languages say. */
  record Off() implements SubtitleTrackChoice {}

  /** The subtitle track at {@code position}, counting from 0 among every subtitle track. */
  record AtPosition(int position) implements SubtitleTrackChoice {}
}
