package com.streamarr.server.repositories.auth;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.AccountInvitation;
import com.streamarr.server.domain.auth.AccountInvitationShareHousehold;
import com.streamarr.server.domain.auth.Household;
import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.auth.ProfileKind;
import com.streamarr.server.fixtures.AccountInvitationFixture;
import com.streamarr.server.fixtures.HouseholdFixture;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Transactional;

@Tag("IntegrationTest")
@DisplayName("Account Invitation Share Household Repository Integration Tests")
@Transactional
class AccountInvitationShareHouseholdRepositoryIT extends AbstractIntegrationTest {

  @Autowired private HouseholdRepository householdRepository;
  @Autowired private AccountInvitationRepository invitationRepository;
  @Autowired private AccountInvitationShareHouseholdRepository shareHouseholdRepository;

  @Test
  @DisplayName("Should reject a duplicate Household when saving an invitation's share Households")
  void shouldRejectDuplicateHouseholdWhenSavingAnInvitationsShareHouseholds() {
    var household =
        householdRepository.saveAndFlush(HouseholdFixture.defaultHouseholdBuilder().build());
    var invitation =
        invitationRepository.saveAndFlush(
            AccountInvitationFixture.pendingInvitationBuilder()
                .recipientEmail("share-household-constraint@example.com")
                .householdId(household.getId())
                .householdName(household.getName())
                .householdRole(HouseholdRole.MEMBER)
                .profileName("Joe")
                .profileKind(ProfileKind.ADULT)
                .expiresAt(Instant.now().plusSeconds(3600))
                .publicId("share-household-constraint")
                .build());
    shareHouseholdRepository.saveAndFlush(shareHousehold(invitation, household));
    var duplicate = shareHousehold(invitation, household);

    assertThatThrownBy(() -> shareHouseholdRepository.saveAndFlush(duplicate))
        .isInstanceOf(DataIntegrityViolationException.class)
        .rootCause()
        .hasMessageContaining("uq_account_invitation_share_household_household");
  }

  private static AccountInvitationShareHousehold shareHousehold(
      AccountInvitation invitation, Household household) {
    return AccountInvitationShareHousehold.builder()
        .invitationId(invitation.getId())
        .householdId(household.getId())
        .householdName(household.getName())
        .build();
  }
}
