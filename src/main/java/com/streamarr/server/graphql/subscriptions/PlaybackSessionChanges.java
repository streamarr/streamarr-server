package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.services.nats.NatsListen;
import com.streamarr.server.services.streaming.PlaybackSessionChange;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/**
 * The playbackSessionChanged operations of this server instance. Each one follows a playback
 * session that this instance holds, or its caller's changes that the instance holding it publishes.
 */
@Component
@RequiredArgsConstructor
public class PlaybackSessionChanges {

  private final KeyedSubscriptionBroadcaster<Audience, Notice> broadcaster;
  private final ObjectProvider<PlaybackSessionEventBridge> bridges;
  // The operations here that follow one playback session share one listen on its subject.
  private final Map<UUID, Listening> listenings = new HashMap<>();

  /** Registers for the changes of a playback session that this server instance holds. */
  public Flux<Notice> heldHere(@NonNull UUID playbackSessionId, @NonNull BooleanSupplier open) {
    return broadcaster.register(new Audience.HeldHere(playbackSessionId), open);
  }

  /**
   * Registers for the caller's changes that the server instance holding the session publishes, and
   * listens for them through NATS while the operation is open.
   */
  public Flux<PlaybackSessionChange> heldElsewhere(
      @NonNull UUID playbackSessionId, @NonNull PlaybackAuthority caller) {
    var changes =
        broadcaster
            .register(new Audience.HeldElsewhere(playbackSessionId, caller))
            .ofType(Notice.Published.class)
            .map(Notice.Published::change);
    var bridge = bridges.getIfAvailable();
    if (bridge == null) {
      return changes;
    }

    return Flux.using(() -> follow(bridge, playbackSessionId), _ -> changes, this::unfollow);
  }

  public void changedHere(@NonNull UUID playbackSessionId) {
    broadcaster.broadcast(new Audience.HeldHere(playbackSessionId), new Notice.Changed());
  }

  public void published(@NonNull PlaybackSessionChange change) {
    broadcaster.broadcast(
        new Audience.HeldElsewhere(change.details().id(), change.owner()),
        new Notice.Published(change));
  }

  private synchronized Listening follow(PlaybackSessionEventBridge bridge, UUID playbackSessionId) {
    var listening =
        listenings.computeIfAbsent(
            playbackSessionId,
            _ ->
                new Listening(
                    playbackSessionId, bridge.listen(playbackSessionId, this::published)));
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

  /** The operations that a change reaches. */
  public sealed interface Audience {

    record HeldHere(@NonNull UUID playbackSessionId) implements Audience {}

    // The owner is part of the key, so another caller's operation never receives the change and
    // cannot overflow on it, which would tell its caller that the playback session exists.
    record HeldElsewhere(@NonNull UUID playbackSessionId, @NonNull PlaybackAuthority owner)
        implements Audience {}
  }

  /** A change to read again here, or the change that the holder published. */
  public sealed interface Notice {

    record Changed() implements Notice {}

    record Published(@NonNull PlaybackSessionChange change) implements Notice {}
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
