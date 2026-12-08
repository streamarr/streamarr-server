package com.streamarr.server.domain.subtitle;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A media file's subtitle extraction as the server stores it: the inputs that the extraction read,
 * the attempt whose report the server accepted, and the outcome. The subtitle documents and fonts
 * of {@code attemptId} live on disk, never in PostgreSQL. {@code inputsDigest} is {@link
 * SubtitleExtractionInputs#digest()} of the requested inputs.
 */
@Builder
public record SubtitleExtraction(
    @NonNull UUID mediaFileId,
    @NonNull UUID attemptId,
    @NonNull SourceFileSnapshot snapshot,
    int extractionVersion,
    @NonNull String inputsDigest,
    @NonNull SubtitleExtractionOutcome outcome) {}
