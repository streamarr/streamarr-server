package com.streamarr.server.repositories.auth;

import com.streamarr.server.domain.auth.AccountInvitationShareHousehold;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface AccountInvitationShareHouseholdRepository
    extends JpaRepository<AccountInvitationShareHousehold, UUID> {

  List<AccountInvitationShareHousehold> findByInvitationId(UUID invitationId);
}
