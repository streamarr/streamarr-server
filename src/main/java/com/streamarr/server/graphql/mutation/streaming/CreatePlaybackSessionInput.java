package com.streamarr.server.graphql.mutation.streaming;

import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.graphql.dto.StreamingOptionsInput;

public record CreatePlaybackSessionInput(
    String playbackSessionId,
    String mediaFileId,
    StreamingOptionsInput options,
    ClientCapabilityDeclarationInput capabilities,
    Double startPositionSeconds,
    Integer subtitleTrackPosition,
    NetworkRoute networkRoute) {}
