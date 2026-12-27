package com.streamarr.server.graphql.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import java.util.List;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * An open list of a Profile's managers and of the invitations to manage it follows what anyone
 * changes about them (ADR 0042, ADR 0136).
 */
@Tag("IntegrationTest")
@DisplayName("Profile Managers Subscription Integration Tests")
class ProfileManagersSubscriptionIT extends AbstractManagerListsIntegrationTest {

  @Test
  @DisplayName(
      "Should keep a manager's lists current when another manager invites, cancels and leaves")
  void shouldKeepAManagersListsCurrentWhenAnotherManagerInvitesCancelsAndLeaves() {
    var miasPage = openedBy(mia);
    var address = addressOfNobody();

    var invitationId = invite(noah, address);
    var invited = nextInvitation(miasPage);
    cancel(noah, invitationId);
    var canceled = nextInvitation(miasPage);
    stopManaging(noah);
    var left = nextManager(miasPage);

    assertWaiting(invited, invitationId);
    assertThat(invited.at("/node/recipientEmail").asString()).isEqualTo(address);
    assertThat(invited.at("/node/profileName").asString()).isEqualTo(alex.getName());
    assertThat(invited.at("/node/inviterDisplayName").asString())
        .isEqualTo(noah.account().getDisplayName());
    assertThat(invited.at("/node/addressedToReader").asBoolean()).isFalse();
    assertGone(canceled, invitationId);
    assertGone(left, noah.account().getId());
  }

  @Test
  @DisplayName("Should turn the invitation into a manager when the invited Account accepts it")
  void shouldTurnTheInvitationIntoAManagerWhenTheInvitedAccountAcceptsIt() {
    var kit = track(auth.createIdentity());
    var miasPage = openedBy(mia);
    var invitationId = invite(noah, kit.account().getEmail());
    assertWaiting(nextInvitation(miasPage), invitationId);

    accept(kit, invitationId);

    assertGone(nextInvitation(miasPage), invitationId);
    var manager = nextManager(miasPage);
    assertManager(manager, kit.account().getId(), "DIRECT");
    assertThat(manager.at("/node/displayName").asString())
        .isEqualTo(kit.account().getDisplayName());
    assertThat(manager.at("/node/reader").asBoolean()).isFalse();
  }

  @Test
  @DisplayName("Should take the invitation off the list when the invited Account declines it")
  void shouldTakeTheInvitationOffTheListWhenTheInvitedAccountDeclinesIt() {
    var kit = track(auth.createIdentity());
    var miasPage = openedBy(mia);
    var invitationId = invite(noah, kit.account().getEmail());
    assertWaiting(nextInvitation(miasPage), invitationId);

    decline(kit, invitationId);

    assertGone(nextInvitation(miasPage), invitationId);
  }

  @Test
  @DisplayName(
      "Should replace the waiting invitation when a manager invites the same address again")
  void shouldReplaceTheWaitingInvitationWhenAManagerInvitesTheSameAddressAgain() {
    var miasPage = openedBy(mia);
    var address = addressOfNobody();
    var replaced = invite(noah, address);
    assertWaiting(nextInvitation(miasPage), replaced);

    var replacement = invite(mia, address);

    assertGone(nextInvitation(miasPage), replaced);
    assertWaiting(nextInvitation(miasPage), replacement);
  }

  @Test
  @DisplayName(
      "Should withdraw the leaving manager's invitations when a manager with waiting invitations"
          + " leaves")
  void shouldWithdrawTheLeavingManagersInvitationsWhenAManagerWithWaitingInvitationsLeaves() {
    var miasPage = openedBy(mia);
    var invitationId = invite(noah, addressOfNobody());
    assertWaiting(nextInvitation(miasPage), invitationId);

    stopManaging(noah);

    assertGone(nextInvitation(miasPage), invitationId);
    assertGone(nextManager(miasPage), noah.account().getId());
  }

