package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import com.streamarr.server.services.streaming.playbacksession.HeldPlaybackSession;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionChange;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionSnapshot;
import java.util.UUID;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/**
 * The playbackSubtitleExtractionFinished operations of this server instance. An operation follows
 * its caller's playback session here and, with NATS, wherever another server instance holds it.
 */
@Component
@RequiredArgsConstructor
public class FinishedSubtitleExtractions {

  private final KeyedSubscriptionBroadcaster<Audience, Notice> broadcaster;
  private final ObjectProvider<PlaybackSessionEventBridge> bridges;
  private final PlaybackSessionService playbackSessions;
  private final PlaybackSessionListens listens = new PlaybackSessionListens();

  /** Whether NATS lets another server instance hold a playback session that is followed here. */
  public boolean crossesServerInstances() {
    return bridges.getIfAvailable() != null;
  }

  /** Registers an operation that no notice reaches. */
  public Flux<Notice> unowned() {
    return broadcaster.registerWithoutKey();
  }

  /**
   * Registers for the notices of the caller's playback session, and listens through NATS for the
   * ones that another server instance publishes while the operation is open.
   */
  public Flux<Notice> owned(UUID playbackSessionId, PlaybackAuthority caller) {
    var notices = broadcaster.register(new Audience(playbackSessionId, caller));
    var bridge = bridges.getIfAvailable();
    if (bridge == null) {
      return notices;
    }

    return listens.following(
        playbackSessionId,
        () -> bridge.listenForFinishedSubtitleExtractions(playbackSessionId, this::published),
        notices);
  }

  /**
   * Hands a notice here to its owner's operations and to the other server instances, unless another
   * stream session became the current one first.
   */
  public void finishedHere(PlaybackSubtitleExtractionFinishedEvent event) {
    var finished = new Notice.FinishedHere(event.streamSessionId());
    playbackSessions
        .held(event.playbackSessionId())
        .filter(held -> finished.playedBy(held.snapshot()))
        .ifPresent(held -> tell(held, finished));
  }

  private void tell(HeldPlaybackSession held, Notice.FinishedHere finished) {
    broadcaster.broadcast(
        new Audience(held.snapshot().playbackSessionId(), held.owner()), finished);
    var bridge = bridges.getIfAvailable();
    if (bridge != null) {
      bridge.publishFinishedSubtitleExtraction(held);
    }
  }

  private void published(PlaybackSessionChange change) {
    broadcaster.broadcast(
        new Audience(change.details().id(), change.owner()), new Notice.Published(change));
  }

  // The owner is part of the key, so another caller's operation never receives a notice and cannot
  // overflow on it, which would tell its caller that the playback session exists.
  public record Audience(@NonNull UUID playbackSessionId, @NonNull PlaybackAuthority owner) {}

  /** A notice to read again here, or the playback session that its holder published. */
  public sealed interface Notice {

    /** The stream session whose text tracks the extraction gave. */
    UUID streamSessionId();

    record FinishedHere(@NonNull UUID streamSessionId) implements Notice {

      /** Whether the playback session still plays the stream session that was told. */
      public boolean playedBy(PlaybackSessionSnapshot snapshot) {
        return snapshot.currentFormatAttempt() instanceof PlaybackFormatAttempt.Ready(var session)
            && session.getStreamSessionId().equals(streamSessionId);
      }
    }

    record Published(@NonNull PlaybackSessionChange change) implements Notice {

      @Override
      public UUID streamSessionId() {
        return change.details().currentFormatAttempt().streamSessionId();
      }
    }
  }
}
