package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.support.PostgresLockTestSupport.awaitWaitersBehind;
import static com.streamarr.server.support.PostgresLockTestSupport.lockRow;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileManagerInvitationStatus;
import com.streamarr.server.repositories.auth.ProfileManagerInvitationRepository;
import com.streamarr.server.services.audit.SystemWork;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import com.streamarr.server.support.ProfileConnections;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * A manager invitation whose time runs out while a write waits for a row expired: that write
 * neither ends it nor says that it did.
 */
@Tag("IntegrationTest")
@DisplayName("Manager Invitation Expiry During Wait Integration Tests")
class ManagerInvitationExpiryDuringWaitIT extends AbstractManagerListsIntegrationTest {

  @Autowired private ProfileManagerInvitationRepository invitations;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbcTemplate;

  private TestIdentity serverAdmin;
  private TestIdentity kit;
  private ProfileConnections connection;
  private ProfileConnections anotherConnection;

  /** Kit lives in Mia's Household, and Noah manages Kit's Profile too. */
  @BeforeEach
  void arrangeServerAdminAndKit() {
    connection = connectionsTo(addressOfNobody());
    anotherConnection = connectionsTo(addressOfNobody());
    serverAdmin = track(auth.createAdminIdentity());
    kit = auth.createHouseholdMemberIdentity(mia);
    cast.grant(noah, kit.profile());
  }

  @AfterEach
  void deleteConnections() {
    connection.deleteConnected();
    anotherConnection.deleteConnected();
  }

  /** What waits for a row and then ends an invitation that waits to a Profile's managers. */
  enum Write {
    GRANT_TO_THE_INVITED_ACCOUNT,
    TRANSFER_OF_THE_PROFILE,
    TRANSFER_OF_THE_ACCOUNT_WITH_ITS_PROFILE,
    DELETION_OF_THE_ACCOUNT_WITH_ITS_PROFILE,
    DELETION_OF_THE_ACCOUNT_WITHOUT_ITS_PROFILE,
    DELETION_OF_THE_INVITED_ACCOUNT,
    DELETION_OF_THE_INVITING_ACCOUNT,
    DISABLING_OF_THE_INVITING_ACCOUNT,
    RESTRICTION_OF_THE_INVITING_ACCOUNT,
    CONNECTION_OF_AN_ACCOUNT_TO_THE_PROFILE
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Write.class)
  @DisplayName("Should store that an invitation expired when its time runs out while a write waits")
  void shouldStoreThatAnInvitationExpiredWhenItsTimeRunsOutWhileAWriteWaits(Write write)
      throws Exception {
    var ending = endingBy(write);

    runOutWhileWaiting(ending);

    assertExpired(ending.invitationId());
  }

  @Test
  @DisplayName(
      "Should store that another invitation to the Account expired when its time runs out while the"
          + " Account's new grant waits")
  void shouldStoreThatAnotherInvitationToTheAccountExpiredWhenItsTimeRunsOutWhileItsGrantWaits()
      throws Exception {
    var toItsFormerAddress = UUID.fromString(invite(noah, kit.account().getEmail()));
    var accepted = invite(noah, changedAddressOf(kit));

    // The permission check reads Kit's Account too, so Kit's row is held only once that is over and
    // the acceptance waits for the Profile.
    try (var executor = SystemWork.newExecutorRunningAsSystemActor("accept-");
        var heldProfile = lockRow(profile(alex))) {
      var accepting = executor.submit(() -> accept(kit, accepted));
      awaitWaitersBehind(jdbcTemplate, heldProfile.backendPid(), 1);
      try (var heldAccount = lockRow(row("user_account", kit.account().getId()))) {
        heldProfile.release();
        awaitWaitersBehind(jdbcTemplate, heldAccount.backendPid(), 1);
        runOut(toItsFormerAddress);
      }

      accepting.get(10, TimeUnit.SECONDS);
    }

    assertExpired(toItsFormerAddress);
  }

  @Test
  @DisplayName(
      "Should store that a replaced invitation expired when its time runs out while the newer one"
          + " waits for a new Account")
  void shouldStoreThatAReplacedInvitationExpiredWhenItsTimeRunsOutWhileTheNewerOneWaits()
      throws Exception {
    var address = addressOfNobody();
    var replaced = UUID.fromString(invite(noah, address));

    // The address gets its Account once the invite has locked the Profiles that it could see, and
    // before it looks for the Account that may accept.
    try (var executor = SystemWork.newExecutorRunningAsSystemActor("invite-");
        var heldProfile = lockRow(profile(alex))) {
      var inviting = executor.submit(() -> invite(noah, address));
      awaitWaitersBehind(jdbcTemplate, heldProfile.backendPid(), 1);
      try (var heldInviter = lockRow(row("user_account", noah.account().getId()))) {
        heldProfile.release();
        awaitWaitersBehind(jdbcTemplate, heldInviter.backendPid(), 1);
        var newcomer = track(auth.createIdentityWithEmail(address));
        try (var heldNewcomer = lockRow(profile(newcomer.profile()))) {
          heldInviter.release();
          awaitWaitersBehind(jdbcTemplate, heldNewcomer.backendPid(), 1);
          runOut(replaced);
        }
      }

      inviting.get(10, TimeUnit.SECONDS);
    }

    assertExpired(replaced);
  }

  @Test
  @DisplayName(
      "Should tell nobody that an invitation left the list when its time runs out while a write"
          + " waits")
  void shouldTellNobodyThatAnInvitationLeftTheListWhenItsTimeRunsOutWhileAWriteWaits()
      throws Exception {
    var ending = endingBy(Write.TRANSFER_OF_THE_PROFILE);
    var pages = List.of(openedBy(mia), openedBy(serverAdmin));

    runOutWhileWaiting(ending);
    var next = invite(noah, addressOfNobody());

    assertExpired(ending.invitationId());
    assertThat(pages).hasSize(2).allSatisfy(page -> assertWaiting(nextInvitation(page), next));
  }

