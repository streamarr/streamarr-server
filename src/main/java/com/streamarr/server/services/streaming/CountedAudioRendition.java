package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.MediaProbe;
import java.time.Duration;
import lombok.NonNull;

/**
 * An audio rendition whose count a copy's or an encoded variant's cost adds beside its video (ADR
 * 0043, 0054): its decision over the probe its cost reads, counted in target-duration segments.
 */
record CountedAudioRendition(
    @NonNull MediaProbe probe,
    @NonNull AudioDecision decision,
    @NonNull Duration targetSegmentDuration) {}
