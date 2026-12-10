package com.streamarr.server.services.streaming;

import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.time.Duration;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * The viewer's switch to another audio track. {@code audioTrackPosition} names the chosen track by
 * its position, counting from 0, among the file's audio tracks in stream order, and a stream
 * session that the switch starts begins at the viewer's {@code position}.
 */
@Builder
public record SwitchPlaybackAudioTrackCommand(
    @NonNull UUID playbackSessionId,
    @NonNull UUID streamSessionId,
    @NonNull AuthenticatedIdentity identity,
    int audioTrackPosition,
    @NonNull Duration position) {}
