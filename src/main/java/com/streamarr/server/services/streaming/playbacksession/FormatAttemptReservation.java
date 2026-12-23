package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * The work that a transition of {@code playback} leaves to the service: end {@code retired}, then
 * start {@code next}. {@code trackSwitch} names the switch whose stream session {@code next} is,
 * after the switch's encode ended, so its refusal returns to that switch.
 */
@Builder
record FormatAttemptReservation(
    PlaybackSession playback,
    StreamSessionRegistration retired,
    Optional<StreamSessionRegistration> next,
    @NonNull Optional<TrackSwitchId> trackSwitch) {}
