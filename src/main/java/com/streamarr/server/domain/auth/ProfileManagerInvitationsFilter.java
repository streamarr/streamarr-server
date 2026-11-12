package com.streamarr.server.domain.auth;

import java.util.UUID;
import lombok.NonNull;

/**
 * The pending invitations to manage one Profile, as one reader reads them (ADR 0024 §Read
 * authorization). To its ProfileManagers, an invitation invalidated because of what became of its
 * invited Account still waits; a ServerAdmin reads it as invalidated, so not as pending.
 */
public record ProfileManagerInvitationsFilter(
    @NonNull UUID profileId, boolean asItsManagersReadThem) {}
