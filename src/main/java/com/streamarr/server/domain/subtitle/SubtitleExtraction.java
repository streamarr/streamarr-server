package com.streamarr.server.domain.subtitle;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A media file's subtitle extraction as the server stores it: the inputs it read, the accepted
 * attempt, whose folder holds the subtitle documents and fonts, and the outcome. {@code
 * inputsDigest} is the requested inputs' {@link SubtitleExtractionInputs#digest()}.
 */
@Builder
public record SubtitleExtraction(
    @NonNull UUID mediaFileId,
    @NonNull UUID attemptId,
    @NonNull SourceFileSnapshot snapshot,
    int extractionVersion,
    @NonNull String inputsDigest,
    @NonNull SubtitleExtractionOutcome outcome) {}
