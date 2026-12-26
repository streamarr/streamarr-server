package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.domain.auth.InvitationListReader;
import com.streamarr.server.domain.auth.WaitingInvitationChange;
import java.util.List;
import java.util.UUID;
import lombok.NonNull;

/**
 * The managerInvitationChanged operations of one Profile that a change reaches. The reader is part
 * of the key, so a manager's operation never receives a change that only ServerAdmins may learn of
 * and cannot overflow on it, which would tell the manager about an Account.
 */
public record ManagerInvitationAudience(
    @NonNull UUID profileId, @NonNull InvitationListReader reader) {

  static List<ManagerInvitationAudience> of(WaitingInvitationChange change) {
    var serverAdmins =
        new ManagerInvitationAudience(change.profileId(), InvitationListReader.SERVER_ADMIN);
    return switch (change.readers()) {
      case SERVER_ADMINS -> List.of(serverAdmins);
      case MANAGERS_AND_SERVER_ADMINS ->
          List.of(
              new ManagerInvitationAudience(change.profileId(), InvitationListReader.MANAGER),
              serverAdmins);
    };
  }
}
