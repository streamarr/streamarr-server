package com.streamarr.server.domain.subtitle;

import lombok.NonNull;

/** One track of a subtitle extraction and what the extraction made of it. */
public record SubtitleTrackResult(
    @NonNull SubtitleExtractionTrack track, @NonNull SubtitleTrackOutcome outcome) {}
