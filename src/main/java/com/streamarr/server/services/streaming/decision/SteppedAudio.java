package com.streamarr.server.services.streaming.decision;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import lombok.NonNull;

/**
 * A session's audio under an audio step (ADR 0050): its default track's audio, the delivery of its
 * renditions, and whether the step lowered any of them.
 */
record SteppedAudio(
    @NonNull AudioDecision audio, @NonNull SessionAudioDelivery delivery, boolean lowered) {}
