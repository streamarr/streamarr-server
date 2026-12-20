package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.services.nats.NatsListen;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import reactor.core.publisher.Flux;

/**
 * The NATS listens of one subscription field's operations here. The operations that follow one
 * playback session share one listen, which closes with the last of them.
 */
final class PlaybackSessionListens {

  private final Map<UUID, Listening> listenings = new HashMap<>();

  /** The notices, with the playback session's listen open while the operation is open. */
  <T> Flux<T> following(UUID playbackSessionId, Supplier<NatsListen> listen, Flux<T> notices) {
    return Flux.using(() -> follow(playbackSessionId, listen), _ -> notices, this::unfollow);
  }

  private synchronized Listening follow(UUID playbackSessionId, Supplier<NatsListen> listen) {
    var listening =
        listenings.computeIfAbsent(
            playbackSessionId, _ -> new Listening(playbackSessionId, listen.get()));
    listening.followers++;
    return listening;
  }

  private synchronized void unfollow(Listening listening) {
    listening.followers--;
    if (listening.followers == 0) {
      listenings.remove(listening.playbackSessionId);
      listening.listen.close();
    }
  }

  private static final class Listening {

    private final UUID playbackSessionId;
    private final NatsListen listen;
    private int followers;

    private Listening(UUID playbackSessionId, NatsListen listen) {
      this.playbackSessionId = playbackSessionId;
      this.listen = listen;
    }
  }
}
