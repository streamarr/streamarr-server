package com.streamarr.server.fakes;

import com.streamarr.server.domain.auth.AccountInvitationShareHousehold;
import com.streamarr.server.repositories.auth.AccountInvitationShareHouseholdRepository;
import java.util.List;
import java.util.UUID;

public class FakeAccountInvitationShareHouseholdRepository
    extends FakeJpaRepository<AccountInvitationShareHousehold>
    implements AccountInvitationShareHouseholdRepository {

  @Override
  public List<AccountInvitationShareHousehold> findByInvitationId(UUID invitationId) {
    return database.values().stream()
        .filter(household -> household.getInvitationId().equals(invitationId))
        .toList();
  }
}
