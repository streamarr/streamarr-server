package com.streamarr.server.services.identity;

import static com.streamarr.server.jooq.generated.tables.Notification.NOTIFICATION;
import static com.streamarr.server.support.GraphQlTestSupport.graphqlRequest;
import static com.streamarr.server.support.StoredNotificationRows.document;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.SourceHouseholdAccess;
import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.domain.notification.SubjectReference;
import com.streamarr.server.repositories.auth.AccountInvitationRepository;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.auth.AccountInvitationService;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.InvitationLifetime;
import com.streamarr.server.services.auth.ProfileShareLifecycle;
import com.streamarr.server.services.events.notification.ProfileShareAnswer;
import com.streamarr.server.services.events.notification.ProfileShareAnsweredSnapshot;
import com.streamarr.server.services.events.notification.ProfileShareEndedBy;
import com.streamarr.server.services.events.notification.ProfileShareEndedSnapshot;
import com.streamarr.server.services.events.notification.ProfileShareReader;
import com.streamarr.server.services.events.notification.ProfileShareRequestedSnapshot;
import com.streamarr.server.services.identity.AccountLifecycleService.TransferAccountCommand;
import com.streamarr.server.services.identity.HouseholdDeletionService.DeleteLastAccountAndHouseholdCommand;
import com.streamarr.server.services.identity.HouseholdDeletionService.TransferLastAccountAndDeleteHouseholdCommand;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.ProfileConnections;
import com.streamarr.server.support.ShareSteps;
import com.streamarr.server.support.StoredNotificationRows;
import com.streamarr.server.support.StoredNotificationRows.Row;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Who the identity domain tells about a Profile share, and what (ADR 0063 §The sharing kinds). Each
 * share write is made as a person makes it, and the Notifications it made are read as they are
 * stored.
 */
@Tag("IntegrationTest")
@DisplayName("Sharing Notifications Integration Tests")
class SharingNotificationsIT extends AbstractIntegrationTest {

  private static final String CONNECTED_EMAIL = "ollie@example.com";
  private static final String REQUESTED = "PROFILE_SHARE_REQUESTED";
  private static final String ANSWERED = "PROFILE_SHARE_ANSWERED";
  private static final String ENDED = "PROFILE_SHARE_ENDED";

  @Autowired private ProfileSharingService sharing;
  @Autowired private ProfileShareLifecycle shareLifecycle;
  @Autowired private AccountAdministrationService accountAdministration;
  @Autowired private AccountLifecycleService accountLifecycle;
  @Autowired private HouseholdDeletionService householdDeletion;
  @Autowired private ProfileManagerAdministrationService profileManagement;
  @Autowired private ProfileAdministrationService profileAdministration;
  @Autowired private ProfileLifecycleService profileLifecycle;
  @Autowired private CredentialIssuanceService credentialIssuance;
  @Autowired private AccountInvitationService accountInvitations;
  @Autowired private AccountInvitationRepository invitationRepository;
  @Autowired private ProfileHouseholdShareRepository shareRepository;
  @Autowired private ProfileRepository profileRepository;
  @Autowired private ProfileManagerRepository profileManagerRepository;
  @Autowired private UserAccountRepository userAccountRepository;
  @Autowired private InvitationLifetime invitationLifetime;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private DSLContext dsl;
  @Autowired private MockMvc mockMvc;

  private final List<TestIdentity> identities = new ArrayList<>();
  private final List<UUID> connectedAccountIds = new ArrayList<>();
  private TestIdentity sam;
  private TestIdentity riverside;
  private TestIdentity riversideAdmin;
  private ShareSteps steps;
  private ProfileConnections connections;
  private StoredNotificationRows rows;

  @BeforeEach
  void setUp() {
    steps =
        ShareSteps.builder()
            .sharing(sharing)
            .auth(authTestSupport)
            .profiles(profileRepository)
            .managers(profileManagerRepository)
            .shares(shareRepository)
            .accounts(userAccountRepository)
            .transactions(transactionTemplate)
            .build();
    connections =
        ProfileConnections.builder()
            .credentialIssuance(credentialIssuance)
            .accountInvitations(accountInvitations)
            .invitations(invitationRepository)
            .accounts(userAccountRepository)
            .auth(authTestSupport)
            .recipientEmail(CONNECTED_EMAIL)
            .build();
    rows = new StoredNotificationRows(dsl);
    sam = track(authTestSupport.createIdentity());
    riverside = track(authTestSupport.createIdentity());
    riversideAdmin =
        steps.promoted(track(authTestSupport.createHouseholdMemberIdentity(riverside)));
  }

  @AfterEach
  void tearDown() {
    var recipientIds = new ArrayList<>(connectedAccountIds);
    identities.forEach(identity -> recipientIds.add(identity.account().getId()));
    dsl.deleteFrom(NOTIFICATION).where(NOTIFICATION.RECIPIENT_ID.in(recipientIds)).execute();
    connections.deleteConnected();
    identities.reversed().forEach(authTestSupport::deleteIdentity);
  }

  @Test
  @DisplayName(
      "Should give each HouseholdAdmin of the target Household a request when someone requests to"
          + " share a Profile")
  void
      shouldGiveEachHouseholdAdminOfTheTargetHouseholdARequestWhenSomeoneRequestsToShareAProfile() {
    var shareRequest = steps.requestShare(sam, sam.profile(), riverside);

    var stored = stored(shareRequest);
    var requestedAt = stored.getExpiresAt().minus(invitationLifetime.invitationLifetime());
    assertThat(requestsAbout(shareRequest))
        .allSatisfy(request -> {
          assertThat(request.form()).isEqualTo("REQUEST");
          assertThat(request.snapshot())
              .isEqualTo(
                  document(
                      new ProfileShareRequestedSnapshot(
                          sam.profile().getName(), Optional.empty())));
          assertThat(request.expiresAt()).contains(stored.getExpiresAt());
          assertThat(request.latestEventAt()).isEqualTo(requestedAt);
          assertThat(request.resolution()).isEmpty();
        })
        .extracting(Row::recipient)
        .containsExactlyInAnyOrder(account(riverside), account(riversideAdmin));
  }

