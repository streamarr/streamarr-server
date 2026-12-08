package com.streamarr.server.domain.subtitle;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/**
 * The version of the server's subtitle extraction rules. A stored extraction of a lower version is
 * extracted again, as a stored probe outcome of a lower probe version is probed again.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class SubtitleExtractionVersion {

  public static final int CURRENT = 1;
}
