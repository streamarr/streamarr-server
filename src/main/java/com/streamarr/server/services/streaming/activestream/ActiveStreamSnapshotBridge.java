package com.streamarr.server.services.streaming.activestream;

import com.streamarr.instances.v1.ActiveStreamsSnapshotProto.ActiveStreamsSnapshot;
import com.streamarr.server.services.nats.ConditionalOnNats;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Publishes this server instance's active streams through NATS every interval and after each
 * playback session change, and keeps the newest snapshot that each other server instance publishes.
 * A snapshot reads the disk, so it has a thread of its own and no playback session waits for it.
 */
@Slf4j
@Component
@ConditionalOnNats
public class ActiveStreamSnapshotBridge {

  private final NatsMessaging nats;
  private final ServerInstance serverInstance;
  private final ActiveStreamService activeStreams;
  private final ActiveStreamSnapshots snapshots;
  private final AtomicReference<Publication> publication = new AtomicReference<>(Publication.IDLE);

  // One publisher at a time, so an earlier snapshot never follows a later one. A change during a
  // publication asks for one more, so the last snapshot carries the latest state.
  private enum Publication {
    IDLE,
    PUBLISHING,
    PUBLISH_AGAIN
  }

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
    schedulePublish();
    snapshots.dropExpired();
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onPlaybackSessionChanged(PlaybackSessionChangedEvent event) {
    schedulePublish();
  }

  private void schedulePublish() {
    var before =
        publication.getAndUpdate(current ->
            current == Publication.IDLE ? Publication.PUBLISHING : Publication.PUBLISH_AGAIN);
    if (before == Publication.IDLE) {
      Thread.ofVirtual()
          .name("active-streams-snapshot")
          .uncaughtExceptionHandler((_, failure) -> endTheFailedPublisher(failure))
          .start(this::publishUntilCurrent);
    }
  }

  // An Error ends the thread, and the next interval starts another one.
  private void endTheFailedPublisher(Throwable failure) {
    publication.set(Publication.IDLE);
    log.error("The thread that publishes the active streams failed.", failure);
  }

  private void publishUntilCurrent() {
    do {
      publication.set(Publication.PUBLISHING);
      publish();
    } while (!publication.compareAndSet(Publication.PUBLISHING, Publication.IDLE));
  }

  // The next interval publishes again after a failure.
  private void publish() {
    try {
      nats.publish(
          NatsSubject.ACTIVE_STREAMS_SNAPSHOTS,
          ActiveStreamSnapshotMessages.snapshotOf(
              serverInstance.id(), activeStreams.localActiveStreams()));
    } catch (RuntimeException e) {
      log.warn("Could not publish the snapshot of the active streams.", e);
    }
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
