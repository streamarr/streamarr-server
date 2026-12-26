package com.streamarr.server.services.identity;

import static com.streamarr.server.support.PostgresLockTestSupport.lockRow;
import static com.streamarr.server.support.PostgresLockTestSupport.waitersBehind;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileManagerInvitationStatus;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.repositories.auth.ProfileManagerInvitationRepository;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import com.streamarr.server.support.ProfileCastSupport;
import com.streamarr.server.support.TestFixtureWork;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * At most ten invitations to manage one Profile wait at once, and an Account sends at most twenty
 * in 24 hours, so of two invitations that find room for one more, exactly one is made (ADR 0024
 * §Invitations). Each race holds rows until both invitations wait, and releases them together.
 */
@Tag("IntegrationTest")
@DisplayName("Manager Invitation Limit Race Integration Tests")
class ManagerInvitationLimitRaceIT extends AbstractIntegrationTest {

  private static final String WAITING_ON_PROFILE = "%profile%";

  @Autowired private ProfileManagerAdministrationService managerService;
  @Autowired private ProfileManagerInvitationRepository invitationRepository;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private ProfileCastSupport cast;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbcTemplate;

  private AuthTestSupport.TestIdentity sam;
  private AuthTestSupport.TestIdentity mia;
  private Profile alex;

  @BeforeEach
  void setUp() {
    sam = authTestSupport.createIdentity();
    mia = authTestSupport.createIdentity();
    alex = cast.profileManagedBy(sam, ProfileFixture.defaultProfileBuilder().name("Alex"));
    cast.grant(mia, alex);
  }

  @AfterEach
  void tearDown() {
    invitationRepository.deleteAll();
    authTestSupport.deleteIdentity(sam);
    authTestSupport.deleteIdentity(mia);
  }

  // Two managers, because two invitations by one would also wait for each other at its own Profile.
  @Test
  @DisplayName(
      "Should issue exactly one invitation when two managers find room for one at the same time")
  void shouldIssueExactlyOneInvitationWhenTwoManagersFindRoomForOneAtTheSameTime()
      throws Exception {
    for (var person = 0; person < 9; person++) {
      assertThat(invite("person.%d@example.com".formatted(person)))
          .isInstanceOf(Outcome.Accepted.class);
    }

    var profileRow =
        RowLockTarget.builder().dataSource(dataSource).table("profile").rowId(alex.getId()).build();
    List<Outcome<ProfileManagerAdministrationService.IssuedManagerInvitation, ?>> outcomes;
    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var profileLock = lockRow(profileRow)) {
      var first = executor.submit(() -> invite("mara@example.com"));
      var second = executor.submit(() -> invite(mia, alex, "cabin.guest@example.com"));
      await()
          .atMost(Duration.ofSeconds(10))
          .until(
              () -> waitersBehind(jdbcTemplate, profileLock.backendPid(), WAITING_ON_PROFILE) == 2);

      profileLock.release();
      outcomes = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
    }

    assertThat(outcomes).filteredOn(Outcome.Accepted.class::isInstance).hasSize(1);
    assertThat(outcomes)
        .filteredOn(Outcome.Rejected.class::isInstance)
        .containsExactly(Outcome.rejected(new ManagerRejections.ManagerInvitationLimitReached()));
    assertThat(invitationRepository.findAll())
        .filteredOn(invitation -> alex.getId().equals(invitation.getProfileId()))
        .filteredOn(invitation ->
            invitation.statusAt(Instant.now()) == ProfileManagerInvitationStatus.PENDING)
        .hasSize(10);
  }

  // Each invitation replaces the one that waits for its Profile, after it counted what Sam sent.
  // Holding both of those rows stops an invitation that does not wait for the other's count.
  @Test
  @DisplayName(
      "Should issue exactly one invitation when two invites to different Profiles find room for one"
          + " more that day")
  void shouldIssueExactlyOneInvitationWhenTwoInvitesToDifferentProfilesFindRoomForOneMoreThatDay()
      throws Exception {
    var robin = cast.profileManagedBy(sam, ProfileFixture.defaultProfileBuilder().name("Robin"));
    for (var sent = 0; sent < 18; sent++) {
      assertThat(invite("mara@example.com")).isInstanceOf(Outcome.Accepted.class);
    }

    assertThat(invite(sam, robin, "mara@example.com")).isInstanceOf(Outcome.Accepted.class);

    List<Outcome<ProfileManagerAdministrationService.IssuedManagerInvitation, ?>> outcomes;
    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var alexsInvitation = lockRow(waitingInvitationTo(alex));
        var robinsInvitation = lockRow(waitingInvitationTo(robin))) {
      var first = executor.submit(() -> invite("mara@example.com"));
      var second = executor.submit(() -> invite(sam, robin, "mara@example.com"));
      await()
          .atMost(Duration.ofSeconds(10))
          .until(() ->
              waitersBehind(jdbcTemplate, alexsInvitation.backendPid(), "%")
                      + waitersBehind(jdbcTemplate, robinsInvitation.backendPid(), "%")
                  == 2);

      alexsInvitation.release();
      robinsInvitation.release();
      outcomes = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
    }

    assertThat(outcomes).filteredOn(Outcome.Accepted.class::isInstance).hasSize(1);
    assertThat(outcomes)
        .filteredOn(Outcome.Rejected.class::isInstance)
        .containsExactly(Outcome.rejected(new ManagerRejections.TooManyInvitationsSent()));
    assertThat(invitationRepository.findAll())
        .filteredOn(invitation -> sam.account().getId().equals(invitation.getInviterAccountId()))
        .hasSize(20);
  }

  private RowLockTarget waitingInvitationTo(Profile profile) {
    var waiting =
        invitationRepository.findAll().stream()
            .filter(invitation -> profile.getId().equals(invitation.getProfileId()))
            .filter(invitation ->
                invitation.statusAt(Instant.now()) == ProfileManagerInvitationStatus.PENDING)
            .toList();
    assertThat(waiting).hasSize(1);
    return RowLockTarget.builder()
        .dataSource(dataSource)
        .table("profile_manager_invitation")
        .rowId(waiting.getFirst().getId())
        .build();
  }

  private Outcome<ProfileManagerAdministrationService.IssuedManagerInvitation, ?> invite(
      String email) {
    return invite(sam, alex, email);
  }

  private Outcome<ProfileManagerAdministrationService.IssuedManagerInvitation, ?> invite(
      AuthTestSupport.TestIdentity inviter, Profile profile, String email) {
    return managerService.inviteProfileManager(
        authTestSupport.identityOf(inviter), profile.getId(), email);
  }
}
