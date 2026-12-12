package com.streamarr.server.graphql.mutation.streaming;

import lombok.Builder;
import lombok.NonNull;

@Builder
public record SwitchPlaybackAudioTrackInput(
    String playbackSessionId,
    String streamSessionId,
    @NonNull AudioTrackSelection selection,
    double positionSeconds) {

  public record AudioTrackSelection(Integer position, String renditionName) {
    @Override
    public String toString() {
      return "AudioTrackSelection[REDACTED]";
    }
  }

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
