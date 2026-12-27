package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.domain.auth.InvitationListReader;
import com.streamarr.server.domain.auth.WaitingInvitationChange;
import java.util.Arrays;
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
    return Arrays.stream(InvitationListReader.values())
        .filter(change.readers()::include)
        .map(reader -> new ManagerInvitationAudience(change.profileId(), reader))
        .toList();
  }
}
