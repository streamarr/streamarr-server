package com.streamarr.server.graphql.subscriptions;

import com.streamarr.playback.v1.PlaybackSessionProto.PlaybackSessionChanged;
import com.streamarr.server.services.nats.ConditionalOnNats;
import com.streamarr.server.services.nats.NatsListen;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.streaming.playbacksession.HeldPlaybackSession;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionChange;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionDetails;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionMessages;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionSnapshot;
import com.streamarr.server.services.streaming.playbacksession.StreamSessionDetails;
import com.streamarr.server.services.streaming.playlist.UploadBudget;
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
  private final UploadBudget uploadBudget;
  private final ReplacementSubtitleTrackDetails replacementTracks;
  private final MeterRegistry meterRegistry;

  @Builder
  PlaybackSessionEventBridge(
      @NonNull NatsMessaging nats,
      @NonNull ServerInstance serverInstance,
      @NonNull PlaybackSessionService playbackSessions,
      @NonNull SignedDecisionsService signedDecisions,
      @NonNull UploadBudget uploadBudget,
      @NonNull ReplacementSubtitleTrackDetails replacementTracks,
      @NonNull MeterRegistry meterRegistry) {
    this.nats = nats;
    this.serverInstance = serverInstance;
    this.playbackSessions = playbackSessions;
    this.signedDecisions = signedDecisions;
    this.uploadBudget = uploadBudget;
    this.replacementTracks = replacementTracks;
    this.meterRegistry = meterRegistry;
  }

  /**
   * Publishes the current state of a playback session that this server instance holds. Publishes
   * nothing once the playback session ended or when reading it fails.
   */
  public void publish(@NonNull UUID playbackSessionId) {
    try {
      playbackSessions
          .held(playbackSessionId)
          .map(this::changeOf)
          .ifPresent(change ->
              nats.publish(
                  NatsSubject.playback(playbackSessionId),
                  PlaybackSessionMessages.toMessage(serverInstance.id(), change)));
    } catch (RuntimeException e) {
      // Publication never fails playback. Other server instances' operations wait for the next
      // change.
      meterRegistry
          .counter(LibraryEventListener.PUBLICATION_FAILURES_METRIC, "field", FIELD)
          .increment();
      log.warn("Could not publish a {} change through NATS.", FIELD, e);
    }
  }

  /**
   * Publishes a playback session that this server instance holds when its current stream session
   * gains the text tracks of a finished subtitle extraction. Throws when reading it fails.
   */
  public void publishFinishedSubtitleExtraction(HeldPlaybackSession held) {
    nats.publish(
        NatsSubject.playbackSubtitles(held.snapshot().playbackSessionId()),
        PlaybackSessionMessages.toMessage(serverInstance.id(), changeOf(held)));
  }

  /** Hands the receiver each change that another server instance publishes until it closes. */
  public NatsListen listen(
      @NonNull UUID playbackSessionId, @NonNull Consumer<PlaybackSessionChange> receiver) {
    return listen(NatsSubject.playback(playbackSessionId), receiver);
  }

  /** Hands the receiver each finished extraction that another server instance publishes. */
  public NatsListen listenForFinishedSubtitleExtractions(
      UUID playbackSessionId, @NonNull Consumer<PlaybackSessionChange> receiver) {
    return listen(NatsSubject.playbackSubtitles(playbackSessionId), receiver);
  }

  private NatsListen listen(
      NatsSubject<PlaybackSessionChanged> subject, Consumer<PlaybackSessionChange> receiver) {
    return nats.listen(subject, message -> receive(message, receiver));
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
        .details(
            PlaybackSessionDetails.of(
                snapshot, signedDecisions::signedDecisionsOf, uploadBudget::useOf))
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
