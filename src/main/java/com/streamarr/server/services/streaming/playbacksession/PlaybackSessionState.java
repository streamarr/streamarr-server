package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * What a playback session holds when it plans a stream session and when it starts one. The software
 * continuation and the encode choice are the current attempt's.
 */
@Builder(toBuilder = true)
record PlaybackSessionState(
    @NonNull StartPlaybackSessionCommand command,
    @NonNull PlayingChoice playing,
    @NonNull PlayingChoice encodeChoice,
    @NonNull Optional<SoftwareContinuation> softwareContinuation,
    @NonNull ViewerChoices viewerChoices,
    @NonNull KnownMediaEnds knownMediaEnds,
    @NonNull FormatFailureHistory formatFailureHistory) {}