  private Ending endingBy(Write write) {
    return switch (write) {
      case GRANT_TO_THE_INVITED_ACCOUNT ->
          ending(
              profile(alex),
              invite(noah, kit.account().getEmail()),
              () -> grantByServerAdmin(serverAdmin, kit));
      case TRANSFER_OF_THE_PROFILE -> {
        var destination = track(auth.createIdentity());
        yield ending(
            profile(alex),
            invite(noah, addressOfNobody()),
            () -> transferProfile(serverAdmin, destination));
      }
      case TRANSFER_OF_THE_ACCOUNT_WITH_ITS_PROFILE ->
          ending(
              profile(kit.profile()),
              invite(noah, kit.profile(), addressOfNobody()),
              () -> transferAccount(kit, noah));
      case DELETION_OF_THE_ACCOUNT_WITH_ITS_PROFILE ->
          ending(
              profile(kit.profile()),
              invite(noah, kit.profile(), addressOfNobody()),
              () -> deleteAccount(serverAdmin, kit));
      case DELETION_OF_THE_ACCOUNT_WITHOUT_ITS_PROFILE ->
          ending(
              profile(kit.profile()),
              invite(noah, kit.profile(), mia.account().getEmail()),
              () -> deleteAccountKeepingProfile(serverAdmin, kit, mia));
      case DELETION_OF_THE_INVITED_ACCOUNT ->
          ending(
              profile(kit.profile()),
              invite(noah, kit.account().getEmail()),
              () -> deleteAccount(serverAdmin, kit));
      case DELETION_OF_THE_INVITING_ACCOUNT -> {
        cast.grant(kit, alex);
        yield ending(
            profile(kit.profile()),
            invite(kit, addressOfNobody()),
            () -> deleteAccount(serverAdmin, kit));
      }
      case DISABLING_OF_THE_INVITING_ACCOUNT -> {
        var inviter = track(auth.createAdminIdentity());
        cast.grant(inviter, alex);
        yield ending(
            row("account_invitation", anotherConnection.invite(alex, inviter).getId()),
            invite(inviter, addressOfNobody()),
            () -> disableAccount(inviter));
      }
      case RESTRICTION_OF_THE_INVITING_ACCOUNT -> {
        cast.grant(mia, kit.profile());
        var received = UUID.fromString(invite(noah, kit.account().getEmail()));
        yield ending(
            row("profile_manager_invitation", received),
            invite(kit, kit.profile(), addressOfNobody()),
            () -> setContentCeiling(serverAdmin, kit.profile().getId(), 12));
      }
      case CONNECTION_OF_AN_ACCOUNT_TO_THE_PROFILE ->
          ending(
              row("account_invitation", anotherConnection.invite(alex, serverAdmin).getId()),
              invite(noah, addressOfNobody()),
              () -> connection.connect(alex, serverAdmin));
    };
  }

  private static Ending ending(RowLockTarget waitedFor, String invitationId, Runnable write) {
    return new Ending(waitedFor, UUID.fromString(invitationId), write);
  }

  private RowLockTarget profile(Profile profile) {
    return row("profile", profile.getId());
  }

  private RowLockTarget row(String table, UUID id) {
    return RowLockTarget.builder().dataSource(dataSource).table(table).rowId(id).build();
  }

  private void disableAccount(TestIdentity disabled) {
    done(
        serverAdmin,
        "disableAccount",
        """
        mutation { disableAccount(input: {accountId: "%s"}) { userErrors { __typename } } }
        """
            .formatted(disabled.account().getId()));
  }

  private void transferAccount(TestIdentity moving, TestIdentity destination) {
    done(
        serverAdmin,
        "transferAccount",
        """
        mutation { transferAccount(input: {accountId: "%s", destinationHouseholdId: "%s",
          reason: "moved"}) { account { id } userErrors { __typename } } }
        """
            .formatted(moving.account().getId(), destination.household().getId()));
  }

  /**
   * Holds the row, lets the invitation's time run out once the write waits for that row, then lets
   * the write finish.
   */
  private void runOutWhileWaiting(Ending ending) throws Exception {
    try (var executor = SystemWork.newExecutorRunningAsSystemActor("write-");
        var held = lockRow(ending.waitedFor())) {
      var writing = executor.submit(ending.write());
      awaitWaitersBehind(jdbcTemplate, held.backendPid(), 1);
      runOut(ending.invitationId());

      held.release();
      writing.get(10, TimeUnit.SECONDS);
    }
  }

  private void runOut(UUID invitationId) {
    var invitation = invitations.findById(invitationId).orElseThrow();
    invitation.setExpiresAt(Instant.now());
    invitations.saveAndFlush(invitation);
  }

  private void assertExpired(UUID invitationId) {
    assertThat(invitations.findById(invitationId))
        .get()
        .satisfies(invitation -> {
          assertThat(invitation.getStatus()).isEqualTo(ProfileManagerInvitationStatus.EXPIRED);
          assertThat(invitation.getRecipientInvalidatedAt()).isNull();
        });
  }

  private String changedAddressOf(TestIdentity identity) {
    var account = accounts.findById(identity.account().getId()).orElseThrow();
    account.setEmail(addressOfNobody());
    return accounts.saveAndFlush(account).getEmail();
  }

  /** The row that the write waits for, and the invitation that the write ends. */
  private record Ending(RowLockTarget waitedFor, UUID invitationId, Runnable write) {}
}
