package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.graphql.dto.PlaybackReportsChange;
import com.streamarr.server.services.playbackreport.events.PlaybackReportsChangeCommittedEvent;
import com.streamarr.server.services.playbackreport.events.PlaybackReportsChangedEvent;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Gathers the playback reports that one transaction changes, so the deletion of a whole Household
 * is one change, and pushes them once it commits. It reads nothing: each operation reads on a
 * delivery thread, never on the writer's.
 */
@Component
@RequiredArgsConstructor
public class PlaybackReportEventListener {

  private final SubscriptionBroadcaster<PlaybackReportsChange> playbackReportsChangeBroadcaster;
  private final ApplicationEventPublisher events;

  @EventListener
  public void onPlaybackReportsChanged(PlaybackReportsChangedEvent event) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      return;
    }

    pendingPush().changed.addAll(event.playbackReportIds());
  }

  @EventListener
  public void onPlaybackReportsChangeCommitted(PlaybackReportsChangeCommittedEvent event) {
    playbackReportsChangeBroadcaster.broadcast(
        new PlaybackReportsChange(event.playbackReportIds()));
  }

  private PendingPush pendingPush() {
    if (TransactionSynchronizationManager.getResource(this) instanceof PendingPush pending) {
      return pending;
    }

    var pending = new PendingPush();
    TransactionSynchronizationManager.bindResource(this, pending);
    TransactionSynchronizationManager.registerSynchronization(pending);
    return pending;
  }

  /** Bound to its transaction, and taken off the thread while an inner one suspends it. */
  private final class PendingPush implements TransactionSynchronization {

    private final Set<UUID> changed = new LinkedHashSet<>();

    @Override
    public void suspend() {
      TransactionSynchronizationManager.unbindResource(PlaybackReportEventListener.this);
    }

    @Override
    public void resume() {
      TransactionSynchronizationManager.bindResource(PlaybackReportEventListener.this, this);
    }

    @Override
    public void afterCommit() {
      events.publishEvent(new PlaybackReportsChangeCommittedEvent(List.copyOf(changed)));
    }

    @Override
    public void afterCompletion(int status) {
      TransactionSynchronizationManager.unbindResourceIfPossible(PlaybackReportEventListener.this);
    }
  }
}
