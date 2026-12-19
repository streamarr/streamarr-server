package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.services.nats.NatsListen;
import com.streamarr.server.services.streaming.PlaybackSessionChange;
import com.streamarr.server.services.streaming.PlaybackSessionService;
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
 * The playbackSessionChanged operations of this server instance. Without NATS, an operation follows
 * a playback session that this instance holds. With NATS, it follows its caller's changes wherever
 * the playback session is held.
 */
@Component
@RequiredArgsConstructor
public class PlaybackSessionChanges {

  private final KeyedSubscriptionBroadcaster<Audience, Notice> broadcaster;
  private final ObjectProvider<PlaybackSessionEventBridge> bridges;
  private final PlaybackSessionService playbackSessions;
  // The operations here that follow one playback session share one listen on its subject.
  private final Map<UUID, Listening> listenings = new HashMap<>();

  /** Whether NATS lets another server instance hold a playback session that is followed here. */
  public boolean crossesServerInstances() {
    return bridges.getIfAvailable() != null;
  }

  /** Registers for the changes of a playback session that this server instance holds. */
  public Flux<Notice> heldHere(@NonNull UUID playbackSessionId, @NonNull BooleanSupplier open) {
    return broadcaster.register(new Audience.HeldHere(playbackSessionId), open);
  }

  /**
   * Registers for the caller's changes of the playback session, and listens through NATS for the
   * changes that another server instance publishes while the operation is open.
   */
  public Flux<Notice> owned(@NonNull UUID playbackSessionId, @NonNull PlaybackAuthority caller) {
    var notices = broadcaster.register(new Audience.Owner(playbackSessionId, caller));
    var bridge = bridges.getIfAvailable();
    if (bridge == null) {
      return notices;
    }

    return Flux.using(() -> follow(bridge, playbackSessionId), _ -> notices, this::unfollow);
  }

  /** Hands a change here to the operations that follow it, and to the other server instances. */
  public void changedHere(@NonNull UUID playbackSessionId) {
    var bridge = bridges.getIfAvailable();
    if (bridge == null) {
      broadcaster.broadcast(new Audience.HeldHere(playbackSessionId), new Notice.Changed());
      return;
    }

    playbackSessions
        .held(playbackSessionId)
        .ifPresent(
            held ->
                broadcaster.broadcast(
                    new Audience.Owner(playbackSessionId, held.owner()), new Notice.Changed()));
    bridge.publish(playbackSessionId);
  }

  public void published(@NonNull PlaybackSessionChange change) {
    broadcaster.broadcast(
        new Audience.Owner(change.details().id(), change.owner()), new Notice.Published(change));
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
    record Owner(@NonNull UUID playbackSessionId, @NonNull PlaybackAuthority owner)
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
