package com.streamarr.server.services.streaming.playlist;

import com.streamarr.server.domain.streaming.StreamSession;
import java.util.UUID;
import lombok.NonNull;

/**
 * The query of every stream URL: {@code ps}, the playback session ID that the gateway routes by
 * (ADR 0119), then the playback token in {@code t}.
 */
public final class StreamUrlQuery {

  public static final String PLAYBACK_SESSION = "ps";

  private StreamUrlQuery() {}

  public static String of(@NonNull StreamSession session, @NonNull String playbackToken) {
    return of(session.getPlaybackSessionId(), playbackToken);
  }

  public static String of(@NonNull UUID playbackSessionId, @NonNull String playbackToken) {
    return PLAYBACK_SESSION + "=" + playbackSessionId + "&t=" + playbackToken;
  }
}
