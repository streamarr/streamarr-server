package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.domain.auth.WaitingInvitationChange;
import com.streamarr.server.services.events.auth.ProfileManagerChangedEvent;
import com.streamarr.server.services.events.auth.ProfileManagerInvitationChangedEvent;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Passes each committed change of a Profile's managers and manager invitations to the operations
 * that follow that Profile. It reads nothing: each subscriber decides on its delivery thread what
 * it may read, after the writer has released its database connection.
 */
@Component
@RequiredArgsConstructor
public class ProfileManagersEventListener {

  private final KeyedSubscriptionBroadcaster<UUID, ProfileManagerChangedEvent>
      profileManagerChangeBroadcaster;
  private final KeyedSubscriptionBroadcaster<ManagerInvitationAudience, WaitingInvitationChange>
      managerInvitationChangeBroadcaster;

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onProfileManagerChanged(ProfileManagerChangedEvent event) {
    profileManagerChangeBroadcaster.broadcast(event.profileId(), event);
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onManagerInvitationChanged(ProfileManagerInvitationChangedEvent event) {
    WaitingInvitationChange.of(event.invitation(), event.action())
        .ifPresent(this::broadcastInvitationChange);
  }

  void broadcastInvitationChange(WaitingInvitationChange change) {
    ManagerInvitationAudience.of(change)
        .forEach(audience -> managerInvitationChangeBroadcaster.broadcast(audience, change));
  }
}
