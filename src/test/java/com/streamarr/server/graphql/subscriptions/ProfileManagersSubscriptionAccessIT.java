package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.jooq.generated.tables.ProfileManager.PROFILE_MANAGER;
import static com.streamarr.server.jooq.generated.tables.ProfileManagerInvitation.PROFILE_MANAGER_INVITATION;
import static com.streamarr.server.jooq.generated.tables.UserAccount.USER_ACCOUNT;
import static com.streamarr.server.support.AuditActorSetting.nameActorIn;
import static com.streamarr.server.support.GraphQlResults.firstErrorCode;
import static com.streamarr.server.support.PostgresLockTestSupport.awaitBlockedBackendPidRunning;
import static com.streamarr.server.support.PostgresLockTestSupport.backendPid;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.auth.ProfileManagerInvitation;
import com.streamarr.server.domain.auth.ProfileManagerInvitationStatus;
import com.streamarr.server.domain.auth.SystemActor;
import com.streamarr.server.domain.auth.WaitingInvitationChange;
import com.streamarr.server.domain.auth.WaitingInvitationChange.Readers;
import com.streamarr.server.repositories.auth.ProfileManagerInvitationRepository;
import com.streamarr.server.services.auth.ManagerInvitationExpirySweeper;
import com.streamarr.server.services.events.auth.ProfileManagerChangedEvent;
import com.streamarr.server.services.identity.ManagerListChangesService;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Who follows a Profile's managers and invitations, decided again before each change, and what no
 * change may tell them (ADR 0024).
 */
@Tag("IntegrationTest")
@DisplayName("Profile Managers Subscription Access Integration Tests")
class ProfileManagersSubscriptionAccessIT extends AbstractManagerListsIntegrationTest {

  @Autowired private DSLContext dsl;
  @Autowired private ManagerInvitationExpirySweeper sweeper;
  @Autowired private TransactionTemplate transactions;
  @Autowired private ManagerListChangesService managerListChanges;
  @Autowired private ProfileManagerInvitationRepository invitations;
  @Autowired private DataSource dataSource;

  @Test
  @DisplayName(
      "Should deliver nothing more, their own removal included, until they manage the Profile"
          + " again when a manager leaves")
  void shouldDeliverNothingMoreUntilTheyManageTheProfileAgainWhenAManagerLeaves() {
    var serverAdmin = track(auth.createAdminIdentity());
    var waiting = invite(mia, addressOfNobody());
    var noahsPage = openedBy(noah);

    stopManaging(noah);
    assertNothingFor(noah, waiting);
    grantByServerAdmin(serverAdmin, noah);
    var seen = invite(mia, addressOfNobody());

    var again = nextManager(noahsPage);
    assertManager(again, noah.account().getId(), "DIRECT");
    assertThat(again.at("/node/reader").asBoolean()).isTrue();
    assertWaiting(nextInvitation(noahsPage), seen);
  }

  @Test
  @DisplayName("Should deliver nothing while the Account is disabled when a manager is disabled")
  void shouldDeliverNothingWhileTheAccountIsDisabledWhenAManagerIsDisabled() {
    var waiting = invite(mia, addressOfNobody());
    var noahsPage = openedBy(noah);

    cast.enable(noah, false);
    assertNothingFor(noah, waiting);
    cast.enable(noah, true);
    var seen = invite(mia, addressOfNobody());

    assertWaiting(nextInvitation(noahsPage), seen);
  }

  // Asked directly, not through the open page: the page decides on a thread of its own, perhaps
  // only
  // once the reader may read the lists again.
  private void assertNothingFor(TestIdentity reader, String waitingInvitationId) {
    var identity = auth.identityOf(reader);
    var invitationId = UUID.fromString(waitingInvitationId);

    assertThat(managerListChanges.managerChange(identity, changeOf(mia))).isEmpty();
    assertThat(managerListChanges.invitationChange(identity, sent(invitationId))).isEmpty();
  }

  private ProfileManagerChangedEvent changeOf(TestIdentity manager) {
    return new ProfileManagerChangedEvent(alex.getId(), manager.account().getId());
  }

  private WaitingInvitationChange sent(UUID invitationId) {
    return new WaitingInvitationChange(
        alex.getId(), invitationId, Readers.MANAGERS_AND_SERVER_ADMINS);
  }

