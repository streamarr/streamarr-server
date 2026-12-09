package com.streamarr.server.graphql.mutation.streaming;

import lombok.Builder;

@Builder
public record SwitchPlaybackSubtitleTrackInput(
    String playbackSessionId,
    String streamSessionId,
    Integer subtitleTrackPosition,
    double positionSeconds) {}
