package com.streamarr.server.graphql.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.repositories.auth.AccountInvitationRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.auth.AccountInvitationService;
import com.streamarr.server.services.identity.CredentialIssuanceService;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.GraphQlHttpTestClient;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import com.streamarr.server.support.ProfileCastSupport;
import com.streamarr.server.support.ProfileConnections;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;

/**
 * Two people, Mia and Noah, manage the Profile Alex, which belongs to Mia's Household. A test opens
 * a reader's page of a Profile's managers and invitations, and changes them as the server's clients
 * do.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
abstract class AbstractManagerListsIntegrationTest extends AbstractIntegrationTest {

  static final String MANAGERS = "profileManagerChanged";
  static final String INVITATIONS = "managerInvitationChanged";
  static final String REMOVED = "RemovedFromList";
  private static final String MANAGER_CHANGES =
      """
      subscription { profileManagerChanged(profileId: "%s") {
        profileId
        placement {
          __typename
          ... on ProfileManagerEdge { cursor orderKey node { accountId displayName source reader } }
          ... on RemovedFromList { nodeId } } } }
      """;
  private static final String INVITATION_CHANGES =
      """
      subscription { managerInvitationChanged(profileId: "%s") {
        profileId
        placement {
          __typename
          ... on ManagerInvitationEdge { cursor orderKey node {
            id profileName inviterDisplayName recipientEmail status addressedToReader } }
          ... on RemovedFromList { nodeId } } } }
      """;

  @LocalServerPort int port;

  @Autowired AuthTestSupport auth;
  @Autowired ProfileCastSupport cast;
  @Autowired UserAccountRepository accounts;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private CredentialIssuanceService credentialIssuance;
  @Autowired private AccountInvitationService accountInvitations;
  @Autowired private AccountInvitationRepository accountInvitationRepository;

  private final List<TestIdentity> identities = new ArrayList<>();
  private final List<GraphQlTransportWsTestClient> sockets = new ArrayList<>();
  private ActiveSubscriptions activeSubscriptions;
  GraphQlHttpTestClient http;
  TestIdentity mia;
  TestIdentity noah;
  Profile alex;

  @BeforeEach
  void arrangeTwoManagers() {
    activeSubscriptions = new ActiveSubscriptions(meterRegistry);
    http = new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)));
    mia = track(auth.createIdentity());
    noah = track(auth.createIdentity());
    alex = cast.profileManagedBy(mia, ProfileFixture.defaultProfileBuilder().name("Alex"));
    cast.grant(noah, alex);
  }

  @AfterEach
  void releaseResources() {
    sockets.forEach(GraphQlTransportWsTestClient::close);
    http.close();
    activeSubscriptions.awaitNoneActive();
    identities.reversed().forEach(auth::deleteIdentity);
  }

  final TestIdentity track(TestIdentity identity) {
    identities.add(identity);
    return identity;
  }

  /** The reader's open page of Alex: one socket that follows both of the Profile's lists. */
  final GraphQlTransportWsTestClient openedBy(TestIdentity reader) {
    return openedBy(reader, alex);
  }

  final GraphQlTransportWsTestClient openedBy(TestIdentity reader, Profile profile) {
    return openedWith(auth.accountBearer(reader), profile);
  }

  final GraphQlTransportWsTestClient openedWith(String bearer, Profile profile) {
    var socket = connect(bearer);
    follow(socket, MANAGERS, managerChangesOf(profile.getId()));
    follow(socket, INVITATIONS, invitationChangesOf(profile.getId()));
    return socket;
  }

  final GraphQlTransportWsTestClient connect(String bearer) {
    var socket = GraphQlTransportWsTestClient.connectWithBearer(port, bearer);
    sockets.add(socket);
    return socket;
  }

  static String managerChangesOf(UUID profileId) {
    return MANAGER_CHANGES.formatted(profileId);
  }

  static String invitationChangesOf(UUID profileId) {
    return INVITATION_CHANGES.formatted(profileId);
  }

  private void follow(GraphQlTransportWsTestClient socket, String field, String document) {
    var before = activeSubscriptions.count(field);
    socket.subscribe(field, document);
    activeSubscriptions.awaitCount(field, (int) before + 1);
  }

  static JsonNode nextManager(GraphQlTransportWsTestClient page) {
    return nextChange(page, MANAGERS).path("placement");
  }

  static JsonNode nextInvitation(GraphQlTransportWsTestClient page) {
    return nextChange(page, INVITATIONS).path("placement");
  }

  static JsonNode nextChange(GraphQlTransportWsTestClient page, String field) {
    var message = page.nextMessageFor(field);
    assertThat(message.path("type").asString()).as("%s", message).isEqualTo("next");
    assertThat(message.path("payload").has("errors")).as("%s", message).isFalse();
    return message.path("payload").path("data").path(field);
  }

  static void assertGone(JsonNode placement, Object nodeId) {
    assertThat(placement.path("__typename").asString()).as("%s", placement).isEqualTo(REMOVED);
    assertThat(placement.path("nodeId").asString()).isEqualTo(nodeId.toString());
  }

  static void assertManager(JsonNode placement, UUID accountId, String source) {
    assertThat(placement.path("__typename").asString())
        .as("%s", placement)
        .isEqualTo("ProfileManagerEdge");
    assertThat(placement.at("/node/accountId").asString()).isEqualTo(accountId.toString());
    assertThat(placement.at("/node/source").asString()).isEqualTo(source);
  }

  static void assertWaiting(JsonNode placement, String invitationId) {
    assertThat(placement.path("__typename").asString())
        .as("%s", placement)
        .isEqualTo("ManagerInvitationEdge");
    assertThat(placement.at("/node/id").asString()).isEqualTo(invitationId);
    assertThat(placement.at("/node/status").asString()).isEqualTo("PENDING");
  }

  static String addressOfNobody() {
    return "nobody-%s@example.com".formatted(UUID.randomUUID());
  }

  /** The inviter invites whoever has the address to manage Alex. Answers the invitation's id. */
  final String invite(TestIdentity inviter, String address) {
    return invite(inviter, alex, address);
  }

  final String invite(TestIdentity inviter, Profile profile, String address) {
    return done(
            inviter,
            "inviteProfileManager",
            """
            mutation { inviteProfileManager(input: {profileId: "%s", recipientEmail: "%s"}) {
              issued { invitation { id } } userErrors { __typename } } }
            """
                .formatted(profile.getId(), address))
        .at("/issued/invitation/id")
        .asString();
  }

  final void cancel(TestIdentity inviter, String invitationId) {
    decide(inviter, "cancelManagerInvitation", invitationId);
  }

  final void accept(TestIdentity invited, String invitationId) {
    decide(invited, "acceptManagerInvitation", invitationId);
  }

  final void decline(TestIdentity invited, String invitationId) {
    decide(invited, "declineManagerInvitation", invitationId);
  }

  private void decide(TestIdentity caller, String mutation, String invitationId) {
    done(
        caller,
        mutation,
        """
        mutation { %s(input: {invitationId: "%s"}) {
          invitation { id } userErrors { __typename } } }
        """
            .formatted(mutation, invitationId));
  }

  final void stopManaging(TestIdentity manager) {
    done(manager, "relinquishProfileManagement", relinquishment(alex.getId()));
  }

  static String relinquishment(UUID profileId) {
    return """
    mutation { relinquishProfileManagement(input: {profileId: "%s"}) {
      profileId userErrors { __typename } } }
    """
        .formatted(profileId);
  }

  /** The ServerAdmin gives the Account management of Alex. */
  final void grantByServerAdmin(TestIdentity serverAdmin, TestIdentity manager) {
    done(
        serverAdmin,
        "administrativelyGrantProfileManager",
        """
        mutation { administrativelyGrantProfileManager(input: {profileId: "%s", accountId: "%s",
          reason: "support"}) { profileId userErrors { __typename } } }
        """
            .formatted(alex.getId(), manager.account().getId()));
  }

  /** The ServerAdmin deletes the Account and its Personal Profile. */
  final void deleteAccount(TestIdentity serverAdmin, TestIdentity doomed) {
    done(
        serverAdmin,
        "administrativelyDeleteAccount",
        """
        mutation { administrativelyDeleteAccount(input: {accountId: "%s",
          profileCleanup: ERASE_PROFILE, reason: "retired"}) {
          accountId userErrors { __typename } } }
        """
            .formatted(doomed.account().getId()));
  }

  /** The ServerAdmin deletes the Account, and the new manager manages its Personal Profile. */
  final void deleteAccountKeepingProfile(
      TestIdentity serverAdmin, TestIdentity doomed, TestIdentity newManager) {
    done(
        serverAdmin,
        "administrativelyDeleteAccount",
        """
        mutation { administrativelyDeleteAccount(input: {accountId: "%s",
          profileCleanup: PRESERVE_PROFILE, replacementManagerAccountId: "%s",
          reason: "retired"}) { accountId userErrors { __typename } } }
        """
            .formatted(doomed.account().getId(), newManager.account().getId()));
  }

  /** The ServerAdmin moves Alex to the Household of the Account, which then manages it. */
  final void transferProfile(TestIdentity serverAdmin, TestIdentity destination) {
    done(
        serverAdmin,
        "transferProfile",
        """
        mutation { transferProfile(input: {profileId: "%s", destinationHouseholdId: "%s",
          profileManagerAccountId: "%s", reason: "moved out"}) {
          profile { id } userErrors { __typename } } }
        """
            .formatted(
                alex.getId(), destination.household().getId(), destination.account().getId()));
  }

  final void setContentCeiling(TestIdentity serverAdmin, UUID profileId, int age) {
    done(
        serverAdmin,
        "setProfileMaximumAllowedRatingAge",
        """
        mutation { setProfileMaximumAllowedRatingAge(input: {profileId: "%s",
          maximumAllowedRatingAge: %d}) { profile { id } userErrors { __typename } } }
        """
            .formatted(profileId, age));
  }

  /** What connects a Profile to the new Account of whoever has the address. */
  final ProfileConnections connectionsTo(String address) {
    return ProfileConnections.builder()
        .credentialIssuance(credentialIssuance)
        .accountInvitations(accountInvitations)
        .invitations(accountInvitationRepository)
        .accounts(accounts)
        .auth(auth)
        .recipientEmail(address)
        .build();
  }

  /** Runs the mutation, just reauthenticated, and answers its payload, which refuses nothing. */
  final JsonNode done(TestIdentity caller, String mutation, String document) {
    var answer = http.execute(auth.freshAccountBearer(caller), document);
    var payload = answer.path("data").path(mutation);
    assertThat(payload.path("userErrors").isArray()).as("%s in %s", mutation, answer).isTrue();
    assertThat(payload.path("userErrors").isEmpty()).as("%s in %s", mutation, answer).isTrue();
    return payload;
  }
}