  @Test
  @DisplayName("Should have nothing for the reader when their own Account was deleted")
  void shouldHaveNothingForTheReaderWhenTheirOwnAccountWasDeleted() {
    var kit = auth.createHouseholdMemberIdentity(noah);
    cast.grant(kit, alex);
    var invitationId = UUID.fromString(invite(mia, addressOfNobody()));

    deleteAccount(track(auth.createAdminIdentity()), kit);

    var kitAsReader = auth.identityOf(kit);
    assertThat(managerListChanges.managerChange(kitAsReader, changeOf(kit))).isEmpty();
    assertThat(managerListChanges.invitationChange(kitAsReader, sent(invitationId))).isEmpty();
  }

  @Test
  @DisplayName(
      "Should still show the managers the invitation when its own change arrives after the invited"
          + " Account was deleted")
  void shouldStillShowTheManagersTheInvitationWhenItsChangeArrivesAfterItsAccountWasDeleted() {
    var serverAdmin = track(auth.createAdminIdentity());
    var kit = auth.createHouseholdMemberIdentity(track(auth.createIdentity()));
    var invitationId = UUID.fromString(invite(noah, kit.account().getEmail()));

    deleteAccount(serverAdmin, kit);

    assertThat(listed(mia, invitationId)).isTrue();
    assertThat(listed(serverAdmin, invitationId)).isFalse();
  }

  /** Whether the reader's list holds the invitation when the change that sent it is delivered. */
  private boolean listed(TestIdentity reader, UUID invitationId) {
    return managerListChanges
        .invitationChange(auth.identityOf(reader), sent(invitationId))
        .orElseThrow()
        .row()
        .isPresent();
  }

