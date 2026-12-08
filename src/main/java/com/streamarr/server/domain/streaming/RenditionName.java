package com.streamarr.server.domain.streaming;

import java.util.Set;
import lombok.NonNull;

/**
 * A rendition's {@code NAME}, and the characteristics that tell a player who the rendition serves.
 */
public record RenditionName(
    @NonNull String name, @NonNull Set<RenditionCharacteristic> characteristics) {}
