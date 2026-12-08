package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import lombok.NonNull;

/**
 * A file in a subtitle extraction attempt's folder. A file is named by numbers alone, never by a
 * name that a worker reported.
 */
public sealed interface SubtitleAttemptFile {

  record WebVttDocument(int trackNumber) implements SubtitleAttemptFile {}

  record OriginalDocument(int trackNumber, @NonNull OriginalDocumentFormat format)
      implements SubtitleAttemptFile {}

  record Font(int streamIndex) implements SubtitleAttemptFile {}
}
