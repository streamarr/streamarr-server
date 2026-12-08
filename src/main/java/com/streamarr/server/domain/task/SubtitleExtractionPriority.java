package com.streamarr.server.domain.task;

/**
 * The extraction scheduler's claim priority of a media file's subtitle extraction: higher values
 * run first. Decision D5 backfills every file at startup at the lowest priority.
 */
public enum SubtitleExtractionPriority {
  /** A file found at startup without a current subtitle extraction. */
  BACKFILL(10),
  /** A file whose new probe outcome was just stored. */
  PROBED(30),
  /** A file that a stream session plays, moved ahead of every other extraction. */
  STREAM_SESSION(50);

  private final int value;

  SubtitleExtractionPriority(int value) {
    this.value = value;
  }

  public int value() {
    return value;
  }
}
