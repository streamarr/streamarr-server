package com.streamarr.server.services.streaming.activestream;

import com.streamarr.instances.v1.ActiveStreamsSnapshotProto.ActiveStreamsSnapshot;
import com.streamarr.server.services.nats.ConditionalOnNats;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Publishes this server instance's active streams through NATS every interval and after each
 * playback session change, and keeps the newest snapshot that each other server instance publishes.
 */
@Component
@ConditionalOnNats
public class ActiveStreamSnapshotBridge {

  private final NatsMessaging nats;
  private final ServerInstance serverInstance;
  private final ActiveStreamService activeStreams;
  private final ActiveStreamSnapshots snapshots;

  @Builder
  ActiveStreamSnapshotBridge(
      @NonNull NatsMessaging nats,
      @NonNull ServerInstance serverInstance,
      @NonNull ActiveStreamService activeStreams,
      @NonNull ActiveStreamSnapshots snapshots) {
    this.nats = nats;
    this.serverInstance = serverInstance;
    this.activeStreams = activeStreams;
    this.snapshots = snapshots;
    nats.subscribe(NatsSubject.ACTIVE_STREAMS_SNAPSHOTS, this::receive);
  }

  @Scheduled(fixedRateString = ActiveStreamSnapshots.INTERVAL)
  public void onInterval() {
    publish();
    snapshots.dropExpired();
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onPlaybackSessionChanged(PlaybackSessionChangedEvent event) {
    publish();
  }

  private void publish() {
    nats.publish(
        NatsSubject.ACTIVE_STREAMS_SNAPSHOTS,
        ActiveStreamSnapshotMessages.snapshotOf(
            serverInstance.id(), activeStreams.localActiveStreams()));
  }

  // The client reports a snapshot that fails to read to its error listener, which logs it.
  private void receive(ActiveStreamsSnapshot snapshot) {
    if (serverInstance.isSelf(snapshot.getServerInstanceId())) {
      return;
    }

    snapshots.keep(
        UUID.fromString(snapshot.getServerInstanceId()),
        ActiveStreamSnapshotMessages.activeStreamsOf(snapshot));
  }
}
