package com.streamarr.server.services.identity;

import com.streamarr.server.domain.auth.ProfileManagerInvitation;
import lombok.NonNull;

/** An invitation that waits to manage a Profile, with the names it shows, read together. */
public record ListedManagerInvitation(
    @NonNull ProfileManagerInvitation invitation, @NonNull ManagerInvitationNames names) {}
