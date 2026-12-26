package com.streamarr.server.domain.auth;

import java.util.UUID;
import lombok.NonNull;

/**
 * The pending invitations to manage one Profile, as one reader reads them (ADR 0024 §Read
 * authorization). One invalidated because of what became of its invited Account still waits to the
 * Profile's ProfileManagers, but not to that Account or to a ServerAdmin.
 */
public record ProfileManagerInvitationsFilter(
    @NonNull UUID profileId, @NonNull UUID readerAccountId, boolean asItsManagersReadThem) {}
