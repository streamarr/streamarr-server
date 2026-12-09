package com.streamarr.server.services.streaming.remote;

import lombok.Builder;

/**
 * The bounds on the subtitle extraction reports that workers send, which the server states when it
 * accepts a worker session. The three length limits are settings; the other bounds are fixed.
 */
@Builder
public record SubtitleReportLimits(
    long documentLengthLimitBytes, long pgsDocumentLengthLimitBytes, long fontLengthLimitBytes) {

  public static final int TRACK_LIMIT = 256;
  public static final int DATA_LENGTH_LIMIT_BYTES = 65_536;
  public static final int FONT_FILE_NAME_LENGTH_LIMIT_BYTES = 512;
  public static final int FONT_MEDIA_TYPE_LENGTH_LIMIT_BYTES = 512;

  public static final SubtitleReportLimits DEFAULT =
      new SubtitleReportLimits(32L * 1024 * 1024, 256L * 1024 * 1024, 64L * 1024 * 1024);

  public SubtitleReportLimits {
    if (documentLengthLimitBytes < 1
        || pgsDocumentLengthLimitBytes < 1
        || fontLengthLimitBytes < 1) {
      throw new IllegalArgumentException("Subtitle report length limits must be positive");
    }
  }
}
