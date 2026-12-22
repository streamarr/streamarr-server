package com.streamarr.server.services.streaming.streamcopy;

import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import java.time.Duration;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * A source and what limits a stream copy of it: the client's declaration, the format attempt's
 * video operations, and the media end that a chosen audio rendition keeps, which a copied video
 * must reach.
 */
@Builder
public record StreamCopyRequest(
    @NonNull MediaProbe source,
    @NonNull ClientCapabilityDeclaration capabilityDeclaration,
    @NonNull VideoFormatConstraint videoFormatConstraint,
    @NonNull Optional<Duration> chosenRenditionEnd) {}
