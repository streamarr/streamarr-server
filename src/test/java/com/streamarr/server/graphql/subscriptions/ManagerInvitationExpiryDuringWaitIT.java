package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.support.PostgresLockTestSupport.awaitWaitersBehind;
import static com.streamarr.server.support.PostgresLockTestSupport.lockRow;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileManagerInvitationStatus;
import com.streamarr.server.repositories.auth.ProfileManagerInvitationRepository;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * A manager invitation whose time runs out while a write waits for the Profile expired: that write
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

  /** Kit lives in Mia's Household, and Noah manages Kit's Profile too. */
  @BeforeEach
  void arrangeServerAdminAndKit() {
    serverAdmin = track(auth.createAdminIdentity());
    kit = auth.createHouseholdMemberIdentity(mia);
    cast.grant(noah, kit.profile());
  }

  /** What waits for a Profile and then ends an invitation that waits to a Profile's managers. */
  enum Write {
    GRANT_TO_THE_INVITED_ACCOUNT,
    TRANSFER_OF_THE_PROFILE,
    TRANSFER_OF_THE_ACCOUNT_WITH_ITS_PROFILE,
    DELETION_OF_THE_ACCOUNT_WITH_ITS_PROFILE,
    DELETION_OF_THE_ACCOUNT_WITHOUT_ITS_PROFILE,
    DELETION_OF_THE_INVITED_ACCOUNT,
    DELETION_OF_THE_INVITING_ACCOUNT
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Write.class)
  @DisplayName("Should store that an invitation expired when its time runs out while a write waits")
  void shouldStoreThatAnInvitationExpiredWhenItsTimeRunsOutWhileAWriteWaits(Write write)
      throws Exception {
    var ending = endingBy(write);

    runOutWhileWaiting(ending);

    assertThat(invitations.findById(ending.invitationId()))
        .get()
        .satisfies(invitation -> {
          assertThat(invitation.getStatus()).isEqualTo(ProfileManagerInvitationStatus.EXPIRED);
          assertThat(invitation.getRecipientInvalidatedAt()).isNull();
        });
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

    assertThat(pages).allSatisfy(page -> assertWaiting(nextInvitation(page), next));
  }

  private Ending endingBy(Write write) {
    return switch (write) {
      case GRANT_TO_THE_INVITED_ACCOUNT ->
          ending(
              alex,
              invite(noah, kit.account().getEmail()),
              () -> grantByServerAdmin(serverAdmin, kit));
      case TRANSFER_OF_THE_PROFILE -> {
        var destination = track(auth.createIdentity());
        yield ending(
            alex, invite(noah, addressOfNobody()), () -> transferProfile(serverAdmin, destination));
      }
      case TRANSFER_OF_THE_ACCOUNT_WITH_ITS_PROFILE ->
          ending(
              kit.profile(),
              invite(noah, kit.profile(), addressOfNobody()),
              () -> transferAccount(kit, noah));
      case DELETION_OF_THE_ACCOUNT_WITH_ITS_PROFILE ->
          ending(
              kit.profile(),
              invite(noah, kit.profile(), addressOfNobody()),
              () -> deleteAccount(serverAdmin, kit));
      case DELETION_OF_THE_ACCOUNT_WITHOUT_ITS_PROFILE ->
          ending(
              kit.profile(),
              invite(noah, kit.profile(), mia.account().getEmail()),
              () -> deleteAccountKeepingProfile(serverAdmin, kit, mia));
      case DELETION_OF_THE_INVITED_ACCOUNT ->
          ending(
              kit.profile(),
              invite(noah, kit.account().getEmail()),
              () -> deleteAccount(serverAdmin, kit));
      case DELETION_OF_THE_INVITING_ACCOUNT -> {
        cast.grant(kit, alex);
        yield ending(
            kit.profile(), invite(kit, addressOfNobody()), () -> deleteAccount(serverAdmin, kit));
      }
    };
  }

  private static Ending ending(Profile waitedFor, String invitationId, Runnable write) {
    return new Ending(waitedFor, UUID.fromString(invitationId), write);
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
   * Holds the Profile's row, lets the invitation's time run out once the write waits for that row,
   * then lets the write finish.
   */
  private void runOutWhileWaiting(Ending ending) throws Exception {
    var profileRow =
        RowLockTarget.builder()
            .dataSource(dataSource)
            .table("profile")
            .rowId(ending.waitedFor().getId())
            .build();
    try (var executor = Executors.newVirtualThreadPerTaskExecutor();
        var held = lockRow(profileRow)) {
      var writing = executor.submit(ending.write());
      awaitWaitersBehind(jdbcTemplate, held.backendPid(), 1);
      var invitation = invitations.findById(ending.invitationId()).orElseThrow();
      invitation.setExpiresAt(Instant.now());
      invitations.saveAndFlush(invitation);

      held.release();
      writing.get(10, TimeUnit.SECONDS);
    }
  }

  /** The Profile whose row the write waits for, and the invitation that the write ends. */
  private record Ending(Profile waitedFor, UUID invitationId, Runnable write) {}
}
