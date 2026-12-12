package com.streamarr.server.services.streaming.remote.subtitle;

import lombok.Builder;

/**
 * The bounds on the subtitle extraction reports that workers send, which the server states when it
 * accepts a worker session. The four length limits are settings; the other bounds are fixed.
 */
@Builder
public record SubtitleReportLimits(
    long documentLengthLimitBytes,
    long assDocumentLengthLimitBytes,
    long pgsDocumentLengthLimitBytes,
    long fontLengthLimitBytes) {

  public static final int TRACK_LIMIT = 256;
  public static final int DATA_LENGTH_LIMIT_BYTES = 65_536;
  public static final int FONT_FILE_NAME_LENGTH_LIMIT_BYTES = 512;
  public static final int FONT_MEDIA_TYPE_LENGTH_LIMIT_BYTES = 512;

  public static final SubtitleReportLimits DEFAULT =
      SubtitleReportLimits.builder()
          .documentLengthLimitBytes(32L * 1024 * 1024)
          .assDocumentLengthLimitBytes(128L * 1024 * 1024)
          .pgsDocumentLengthLimitBytes(256L * 1024 * 1024)
          .fontLengthLimitBytes(64L * 1024 * 1024)
          .build();

  public SubtitleReportLimits {
    if (documentLengthLimitBytes < 1
        || assDocumentLengthLimitBytes < 1
        || pgsDocumentLengthLimitBytes < 1
        || fontLengthLimitBytes < 1) {
      throw new IllegalArgumentException("Subtitle report length limits must be positive");
    }
  }
}
