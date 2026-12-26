package com.streamarr.server.services.identity;

import com.streamarr.server.services.auth.ProfileManagerInvitationLifecycle;
import com.streamarr.server.services.auth.ProfileShareLifecycle;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Withdraws what a manager sent for one Profile once it stops managing it, however it stops (ADR
 * 0024 §Invitations): its invitations to manage the Profile and its share requests for the Profile.
 * Runs inside the caller's transaction.
 */
@Component
@RequiredArgsConstructor
class LeavingManagerProposals {

  static final String INVITER_LEFT_REASON = "inviting manager lost management";

  private final ProfileManagerInvitationLifecycle invitationLifecycle;
  private final ProfileShareLifecycle shareLifecycle;

  void withdraw(UUID profileId, UUID leaverAccountId, Instant now) {
    invitationLifecycle.invalidatePendingByProfileIdAndInviterAccountId(
        profileId, leaverAccountId, INVITER_LEFT_REASON, now);
    shareLifecycle.invalidatePendingByProfileIdAndRequesterAccountId(
        profileId, leaverAccountId, "requester no longer manages this Profile", now);
  }
}
