package com.streamarr.server.domain.playbackreport;

import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A stored playback report (ADR 0088). {@code streamSessionId} names the format attempt whose
 * figures the player captured. {@code readAt} is when a ServerAdmin first marked it read. {@code
 * mediaFileId} is empty once the media file is removed.
 */
@Builder(toBuilder = true)
public record StoredPlaybackReport(
    @NonNull UUID id,
    @NonNull Instant sharedAt,
    @NonNull Optional<Instant> readAt,
    @NonNull UUID profileId,
    @NonNull String profileName,
    @NonNull UUID playbackSessionId,
    @NonNull UUID streamSessionId,
    @NonNull Optional<UUID> mediaFileId,
    @NonNull Optional<String> note,
    @NonNull DecidedPlaybackMessage decidedPlayback,
    @NonNull PlayerFigures player,
    @NonNull Optional<ClientCapabilityDeclaration> capabilityDeclaration) {}
