package com.streamarr.server.services.streaming;

import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.time.Duration;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * The viewer's switch to another audio track during direct play. {@code audioTrackPosition} names
 * the chosen track by its position, counting from 0, among the file's audio tracks in stream order.
 * The new stream session starts at the viewer's {@code position}.
 */
@Builder
public record SwitchPlaybackAudioTrackCommand(
    @NonNull UUID playbackSessionId,
    @NonNull UUID streamSessionId,
    @NonNull AuthenticatedIdentity identity,
    int audioTrackPosition,
    @NonNull Duration position) {}
