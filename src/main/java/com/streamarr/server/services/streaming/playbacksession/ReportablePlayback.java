package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * What the server knows of a playback session for a playback report (ADR 0088). {@code decided} is
 * empty when no format attempt started the captured stream session. A playback session that a
 * stream request started again has no capability declaration (ADR 0119).
 */
@Builder
public record ReportablePlayback(
    @NonNull UUID mediaFileId,
    @NonNull Optional<DecidedPlayback> decided,
    @NonNull Optional<ClientCapabilityDeclaration> capabilityDeclaration) {}
