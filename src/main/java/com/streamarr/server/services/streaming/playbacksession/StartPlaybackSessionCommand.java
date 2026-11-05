package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * Every format attempt of the playback session replays the options, capability declaration and
 * network route. A format attempt starts at {@code startPosition} until playback moves from it, and
 * on the subtitle track at {@code subtitleTrackPosition} until the viewer switches subtitle tracks.
 */
@Builder
public record StartPlaybackSessionCommand(
    @NonNull UUID playbackSessionId,
    @NonNull UUID mediaFileId,
    @NonNull AuthenticatedIdentity identity,
    @NonNull StreamingOptions options,
    @NonNull ClientCapabilityDeclaration capabilityDeclaration,
    @NonNull Optional<Duration> startPosition,
    @NonNull OptionalInt subtitleTrackPosition,
    @NonNull NetworkRoute networkRoute) {

  // Lombok builder default — its generated setter assigns it
  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class StartPlaybackSessionCommandBuilder {
    private Optional<Duration> startPosition = Optional.empty();
    private OptionalInt subtitleTrackPosition = OptionalInt.empty();
  }
}
