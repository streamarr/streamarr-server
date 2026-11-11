package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.services.events.auth.ProfileShareChangedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Passes each committed share change to every profileShareChanged operation. It reads nothing: each
 * subscriber decides on its delivery thread what it may read, after the writer has released its
 * database connection.
 */
@Component
@RequiredArgsConstructor
public class ProfileShareEventListener {

  private final SubscriptionBroadcaster<ProfileShareChangedEvent> profileShareChangeBroadcaster;

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onProfileShareChanged(ProfileShareChangedEvent event) {
    profileShareChangeBroadcaster.broadcast(event);
  }
}
