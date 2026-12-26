package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A stream request rebuilt {@code streamSession} from its signed decisions (ADR 0119). Its playback
 * session plays it for the identity of the stream URL's playback token, on {@code signedChoice}.
 */
@Builder
public record StartPlaybackSessionAgainCommand(
    @NonNull UUID playbackSessionId,
    @NonNull AuthenticatedIdentity identity,
    @NonNull StreamSession streamSession,
    @NonNull SignedChoice signedChoice) {

  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class StartPlaybackSessionAgainCommandBuilder {
    private SignedChoice signedChoice = SignedChoice.of(VideoQuality.AUTO);
  }
}
