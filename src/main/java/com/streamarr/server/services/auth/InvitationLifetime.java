package com.streamarr.server.services.auth;

import java.time.Duration;

/**
 * The invitation lifetime (ADR 0024 §Invitations): how long an Account invitation, a ProfileManager
 * invitation, or a share request waits for its answer after it is sent.
 */
@FunctionalInterface
public interface InvitationLifetime {

  Duration invitationLifetime();
}
