package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.time.Duration;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A file position selects a direct-play or replacement audio track. A rendition name selects the
 * track as the current HLS stream session delivers it, even when its copy is a replacement choice.
 */
@Builder
public record SwitchPlaybackAudioTrackCommand(
    @NonNull UUID playbackSessionId,
    @NonNull UUID streamSessionId,
    @NonNull AuthenticatedIdentity identity,
    @NonNull Selection selection,
    @NonNull Duration position) {

  public sealed interface Selection {}

  public record AtPosition(int audioTrackPosition) implements Selection {}

  public record Rendition(@NonNull String name) implements Selection {
    @Override
    public String toString() {
      return "Rendition[REDACTED]";
    }
  }

  public static class SwitchPlaybackAudioTrackCommandBuilder {
    public SwitchPlaybackAudioTrackCommandBuilder audioTrackPosition(int position) {
      return selection(new AtPosition(position));
    }

    public SwitchPlaybackAudioTrackCommandBuilder audioRenditionName(String name) {
      return selection(new Rendition(name));
    }
  }
}