  @Test
  @DisplayName("Should place each edge where the queries list it when a change adds it")
  void shouldPlaceEachEdgeWhereTheQueriesListItWhenAChangeAddsIt() {
    var serverAdmin = track(auth.createAdminIdentity());
    var kit = track(auth.createIdentity());
    var ada = track(auth.createIdentity());
    cast.rename(mia, "Mia");
    cast.rename(noah, "noah");
    cast.rename(kit, "Kit");
    cast.rename(ada, "Åda");
    var miasPage = openedBy(mia);

    grantByServerAdmin(serverAdmin, kit);
    grantByServerAdmin(serverAdmin, ada);
    var addedManagers = List.of(nextManager(miasPage), nextManager(miasPage));
    invite(noah, addressOfNobody());
    invite(noah, addressOfNobody());
    var addedInvitations = List.of(nextInvitation(miasPage), nextInvitation(miasPage));

    var managers = edgesOf(mia, "profileManagers", "accountId");
    var invitations = edgesOf(mia, "pendingManagerInvitationsForProfile", "id");
    assertThat(managers).extracting(edge -> edge.path("orderKey").asString()).isSorted();
    assertThat(managers).hasSize(4);
    assertThat(invitations).extracting(edge -> edge.path("orderKey").asString()).isSorted();
    assertThat(placesOf(addedManagers, "accountId"))
        .doesNotHaveDuplicates()
        .isSubsetOf(placesOf(managers, "accountId"));
    assertThat(placesOf(addedInvitations, "id"))
        .containsExactlyElementsOf(placesOf(invitations.reversed(), "id"));
  }

  @Test
  @DisplayName("Should deliver nothing when a manager's departure rolls back")
  void shouldDeliverNothingWhenAManagersDepartureRollsBack() {
    var serverAdmin = track(auth.createAdminIdentity());
    var kit = track(auth.createIdentity());
    grantByServerAdmin(serverAdmin, kit);
    var noahsPage = openedBy(noah);

    // At commit, the database refuses to leave the Profile without a manager in its Household.
    var refused =
        http.execute(auth.freshAccountBearer(mia), relinquishment(alex.getId()))
            .at("/data/relinquishProfileManagement/userErrors/0/__typename")
            .asString();
    stopManaging(kit);

    assertThat(refused).isEqualTo("ProfileRequiresEligibleManagerError");
    assertGone(nextManager(noahsPage), kit.account().getId());
  }

  @Test
  @DisplayName("Should not deliver another Profile's changes when a page follows one Profile")
  void shouldNotDeliverAnotherProfilesChangesWhenAPageFollowsOneProfile() {
    var noahsOwnProfile = openedBy(noah, noah.profile());
    var alexsPage = openedBy(noah);

    var invitationId = invite(mia, addressOfNobody());
    assertWaiting(nextInvitation(alexsPage), invitationId);
    var ownInvitationId = invite(noah, noah.profile(), addressOfNobody());

    var change = nextChange(noahsOwnProfile, INVITATIONS);
    assertThat(change.path("profileId").asString()).isEqualTo(noah.profile().getId().toString());
    assertWaiting(change.path("placement"), ownInvitationId);
  }

  @Test
  @DisplayName("Should follow the page's Profile when the session has another Profile selected")
  void shouldFollowThePagesProfileWhenTheSessionHasAnotherProfileSelected() {
    var noahsPage = openedWith(auth.profileBearer(noah), alex);

    var invitationId = invite(mia, addressOfNobody());

    assertWaiting(nextInvitation(noahsPage), invitationId);
  }

  private List<JsonNode> edgesOf(TestIdentity reader, String query, String idField) {
    return http.execute(
            auth.accountBearer(reader),
            """
            query { %s(profileId: "%s", first: 50) { edges { cursor orderKey node { %s } } } }
            """
                .formatted(query, alex.getId(), idField))
        .at("/data/%s/edges".formatted(query))
        .valueStream()
        .toList();
  }

  private static List<Place> placesOf(List<JsonNode> edges, String idField) {
    return edges.stream()
        .map(edge ->
            Place.builder()
                .itemId(edge.path("node").path(idField).asString())
                .cursor(edge.path("cursor").asString())
                .orderKey(edge.path("orderKey").asString())
                .build())
        .toList();
  }

  @Builder
  private record Place(String itemId, String cursor, String orderKey) {}
}