  @Test
  @DisplayName(
      "Should deliver the inviter's name from the time of the decision when the reader loses the"
          + " list and the inviter is renamed meanwhile")
  void shouldDeliverTheInvitersNameAtTheDecisionWhenTheReaderLosesTheListMeanwhile()
      throws Exception {
    var change = sent(UUID.fromString(invite(mia, addressOfNobody())));
    var reader = auth.identityOf(noah);

    try (var executor = Executors.newVirtualThreadPerTaskExecutor();
        var observer = dataSource.getConnection();
        var writer = dataSource.getConnection()) {
      writer.setAutoCommit(false);
      var writes = DSL.using(writer, SQLDialect.POSTGRES);
      writes.execute("LOCK TABLE profile_manager_invitation IN ACCESS EXCLUSIVE MODE");
      var delivered = executor.submit(() -> managerListChanges.invitationChange(reader, change));
      awaitBlockedBackendPidRunning(
          observer, backendPid(writer), "%from%profile_manager_invitation%");

      nameActorIn(writer, SystemActor.ID.toString());
      writes
          .deleteFrom(PROFILE_MANAGER)
          .where(PROFILE_MANAGER.ACCOUNT_ID.eq(noah.account().getId()))
          .execute();
      writes
          .update(USER_ACCOUNT)
          .set(USER_ACCOUNT.DISPLAY_NAME, "Renamed")
          .where(USER_ACCOUNT.ID.eq(mia.account().getId()))
          .execute();
      writer.commit();

      var listed = delivered.get(10, TimeUnit.SECONDS).orElseThrow().row().orElseThrow().item();
      assertThat(listed.names().inviterDisplayName()).isEqualTo(mia.account().getDisplayName());
    }

    assertThat(managerListChanges.invitationChange(reader, change)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should not tell a manager that the invited Account was deleted when they stopped being a"
          + " ServerAdmin")
  void shouldNotTellAManagerThatTheInvitedAccountWasDeletedWhenTheyStoppedBeingAServerAdmin() {
    var serverAdmin = track(auth.createAdminIdentity());
    var formerServerAdmin = track(auth.createAdminIdentity());
    cast.grant(formerServerAdmin, alex);
    var kit = auth.createHouseholdMemberIdentity(noah);
    invite(noah, kit.account().getEmail());
    var openPage = openedBy(formerServerAdmin);

    revokeServerAdmin(serverAdmin, formerServerAdmin);
    deleteAccount(serverAdmin, kit);
    var next = invite(noah, addressOfNobody());

    assertWaiting(nextInvitation(openPage), next);
  }

  private void revokeServerAdmin(TestIdentity serverAdmin, TestIdentity former) {
    done(
        serverAdmin,
        "revokeServerAdmin",
        """
        mutation { revokeServerAdmin(input: {accountId: "%s", reason: "rotation"}) {
          account { id } userErrors { __typename } } }
        """
            .formatted(former.account().getId()));
  }

  /** Who the address that a manager invites belongs to. */
  enum Address {
    OF_NOBODY,
    OF_AN_ACCOUNT,
    OF_A_DISABLED_ACCOUNT,
    OF_A_MANAGER
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Address.class)
  @DisplayName(
      "Should deliver the same changes to the managers when the invited address is anyone's or"
          + " nobody's")
  void shouldDeliverTheSameChangesToTheManagersWhenTheAddressIsAnyonesOrNobodys(Address whose) {
    var miasPage = openedBy(mia);
    var address = address(whose);

    var first = invite(noah, address);
    assertWaiting(nextInvitation(miasPage), first);
    var second = invite(noah, address);
    assertGone(nextInvitation(miasPage), first);
    var waiting = nextInvitation(miasPage);
    cancel(noah, second);
    var canceled = nextInvitation(miasPage);

    assertWaiting(waiting, second);
    assertThat(waiting.at("/node/recipientEmail").asString()).isEqualTo(address);
    assertThat(waiting.at("/node/addressedToReader").asBoolean()).isFalse();
    assertGone(canceled, second);
  }

  private String address(Address whose) {
    return switch (whose) {
      case OF_NOBODY -> addressOfNobody();
      case OF_AN_ACCOUNT -> track(auth.createIdentity()).account().getEmail();
      case OF_A_DISABLED_ACCOUNT -> {
        var disabled = track(auth.createIdentity());
        cast.enable(disabled, false);
        yield disabled.account().getEmail();
      }
      case OF_A_MANAGER -> {
        var manager = track(auth.createIdentity());
        cast.grant(manager, alex);
        yield manager.account().getEmail();
      }
    };
  }

  @Test
  @DisplayName(
      "Should tell only ServerAdmins that the invitation no longer waits when the invited Account"
          + " is deleted")
  void shouldTellOnlyServerAdminsThatTheInvitationNoLongerWaitsWhenTheInvitedAccountIsDeleted() {
    var serverAdmin = track(auth.createAdminIdentity());
    var kit = auth.createHouseholdMemberIdentity(track(auth.createIdentity()));
    var invitationId = invite(noah, kit.account().getEmail());
    var miasPage = openedBy(mia);
    var adminsPage = openedBy(serverAdmin);

    deleteAccount(serverAdmin, kit);
    var next = invite(noah, addressOfNobody());

    assertWaiting(nextInvitation(miasPage), next);
    assertGone(nextInvitation(adminsPage), invitationId);
    assertWaiting(nextInvitation(adminsPage), next);
  }

  @Test
  @DisplayName(
      "Should show the managers the new manager but not the invitation's end when a ServerAdmin"
          + " grants management to the invited Account")
  void shouldShowTheManagersTheNewManagerButNotTheInvitationsEndWhenAServerAdminGrantsManagement() {
    var serverAdmin = track(auth.createAdminIdentity());
    var kit = track(auth.createIdentity());
    var invitationId = invite(noah, kit.account().getEmail());
    var miasPage = openedBy(mia);
    var adminsPage = openedBy(serverAdmin);

    grantByServerAdmin(serverAdmin, kit);
    var next = invite(noah, addressOfNobody());

    assertManager(nextManager(miasPage), kit.account().getId(), "DIRECT");
    assertWaiting(nextInvitation(miasPage), next);
    assertGone(nextInvitation(adminsPage), invitationId);
  }

  @Test
  @DisplayName("Should tell nobody when the server stores that an invitation expired")
  void shouldTellNobodyWhenTheServerStoresThatAnInvitationExpired() {
    var serverAdmin = track(auth.createAdminIdentity());
    var lapsing = invite(noah, addressOfNobody());
    var pages = List.of(openedBy(mia), openedBy(serverAdmin));

    transactions.executeWithoutResult(_ ->
        dsl.update(PROFILE_MANAGER_INVITATION)
            .set(
                PROFILE_MANAGER_INVITATION.EXPIRES_AT,
                OffsetDateTime.now(ZoneOffset.UTC).minusHours(1))
            .where(PROFILE_MANAGER_INVITATION.ID.eq(UUID.fromString(lapsing)))
            .execute());
    sweeper.sweep();
    var next = invite(noah, addressOfNobody());

    assertThat(invitations.findById(UUID.fromString(lapsing)))
        .get()
        .extracting(ProfileManagerInvitation::getStatus)
        .isEqualTo(ProfileManagerInvitationStatus.EXPIRED);
    assertThat(pages).hasSize(2).allSatisfy(page -> assertWaiting(nextInvitation(page), next));
  }

  /** Someone who may not read who manages the Profile. */
  enum Outsider {
    A_STRANGER,
    A_HOUSEHOLD_ADMIN_WHO_ONLY_SUPERVISES,
    A_LINKED_TV,
    A_DISABLED_MANAGER
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Outsider.class)
  @DisplayName("Should refuse both fields with FORBIDDEN when the caller may not read the lists")
  void shouldRefuseBothFieldsWithForbiddenWhenTheCallerMayNotReadTheLists(Outsider who) {
    var refused = refusals(connectedAs(who), profileIdFor(who));

    assertThat(refused).hasSize(2).allSatisfy(ProfileManagersSubscriptionAccessIT::assertForbidden);
  }

  private final List<UUID> supervisedProfileIds = new ArrayList<>();

  private GraphQlTransportWsTestClient connectedAs(Outsider who) {
    return switch (who) {
      case A_STRANGER -> connect(auth.accountBearer(track(auth.createIdentity())));
      case A_LINKED_TV -> connect(auth.deviceBoundProfileBearer(noah));
      case A_HOUSEHOLD_ADMIN_WHO_ONLY_SUPERVISES -> {
        var supervised = cast.supervisedMemberOf(mia);
        supervisedProfileIds.add(supervised.profile().getId());
        yield connect(auth.accountBearer(cast.secondAdminOf(mia)));
      }
      case A_DISABLED_MANAGER -> {
        var socket = connect(auth.accountBearer(noah));
        cast.enable(noah, false);
        yield socket;
      }
    };
  }

  private UUID profileIdFor(Outsider who) {
    return who == Outsider.A_HOUSEHOLD_ADMIN_WHO_ONLY_SUPERVISES
        ? supervisedProfileIds.getFirst()
        : alex.getId();
  }

  @ParameterizedTest(name = "a ServerAdmin: {0}")
  @ValueSource(booleans = {true, false})
  @DisplayName("Should give the same refusal when the Profile does not exist or may not be read")
  void shouldGiveTheSameRefusalWhenTheProfileDoesNotExistOrMayNotBeRead(boolean serverAdmin) {
    var caller = track(serverAdmin ? auth.createAdminIdentity() : auth.createIdentity());
    var stranger = track(auth.createIdentity());

    var missing = refusals(connect(auth.accountBearer(caller)), UUID.randomUUID());
    var unreadable = refusals(connect(auth.accountBearer(stranger)), alex.getId());

    assertThat(missing).hasSize(2).allSatisfy(ProfileManagersSubscriptionAccessIT::assertForbidden);
    assertThat(messagesOf(missing)).isEqualTo(messagesOf(unreadable));
  }

  @Test
  @DisplayName("Should follow any Profile when the caller is a ServerAdmin")
  void shouldFollowAnyProfileWhenTheCallerIsAServerAdmin() {
    var adminsPage = openedBy(track(auth.createAdminIdentity()));

    var invitationId = invite(noah, addressOfNobody());
    assertWaiting(nextInvitation(adminsPage), invitationId);
    stopManaging(noah);

    assertGone(nextInvitation(adminsPage), invitationId);
    assertGone(nextManager(adminsPage), noah.account().getId());
  }

  private static List<JsonNode> refusals(GraphQlTransportWsTestClient socket, UUID profileId) {
    socket.subscribe(MANAGERS, managerChangesOf(profileId));
    var managers = socket.nextMessageFor(MANAGERS);
    socket.subscribe(INVITATIONS, invitationChangesOf(profileId));
    return List.of(managers, socket.nextMessageFor(INVITATIONS));
  }

  private static void assertForbidden(JsonNode message) {
    assertThat(firstErrorCode(message.path("payload"))).as("%s", message).isEqualTo("FORBIDDEN");
  }

  private static List<String> messagesOf(List<JsonNode> refusals) {
    return refusals.stream()
        .map(refusal -> refusal.at("/payload/errors/0/message").asString())
        .toList();
  }
}
