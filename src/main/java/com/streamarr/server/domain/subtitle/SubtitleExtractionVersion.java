package com.streamarr.server.domain.subtitle;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/**
 * A version of the server's subtitle extraction rules. A stored extraction whose inputs name a
 * different version is extracted again.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class SubtitleExtractionVersion {

  /** The text subtitle tracks of a media file and its subtitle files (issue #60). */
  public static final int TEXT_SUBTITLES = 1;

  /** Version 1's tracks and the captions that a video stream carries (issue #505). */
  public static final int CAPTIONS = 2;

  /** Version 2's tracks and the PGS tracks of the media file (issue #506). */
  public static final int PGS_TRACKS = 3;
}
