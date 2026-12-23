package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

@Builder
public record ReportPlaybackFormatFailureCommand(
    @NonNull UUID playbackSessionId,
    @NonNull UUID streamSessionId,
    @NonNull AuthenticatedIdentity identity,
    @NonNull PlaybackFormatFailure reason) {}