  @Test
  @DisplayName(
      "Should tell the Account that sent the share request nothing when it administers the target"
          + " Household")
  void shouldTellTheAccountThatSentTheShareRequestNothingWhenItAdministersTheTargetHousehold() {
    var kai = track(authTestSupport.createIdentity());
    var ollie = steps.profileManagedBy("Ollie", kai, kai, riverside);

    var shareRequest = steps.requestShare(riverside, ollie, riverside);

    assertThat(requestsAbout(shareRequest))
        .extracting(Row::recipient)
        .containsExactly(account(riversideAdmin));
  }

  @Test
  @DisplayName(
      "Should give no Notification request to a HouseholdAdmin when it was promoted after the share"
          + " request")
  void shouldGiveNoNotificationRequestToAHouseholdAdminWhenItWasPromotedAfterTheShareRequest() {
    var member = track(authTestSupport.createHouseholdMemberIdentity(riverside));
    var shareRequest = steps.requestShare(sam, sam.profile(), riverside);
    var serverAdmin = track(authTestSupport.createAdminIdentity());

    var outcome =
        accountAdministration.grantHouseholdAdmin(
            authTestSupport.freshIdentityOf(serverAdmin), member.account().getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(rows.of(account(member))).isEmpty();
    assertThat(requestsAbout(shareRequest)).hasSize(2);
  }

  @Test
  @DisplayName("Should still give a request to a HouseholdAdmin when its Account is disabled")
  void shouldStillGiveARequestToAHouseholdAdminWhenItsAccountIsDisabled() {
    transactionTemplate.executeWithoutResult(
        _ -> userAccountRepository.tryDisable(riversideAdmin.account().getId()));

    var shareRequest = steps.requestShare(sam, sam.profile(), riverside);

    assertThat(requestsAbout(shareRequest))
        .extracting(Row::recipient)
        .contains(account(riversideAdmin));
  }

  @Test
  @DisplayName(
      "Should give no request to a ServerAdmin when it does not administer the target Household")
  void shouldGiveNoRequestToAServerAdminWhenItDoesNotAdministerTheTargetHousehold() {
    var serverAdmin = track(authTestSupport.createAdminIdentity());

    var shareRequest = steps.requestShare(sam, sam.profile(), riverside);

    assertThat(rows.of(account(serverAdmin))).isEmpty();
    assertThat(requestsAbout(shareRequest))
        .extracting(Row::recipient)
        .containsExactlyInAnyOrder(account(riverside), account(riversideAdmin));
  }

  @Test
  @DisplayName(
      "Should give each HouseholdAdmin a request when connecting a Profile requests its share again")
  void shouldGiveEachHouseholdAdminARequestWhenConnectingAProfileRequestsItsShareAgain() {
    var ollie = steps.profileManagedBy("Ollie", sam, sam);
    steps.accept(riverside, steps.requestShare(sam, ollie, riverside));

    connect(ollie, riverside);

    var requestedAgain =
        shareRepository.findByProfileId(ollie.getId()).stream()
            .filter(share -> share.getStatus() == ProfileShareStatus.PENDING)
            .filter(share -> share.getHouseholdId().equals(riverside.household().getId()))
            .findFirst()
            .orElseThrow();
    assertThat(requestsAbout(requestedAgain))
        .allSatisfy(request ->
            assertThat(request.snapshot())
                .isEqualTo(document(new ProfileShareRequestedSnapshot("Ollie", Optional.empty()))))
        .extracting(Row::recipient)
        .containsExactlyInAnyOrder(account(riverside), account(riversideAdmin));
  }

  @Test
  @DisplayName(
      "Should keep nothing of the Accounts that acted when a share request and its decline tell"
          + " both sides")
  void shouldKeepNothingOfTheAccountsThatActedWhenAShareRequestAndItsDeclineTellBothSides()
      throws Exception {
    var shareRequest =
        UUID.fromString(
            graphql(
                sam,
                "$.data.requestProfileShare.share.id",
                """
                mutation { requestProfileShare(input: {profileId: "%s", shareCode: "%s"}) {
                  share { id } userErrors { __typename } } }
                """
                    .formatted(sam.profile().getId(), authTestSupport.shareCodeFor(riverside))));

    graphql(
        riversideAdmin,
        "$.data.declineProfileShare.share.status",
        """
        mutation { declineProfileShare(input: {shareId: "%s"}) {
          share { status } userErrors { __typename } } }
        """
            .formatted(shareRequest));

    var actors =
        new String[] {
          sam.account().getId().toString(), riversideAdmin.account().getId().toString()
        };
    assertThat(storedCopiesAbout(shareRequest))
        .hasSize(3)
        .allSatisfy(stored -> assertThat(stored).doesNotContain(actors));
  }

  @Test
  @DisplayName("Should make no Notification when the share request that would make it rolls back")
  void shouldMakeNoNotificationWhenTheShareRequestThatWouldMakeItRollsBack() {
    var now = Instant.now();

    var shareRequest =
        transactionTemplate.execute(status -> {
          var made =
              shareLifecycle.create(
                  ProfileHouseholdShare.builder()
                      .profileId(sam.profile().getId())
                      .householdId(riverside.household().getId())
                      .status(ProfileShareStatus.PENDING)
                      .requestedByAccountId(sam.account().getId())
                      .expiresAt(now.plus(invitationLifetime.invitationLifetime()))
                      .build(),
                  now);
          status.setRollbackOnly();
          return made;
        });

    assertThat(rows.about(SubjectReference.profileShare(shareRequest.getId()))).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(ProfileShareAnswer.class)
  @DisplayName(
      "Should resolve the Notification requests as decided with the answer when the share request"
          + " is accepted or declined")
  void
      shouldResolveTheNotificationRequestsAsDecidedWithTheAnswerWhenTheShareRequestIsAcceptedOrDeclined(
          ProfileShareAnswer answer) {
    var shareRequest = steps.requestShare(sam, sam.profile(), riverside);

    Outcome<?, ?> outcome =
        switch (answer) {
          case ACCEPTED -> sharing.acceptProfileShare(identityOf(riverside), shareRequest.getId());
          case DECLINED -> sharing.declineProfileShare(identityOf(riverside), shareRequest.getId());
        };

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    var decidedAt = stored(shareRequest).getDecidedAt();
    assertThat(requestsAbout(shareRequest))
        .hasSize(2)
        .allSatisfy(request -> {
          assertThat(request.resolution()).contains("DECIDED");
          assertThat(request.resolvedAt()).contains(decidedAt);
          assertThat(request.snapshot())
              .isEqualTo(
                  document(
                      new ProfileShareRequestedSnapshot(
                          sam.profile().getName(), Optional.of(answer))));
        });
  }

  @ParameterizedTest
  @EnumSource(Withdrawal.class)
  @DisplayName(
      "Should resolve the Notification requests as withdrawn when the share request is canceled,"
          + " replaced or invalidated")
  void
      shouldResolveTheNotificationRequestsAsWithdrawnWhenTheShareRequestIsCanceledReplacedOrInvalidated(
          Withdrawal withdrawal) {
    var theo = track(authTestSupport.createHouseholdMemberIdentity(sam));
    var kai = steps.profileManagedBy("Kai", sam, sam, theo);
    var shareRequest = steps.requestShare(theo, kai, riverside);

    switch (withdrawal) {
      case CANCELED -> sharing.cancelProfileShare(identityOf(theo), shareRequest.getId());
      case REPLACED -> steps.requestShare(theo, kai, riverside);
      case REQUESTER_NO_LONGER_AUTHORIZED -> {
        // Disabled in the database alone, so the share request still waits when the Household
        // accepts it.
        var requester = userAccountRepository.findById(theo.account().getId()).orElseThrow();
        requester.setEnabled(false);
        userAccountRepository.saveAndFlush(requester);
        sharing.acceptProfileShare(identityOf(riverside), shareRequest.getId());
      }
    }

    assertThat(stored(shareRequest).getStatus()).isEqualTo(withdrawal.status);
    assertWithdrawn(shareRequest);
  }

  /** How a share request stops waiting with nobody deciding it. */
  enum Withdrawal {
    CANCELED(ProfileShareStatus.CANCELED),
    REPLACED(ProfileShareStatus.CANCELED),
    REQUESTER_NO_LONGER_AUTHORIZED(ProfileShareStatus.INVALIDATED);

    private final ProfileShareStatus status;

    Withdrawal(ProfileShareStatus status) {
      this.status = status;
    }
  }

  @Test
  @DisplayName(
      "Should give new Notification requests and withdraw the older ones when a share request"
          + " replaces an older share request")
  void
      shouldGiveNewNotificationRequestsAndWithdrawTheOlderOnesWhenAShareRequestReplacesAnOlderShareRequest() {
    var older = steps.requestShare(sam, sam.profile(), riverside);

    var newer = steps.requestShare(sam, sam.profile(), riverside);

    assertWithdrawn(older);
    assertThat(requestsAbout(newer))
        .allSatisfy(request -> assertThat(request.resolution()).isEmpty())
        .extracting(Row::recipient)
        .containsExactlyInAnyOrder(account(riverside), account(riversideAdmin));
  }

  @Test
  @DisplayName(
      "Should resolve the Notification request as withdrawn when an Account transfer turns the"
          + " share request into its Profile's home share")
  void
      shouldResolveTheNotificationRequestAsWithdrawnWhenAnAccountTransferTurnsTheShareRequestIntoItsProfilesHomeShare() {
    var ben = track(authTestSupport.createHouseholdMemberIdentity(riverside));
    var shareRequest = steps.requestShare(ben, ben.profile(), sam);
    var serverAdmin = track(authTestSupport.createAdminIdentity());

    var outcome =
        accountLifecycle.transferAccount(
            authTestSupport.freshIdentityOf(serverAdmin),
            TransferAccountCommand.builder()
                .accountId(ben.account().getId())
                .destinationHouseholdId(sam.household().getId())
                .sourceHouseholdAccess(SourceHouseholdAccess.END)
                .reason("moved in with Sam")
                .build());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    var home = stored(shareRequest);
    assertThat(home.getStatus()).isEqualTo(ProfileShareStatus.ACTIVE);
    assertThat(requestsAbout(shareRequest))
        .singleElement()
        .satisfies(request -> {
          assertThat(request.recipient()).isEqualTo(account(sam));
          assertThat(request.resolution()).contains("WITHDRAWN");
          assertThat(request.resolvedAt()).contains(home.getDecidedAt());
          assertThat(request.snapshot())
              .isEqualTo(
                  document(
                      new ProfileShareRequestedSnapshot(
                          ben.profile().getName(), Optional.empty())));
        });
    assertThat(answersAbout(shareRequest)).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(RequesterChange.class)
  @DisplayName(
      "Should withdraw the Notification requests when the Account that sent the share request is"
          + " disabled, deleted or loses ServerAdmin")
  void
      shouldWithdrawTheNotificationRequestsWhenTheAccountThatSentTheShareRequestIsDisabledDeletedOrLosesServerAdmin(
          RequesterChange change) {
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var requester =
        switch (change) {
          case DISABLED, DELETED -> track(authTestSupport.createHouseholdMemberIdentity(sam));
          case SERVER_ADMIN_REVOKED -> track(authTestSupport.createAdminIdentity());
        };
    var kai =
        switch (change) {
          case DISABLED, DELETED -> steps.profileManagedBy("Kai", sam, sam, requester);
          case SERVER_ADMIN_REVOKED -> steps.profileManagedBy("Kai", sam, sam);
        };
    var shareRequest = steps.requestShare(requester, kai, riverside);

    Outcome<?, ?> outcome =
        switch (change) {
          case DISABLED ->
              accountAdministration.disableAccount(
                  authTestSupport.freshIdentityOf(serverAdmin), requester.account().getId());
          case DELETED ->
              accountLifecycle.deleteMyAccount(
                  authTestSupport.freshIdentityOf(requester), "DELETE");
          case SERVER_ADMIN_REVOKED ->
              accountAdministration.revokeServerAdmin(
                  authTestSupport.freshIdentityOf(serverAdmin),
                  requester.account().getId(),
                  "rotation");
        };

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(stored(shareRequest).getStatus()).isEqualTo(ProfileShareStatus.INVALIDATED);
    assertThat(stored(shareRequest).getInvalidationReason()).contains(change.reason);
    assertWithdrawn(shareRequest);
  }

  /** What becomes of the Account that sent a share request while it waits. */
  enum RequesterChange {
    DISABLED("requester can no longer share this Profile"),
    DELETED("requester's Account was deleted"),
    SERVER_ADMIN_REVOKED("requester can no longer share this Profile");

    private final String reason;

    RequesterChange(String reason) {
      this.reason = reason;
    }
  }

  @Test
  @DisplayName(
      "Should withdraw the Notification requests when the manager that sent the share request stops"
          + " managing the Profile")
  void
      shouldWithdrawTheNotificationRequestsWhenTheManagerThatSentTheShareRequestStopsManagingTheProfile() {
    var theo = track(authTestSupport.createHouseholdMemberIdentity(sam));
    var kai = steps.profileManagedBy("Kai", sam, sam, theo);
    var shareRequest = steps.requestShare(theo, kai, riverside);

    var outcome = profileManagement.relinquishProfileManagement(identityOf(theo), kai.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(stored(shareRequest).getStatus()).isEqualTo(ProfileShareStatus.INVALIDATED);
    assertWithdrawn(shareRequest);
  }

  @Test
  @DisplayName(
      "Should withdraw the Notification requests when the Profile of a manager's share request"
          + " becomes self-managed")
  void
      shouldWithdrawTheNotificationRequestsWhenTheProfileOfAManagersShareRequestBecomesSelfManaged() {
    var theo = memberSupervisedBySam();
    var shareRequest = steps.requestShare(sam, theo.profile(), riverside);

    liftTheLastRestrictionOf(theo.profile());

    assertThat(stored(shareRequest).getStatus()).isEqualTo(ProfileShareStatus.INVALIDATED);
    assertThat(stored(shareRequest).getInvalidationReason())
        .contains("requester can no longer share this Profile");
    assertWithdrawn(shareRequest);
  }

  @Test
  @DisplayName(
      "Should keep the share request waiting when a ServerAdmin sent it and its Profile becomes"
          + " self-managed")
  void shouldKeepTheShareRequestWaitingWhenAServerAdminSentItAndItsProfileBecomesSelfManaged() {
    var theo = memberSupervisedBySam();
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var shareRequest = steps.requestShare(serverAdmin, theo.profile(), riverside);

    liftTheLastRestrictionOf(theo.profile());

    assertThat(stored(shareRequest).getStatus()).isEqualTo(ProfileShareStatus.PENDING);
    assertThat(requestsAbout(shareRequest))
        .hasSize(2)
        .allSatisfy(request -> assertThat(request.resolution()).isEmpty());
  }

  @Test
  @DisplayName(
      "Should keep a manager's share request waiting when the Profile that loses its last"
          + " restriction has no Account")
  void
      shouldKeepAManagersShareRequestWaitingWhenTheProfileThatLosesItsLastRestrictionHasNoAccount() {
    var kai = steps.profileManagedBy("Kai", sam, sam);
    giveAContentCeilingTo(kai);
    var shareRequest = steps.requestShare(sam, kai, riverside);

    liftTheLastRestrictionOf(kai);

    assertThat(stored(shareRequest).getStatus()).isEqualTo(ProfileShareStatus.PENDING);
  }

  @Test
  @DisplayName(
      "Should tell the Profile's side, except the Account that answered, when a share request is"
          + " accepted")
  void shouldTellTheProfilesSideExceptTheAccountThatAnsweredWhenAShareRequestIsAccepted() {
    var theo = track(authTestSupport.createHouseholdMemberIdentity(sam));
    var ollie = steps.profileManagedBy("Ollie", sam, sam, theo, riversideAdmin);
    var shareRequest = steps.requestShare(sam, ollie, riverside);

    var outcome = sharing.acceptProfileShare(identityOf(riversideAdmin), shareRequest.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    var answeredAt = stored(shareRequest).getDecidedAt();
    assertThat(answersAbout(shareRequest))
        .allSatisfy(news -> {
          assertThat(news.form()).isEqualTo("NEWS");
          assertThat(news.snapshot())
              .isEqualTo(
                  answeredByRiverside(
                      ollie, ProfileShareReader.PROFILE_MANAGER, ProfileShareAnswer.ACCEPTED));
          assertThat(news.latestEventAt()).isEqualTo(answeredAt);
          assertThat(news.readAt()).isEmpty();
        })
        .extracting(Row::recipient)
        .containsExactlyInAnyOrder(account(sam), account(theo));
  }

  @Test
  @DisplayName(
      "Should tell the Profile's own Account of its own Profile and the requesting ServerAdmin of the"
          + " Profile by name when the share request is answered")
  void shouldTellTheProfilesOwnAccountOfItsOwnProfileWhenTheShareRequestIsAnswered() {
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var shareRequest = steps.requestShare(serverAdmin, sam.profile(), riverside);

    var outcome = sharing.acceptProfileShare(identityOf(riverside), shareRequest.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(answersAbout(shareRequest))
        .extracting(Row::recipient, Row::snapshot)
        .containsExactlyInAnyOrder(
            tuple(
                account(sam),
                answeredByRiverside(
                    sam.profile(),
                    ProfileShareReader.PROFILE_ACCOUNT,
                    ProfileShareAnswer.ACCEPTED)),
            tuple(
                account(serverAdmin),
                answeredByRiverside(
                    sam.profile(),
                    ProfileShareReader.PROFILE_MANAGER,
                    ProfileShareAnswer.ACCEPTED)));
  }

  @Test
  @DisplayName(
      "Should tell a direct manager of someone's own Personal Profile of the Profile by name when the"
          + " share request is answered")
  void shouldTellADirectManagerOfAPersonalProfileByNameWhenTheShareRequestIsAnswered() {
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var theo = track(authTestSupport.createHouseholdMemberIdentity(sam));
    steps.addManager(sam.profile(), theo);
    var shareRequest = steps.requestShare(serverAdmin, sam.profile(), riverside);

    var outcome = sharing.acceptProfileShare(identityOf(riverside), shareRequest.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(answersAbout(shareRequest))
        .extracting(Row::recipient, Row::snapshot)
        .containsExactlyInAnyOrder(
            tuple(
                account(sam),
                answeredByRiverside(
                    sam.profile(),
                    ProfileShareReader.PROFILE_ACCOUNT,
                    ProfileShareAnswer.ACCEPTED)),
            tuple(
                account(theo),
                answeredByRiverside(
                    sam.profile(),
                    ProfileShareReader.PROFILE_MANAGER,
                    ProfileShareAnswer.ACCEPTED)),
            tuple(
                account(serverAdmin),
                answeredByRiverside(
                    sam.profile(),
                    ProfileShareReader.PROFILE_MANAGER,
                    ProfileShareAnswer.ACCEPTED)));
  }

  @Test
  @DisplayName(
      "Should tell a ServerAdmin of its own Profile when it requested that Profile's share and the"
          + " share request is answered")
  void
      shouldTellAServerAdminOfItsOwnProfileWhenItRequestedThatProfilesShareAndTheShareRequestIsAnswered() {
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var shareRequest = steps.requestShare(serverAdmin, serverAdmin.profile(), riverside);

    var outcome = sharing.acceptProfileShare(identityOf(riverside), shareRequest.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(answersAbout(shareRequest))
        .extracting(Row::recipient, Row::snapshot)
        .containsExactly(
            tuple(
                account(serverAdmin),
                answeredByRiverside(
                    serverAdmin.profile(),
                    ProfileShareReader.PROFILE_ACCOUNT,
                    ProfileShareAnswer.ACCEPTED)));
  }

  @Test
  @DisplayName(
      "Should tell the Account of a restricted Personal Profile nothing when a share request for"
          + " its Profile is answered")
  void
      shouldTellTheAccountOfARestrictedPersonalProfileNothingWhenAShareRequestForItsProfileIsAnswered() {
    var kid = steps.supervised(track(authTestSupport.createHouseholdMemberIdentity(sam)), sam);
    var shareRequest = steps.requestShare(sam, kid.profile(), riverside);

    var outcome = sharing.declineProfileShare(identityOf(riversideAdmin), shareRequest.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(answersAbout(shareRequest)).extracting(Row::recipient).containsExactly(account(sam));
    assertThat(rows.of(account(kid))).isEmpty();
  }

  @Test
  @DisplayName(
      "Should tell the Account that sent the share request when a ServerAdmin requested a Profile's"
          + " share")
  void shouldTellTheAccountThatSentTheShareRequestWhenAServerAdminRequestedAProfilesShare() {
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var ollie = steps.profileManagedBy("Ollie", sam, sam);
    var shareRequest = steps.requestShare(serverAdmin, ollie, riverside);

    var outcome = sharing.declineProfileShare(identityOf(riverside), shareRequest.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(answersAbout(shareRequest))
        .allSatisfy(news ->
            assertThat(news.snapshot())
                .isEqualTo(
                    answeredByRiverside(
                        ollie, ProfileShareReader.PROFILE_MANAGER, ProfileShareAnswer.DECLINED)))
        .extracting(Row::recipient)
        .containsExactlyInAnyOrder(account(sam), account(serverAdmin));
  }

  @Test
  @DisplayName("Should tell nobody anything new when the share request is canceled")
  void shouldTellNobodyAnythingNewWhenTheShareRequestIsCanceled() {
    var shareRequest = steps.requestShare(sam, sam.profile(), riverside);

    sharing.cancelProfileShare(identityOf(sam), shareRequest.getId());

    assertThat(stored(shareRequest).getStatus()).isEqualTo(ProfileShareStatus.CANCELED);
    assertThat(rows.about(SubjectReference.profileShare(shareRequest.getId())))
        .extracting(Row::kind)
        .containsOnly(REQUESTED);
  }

  @Test
  @DisplayName("Should make no Notification when the acceptance that would make it rolls back")
  void shouldMakeNoNotificationWhenTheAcceptanceThatWouldMakeItRollsBack() {
    var ollie = steps.profileManagedBy("Ollie", sam, sam);
    steps.profileManagedBy("Ollie", riverside, riverside);
    var shareRequest = steps.requestShare(sam, ollie, riverside);

    var outcome = sharing.acceptProfileShare(identityOf(riverside), shareRequest.getId());

    assertThat(outcome).isEqualTo(Outcome.rejected(new ShareRejections.NameConflict()));
    assertThat(answersAbout(shareRequest)).isEmpty();
    assertThat(requestsAbout(shareRequest))
        .hasSize(2)
        .allSatisfy(request -> assertThat(request.resolution()).isEmpty());
  }

  @Test
  @DisplayName(
      "Should tell the Profile's side when a HouseholdAdmin of the Household ends the share")
  void shouldTellTheProfilesSideWhenAHouseholdAdminOfTheHouseholdEndsTheShare() {
    var share = steps.accept(riverside, steps.requestShare(sam, sam.profile(), riverside));

    var outcome = sharing.endProfileShare(identityOf(riversideAdmin), share.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    var endedAt = stored(share).getEndedAt();
    assertThat(endingsAbout(share))
        .singleElement()
        .satisfies(news -> {
          assertThat(news.recipient()).isEqualTo(account(sam));
          assertThat(news.form()).isEqualTo("NEWS");
          assertThat(news.snapshot())
              .isEqualTo(
                  endedInRiverside(
                      sam.profile(),
                      ProfileShareReader.PROFILE_ACCOUNT,
                      ProfileShareEndedBy.HOUSEHOLD_SIDE));
          assertThat(news.latestEventAt()).isEqualTo(endedAt);
          assertThat(news.readAt()).isEmpty();
        });
  }

  @Test
  @DisplayName("Should tell the Household's side when the Profile's own Account ends the share")
  void shouldTellTheHouseholdsSideWhenTheProfilesOwnAccountEndsTheShare() {
    var share = steps.accept(riverside, steps.requestShare(sam, sam.profile(), riverside));

    sharing.endProfileShare(identityOf(sam), share.getId());

    var told =
        endedInRiverside(
            sam.profile(), ProfileShareReader.HOUSEHOLD_ADMIN, ProfileShareEndedBy.PROFILE_SIDE);
    assertThat(endingsAbout(share))
        .extracting(Row::recipient, Row::snapshot)
        .containsExactlyInAnyOrder(
            tuple(account(riverside), told), tuple(account(riversideAdmin), told));
  }

  @Test
  @DisplayName(
      "Should tell the Household's side and no other ProfileManager when a ProfileManager ends the"
          + " share")
  void shouldTellTheHouseholdsSideAndNoOtherProfileManagerWhenAProfileManagerEndsTheShare() {
    var theo = track(authTestSupport.createHouseholdMemberIdentity(sam));
    var rowan = track(authTestSupport.createHouseholdMemberIdentity(riverside));
    var ollie = steps.profileManagedBy("Ollie", sam, sam, theo, rowan);
    var share = steps.accept(riverside, steps.requestShare(sam, ollie, riverside));

    var outcome = sharing.endProfileShare(identityOf(rowan), share.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    var told =
        endedInRiverside(
            ollie, ProfileShareReader.HOUSEHOLD_ADMIN, ProfileShareEndedBy.PROFILE_SIDE);
    assertThat(endingsAbout(share))
        .extracting(Row::recipient, Row::snapshot)
        .containsExactlyInAnyOrder(
            tuple(account(riverside), told), tuple(account(riversideAdmin), told));
  }

  @Test
  @DisplayName(
      "Should end the share for the Household's side when its ender also manages the Profile")
  void shouldEndTheShareForTheHouseholdsSideWhenItsEnderAlsoManagesTheProfile() {
    var ollie = steps.profileManagedBy("Ollie", sam, sam, riversideAdmin);
    var share = steps.accept(riverside, steps.requestShare(sam, ollie, riverside));

    sharing.endProfileShare(identityOf(riversideAdmin), share.getId());

    assertThat(endingsAbout(share))
        .extracting(Row::recipient, Row::snapshot)
        .containsExactly(
            tuple(
                account(sam),
                endedInRiverside(
                    ollie,
                    ProfileShareReader.PROFILE_MANAGER,
                    ProfileShareEndedBy.HOUSEHOLD_SIDE)));
  }

  @Test
  @DisplayName("Should tell both sides, except the ServerAdmin, when a ServerAdmin ends the share")
  void shouldTellBothSidesExceptTheServerAdminWhenAServerAdminEndsTheShare() {
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var ollie = steps.profileManagedBy("Ollie", sam, sam, serverAdmin);
    var share = steps.accept(riverside, steps.requestShare(sam, ollie, riverside));

    var outcome =
        sharing.administrativelyEndProfileShare(
            authTestSupport.freshIdentityOf(serverAdmin), share.getId(), "requested by Sam");

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(endingsAbout(share))
        .extracting(Row::recipient, Row::snapshot)
        .containsExactlyInAnyOrder(
            tuple(
                account(sam),
                endedInRiverside(
                    ollie, ProfileShareReader.PROFILE_MANAGER, ProfileShareEndedBy.SERVER)),
            tuple(
                account(riverside),
                endedInRiverside(
                    ollie, ProfileShareReader.HOUSEHOLD_ADMIN, ProfileShareEndedBy.SERVER)),
            tuple(
                account(riversideAdmin),
                endedInRiverside(
                    ollie, ProfileShareReader.HOUSEHOLD_ADMIN, ProfileShareEndedBy.SERVER)));
  }

  @Test
  @DisplayName(
      "Should give an Account on both sides one Share ended news, as the Profile's manager, when a"
          + " ServerAdmin ends the share")
  void
      shouldGiveAnAccountOnBothSidesOneShareEndedNewsAsTheProfilesManagerWhenAServerAdminEndsTheShare() {
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var ollie = steps.profileManagedBy("Ollie", sam, sam, riversideAdmin);
    var share = steps.accept(riverside, steps.requestShare(sam, ollie, riverside));

    sharing.administrativelyEndProfileShare(
        authTestSupport.freshIdentityOf(serverAdmin), share.getId(), "requested by Sam");

    assertThat(endingsAbout(share))
        .extracting(Row::recipient, Row::snapshot)
        .containsExactlyInAnyOrder(
            tuple(
                account(sam),
                endedInRiverside(
                    ollie, ProfileShareReader.PROFILE_MANAGER, ProfileShareEndedBy.SERVER)),
            tuple(
                account(riverside),
                endedInRiverside(
                    ollie, ProfileShareReader.HOUSEHOLD_ADMIN, ProfileShareEndedBy.SERVER)),
            tuple(
                account(riversideAdmin),
                endedInRiverside(
                    ollie, ProfileShareReader.PROFILE_MANAGER, ProfileShareEndedBy.SERVER)));
  }

  @Test
  @DisplayName(
      "Should tell an Account on both sides as the Household's when another ProfileManager ends the"
          + " share")
  void shouldTellAnAccountOnBothSidesAsTheHouseholdsWhenAnotherProfileManagerEndsTheShare() {
    var rowan = track(authTestSupport.createHouseholdMemberIdentity(riverside));
    var ollie = steps.profileManagedBy("Ollie", sam, sam, rowan, riversideAdmin);
    var share = steps.accept(riverside, steps.requestShare(sam, ollie, riverside));

    var outcome = sharing.endProfileShare(identityOf(rowan), share.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    var told =
        endedInRiverside(
            ollie, ProfileShareReader.HOUSEHOLD_ADMIN, ProfileShareEndedBy.PROFILE_SIDE);
    assertThat(endingsAbout(share))
        .extracting(Row::recipient, Row::snapshot)
        .containsExactlyInAnyOrder(
            tuple(account(riverside), told), tuple(account(riversideAdmin), told));
  }

  @Test
  @DisplayName("Should tell each kind of reader in its own words when a ServerAdmin ends the share")
  void shouldTellEachKindOfReaderInItsOwnWordsWhenAServerAdminEndsTheShare() {
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var theo = track(authTestSupport.createHouseholdMemberIdentity(sam));
    steps.addManager(sam.profile(), theo);
    var share = steps.accept(riverside, steps.requestShare(sam, sam.profile(), riverside));

    var outcome =
        sharing.administrativelyEndProfileShare(
            authTestSupport.freshIdentityOf(serverAdmin), share.getId(), "requested by Sam");

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    var household =
        endedInRiverside(
            sam.profile(), ProfileShareReader.HOUSEHOLD_ADMIN, ProfileShareEndedBy.SERVER);
    assertThat(endingsAbout(share))
        .extracting(Row::recipient, Row::snapshot)
        .containsExactlyInAnyOrder(
            tuple(
                account(sam),
                endedInRiverside(
                    sam.profile(), ProfileShareReader.PROFILE_ACCOUNT, ProfileShareEndedBy.SERVER)),
            tuple(
                account(theo),
                endedInRiverside(
                    sam.profile(), ProfileShareReader.PROFILE_MANAGER, ProfileShareEndedBy.SERVER)),
            tuple(account(riverside), household),
            tuple(account(riversideAdmin), household));
  }

  @Test
  @DisplayName(
      "Should tell the former requester nothing when it stopped managing the Profile before the"
          + " share ended")
  void shouldTellTheFormerRequesterNothingWhenItStoppedManagingTheProfileBeforeTheShareEnded() {
    var theo = track(authTestSupport.createHouseholdMemberIdentity(sam));
    var kai = steps.profileManagedBy("Kai", sam, sam, theo);
    var share = steps.accept(riverside, steps.requestShare(theo, kai, riverside));
    var relinquished = profileManagement.relinquishProfileManagement(identityOf(theo), kai.getId());

    sharing.endProfileShare(identityOf(riverside), share.getId());

    assertThat(relinquished).isInstanceOf(Outcome.Accepted.class);
    assertThat(endingsAbout(share)).extracting(Row::recipient).containsExactly(account(sam));
  }

  @Test
  @DisplayName("Should keep the answer and the end side by side when an accepted share later ends")
  void shouldKeepTheAnswerAndTheEndSideBySideWhenAnAcceptedShareLaterEnds() {
    var ollie = steps.profileManagedBy("Ollie", sam, sam);
    var share = steps.accept(riverside, steps.requestShare(sam, ollie, riverside));

    sharing.endProfileShare(identityOf(riverside), share.getId());

    assertThat(rows.of(account(sam)))
        .extracting(Row::kind)
        .containsExactlyInAnyOrder(ANSWERED, ENDED);
  }

  @Test
  @DisplayName(
      "Should tell both sides of each visit, except the new Account, when a Profile is connected to"
          + " an Account")
  void shouldTellBothSidesOfEachVisitExceptTheNewAccountWhenAProfileIsConnectedToAnAccount() {
    var kai = track(authTestSupport.createIdentity());
    var ollie = steps.profileManagedBy("Ollie", sam, sam);
    var visit = steps.accept(riverside, steps.requestShare(sam, ollie, riverside));
    var waiting = steps.requestShare(sam, ollie, kai);

    var connected = connect(ollie, riverside);

    assertThat(endingsAbout(visit))
        .extracting(Row::recipient, Row::snapshot)
        .containsExactlyInAnyOrder(
            tuple(
                account(sam),
                endedInRiverside(
                    ollie, ProfileShareReader.PROFILE_MANAGER, ProfileShareEndedBy.SERVER)),
            tuple(
                account(riverside),
                endedInRiverside(
                    ollie, ProfileShareReader.HOUSEHOLD_ADMIN, ProfileShareEndedBy.SERVER)),
            tuple(
                account(riversideAdmin),
                endedInRiverside(
                    ollie, ProfileShareReader.HOUSEHOLD_ADMIN, ProfileShareEndedBy.SERVER)));
    assertThat(rows.of(RecipientReference.account(connected))).isEmpty();
    assertThat(rows.about(SubjectReference.profileShare(waiting.getId())))
        .singleElement()
        .satisfies(request -> {
          assertThat(request.kind()).isEqualTo(REQUESTED);
          assertThat(request.resolution()).contains("WITHDRAWN");
        });
  }

  @Test
  @DisplayName(
      "Should tell both sides when an Account transfer ends the share into the Household it leaves")
  void shouldTellBothSidesWhenAnAccountTransferEndsTheShareIntoTheHouseholdItLeaves() {
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var ben = track(authTestSupport.createHouseholdMemberIdentity(riverside));
    var home =
        shareRepository
            .findByProfileIdAndHouseholdIdAndStatus(
                ben.profile().getId(), riverside.household().getId(), ProfileShareStatus.ACTIVE)
            .orElseThrow();

    var outcome =
        accountLifecycle.transferAccount(
            authTestSupport.freshIdentityOf(serverAdmin),
            TransferAccountCommand.builder()
                .accountId(ben.account().getId())
                .destinationHouseholdId(sam.household().getId())
                .sourceHouseholdAccess(SourceHouseholdAccess.END)
                .reason("moved in with Sam")
                .build());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(endingsAbout(home))
        .extracting(Row::recipient, Row::snapshot)
        .containsExactlyInAnyOrder(
            tuple(
                account(ben),
                endedInRiverside(
                    ben.profile(), ProfileShareReader.PROFILE_ACCOUNT, ProfileShareEndedBy.SERVER)),
            tuple(
                account(riverside),
                endedInRiverside(
                    ben.profile(), ProfileShareReader.HOUSEHOLD_ADMIN, ProfileShareEndedBy.SERVER)),
            tuple(
                account(riversideAdmin),
                endedInRiverside(
                    ben.profile(),
                    ProfileShareReader.HOUSEHOLD_ADMIN,
                    ProfileShareEndedBy.SERVER)));
  }

  @ParameterizedTest
  @EnumSource(ProfileDeletion.class)
  @DisplayName(
      "Should dismiss every Notification about a share for every recipient when its Profile is"
          + " deleted")
  void shouldDismissEveryNotificationAboutAShareForEveryRecipientWhenItsProfileIsDeleted(
      ProfileDeletion deletion) {
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var ollie = steps.unsharedProfileManagedBy("Ollie", sam, sam);
    var share = steps.accept(riverside, steps.requestShare(sam, ollie, riverside));
    sharing.endProfileShare(identityOf(riverside), share.getId());
    var subject = SubjectReference.profileShare(share.getId());
    assertThat(rows.about(subject))
        .extracting(Row::kind)
        .containsExactlyInAnyOrder(REQUESTED, REQUESTED, ANSWERED, ENDED);

    Outcome<?, ?> outcome =
        switch (deletion) {
          case BY_ITS_SOLE_MANAGER ->
              profileAdministration.deleteProfile(
                  authTestSupport.freshIdentityOf(sam), ollie.getId());
          case BY_A_SERVER_ADMIN ->
              profileLifecycle.administrativelyDeleteProfile(
                  authTestSupport.freshIdentityOf(serverAdmin), ollie.getId(), "a duplicate");
          case WITH_ITS_HOUSEHOLD ->
              householdDeletion.deleteLastAccountAndHousehold(
                  authTestSupport.freshIdentityOf(serverAdmin),
                  DeleteLastAccountAndHouseholdCommand.builder()
                      .householdId(sam.household().getId())
                      .reason("closing")
                      .build());
        };

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(profileRepository.findById(ollie.getId())).isEmpty();
    assertThat(rows.about(subject)).isEmpty();
  }

  /** How a Profile is deleted: each path deletes its shares with it. */
  enum ProfileDeletion {
    BY_ITS_SOLE_MANAGER,
    BY_A_SERVER_ADMIN,
    WITH_ITS_HOUSEHOLD
  }

  @Test
  @DisplayName(
      "Should dismiss every Notification about the shares into a Household when the Household is"
          + " deleted")
  void shouldDismissEveryNotificationAboutTheSharesIntoAHouseholdWhenTheHouseholdIsDeleted() {
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var lakeside = track(authTestSupport.createIdentity());
    var accepted =
        steps.accept(
            lakeside, steps.requestShare(sam, steps.profileManagedBy("Ollie", sam, sam), lakeside));
    var waiting = steps.requestShare(sam, steps.profileManagedBy("Kai", sam, sam), lakeside);
    var elsewhere = steps.requestShare(sam, sam.profile(), riverside);

    var outcome =
        householdDeletion.transferLastAccountAndDeleteHousehold(
            authTestSupport.freshIdentityOf(serverAdmin),
            TransferLastAccountAndDeleteHouseholdCommand.builder()
                .householdId(lakeside.household().getId())
                .destinationHouseholdId(serverAdmin.household().getId())
                .reason("closing")
                .build());

    assertThat(outcome).isEqualTo(Outcome.accepted(lakeside.household().getId()));
    assertThat(rows.about(SubjectReference.profileShare(accepted.getId()))).isEmpty();
    assertThat(rows.about(SubjectReference.profileShare(waiting.getId()))).isEmpty();
    assertThat(requestsAbout(elsewhere)).hasSize(2);
  }

  /** A member of Sam's Household whose Personal Profile has a Content Ceiling, managed by Sam. */
  private TestIdentity memberSupervisedBySam() {
    var member = track(authTestSupport.createHouseholdMemberIdentity(sam));
    steps.addManager(member.profile(), sam);
    giveAContentCeilingTo(member.profile());
    return member;
  }

  private void giveAContentCeilingTo(Profile profile) {
    transactionTemplate.executeWithoutResult(_ -> {
      var stored = profileRepository.findById(profile.getId()).orElseThrow();
      stored.setMaximumAllowedRatingAge(12);
      profileRepository.saveAndFlush(stored);
    });
  }

  private void liftTheLastRestrictionOf(Profile profile) {
    var outcome =
        profileAdministration.removeProfileContentCeiling(
            authTestSupport.freshIdentityOf(sam), profile.getId());
    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(profileRepository.findById(profile.getId()).orElseThrow().isRestricted()).isFalse();
  }

  private void assertWithdrawn(ProfileHouseholdShare shareRequest) {
    assertResolvedWithoutAnAnswer(shareRequest, "WITHDRAWN");
  }

  // Every recipient's request resolves at once, at the instant the share records.
  private void assertResolvedWithoutAnAnswer(
      ProfileHouseholdShare shareRequest, String resolution) {
    var stored = stored(shareRequest);
    var profileName = profileRepository.findById(stored.getProfileId()).orElseThrow().getName();
    assertThat(requestsAbout(shareRequest))
        .hasSize(2)
        .allSatisfy(request -> {
          assertThat(request.resolution()).contains(resolution);
          assertThat(request.resolvedAt()).contains(stored.getDecidedAt());
          assertThat(request.snapshot())
              .isEqualTo(
                  document(new ProfileShareRequestedSnapshot(profileName, Optional.empty())));
        });
  }

  /** Every column of each copy about the share, as text, without the copy's own recipient. */
  private List<String> storedCopiesAbout(UUID shareId) {
    return dsl.fetch(
            "SELECT recipient_id::text, row_to_json(n)::text FROM notification n WHERE subject_id = ?",
            shareId)
        .map(copy -> copy.get(1, String.class).replace(copy.get(0, String.class), ""));
  }

  /** Runs the operation as the Account, as its client sends it, and answers the value at path. */
  private String graphql(TestIdentity account, String path, String operation) throws Exception {
    var body =
        mockMvc
            .perform(graphqlRequest(authTestSupport.accountBearer(account), operation))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return JsonPath.read(body, path);
  }

  private ProfileHouseholdShare stored(ProfileHouseholdShare share) {
    return shareRepository.findById(share.getId()).orElseThrow();
  }

  private List<Row> requestsAbout(ProfileHouseholdShare share) {
    return rows.about(SubjectReference.profileShare(share.getId())).stream()
        .filter(row -> row.kind().equals(REQUESTED))
        .toList();
  }

  private List<Row> answersAbout(ProfileHouseholdShare share) {
    return rows.about(SubjectReference.profileShare(share.getId())).stream()
        .filter(row -> row.kind().equals(ANSWERED))
        .toList();
  }

  private List<Row> endingsAbout(ProfileHouseholdShare share) {
    return rows.about(SubjectReference.profileShare(share.getId())).stream()
        .filter(row -> row.kind().equals(ENDED))
        .toList();
  }

  private JsonNode answeredByRiverside(
      Profile profile, ProfileShareReader reader, ProfileShareAnswer answer) {
    return document(
        new ProfileShareAnsweredSnapshot(
            profile.getName(), riverside.household().getName(), reader, answer));
  }

  private JsonNode endedInRiverside(
      Profile profile, ProfileShareReader reader, ProfileShareEndedBy endedBy) {
    return document(
        new ProfileShareEndedSnapshot(
            profile.getName(), riverside.household().getName(), reader, endedBy));
  }

  private UUID connect(Profile profile, TestIdentity requestedAgainFrom) {
    var connected =
        connections.connect(
            profile, track(authTestSupport.createAdminIdentity()), requestedAgainFrom);
    connectedAccountIds.add(connected);
    return connected;
  }

  private AuthenticatedIdentity identityOf(TestIdentity identity) {
    return authTestSupport.identityOf(identity);
  }

  private static RecipientReference account(TestIdentity identity) {
    return RecipientReference.account(identity.account().getId());
  }

  private TestIdentity track(TestIdentity identity) {
    identities.add(identity);
    return identity;
  }
}
