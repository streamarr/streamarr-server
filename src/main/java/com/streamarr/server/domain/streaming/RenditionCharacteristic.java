package com.streamarr.server.domain.streaming;

/**
 * An accessibility characteristic of a rendition. An SDH subtitle rendition carries the first two,
 * and an audio description rendition carries {@link #DESCRIBES_VIDEO} (ADR 0043).
 */
public enum RenditionCharacteristic {
  TRANSCRIBES_SPOKEN_DIALOG("public.accessibility.transcribes-spoken-dialog"),
  DESCRIBES_MUSIC_AND_SOUND("public.accessibility.describes-music-and-sound"),
  DESCRIBES_VIDEO("public.accessibility.describes-video");

  private final String identifier;

  RenditionCharacteristic(String identifier) {
    this.identifier = identifier;
  }

  /** The characteristic's HLS identifier, as an {@code EXT-X-MEDIA} attribute writes it. */
  public String identifier() {
    return identifier;
  }
}
