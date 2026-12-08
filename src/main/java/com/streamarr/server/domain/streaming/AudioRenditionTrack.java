package com.streamarr.server.domain.streaming;

import lombok.Builder;
import lombok.NonNull;

/**
 * An audio track that becomes an audio rendition, and whether the rendition copies the track. A
 * copy keeps the track's Dolby Atmos or DTS:X objects, and an encode loses them.
 */
@Builder
public record AudioRenditionTrack(@NonNull StreamInfo stream, boolean copied) {}
