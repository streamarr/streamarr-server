package com.streamarr.server.domain.playbackreport;

import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/** A report as the viewer shares it, before the server stores it. */
@Builder(toBuilder = true)
public record NewPlaybackReport(
    @NonNull Instant sharedAt,
    @NonNull UUID profileId,
    @NonNull UUID playbackSessionId,
    @NonNull UUID streamSessionId,
    @NonNull UUID submissionId,
    @NonNull UUID mediaFileId,
    @NonNull Optional<String> note,
    @NonNull DecidedPlaybackMessage decidedPlayback,
    @NonNull PlayerFigures player,
    @NonNull Optional<ClientCapabilityDeclaration> capabilityDeclaration) {}
