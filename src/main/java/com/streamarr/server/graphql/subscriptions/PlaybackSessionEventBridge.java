package com.streamarr.server.graphql.subscriptions;

import com.streamarr.playback.v1.PlaybackSessionProto.PlaybackSessionChanged;
import com.streamarr.server.services.nats.ConditionalOnNats;
import com.streamarr.server.services.nats.NatsListen;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.streaming.HeldPlaybackSession;
import com.streamarr.server.services.streaming.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.PlaybackSessionChange;
import com.streamarr.server.services.streaming.PlaybackSessionDetails;
import com.streamarr.server.services.streaming.PlaybackSessionMessages;
import com.streamarr.server.services.streaming.PlaybackSessionService;
import com.streamarr.server.services.streaming.PlaybackSessionSnapshot;
import com.streamarr.server.services.streaming.StreamSessionDetails;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.signed.SignedDecisionsService;
import com.streamarr.server.services.streaming.subtitle.ReplacementSubtitleTrackDetails;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Publishes each change of a playback session that this server instance holds through NATS, and
 * listens for the changes of a playback session that another instance holds.
 */
@Slf4j
@Component
@ConditionalOnNats
public class PlaybackSessionEventBridge {

  private static final String FIELD = "playbackSessionChanged";

  private final NatsMessaging nats;
  private final ServerInstance serverInstance;
  private final PlaybackSessionService playbackSessions;
  private final SignedDecisionsService signedDecisions;
  private final ReplacementSubtitleTrackDetails replacementTracks;
  private final MeterRegistry meterRegistry;

  @Builder
  PlaybackSessionEventBridge(
      @NonNull NatsMessaging nats,
      @NonNull ServerInstance serverInstance,
      @NonNull PlaybackSessionService playbackSessions,
      @NonNull SignedDecisionsService signedDecisions,
      @NonNull ReplacementSubtitleTrackDetails replacementTracks,
      @NonNull MeterRegistry meterRegistry) {
    this.nats = nats;
    this.serverInstance = serverInstance;
    this.playbackSessions = playbackSessions;
    this.signedDecisions = signedDecisions;
    this.replacementTracks = replacementTracks;
    this.meterRegistry = meterRegistry;
  }

  // An ended playback session publishes nothing. Publication never fails playback: a failure is
  // counted, and the other instances' operations wait for the next change.
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onPlaybackSessionChanged(PlaybackSessionChangedEvent event) {
    if (event.change() != PlaybackSessionChangedEvent.Change.PLAYBACK) {
      return;
    }

    var playbackSessionId = event.playbackSessionId();
    try {
      playbackSessions
          .held(playbackSessionId)
          .map(this::changeOf)
          .ifPresent(
              change ->
                  nats.publish(
                      NatsSubject.playback(playbackSessionId),
                      PlaybackSessionMessages.toMessage(serverInstance.id(), change)));
    } catch (RuntimeException e) {
      meterRegistry
          .counter(LibraryEventListener.PUBLICATION_FAILURES_METRIC, "field", FIELD)
          .increment();
      log.warn("Could not publish a {} change through NATS.", FIELD, e);
    }
  }

  /** Hands the receiver each change that another server instance publishes until it closes. */
  public NatsListen listen(
      @NonNull UUID playbackSessionId, @NonNull Consumer<PlaybackSessionChange> receiver) {
    return nats.listen(
        NatsSubject.playback(playbackSessionId), message -> receive(message, receiver));
  }

  // The client reports a message that fails to read to its error listener, which logs it.
  private void receive(PlaybackSessionChanged message, Consumer<PlaybackSessionChange> receiver) {
    if (serverInstance.isSelf(message.getServerInstanceId())) {
      return;
    }

    receiver.accept(PlaybackSessionMessages.fromMessage(message));
  }

  private PlaybackSessionChange changeOf(HeldPlaybackSession held) {
    var snapshot = held.snapshot();
    return PlaybackSessionChange.builder()
        .owner(held.owner())
        .details(PlaybackSessionDetails.of(snapshot, signedDecisions::signedDecisionsOf))
        .replacementSubtitleTracks(replacementTracksOf(snapshot))
        .build();
  }

  private List<StreamSessionDetails.ReplacementSubtitleTrack> replacementTracksOf(
      PlaybackSessionSnapshot snapshot) {
    if (!(snapshot.currentFormatAttempt() instanceof PlaybackFormatAttempt.Ready(var session))) {
      return List.of();
    }

    return replacementTracks.of(session);
  }
}
