package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * The viewer chose another track while {@code streamSessionId} played. A switch that starts a
 * stream session gives it the registration {@code next}.
 */
sealed interface TrackSwitchRequest {
  TrackSwitchId id();

  UUID streamSessionId();

  @Builder(toBuilder = true)
  record Audio(
      @NonNull TrackSwitchId id,
      @NonNull UUID streamSessionId,
      @NonNull SwitchPlaybackAudioTrackCommand.Selection selection,
      @NonNull Duration position,
      // Where a copy of the track ends, if the streaming service knows and it matters.
      @NonNull Optional<Duration> copiedAudioEnd,
      @NonNull StreamSessionRegistration next)
      implements TrackSwitchRequest {}

  @Builder
  record Subtitle(
      @NonNull TrackSwitchId id,
      @NonNull UUID streamSessionId,
      @NonNull ChosenTrack.Subtitle track,
      @NonNull StreamSessionRegistration next)
      implements TrackSwitchRequest {}
}
