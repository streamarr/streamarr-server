package com.streamarr.server.graphql.mutation.sharing;

import com.streamarr.server.graphql.mutation.ProfileManagersOnlyMessages;
import com.streamarr.server.services.identity.ProfileRejections;
import lombok.NonNull;

/**
 * The caller may still read the Profile, but does not manage it and is no ServerAdmin, so it may
 * not send a share request for it; reason says what it is to the Profile now. Each union's members
 * share its package, and DGS resolves the schema type by the record name.
 */
public record ProfileManagersOnlyError(String message, ProfileRejections.ManagersOnlyReason reason)
    implements RequestProfileShareError {

  static ProfileManagersOnlyError of(@NonNull ProfileRejections.ManagersOnly refusal) {
    return new ProfileManagersOnlyError(
        ProfileManagersOnlyMessages.messageFor(refusal.reason()), refusal.reason());
  }
}
