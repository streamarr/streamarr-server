package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.MediaProbe;
import lombok.NonNull;

/**
 * An audio rendition whose count a copy's or an encoded variant's cost adds beside its video (ADR
 * 0043, 0054): the rendition's decision over the probe its cost reads — the session's probe with
 * the rendition's track as the session's audio when the probe lists it, else the probe as it is.
 */
record CountedAudioRendition(@NonNull MediaProbe probe, @NonNull AudioDecision decision) {}
