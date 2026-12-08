package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * One try at extracting a media file's text subtitle tracks. The worker writes its documents and
 * fonts into the folder {@code new SubtitleAttemptFolder(mediaFileId, attemptId)}.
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
