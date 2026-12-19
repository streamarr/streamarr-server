package com.streamarr.server.graphql.mutation.streaming;

import com.streamarr.server.graphql.dto.StreamingOptionsInput;

public record CreatePlaybackSessionInput(
    String playbackSessionId,
    String mediaFileId,
    StreamingOptionsInput options,
    ClientCapabilityDeclarationInput capabilities,
    Double startPositionSeconds,
    Integer subtitleTrackPosition) {}
