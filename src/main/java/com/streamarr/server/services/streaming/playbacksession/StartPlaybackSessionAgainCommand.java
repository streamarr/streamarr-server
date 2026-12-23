package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A stream request rebuilt {@code streamSession} from its signed decisions (ADR 0119). Its playback
 * session plays it for the identity of the stream URL's playback token.
 */
@Builder
public record StartPlaybackSessionAgainCommand(
    @NonNull UUID playbackSessionId,
    @NonNull AuthenticatedIdentity identity,
    @NonNull StreamSession streamSession) {}
