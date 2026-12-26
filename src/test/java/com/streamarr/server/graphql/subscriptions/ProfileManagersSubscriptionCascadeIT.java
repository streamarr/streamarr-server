package com.streamarr.server.graphql.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.repositories.auth.AccountInvitationRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.auth.AccountInvitationService;
import com.streamarr.server.services.identity.CredentialIssuanceService;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.ProfileConnections;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * An open list of a Profile's managers follows the changes that nobody made to the managers
 * themselves: to an Account, a Household or the Profile (ADR 0024 §ProfileManager).
 */
@Tag("IntegrationTest")
@DisplayName("Profile Managers Subscription Cascade Integration Tests")
class ProfileManagersSubscriptionCascadeIT extends AbstractManagerListsIntegrationTest {

  @Autowired private CredentialIssuanceService credentialIssuance;
  @Autowired private AccountInvitationService accountInvitations;
  @Autowired private AccountInvitationRepository accountInvitationRepository;
  @Autowired private UserAccountRepository accounts;

  private TestIdentity serverAdmin;

  @BeforeEach
  void arrangeServerAdmin() {
    serverAdmin = track(auth.createAdminIdentity());
  }

  @Test
  @DisplayName("Should remove the manager when their Account is deleted")
  void shouldRemoveTheManagerWhenTheirAccountIsDeleted() {
    var kit = auth.createHouseholdMemberIdentity(noah);
    cast.grant(kit, alex);
    var miasPage = openedBy(mia);

    deleteAccount(serverAdmin, kit);

    assertGone(nextManager(miasPage), kit.account().getId());
  }

  @Test
  @DisplayName("Should remove the manager when their Household is deleted with their Account")
  void shouldRemoveTheManagerWhenTheirHouseholdIsDeletedWithTheirAccount() {
    var kit = auth.createIdentity();
    cast.grant(kit, alex);
    var miasPage = openedBy(mia);

    done(
        serverAdmin,
        "deleteLastAccountAndHousehold",
        """
        mutation { deleteLastAccountAndHousehold(input: {householdId: "%s", reason: "moved away"}) {
          deletedHouseholdId userErrors { __typename } } }
        """
            .formatted(kit.household().getId()));

    assertGone(nextManager(miasPage), kit.account().getId());
  }

  @Test
  @DisplayName(
      "Should replace the Profile's own Account with the new manager when the Account is deleted"
          + " and its Profile kept")
  void shouldReplaceTheOwnAccountWithTheNewManagerWhenTheAccountIsDeletedAndItsProfileKept() {
    var kit = auth.createHouseholdMemberIdentity(mia);
    cast.grant(noah, kit.profile());
    var noahsPage = openedBy(noah, kit.profile());

    done(
        serverAdmin,
        "administrativelyDeleteAccount",
        """
        mutation { administrativelyDeleteAccount(input: {accountId: "%s",
          profileCleanup: PRESERVE_PROFILE, replacementManagerAccountId: "%s",
          reason: "retired"}) { accountId userErrors { __typename } } }
        """
            .formatted(kit.account().getId(), mia.account().getId()));

    assertManager(nextManager(noahsPage), mia.account().getId(), "DIRECT");
    assertGone(nextManager(noahsPage), kit.account().getId());
  }

  @Test
  @DisplayName(
      "Should remove and return the Profile's own Account when its Content Ceiling is set and"
          + " lifted")
  void shouldRemoveAndReturnTheOwnAccountWhenItsContentCeilingIsSetAndLifted() {
    var kit = auth.createHouseholdMemberIdentity(mia);
    cast.grant(mia, kit.profile());
    var miasPage = openedBy(mia, kit.profile());

    setContentCeiling(kit.profile().getId(), 12);
    var restricted = nextManager(miasPage);
    setContentCeiling(kit.profile().getId(), 15);
    liftContentCeiling(kit.profile().getId());
    var unrestricted = nextManager(miasPage);

    assertGone(restricted, kit.account().getId());
    assertManager(unrestricted, kit.account().getId(), "DERIVED");
  }

  @Test
  @DisplayName("Should put the Profile's new Account first when an Account is connected to it")
  void shouldPutTheProfilesNewAccountFirstWhenAnAccountIsConnectedToIt() {
    var connections =
        ProfileConnections.builder()
            .credentialIssuance(credentialIssuance)
            .accountInvitations(accountInvitations)
            .invitations(accountInvitationRepository)
            .accounts(accounts)
            .auth(auth)
            .recipientEmail("alex-%s@example.com".formatted(UUID.randomUUID()))
            .build();
    var miasPage = openedBy(mia);

    try {
      var ownAccountId = connections.connect(alex, serverAdmin);

      var own = nextManager(miasPage);
      assertManager(own, ownAccountId, "DERIVED");
      assertThat(own.path("orderKey").asString()).isLessThan(directManagersOrderKeys().getFirst());
    } finally {
      connections.deleteConnected();
    }
  }

  @Test
  @DisplayName(
      "Should add the manager in its new Household when a ServerAdmin transfers the Profile")
  void shouldAddTheManagerInItsNewHouseholdWhenAServerAdminTransfersTheProfile() {
    var kit = track(auth.createIdentity());
    var miasPage = openedBy(mia);

    done(
        serverAdmin,
        "transferProfile",
        """
        mutation { transferProfile(input: {profileId: "%s", destinationHouseholdId: "%s",
          profileManagerAccountId: "%s", reason: "moved out"}) {
          profile { id } userErrors { __typename } } }
        """
            .formatted(alex.getId(), kit.household().getId(), kit.account().getId()));

    assertManager(nextManager(miasPage), kit.account().getId(), "DIRECT");
  }

  private void setContentCeiling(UUID profileId, int age) {
    done(
        serverAdmin,
        "setProfileMaximumAllowedRatingAge",
        """
        mutation { setProfileMaximumAllowedRatingAge(input: {profileId: "%s",
          maximumAllowedRatingAge: %d}) { profile { id } userErrors { __typename } } }
        """
            .formatted(profileId, age));
  }

  private void liftContentCeiling(UUID profileId) {
    done(
        serverAdmin,
        "removeProfileMaximumAllowedRatingAge",
        """
        mutation { removeProfileMaximumAllowedRatingAge(input: {profileId: "%s"}) {
          profile { id } userErrors { __typename } } }
        """
            .formatted(profileId));
  }

  private List<String> directManagersOrderKeys() {
    return http.execute(
            auth.accountBearer(mia),
            """
            query { profileManagers(profileId: "%s", first: 50) {
              edges { orderKey node { source } } } }
            """
                .formatted(alex.getId()))
        .at("/data/profileManagers/edges")
        .valueStream()
        .filter(edge -> "DIRECT".equals(edge.at("/node/source").asString()))
        .map(edge -> edge.path("orderKey").asString())
        .toList();
  }
}
