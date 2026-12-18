package com.streamarr.server.services.streaming;

import java.util.Optional;
import java.util.UUID;
import lombok.NonNull;

/**
 * What a stream request's URL names beside its playback token: the stream session in the path, the
 * signed decisions right after it, and the text of {@code ps}, which the gateway routes by.
 */
public record StreamRequestUrl(
    @NonNull UUID streamSessionId,
    @NonNull String signedDecisions,
    @NonNull Optional<String> playbackSessionId) {

  @Override
  public String toString() {
    return "StreamRequestUrl[streamSessionId=%s, playbackSessionId=%s]"
        .formatted(streamSessionId, playbackSessionId);
  }
}
