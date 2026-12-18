package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.services.streaming.PlaybackSessionChange;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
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

  /** Registers for the changes of a playback session that this server instance holds. */
  public Flux<Notice> heldHere(@NonNull UUID playbackSessionId, @NonNull BooleanSupplier open) {
    return broadcaster.register(new Audience.HeldHere(playbackSessionId), open);
  }

  /** Registers for the caller's changes that the server instance holding the session publishes. */
  public Flux<PlaybackSessionChange> heldElsewhere(
      @NonNull UUID playbackSessionId, @NonNull PlaybackAuthority caller) {
    return broadcaster
        .register(new Audience.HeldElsewhere(playbackSessionId, caller))
        .ofType(Notice.Published.class)
        .map(Notice.Published::change);
  }

  public void changedHere(@NonNull UUID playbackSessionId) {
    broadcaster.broadcast(new Audience.HeldHere(playbackSessionId), new Notice.Changed());
  }

  public void published(@NonNull PlaybackSessionChange change) {
    broadcaster.broadcast(
        new Audience.HeldElsewhere(change.details().id(), change.owner()),
        new Notice.Published(change));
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
}
