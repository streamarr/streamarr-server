package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.time.Duration;
import java.util.OptionalInt;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * The viewer's switch to a subtitle track of the media file's stored extraction. {@code
 * subtitleTrackPosition} names the track by its position, counting from 0 among every subtitle
 * track, and an empty one turns subtitles off. {@code position} is where the viewer watches now.
 */
@Builder
public record SwitchPlaybackSubtitleTrackCommand(
    @NonNull UUID playbackSessionId,
    @NonNull UUID streamSessionId,
    @NonNull AuthenticatedIdentity identity,
    @NonNull OptionalInt subtitleTrackPosition,
    @NonNull Duration position) {}
