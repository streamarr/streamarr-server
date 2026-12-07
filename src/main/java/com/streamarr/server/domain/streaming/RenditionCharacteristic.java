package com.streamarr.server.domain.streaming;

/**
 * An accessibility characteristic of a rendition. An SDH subtitle rendition carries the first two,
 * and an audio description rendition carries {@link #DESCRIBES_VIDEO} (ADR 0043).
 */
public enum RenditionCharacteristic {
  TRANSCRIBES_SPOKEN_DIALOG,
  DESCRIBES_MUSIC_AND_SOUND,
  DESCRIBES_VIDEO
}
