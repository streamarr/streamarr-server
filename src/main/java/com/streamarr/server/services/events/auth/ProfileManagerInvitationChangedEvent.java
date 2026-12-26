package com.streamarr.server.services.events.auth;

import com.streamarr.server.domain.auth.ChangedManagerInvitation;
import com.streamarr.server.domain.auth.ManagerInvitationAction;
import java.time.Instant;
import lombok.NonNull;

/**
 * A write changed one manager invitation; published inside the writer's transaction. {@code action}
 * says what the write did and which Account did it. {@code changedAt} is the instant the write
 * records on the invitation and checks its expiry against.
 */
public record ProfileManagerInvitationChangedEvent(
    @NonNull ChangedManagerInvitation invitation,
    @NonNull ManagerInvitationAction action,
    @NonNull Instant changedAt) {}
