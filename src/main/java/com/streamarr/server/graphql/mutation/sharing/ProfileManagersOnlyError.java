package com.streamarr.server.graphql.mutation.sharing;

import com.streamarr.server.graphql.mutation.ProfileManagersOnlyMessages;
import com.streamarr.server.services.identity.ProfileRejections;
import lombok.NonNull;

/**
 * The Profile's managers and ServerAdmins send share requests for it, and the caller, who may still
 * read the Profile, is neither; reason says what it is to the Profile now. Each union's members
 * share its package, and DGS resolves the schema type by the record name.
 */
public record ProfileManagersOnlyError(String message, ProfileRejections.ManagersOnlyReason reason)
    implements RequestProfileShareError {

  static ProfileManagersOnlyError of(@NonNull ProfileRejections.ManagersOnly refusal) {
    return new ProfileManagersOnlyError(
        ProfileManagersOnlyMessages.messageFor(refusal.reason()), refusal.reason());
  }
}
