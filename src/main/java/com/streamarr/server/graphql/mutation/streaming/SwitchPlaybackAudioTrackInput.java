package com.streamarr.server.graphql.mutation.streaming;

import lombok.Builder;

@Builder
public record SwitchPlaybackAudioTrackInput(
    String playbackSessionId,
    String streamSessionId,
    Integer audioTrackPosition,
    String audioRenditionName,
    double positionSeconds) {

  @Override
  public String toString() {
    return "SwitchPlaybackAudioTrackInput[REDACTED]";
  }

  public static class SwitchPlaybackAudioTrackInputBuilder {
    @Override
    public String toString() {
      return "SwitchPlaybackAudioTrackInputBuilder[REDACTED]";
    }
  }
}
