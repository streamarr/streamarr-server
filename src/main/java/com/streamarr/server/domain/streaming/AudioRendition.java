package com.streamarr.server.domain.streaming;

import lombok.NonNull;

/** An audio track's rendition: the track's stream index and the copy or encode that delivers it. */
public record AudioRendition(int streamIndex, @NonNull AudioDecision decision) {}
