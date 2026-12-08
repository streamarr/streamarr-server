package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * One try at extracting a media file's text subtitle tracks. The server stores the documents and
 * fonts that the worker reports in the attempt's {@link #folder()} as the report arrives.
 */
@Builder
public record SubtitleExtractionAttempt(
    @NonNull UUID attemptId,
    @NonNull UUID mediaFileId,
    @NonNull String filepathUri,
    @NonNull SubtitleExtractionInputs inputs) {

  public SubtitleAttemptFolder folder() {
    return new SubtitleAttemptFolder(mediaFileId, attemptId);
  }
}
