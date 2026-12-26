package com.streamarr.server.services.notification;

import static com.streamarr.server.fixtures.ShareNewsFixture.answeredShare;
import static com.streamarr.server.support.GraphQlResults.firstErrorCode;
import static com.streamarr.server.support.GraphQlTestSupport.graphqlRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileManagerInvitation;
import com.streamarr.server.domain.auth.SourceHouseholdAccess;
import com.streamarr.server.domain.notification.ChangedNotification;
import com.streamarr.server.domain.notification.DismissalSelector;
import com.streamarr.server.domain.notification.NotificationKind;
import com.streamarr.server.domain.notification.NotificationTell;
import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.domain.notification.ResolvedRequests;
import com.streamarr.server.domain.notification.StoredNotification;
import com.streamarr.server.domain.notification.SubjectReference;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.repositories.auth.AccountInvitationRepository;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileManagerInvitationRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.repositories.notification.JooqNotificationRepository;
import com.streamarr.server.repositories.notification.NotificationRepository;
import com.streamarr.server.services.auth.AccountInvitationService;
import com.streamarr.server.services.auth.ManagerInvitationExpirySweeper;
import com.streamarr.server.services.events.notification.ProfileShareAnswer;
import com.streamarr.server.services.events.notification.SharingNotificationKinds;
import com.streamarr.server.services.events.notification.TellNotificationEvent;
import com.streamarr.server.services.identity.AccountAdministrationService;
import com.streamarr.server.services.identity.AccountLifecycleService;
import com.streamarr.server.services.identity.AccountLifecycleService.TransferAccountCommand;
import com.streamarr.server.services.identity.CredentialIssuanceService;
import com.streamarr.server.services.identity.HouseholdDeletionService;
import com.streamarr.server.services.identity.HouseholdDeletionService.TransferLastAccountAndDeleteHouseholdCommand;
import com.streamarr.server.services.identity.ProfileAdministrationService;
import com.streamarr.server.services.identity.ProfileLifecycleService;
import com.streamarr.server.services.identity.ProfileLifecycleService.TransferProfileCommand;
import com.streamarr.server.services.identity.ProfileManagerAdministrationService;
import com.streamarr.server.services.identity.ProfileSharingService;
import com.streamarr.server.services.identity.ShareRejections;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.notification.events.NotificationsChangedEvent;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import com.streamarr.server.support.ManagerInvitationSteps;
import com.streamarr.server.support.ProfileCastSupport;
import com.streamarr.server.support.ProfileConnections;
import com.streamarr.server.support.ShareSteps;
import com.streamarr.server.support.SpecifiedOnlyNotificationKinds;
import com.streamarr.server.support.SpecifiedOnlyNotificationKinds.HouseholdNewsSnapshot;
import com.streamarr.server.support.SpecifiedOnlyNotificationKinds.UnmatchedItemsSnapshot;
import com.streamarr.server.support.StatementCount;
import com.streamarr.server.support.StoredNotificationRows;
import com.streamarr.server.support.StoredNotificationRows.Row;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Each committed change to an Account's Notifications reaches every open socket of that Account,
 * with the edge the notifications query shows it, read from the Account's own Notifications.
 */
@Tag("IntegrationTest")
@DisplayName("Notifications Subscription Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class NotificationsSubscriptionIT extends AbstractIntegrationTest {

  private static final String FIELD = "notificationsChanged";
  private static final String OPERATION = "notifications";
  private static final String SUBSCRIPTION =
      """
      subscription {
        notificationsChanged {
          unreadNotificationCount
          notifications {
            __typename
            ... on NotificationEdge {
              cursor orderKey
              node {
                __typename id unread message
                ... on RequestNotification { resolution }
                ... on ProfileShareAnsweredNotification { answer }
                ... on ProfileManagerInvitationAnsweredNotification { invitationAnswer: answer }
                ... on ProfileManagementRemovedNotification { profileName }
              }
            }
            ... on RemovedFromList { nodeId }
          }
        }
      }
      """;

  // The same edge fields as SUBSCRIPTION, read through the notifications query.
  private static final String FRESH_QUERY =
      """
      query {
        unreadNotificationCount
        notifications(first: 50) {
          edges {
            __typename cursor orderKey
            node {
              __typename id unread message
              ... on RequestNotification { resolution }
              ... on ProfileShareAnsweredNotification { answer }
              ... on ProfileManagerInvitationAnsweredNotification { invitationAnswer: answer }
              ... on ProfileManagementRemovedNotification { profileName }
            }
          }
        }
      }
      """;

  private static final String MARK =
      """
      mutation {
        markNotificationsRead(input: {notificationIds: [%s]}) { userErrors { __typename } }
      }
      """;

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String CONNECTED_EMAIL = "ollie.connected@example.com";

  @LocalServerPort private int port;
  @Autowired private MockMvc mockMvc;
  @Autowired private ProfileSharingService sharing;
  @Autowired private AccountLifecycleService accountLifecycle;
  @Autowired private AccountAdministrationService accountAdministration;
  @Autowired private CredentialIssuanceService credentialIssuance;
  @Autowired private AccountInvitationService accountInvitations;
  @Autowired private AccountInvitationRepository invitationRepository;
  @Autowired private ProfileManagerAdministrationService profileManagement;
  @Autowired private ProfileManagerInvitationRepository managerInvitationRepository;
  @Autowired private ManagerInvitationExpirySweeper invitationExpirySweeper;
  @Autowired private ProfileAdministrationService profileAdministration;
  @Autowired private ProfileLifecycleService profileLifecycle;
  @Autowired private HouseholdDeletionService householdDeletion;
  @Autowired private NotificationService notificationService;
  @Autowired private ProfileRepository profileRepository;
  @Autowired private ProfileManagerRepository profileManagerRepository;
  @Autowired private ProfileHouseholdShareRepository shareRepository;
  @Autowired private UserAccountRepository userAccountRepository;
  @Autowired private ApplicationEventPublisher eventPublisher;
  @Autowired private DSLContext dsl;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private ProfileCastSupport cast;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private StatementCount statementCount;

  @Autowired private UnreadCountFailures unreadCountFailures;

  private final List<TestIdentity> identities = new ArrayList<>();
  private final List<GraphQlTransportWsTestClient> sockets = new ArrayList<>();
  private ActiveSubscriptions activeSubscriptions;
  private TestIdentity sam;
  private TestIdentity theo;
  private TestIdentity riverside;
  private TestIdentity riversideAdmin;
  private ShareSteps steps;
  private ManagerInvitationSteps invitations;
  private ProfileConnections connections;
  private StoredNotificationRows rows;

  @BeforeEach
  void setUp() {
    rows = new StoredNotificationRows(dsl);
    activeSubscriptions = new ActiveSubscriptions(meterRegistry);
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
    invitations =
        ManagerInvitationSteps.builder()
            .management(profileManagement)
            .auth(authTestSupport)
            .invitations(managerInvitationRepository)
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
    sam = track(authTestSupport.createIdentity());
    theo = track(authTestSupport.createHouseholdMemberIdentity(sam));
    riverside = track(authTestSupport.createIdentity());
    riversideAdmin =
        steps.promoted(track(authTestSupport.createHouseholdMemberIdentity(riverside)));
  }

  @AfterEach
  void tearDown() {
    sockets.forEach(GraphQlTransportWsTestClient::close);
    activeSubscriptions.awaitNoneActive();
    connections.deleteConnected();
    rows.deleteOf(identities.stream().map(NotificationsSubscriptionIT::accountOf).toList());
    managerInvitationRepository.deleteAll();
    identities.reversed().forEach(authTestSupport::deleteIdentity);
  }

  @Test
  @DisplayName(
      "Should deliver the new Notification request and then its resolution when a share request is"
          + " sent and declined")
  void
      shouldDeliverTheNewNotificationRequestAndThenItsResolutionWhenAShareRequestIsSentAndDeclined()
          throws Exception {
    var socket = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));

    var shareRequest = steps.requestShare(sam, kai(), riverside);
    var made = nextChange(socket);
    assertMatchesAFreshQuery(made, riversideAdmin);
    sharing.declineProfileShare(authTestSupport.identityOf(riverside), shareRequest.getId());
    var resolved = nextChange(socket);

    var request = requestFor(riversideAdmin, shareRequest);
    assertThat(made.path("unreadNotificationCount").asInt()).isEqualTo(1);
    assertThat(changedId(made)).isEqualTo(request.id().toString());
    assertThat(nodeOf(made).path("__typename").asString())
        .isEqualTo("ProfileShareRequestedNotification");
    assertThat(nodeOf(made).path("unread").asBoolean()).isTrue();
    assertThat(onlyChange(made).path("cursor").asString()).isNotEmpty();
    assertThat(resolved.path("unreadNotificationCount").asInt()).isZero();
    assertThat(nodeOf(resolved).path("unread").asBoolean()).isFalse();
    assertThat(nodeOf(resolved).path("resolution").asString()).isEqualTo("DECIDED");
    assertMatchesAFreshQuery(resolved, riversideAdmin);
  }

  @Test
  @DisplayName(
      "Should deliver the answer to the Profile's side and the decision to the Household's side"
          + " when a share request is accepted")
  void shouldDeliverTheAnswerAndTheDecisionWhenAShareRequestIsAccepted() throws Exception {
    var shareRequest =
        steps.requestShare(sam, steps.profileManagedBy("Kai", sam, sam, theo), riverside);
    var profileSide = subscribedSocket(authTestSupport.accountBearer(theo));
    var householdSide = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));

    steps.accept(riverside, shareRequest);

    var answered = nextChange(profileSide);
    assertThat(nodeOf(answered).path("answer").asString()).isEqualTo("ACCEPTED");
    assertMatchesAFreshQuery(answered, theo);
    var decided = nextChange(householdSide);
    assertThat(nodeOf(decided).path("resolution").asString()).isEqualTo("DECIDED");
    assertMatchesAFreshQuery(decided, riversideAdmin);
  }

  @Test
  @DisplayName(
      "Should deliver the Notification request's withdrawal when its acceptance finds the Account"
          + " that sent the share request no longer authorized")
  void
      shouldDeliverTheNotificationRequestsWithdrawalWhenItsAcceptanceFindsTheRequesterNoLongerAuthorized()
          throws Exception {
    var shareRequest =
        steps.requestShare(theo, steps.profileManagedBy("Kai", sam, sam, theo), riverside);
    var socket = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));
    // Disabled in the database alone, so the share request still waits when the Household accepts
    // it.
    var requester = userAccountRepository.findById(theo.account().getId()).orElseThrow();
    requester.setEnabled(false);
    userAccountRepository.saveAndFlush(requester);

    var outcome =
        sharing.acceptProfileShare(authTestSupport.identityOf(riverside), shareRequest.getId());

    assertThat(outcome).isEqualTo(Outcome.rejected(new ShareRejections.ShareRequestInvalidated()));
    assertWithdrawn(nextChange(socket), riversideAdmin, shareRequest);
  }

  @Test
  @DisplayName(
      "Should deliver the Notification request's withdrawal when its share request is canceled")
  void shouldDeliverTheNotificationRequestsWithdrawalWhenItsShareRequestIsCanceled()
      throws Exception {
    var shareRequest = steps.requestShare(sam, kai(), riverside);
    var socket = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));

    sharing.cancelProfileShare(authTestSupport.identityOf(sam), shareRequest.getId());

    var withdrawn = nextChange(socket);
    assertThat(nodeOf(withdrawn).path("resolution").asString()).isEqualTo("WITHDRAWN");
    assertMatchesAFreshQuery(withdrawn, riversideAdmin);
  }

  @Test
  @DisplayName(
      "Should deliver the older Notification request's withdrawal with the new Notification request"
          + " in one change when a new share request replaces it")
  void
      shouldDeliverTheOlderNotificationRequestsWithdrawalWithTheNewNotificationRequestWhenANewShareRequestReplacesIt()
          throws Exception {
    var kai = kai();
    var older = steps.requestShare(sam, kai, riverside);
    var socket = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));

    var newer = steps.requestShare(sam, kai, riverside);

    var replaced = nextChange(socket);
    assertThat(
            replaced
                .path("notifications")
                .valueStream()
                .map(change ->
                    tuple(idOf(change), textOrNull(change.path("node").path("resolution")))))
        .containsExactly(
            tuple(requestFor(riversideAdmin, older).id().toString(), "WITHDRAWN"),
            tuple(requestFor(riversideAdmin, newer).id().toString(), null));
    assertMatchesAFreshQuery(replaced, riversideAdmin);
  }

  @Test
  @DisplayName(
      "Should deliver the end to the Profile's side when the Household's side ends the share")
  void shouldDeliverTheEndToTheProfilesSideWhenTheHouseholdsSideEndsTheShare() throws Exception {
    var share =
        steps.accept(
            riverside,
            steps.requestShare(sam, steps.profileManagedBy("Kai", sam, sam, theo), riverside));
    var socket = subscribedSocket(authTestSupport.accountBearer(theo));

    sharing.endProfileShare(authTestSupport.identityOf(riversideAdmin), share.getId());

    var ended = nextChange(socket);
    assertThat(nodeOf(ended).path("__typename").asString())
        .isEqualTo("ProfileShareEndedNotification");
    assertMatchesAFreshQuery(ended, theo);
  }

  @Test
  @DisplayName(
      "Should deliver the end to the Household's side when the Profile's side ends the share")
  void shouldDeliverTheEndToTheHouseholdsSideWhenTheProfilesSideEndsTheShare() throws Exception {
    var share = steps.accept(riverside, steps.requestShare(sam, sam.profile(), riverside));
    var socket = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));

    sharing.endProfileShare(authTestSupport.identityOf(sam), share.getId());

    var ended = nextChange(socket);
    assertThat(nodeOf(ended).path("__typename").asString())
        .isEqualTo("ProfileShareEndedNotification");
    assertMatchesAFreshQuery(ended, riversideAdmin);
  }

  @Test
  @DisplayName(
      "Should deliver the end to the Household an Account leaves when its transfer ends the share"
          + " into it")
  void shouldDeliverTheEndToTheHouseholdAnAccountLeavesWhenItsTransferEndsTheShareIntoIt()
      throws Exception {
    var ben = track(authTestSupport.createHouseholdMemberIdentity(riverside));
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var socket = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));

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
    var ended = nextChange(socket);
    assertThat(nodeOf(ended).path("__typename").asString())
        .isEqualTo("ProfileShareEndedNotification");
    assertMatchesAFreshQuery(ended, riversideAdmin);
  }

  @Test
  @DisplayName("Should deliver the end to both sides when a ServerAdmin ends the share")
  void shouldDeliverTheEndToBothSidesWhenAServerAdminEndsTheShare() throws Exception {
    var share = steps.accept(riverside, steps.requestShare(sam, kai(), riverside));
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var profileSide = subscribedSocket(authTestSupport.accountBearer(sam));
    var householdSide = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));

    sharing.administrativelyEndProfileShare(
        authTestSupport.freshIdentityOf(serverAdmin), share.getId(), "a mistaken share");

    var toldProfileSide = nextChange(profileSide);
    assertThat(nodeOf(toldProfileSide).path("__typename").asString())
        .isEqualTo("ProfileShareEndedNotification");
    assertMatchesAFreshQuery(toldProfileSide, sam);
    var toldHousehold = nextChange(householdSide);
    assertThat(nodeOf(toldHousehold).path("__typename").asString())
        .isEqualTo("ProfileShareEndedNotification");
    assertMatchesAFreshQuery(toldHousehold, riversideAdmin);
  }

  @Test
  @DisplayName(
      "Should deliver the Notification request's withdrawal when the Account that sent the share"
          + " request is disabled")
  void
      shouldDeliverTheNotificationRequestsWithdrawalWhenTheAccountThatSentTheShareRequestIsDisabled()
          throws Exception {
    steps.requestShare(sam, kai(), riverside);
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var socket = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));

    accountAdministration.disableAccount(
        authTestSupport.freshIdentityOf(serverAdmin), sam.account().getId());

    var withdrawn = nextChange(socket);
    assertThat(nodeOf(withdrawn).path("resolution").asString()).isEqualTo("WITHDRAWN");
    assertMatchesAFreshQuery(withdrawn, riversideAdmin);
  }

  @Test
  @DisplayName(
      "Should deliver the request's withdrawal and the end of the share into the Household the"
          + " Profile leaves when the Profile is transferred")
  void shouldDeliverTheWithdrawalAndTheEndOfTheShareItLeavesWhenTheProfileIsTransferred()
      throws Exception {
    var kai = kai();
    var shareRequest = steps.requestShare(sam, kai, riverside);
    var brook = track(authTestSupport.createIdentity());
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var householdLeft = subscribedSocket(authTestSupport.accountBearer(sam));
    var targetHousehold = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));

    var outcome =
        profileLifecycle.transferProfile(
            authTestSupport.freshIdentityOf(serverAdmin),
            TransferProfileCommand.builder()
                .profileId(kai.getId())
                .destinationHouseholdId(brook.household().getId())
                .localManagerAccountId(brook.account().getId())
                .reason("Kai lives with Brook now")
                .build());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertWithdrawn(nextChange(targetHousehold), riversideAdmin, shareRequest);
    var ended = nextChange(householdLeft);
    assertThat(nodeOf(ended).path("__typename").asString())
        .isEqualTo("ProfileShareEndedNotification");
    assertMatchesAFreshQuery(ended, sam);
  }

  @Test
  @DisplayName(
      "Should deliver the Notification request's withdrawal when the manager that sent the share"
          + " request relinquishes management")
  void
      shouldDeliverTheNotificationRequestsWithdrawalWhenTheManagerThatSentTheShareRequestRelinquishesManagement()
          throws Exception {
    var kai = steps.profileManagedBy("Kai", sam, sam, theo);
    var shareRequest = steps.requestShare(theo, kai, riverside);
    var socket = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));

    var outcome =
        profileManagement.relinquishProfileManagement(
            authTestSupport.identityOf(theo), kai.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertWithdrawn(nextChange(socket), riversideAdmin, shareRequest);
  }

  @Test
  @DisplayName(
      "Should deliver the Notification request's withdrawal when the manager that sent the share"
          + " request loses management")
  void
      shouldDeliverTheNotificationRequestsWithdrawalWhenTheManagerThatSentTheShareRequestLosesManagement()
          throws Exception {
    var kai = steps.profileManagedBy("Kai", sam, sam, theo);
    var shareRequest = steps.requestShare(theo, kai, riverside);
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var socket = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));

    var outcome =
        profileManagement.administrativelyRemoveProfileManager(
            authTestSupport.freshIdentityOf(serverAdmin),
            kai.getId(),
            theo.account().getId(),
            "no longer looks after Kai");

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertWithdrawn(nextChange(socket), riversideAdmin, shareRequest);
  }

  @Test
  @DisplayName(
      "Should deliver the Notification request's withdrawal when the Account that sent the share"
          + " request is deleted")
  void
      shouldDeliverTheNotificationRequestsWithdrawalWhenTheAccountThatSentTheShareRequestIsDeleted()
          throws Exception {
    var shareRequest =
        steps.requestShare(theo, steps.profileManagedBy("Kai", sam, sam, theo), riverside);
    var socket = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));

    var outcome = accountLifecycle.deleteMyAccount(authTestSupport.freshIdentityOf(theo), "DELETE");

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertWithdrawn(nextChange(socket), riversideAdmin, shareRequest);
  }

  @Test
  @DisplayName(
      "Should deliver the Notification request's withdrawal when the ServerAdmin that sent the"
          + " share request loses that authority")
  void
      shouldDeliverTheNotificationRequestsWithdrawalWhenTheServerAdminThatSentTheShareRequestLosesThatAuthority()
          throws Exception {
    var requester = track(authTestSupport.createAdminIdentity());
    var shareRequest = steps.requestShare(requester, kai(), riverside);
    var revoker = track(authTestSupport.createAdminIdentity());
    var socket = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));

    var outcome =
        accountAdministration.revokeServerAdmin(
            authTestSupport.freshIdentityOf(revoker), requester.account().getId(), "rotation");

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertWithdrawn(nextChange(socket), riversideAdmin, shareRequest);
  }

  @Test
  @DisplayName(
      "Should deliver each visit's end, each withdrawn request and each new request when a Profile"
          + " is connected to an Account")
  void shouldDeliverEachEndWithdrawalAndNewRequestWhenAProfileIsConnectedToAnAccount()
      throws Exception {
    var brook = track(authTestSupport.createIdentity());
    var ollie = steps.profileManagedBy("Ollie", sam, sam);
    steps.accept(riverside, steps.requestShare(sam, ollie, riverside));
    var waiting = steps.requestShare(sam, ollie, brook);
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var profileSide = subscribedSocket(authTestSupport.accountBearer(sam));
    var householdSide = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));
    var waitedOn = subscribedSocket(authTestSupport.accountBearer(brook));

    connections.connect(ollie, serverAdmin, riverside);

    var toldProfileSide = nextChange(profileSide);
    assertThat(nodeOf(toldProfileSide).path("__typename").asString())
        .isEqualTo("ProfileShareEndedNotification");
    assertMatchesAFreshQuery(toldProfileSide, sam);
    var endedAndRequestedAgain = nextChange(householdSide);
    assertThat(
            endedAndRequestedAgain
                .path("notifications")
                .valueStream()
                .map(change -> change.path("node")))
        .extracting(
            node -> node.path("__typename").asString(), node -> node.path("unread").asBoolean())
        .containsExactlyInAnyOrder(
            tuple("ProfileShareEndedNotification", true),
            tuple("ProfileShareRequestedNotification", true));
    assertMatchesAFreshQuery(endedAndRequestedAgain, riversideAdmin);
    assertWithdrawn(nextChange(waitedOn), brook, waiting);
  }

  @Test
  @DisplayName(
      "Should deliver the Notification request's withdrawal when an Account transfer takes the"
          + " share request to the Profile's new home")
  void
      shouldDeliverTheNotificationRequestsWithdrawalWhenAnAccountTransferTakesTheShareRequestToItsNewHome()
          throws Exception {
    var ben = track(authTestSupport.createHouseholdMemberIdentity(riverside));
    var shareRequest = steps.requestShare(ben, ben.profile(), sam);
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var socket = subscribedSocket(authTestSupport.accountBearer(sam));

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
    assertWithdrawn(nextChange(socket), sam, shareRequest);
  }

  @Test
  @DisplayName(
      "Should deliver the Notification request's withdrawal when deleting a Household moves its"
          + " final Account into the Household its share request was sent to")
  void
      shouldDeliverTheNotificationRequestsWithdrawalWhenDeletingAHouseholdMovesItsFinalAccountIntoTheHouseholdOfItsShareRequest()
          throws Exception {
    var brook = track(authTestSupport.createIdentity());
    var shareRequest = steps.requestShare(brook, brook.profile(), sam);
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var socket = subscribedSocket(authTestSupport.accountBearer(sam));

    var outcome =
        householdDeletion.transferLastAccountAndDeleteHousehold(
            authTestSupport.freshIdentityOf(serverAdmin),
            TransferLastAccountAndDeleteHouseholdCommand.builder()
                .householdId(brook.household().getId())
                .destinationHouseholdId(sam.household().getId())
                .reason("Brook moved in with Sam")
                .build());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertWithdrawn(nextChange(socket), sam, shareRequest);
  }

  @Test
  @DisplayName(
      "Should deliver one change to each recipient, taking only its own Notifications off the list,"
          + " when deleting a Profile dismisses what was said about it and its shares")
  void shouldDeliverOneChangeToEachRecipientWhenDeletingAProfileDismissesWhatWasSaidAboutIt() {
    var kai = kai();
    var ended = steps.accept(riverside, steps.requestShare(sam, kai, riverside));
    sharing.endProfileShare(authTestSupport.identityOf(riversideAdmin), ended.getId());
    steps.requestShare(sam, kai, riverside);
    var samsLost = idsOf(sam);
    var adminsLost = idsOf(riversideAdmin);
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var profileSide = subscribedSocket(authTestSupport.accountBearer(sam));
    var householdSide = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));

    var outcome =
        profileLifecycle.administrativelyDeleteProfile(
            authTestSupport.freshIdentityOf(serverAdmin), kai.getId(), "a duplicate");

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertDismissed(nextChange(profileSide), samsLost);
    assertDismissed(nextChange(householdSide), adminsLost);
    var sentinel = tellSentinel(sam, riversideAdmin);
    assertThat(changedId(nextChange(profileSide)))
        .isEqualTo(sentinel.get(accountOf(sam)).toString());
    assertThat(changedId(nextChange(householdSide)))
        .isEqualTo(sentinel.get(accountOf(riversideAdmin)).toString());
  }

  @Test
  @DisplayName(
      "Should push no Share ended news, only the dismissal of what the Profile's side was told,"
          + " when deleting a Household ends its shares")
  void shouldPushNoShareEndedNewsWhenDeletingAHouseholdEndsItsShares() {
    var lakeside = track(authTestSupport.createIdentity());
    var share = steps.accept(lakeside, steps.requestShare(sam, kai(), lakeside));
    var told = requestFor(sam, share).id().toString();
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var profileSide = subscribedSocket(authTestSupport.accountBearer(sam));

    var outcome =
        householdDeletion.transferLastAccountAndDeleteHousehold(
            authTestSupport.freshIdentityOf(serverAdmin),
            TransferLastAccountAndDeleteHouseholdCommand.builder()
                .householdId(lakeside.household().getId())
                .destinationHouseholdId(serverAdmin.household().getId())
                .reason("closing")
                .build());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertDismissed(nextChange(profileSide), List.of(told));
    var sentinel = tellSentinel(sam);
    assertThat(changedId(nextChange(profileSide)))
        .isEqualTo(sentinel.get(accountOf(sam)).toString());
  }

  @Test
  @DisplayName(
      "Should push no Share ended news, only the dismissal of what each side was told, when"
          + " deleting a Profile ends its shares")
  void shouldPushNoShareEndedNewsWhenDeletingAProfileEndsItsShares() {
    var kai = kai();
    var share = steps.accept(riverside, steps.requestShare(sam, kai, riverside));
    var toldProfileSide = requestFor(sam, share).id().toString();
    var toldHouseholdSide = requestFor(riversideAdmin, share).id().toString();
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var profileSide = subscribedSocket(authTestSupport.accountBearer(sam));
    var householdSide = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));

    var outcome =
        profileLifecycle.administrativelyDeleteProfile(
            authTestSupport.freshIdentityOf(serverAdmin), kai.getId(), "a duplicate");

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertDismissed(nextChange(profileSide), List.of(toldProfileSide));
    assertDismissed(nextChange(householdSide), List.of(toldHouseholdSide));
    var sentinel = tellSentinel(sam, riversideAdmin);
    assertThat(changedId(nextChange(profileSide)))
        .isEqualTo(sentinel.get(accountOf(sam)).toString());
    assertThat(changedId(nextChange(householdSide)))
        .isEqualTo(sentinel.get(accountOf(riversideAdmin)).toString());
  }

  @Test
  @DisplayName(
      "Should deliver one Share ended news to an Account on both sides when a ServerAdmin ends the"
          + " share")
  void shouldDeliverOneShareEndedNewsToAnAccountOnBothSidesWhenAServerAdminEndsTheShare()
      throws Exception {
    var ollie = steps.profileManagedBy("Ollie", sam, sam, riversideAdmin);
    var share = steps.accept(riverside, steps.requestShare(sam, ollie, riverside));
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var bothSides = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));

    sharing.administrativelyEndProfileShare(
        authTestSupport.freshIdentityOf(serverAdmin), share.getId(), "a mistaken share");

    var ended = nextChange(bothSides);
    assertThat(nodeOf(ended).path("__typename").asString())
        .isEqualTo("ProfileShareEndedNotification");
    assertMatchesAFreshQuery(ended, riversideAdmin);
    var sentinel = tellSentinel(riversideAdmin);
    assertThat(changedId(nextChange(bothSides)))
        .isEqualTo(sentinel.get(accountOf(riversideAdmin)).toString());
  }

  @Test
  @DisplayName(
      "Should deliver the dismissal of its waiting request when a HouseholdAdmin is demoted")
  void shouldDeliverTheDismissalWhenAHouseholdAdminIsDemoted() {
    var shareRequest = steps.requestShare(sam, kai(), riverside);
    var request = requestFor(riversideAdmin, shareRequest);
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var socket = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));

    var outcome =
        accountAdministration.revokeHouseholdAdmin(
            authTestSupport.freshIdentityOf(serverAdmin), riversideAdmin.account().getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    var dismissed = nextChange(socket);
    assertThat(changedId(dismissed)).isEqualTo(request.id().toString());
    assertThat(isRemoved(onlyChange(dismissed))).isTrue();
    assertThat(dismissed.path("unreadNotificationCount").asInt()).isZero();
    assertThat(requestFor(riverside, shareRequest).resolution()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should deliver the dismissal of its waiting request when a HouseholdAdmin's Account moves to"
          + " another Household")
  void shouldDeliverTheDismissalWhenAHouseholdAdminsAccountMovesToAnotherHousehold() {
    var shareRequest = steps.requestShare(sam, kai(), riverside);
    var request = requestFor(riversideAdmin, shareRequest);
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var socket = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));

    var outcome =
        accountLifecycle.transferAccount(
            authTestSupport.freshIdentityOf(serverAdmin),
            TransferAccountCommand.builder()
                .accountId(riversideAdmin.account().getId())
                .destinationHouseholdId(sam.household().getId())
                .sourceHouseholdAccess(SourceHouseholdAccess.KEEP_AS_VISITOR)
                .reason("moved in with Sam")
                .build());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    var dismissed = nextChange(socket);
    assertThat(changedId(dismissed)).isEqualTo(request.id().toString());
    assertThat(isRemoved(onlyChange(dismissed))).isTrue();
    assertThat(dismissed.path("unreadNotificationCount").asInt()).isZero();
    assertThat(requestFor(riverside, shareRequest).resolution()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should deliver the request, then its decision, and the answer to the inviter when an"
          + " invitation is accepted")
  void shouldDeliverTheRequestThenItsDecisionAndTheAnswerToTheInviterWhenAnInvitationIsAccepted()
      throws Exception {
    var mara = track(authTestSupport.createIdentity());
    var invited = subscribedSocket(authTestSupport.accountBearer(mara));
    var inviter = subscribedSocket(authTestSupport.accountBearer(sam));

    var invitation = invitations.invite(sam, alex(), mara.account().getEmail()).invitation();
    var made = nextChange(invited);
    assertThat(changedId(made)).isEqualTo(toldAbout(mara, invitation).id().toString());
    assertThat(nodeOf(made).path("__typename").asString())
        .isEqualTo("ProfileManagerInvitationReceivedNotification");
    assertThat(made.path("unreadNotificationCount").asInt()).isEqualTo(1);
    assertMatchesAFreshQuery(made, mara);
    var outcome =
        profileManagement.acceptManagerInvitation(
            authTestSupport.identityOf(mara), invitation.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    var decided = nextChange(invited);
    assertThat(changedId(decided)).isEqualTo(changedId(made));
    assertThat(nodeOf(decided).path("resolution").asString()).isEqualTo("DECIDED");
    assertThat(decided.path("unreadNotificationCount").asInt()).isZero();
    assertMatchesAFreshQuery(decided, mara);
    var answered = nextChange(inviter);
    assertThat(changedId(answered)).isEqualTo(toldAbout(sam, invitation).id().toString());
    assertThat(nodeOf(answered).path("__typename").asString())
        .isEqualTo("ProfileManagerInvitationAnsweredNotification");
    assertThat(nodeOf(answered).path("invitationAnswer").asString()).isEqualTo("ACCEPTED");
    assertThat(answered.path("unreadNotificationCount").asInt()).isEqualTo(1);
    assertMatchesAFreshQuery(answered, sam);
  }

  @Test
  @DisplayName(
      "Should deliver the decision and the answer to the inviter when an invitation is declined")
  void shouldDeliverTheDecisionAndTheAnswerToTheInviterWhenAnInvitationIsDeclined()
      throws Exception {
    var mara = track(authTestSupport.createIdentity());
    var invitation = invitations.invite(sam, alex(), mara.account().getEmail()).invitation();
    var invited = subscribedSocket(authTestSupport.accountBearer(mara));
    var inviter = subscribedSocket(authTestSupport.accountBearer(sam));

    var outcome =
        profileManagement.declineManagerInvitation(
            authTestSupport.identityOf(mara), invitation.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    var decided = nextChange(invited);
    assertThat(changedId(decided)).isEqualTo(toldAbout(mara, invitation).id().toString());
    assertThat(nodeOf(decided).path("resolution").asString()).isEqualTo("DECIDED");
    assertThat(decided.path("unreadNotificationCount").asInt()).isZero();
    assertMatchesAFreshQuery(decided, mara);
    var answered = nextChange(inviter);
    assertThat(changedId(answered)).isEqualTo(toldAbout(sam, invitation).id().toString());
    assertThat(nodeOf(answered).path("invitationAnswer").asString()).isEqualTo("DECLINED");
    assertThat(answered.path("unreadNotificationCount").asInt()).isEqualTo(1);
    assertMatchesAFreshQuery(answered, sam);
  }

  @Test
  @DisplayName(
      "Should deliver the request's withdrawal when the manager that sent the invitation"
          + " relinquishes management")
  void shouldDeliverTheRequestsWithdrawalWhenTheManagerThatSentTheInvitationRelinquishesManagement()
      throws Exception {
    var mara = track(authTestSupport.createIdentity());
    var alex = steps.profileManagedBy("Alex", sam, sam, theo);
    var invitation = invitations.invite(theo, alex, mara.account().getEmail()).invitation();
    var socket = subscribedSocket(authTestSupport.accountBearer(mara));

    var outcome =
        profileManagement.relinquishProfileManagement(
            authTestSupport.identityOf(theo), alex.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertInvitationWithdrawn(nextChange(socket), mara, invitation);
  }

  @Test
  @DisplayName(
      "Should deliver the older request's withdrawal with the new request in one change when a new"
          + " invitation replaces it")
  void
      shouldDeliverTheOlderRequestsWithdrawalWithTheNewRequestInOneChangeWhenANewInvitationReplacesIt()
          throws Exception {
    var mara = track(authTestSupport.createIdentity());
    var alex = alex();
    var older = invitations.invite(sam, alex, mara.account().getEmail()).invitation();
    var socket = subscribedSocket(authTestSupport.accountBearer(mara));

    var newer = invitations.invite(sam, alex, mara.account().getEmail()).invitation();

    var replaced = nextChange(socket);
    assertThat(
            replaced
                .path("notifications")
                .valueStream()
                .map(change ->
                    tuple(idOf(change), textOrNull(change.path("node").path("resolution")))))
        .containsExactly(
            tuple(toldAbout(mara, older).id().toString(), "WITHDRAWN"),
            tuple(toldAbout(mara, newer).id().toString(), null));
    assertThat(replaced.path("unreadNotificationCount").asInt()).isEqualTo(1);
    assertMatchesAFreshQuery(replaced, mara);
  }

  @Test
  @DisplayName("Should deliver the request's withdrawal when its invitation is canceled")
  void shouldDeliverTheRequestsWithdrawalWhenItsInvitationIsCanceled() throws Exception {
    var mara = track(authTestSupport.createIdentity());
    var invitation = invitations.invite(sam, alex(), mara.account().getEmail()).invitation();
    var socket = subscribedSocket(authTestSupport.accountBearer(mara));

    var outcome =
        profileManagement.cancelManagerInvitation(
            authTestSupport.identityOf(sam), invitation.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertInvitationWithdrawn(nextChange(socket), mara, invitation);
  }

  @ParameterizedTest
  @EnumSource(InviteeChange.class)
  @DisplayName(
      "Should deliver the request's withdrawal when its Account becomes ineligible or is granted"
          + " management")
  void shouldDeliverTheRequestsWithdrawalWhenItsAccountBecomesIneligibleOrIsGrantedManagement(
      InviteeChange change) throws Exception {
    var alex = alex();
    var invitation = invitations.invite(sam, alex, theo.account().getEmail()).invitation();
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var socket = subscribedSocket(authTestSupport.accountBearer(theo));

    var outcome =
        switch (change) {
          case BECAME_INELIGIBLE -> {
            // A restricted Profile needs an eligible manager besides its own Account.
            cast.grant(sam, theo.profile());
            yield profileAdministration.setProfileContentCeiling(
                authTestSupport.freshIdentityOf(serverAdmin), theo.profile().getId(), 12);
          }
          case GRANTED_MANAGEMENT ->
              profileManagement.administrativelyGrantProfileManager(
                  authTestSupport.freshIdentityOf(serverAdmin),
                  alex.getId(),
                  theo.account().getId(),
                  "looks after Alex");
        };

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertInvitationWithdrawn(nextChange(socket), theo, invitation);
  }

  /** What becomes of an invited Account that ends its invitation for it alone. */
  enum InviteeChange {
    BECAME_INELIGIBLE,
    GRANTED_MANAGEMENT
  }

  @Test
  @DisplayName(
      "Should deliver the request's withdrawal when the invitation's Profile is connected to an"
          + " Account")
  void shouldDeliverTheRequestsWithdrawalWhenTheInvitationsProfileIsConnectedToAnAccount()
      throws Exception {
    var mara = track(authTestSupport.createIdentity());
    var alex = alex();
    var invitation = invitations.invite(sam, alex, mara.account().getEmail()).invitation();
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var socket = subscribedSocket(authTestSupport.accountBearer(mara));

    connections.connect(alex, serverAdmin);

    assertInvitationWithdrawn(nextChange(socket), mara, invitation);
  }

  @Test
  @DisplayName("Should deliver the request's expiry when the sweep stores the invitation's expiry")
  void shouldDeliverTheRequestsExpiryWhenTheSweepStoresTheInvitationsExpiry() throws Exception {
    var mara = track(authTestSupport.createIdentity());
    var invitation = invitations.invite(sam, alex(), mara.account().getEmail()).invitation();
    var socket = subscribedSocket(authTestSupport.accountBearer(mara));

    invitations.lapse(invitation);
    invitationExpirySweeper.sweep();

    var expired = nextChange(socket);
    assertThat(changedId(expired)).isEqualTo(toldAbout(mara, invitation).id().toString());
    assertThat(nodeOf(expired).path("resolution").asString()).isEqualTo("EXPIRED");
    assertThat(expired.path("unreadNotificationCount").asInt()).isZero();
    assertMatchesAFreshQuery(expired, mara);
  }

  @Test
  @DisplayName(
      "Should deliver the removal and then its update in place when the same Account is removed"
          + " again before reading it")
  void
      shouldDeliverTheRemovalAndThenItsUpdateInPlaceWhenTheSameAccountIsRemovedAgainBeforeReadingIt()
          throws Exception {
    var mara = track(authTestSupport.createIdentity());
    var alex = alex();
    cast.grant(mara, alex);
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var socket = subscribedSocket(authTestSupport.accountBearer(mara));

    invitations.removeManagement(serverAdmin, mara, alex);
    var made = nextChange(socket);
    assertThat(nodeOf(made).path("__typename").asString())
        .isEqualTo("ProfileManagementRemovedNotification");
    assertThat(nodeOf(made).path("profileName").asString()).isEqualTo("Alex");
    assertThat(made.path("unreadNotificationCount").asInt()).isEqualTo(1);
    assertMatchesAFreshQuery(made, mara);
    cast.grant(mara, alex);
    cast.rename(alex, "Alexandra");
    invitations.removeManagement(serverAdmin, mara, alex);

    var updated = nextChange(socket);
    assertThat(changedId(updated)).isEqualTo(changedId(made));
    assertThat(nodeOf(updated).path("profileName").asString()).isEqualTo("Alexandra");
    assertThat(updated.path("unreadNotificationCount").asInt()).isEqualTo(1);
    assertMatchesAFreshQuery(updated, mara);
  }

  @Test
  @DisplayName(
      "Should deliver the dismissal of every invitation Notification when its Profile is deleted")
  void shouldDeliverTheDismissalOfEveryInvitationNotificationWhenItsProfileIsDeleted() {
    var mara = track(authTestSupport.createIdentity());
    var alex = alex();
    var answered = invitations.invite(sam, alex, mara.account().getEmail()).invitation();
    assertThat(
            profileManagement.declineManagerInvitation(
                authTestSupport.identityOf(mara), answered.getId()))
        .isInstanceOf(Outcome.Accepted.class);
    var waiting = invitations.invite(sam, alex, mara.account().getEmail()).invitation();
    var invitedLost =
        List.of(
            toldAbout(mara, answered).id().toString(), toldAbout(mara, waiting).id().toString());
    var inviterLost = List.of(toldAbout(sam, answered).id().toString());
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var invited = subscribedSocket(authTestSupport.accountBearer(mara));
    var inviter = subscribedSocket(authTestSupport.accountBearer(sam));

    var outcome =
        profileLifecycle.administrativelyDeleteProfile(
            authTestSupport.freshIdentityOf(serverAdmin), alex.getId(), "a duplicate");

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertDismissed(nextChange(invited), invitedLost);
    assertDismissed(nextChange(inviter), inviterLost);
    var sentinel = tellSentinel(mara, sam);
    assertThat(changedId(nextChange(invited))).isEqualTo(sentinel.get(accountOf(mara)).toString());
    assertThat(changedId(nextChange(inviter))).isEqualTo(sentinel.get(accountOf(sam)).toString());
  }

  @Test
  @DisplayName(
      "Should deliver the mark to every open socket of the Account when its recipient marks the"
          + " news read")
  void shouldDeliverTheMarkToEveryOpenSocketOfTheAccountWhenItsRecipientMarksTheNewsRead()
      throws Exception {
    var shareRequest =
        steps.requestShare(sam, steps.profileManagedBy("Kai", sam, sam, theo), riverside);
    steps.accept(riverside, shareRequest);
    var news = requestFor(theo, shareRequest);
    var phone = subscribedSocket(authTestSupport.accountBearer(theo));
    var laptop = subscribedSocket(authTestSupport.accountBearer(theo));

    notificationService.markNotificationsRead(authTestSupport.identityOf(theo), List.of(news.id()));

    var onPhone = nextChange(phone);
    var onLaptop = nextChange(laptop);
    assertThat(List.of(onPhone, onLaptop))
        .hasSize(2)
        .allSatisfy(marked -> {
          assertThat(changedId(marked)).isEqualTo(news.id().toString());
          assertThat(nodeOf(marked).path("__typename").asString())
              .isEqualTo("ProfileShareAnsweredNotification");
          assertThat(nodeOf(marked).path("unread").asBoolean()).isFalse();
          assertThat(marked.path("unreadNotificationCount").asInt()).isZero();
        });
    assertMatchesAFreshQuery(onPhone, theo);
    assertMatchesAFreshQuery(onLaptop, theo);
  }

  @Test
  @DisplayName(
      "Should deliver one change with every Notification marked when its recipient marks several"
          + " read")
  void shouldDeliverOneChangeWithEveryNotificationMarkedWhenItsRecipientMarksSeveralRead()
      throws Exception {
    var kai = newsFor(theo, "Kai");
    var ollie = newsFor(theo, "Ollie");
    var socket = subscribedSocket(authTestSupport.accountBearer(theo));

    markRead(theo, kai, ollie);

    var marked = nextChange(socket);
    assertThat(marked.path("notifications").valueStream().map(NotificationsSubscriptionIT::idOf))
        .containsExactlyInAnyOrder(kai.id().toString(), ollie.id().toString());
    assertThat(marked.path("unreadNotificationCount").asInt()).isZero();
    assertMatchesAFreshQuery(marked, theo);
    var sentinel = newsFor(theo, "Ash");
    assertThat(changedId(nextChange(socket))).isEqualTo(sentinel.id().toString());
  }

  @Test
  @DisplayName(
      "Should run as many statements for one Notification as for three when pushing one change")
  void shouldRunAsManyStatementsForOneNotificationAsForThreeWhenPushingOneChange()
      throws Exception {
    var kai = newsFor(theo, "Kai");
    var ollie = newsFor(theo, "Ollie");
    var ash = newsFor(theo, "Ash");
    var socket = subscribedSocket(authTestSupport.accountBearer(theo));

    var forOne = statementCount.statementsWhile(() -> assertPushed(socket, kai));
    var forThree = statementCount.statementsWhile(() -> assertPushed(socket, kai, ollie, ash));

    assertThat(forThree).isEqualTo(forOne);
  }

  @Test
  @DisplayName("Should deliver nothing when no Notification among the ids becomes read")
  void shouldDeliverNothingWhenNoNotificationAmongTheIdsBecomesRead() throws Exception {
    var kai = newsFor(theo, "Kai");
    var socket = subscribedSocket(authTestSupport.accountBearer(theo));
    markRead(theo, kai);
    assertThat(changedId(nextChange(socket))).isEqualTo(kai.id().toString());

    markRead(
        theo, kai, requestFor(sam, shareRepository.findById(kai.subject().id()).orElseThrow()));
    var sentinel = newsFor(theo, "Ash");

    assertThat(changedId(nextChange(socket))).isEqualTo(sentinel.id().toString());
  }

  @Test
  @DisplayName("Should deliver nothing when the recipient marks a request that was decided")
  void shouldDeliverNothingWhenTheRecipientMarksARequestThatWasDecided() throws Exception {
    var shareRequest = steps.requestShare(sam, kai(), riverside);
    sharing.declineProfileShare(authTestSupport.identityOf(riverside), shareRequest.getId());
    var decided = requestFor(riversideAdmin, shareRequest);
    var socket = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));

    markRead(riversideAdmin, decided);
    var sentinel = tellSentinel(riversideAdmin);

    assertThat(changedId(nextChange(socket)))
        .isEqualTo(sentinel.get(accountOf(riversideAdmin)).toString());
  }

  @Test
  @DisplayName("Should deliver nothing and leave the news unread when the mark rolls back")
  void shouldDeliverNothingAndLeaveTheNewsUnreadWhenTheMarkRollsBack() {
    var kai = newsFor(theo, "Kai");
    var socket = subscribedSocket(authTestSupport.accountBearer(theo));

    transactionTemplate.executeWithoutResult(status -> {
      notificationService.markNotificationsRead(
          authTestSupport.identityOf(theo), List.of(kai.id()));
      status.setRollbackOnly();
    });
    var sentinel = newsFor(theo, "Ash");

    assertThat(changedId(nextChange(socket))).isEqualTo(sentinel.id().toString());
    assertThat(stored(kai).readAt()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should deliver what each transaction changed on its own when one suspends the other")
  void shouldDeliverWhatEachTransactionChangedOnItsOwnWhenOneSuspendsTheOther() {
    var kai = newsFor(theo, "Kai");
    var ollie = newsFor(theo, "Ollie");
    var ash = newsFor(theo, "Ash");
    var socket = subscribedSocket(authTestSupport.accountBearer(theo));
    var inner = new TransactionTemplate(transactionTemplate.getTransactionManager());
    inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

    transactionTemplate.executeWithoutResult(_ -> {
      eventPublisher.publishEvent(changeOf(kai));
      inner.executeWithoutResult(_ -> eventPublisher.publishEvent(changeOf(ollie)));
      eventPublisher.publishEvent(changeOf(ash));
    });

    assertNextNames(socket, ollie);
    assertNextNames(socket, kai, ash);
  }

  @Test
  @DisplayName("Should deliver nothing when a change is announced with no transaction behind it")
  void shouldDeliverNothingWhenAChangeIsAnnouncedWithNoTransactionBehindIt() {
    var kai = newsFor(theo, "Kai");
    var socket = subscribedSocket(authTestSupport.accountBearer(theo));

    eventPublisher.publishEvent(
        new NotificationsChangedEvent(List.of(new ChangedNotification(kai.id(), accountOf(theo)))));
    var sentinel = newsFor(theo, "Ash");

    assertThat(changedId(nextChange(socket))).isEqualTo(sentinel.id().toString());
  }

  @Test
  @DisplayName(
      "Should null the unread count with an error at its path, and deliver the next change on the"
          + " same operation, when the count cannot be read")
  void shouldNullTheUnreadCountAndDeliverTheNextChangeWhenTheCountCannotBeRead() {
    var socket = subscribedSocket(authTestSupport.accountBearer(theo));
    unreadCountFailures.failTheNextCount();

    var first = tellSentinel(theo).get(accountOf(theo));
    var failed = socket.nextMessageFor(OPERATION);
    var second = tellSentinel(theo).get(accountOf(theo));
    var delivered = nextChange(socket);

    assertThat(failed.path("type").asString()).isEqualTo("next");
    assertThat(failed.path("payload").path("errors").valueStream())
        .singleElement()
        .satisfies(error ->
            assertThat(error.path("path").valueStream().map(JsonNode::asString))
                .containsExactly(FIELD, "unreadNotificationCount"));
    var withoutCount = failed.path("payload").path("data").path(FIELD);
    assertThat(withoutCount.path("unreadNotificationCount").isNull()).isTrue();
    assertThat(changedId(withoutCount)).isEqualTo(first.toString());
    assertThat(isRemoved(onlyChange(withoutCount))).isFalse();
    assertThat(changedId(delivered)).isEqualTo(second.toString());
    assertThat(delivered.path("unreadNotificationCount").asInt()).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "Should null the node alone, with an error at its path, when the schema has no type for its"
          + " kind")
  void shouldNullTheNodeAloneWhenTheSchemaHasNoTypeForItsKind() {
    var socket = subscribedSocket(authTestSupport.accountBearer(theo));

    publish(
        TellNotificationEvent.builder()
            .kind(SpecifiedOnlyNotificationKinds.HOUSEHOLD_NEWS)
            .subject(SubjectReference.household(sam.household().getId()))
            .recipients(Set.of(accountOf(theo)))
            .snapshot(new HouseholdNewsSnapshot("Brook House"))
            .at(Instant.now())
            .build());

    var pushed = socket.nextMessageFor(OPERATION).path("payload");
    assertThat(pushed.path("errors").valueStream())
        .as("errors in %s", pushed)
        .singleElement()
        .satisfies(error ->
            assertThat(error.path("path").valueStream().map(JsonNode::asString))
                .containsExactly(FIELD, "notifications", "0", "node"));
    var change = pushed.path("data").path(FIELD);
    assertThat(change.path("unreadNotificationCount").asInt()).isEqualTo(1);
    assertThat(onlyChange(change).path("cursor").asString()).isNotEmpty();
    assertThat(nodeOf(change).isNull()).isTrue();
  }

  @Test
  @DisplayName(
      "Should null the placements with an error at their path when a newer server instance stored"
          + " the Notification with a kind this one does not know")
  void shouldNullThePlacementsWithAnErrorWhenANewerServerInstanceStoredAKindThisOneDoesNotKnow() {
    var socket = subscribedSocket(authTestSupport.accountBearer(theo));

    publish(
        TellNotificationEvent.builder()
            .kind(SpecifiedOnlyNotificationKinds.UNMATCHED_ITEMS)
            .subject(
                new SubjectReference(SpecifiedOnlyNotificationKinds.LIBRARY, UUID.randomUUID()))
            .recipients(Set.of(accountOf(theo)))
            .snapshot(new UnmatchedItemsSnapshot("Documentaries", 3))
            .at(Instant.now())
            .build());

    var pushed = socket.nextMessageFor(OPERATION).path("payload");
    assertThat(pushed.path("errors").valueStream())
        .as("errors in %s", pushed)
        .singleElement()
        .satisfies(error ->
            assertThat(error.path("path").valueStream().map(JsonNode::asString))
                .containsExactly(FIELD, "notifications"));
    var change = pushed.path("data").path(FIELD);
    assertThat(change.path("notifications").isNull()).isTrue();
    assertThat(change.path("unreadNotificationCount").asInt()).isZero();
  }

  @Test
  @DisplayName("Should refuse notificationsChanged with FORBIDDEN when the session is device-bound")
  void shouldRefuseNotificationsChangedWithForbiddenWhenTheSessionIsDeviceBound() {
    var socket = connect(authTestSupport.deviceBoundProfileBearer(riversideAdmin));

    socket.subscribe(OPERATION, SUBSCRIPTION);

    var refusal = socket.nextMessageFor(OPERATION);
    assertThat(refusal.path("type").asString()).isEqualTo("next");
    assertThat(firstErrorCode(refusal.path("payload"))).isEqualTo("FORBIDDEN");
    assertThat(socket.nextMessageFor(OPERATION).path("type").asString()).isEqualTo("complete");
    assertThat(activeSubscriptions.count(FIELD)).isZero();
  }

  @Test
  @DisplayName(
      "Should end notificationsChanged with FORBIDDEN at the next change, which stays stored, when"
          + " the Account is disabled after subscribing")
  void
      shouldEndNotificationsChangedWithForbiddenAtTheNextChangeWhenTheAccountIsDisabledAfterSubscribing() {
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    var socket = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));
    var disabled =
        accountAdministration.disableAccount(
            authTestSupport.freshIdentityOf(serverAdmin), riversideAdmin.account().getId());

    var shareRequest = steps.requestShare(sam, kai(), riverside);

    assertThat(disabled).isInstanceOf(Outcome.Accepted.class);
    var ending = socket.nextMessageFor(OPERATION);
    assertThat(ending.path("type").asString()).isEqualTo("error");
    assertThat(ending.path("payload").path(0).path("extensions").path("code").asString())
        .isEqualTo("FORBIDDEN");
    activeSubscriptions.awaitCount(FIELD, 0);
    assertThat(requestFor(riversideAdmin, shareRequest).resolution()).isEmpty();
  }

  /** Announces a change of Theo's Notifications, and reads each one's edge from the push. */
  private void assertPushed(GraphQlTransportWsTestClient socket, Row... changed) {
    publish(changeOf(changed));

    assertNextNames(socket, changed);
  }

  private static NotificationsChangedEvent changeOf(Row... changed) {
    return new NotificationsChangedEvent(
        Stream.of(changed)
            .map(notification ->
                new ChangedNotification(notification.id(), notification.recipient()))
            .toList());
  }

  private static void assertNextNames(GraphQlTransportWsTestClient socket, Row... changed) {
    var ids = Stream.of(changed).map(notification -> notification.id().toString()).toList();
    assertThat(nextChange(socket).path("notifications").valueStream())
        .extracting(change -> change.path("node").path("id").asString())
        .containsExactlyElementsOf(ids);
  }

  private Profile kai() {
    return steps.profileManagedBy("Kai", sam, sam);
  }

  private Profile alex() {
    return steps.profileManagedBy("Alex", sam, sam);
  }

  /** The recipient's Notification about the invitation. */
  private Row toldAbout(TestIdentity recipient, ProfileManagerInvitation invitation) {
    return rows.about(SubjectReference.profileManagerInvitation(invitation.getId())).stream()
        .filter(notification -> notification.recipient().equals(accountOf(recipient)))
        .findFirst()
        .orElseThrow();
  }

  /**
   * The change resolves the recipient's request about the invitation as withdrawn, as a fresh query
   * reads it.
   */
  private void assertInvitationWithdrawn(
      JsonNode change, TestIdentity recipient, ProfileManagerInvitation invitation)
      throws Exception {
    assertThat(changedId(change)).isEqualTo(toldAbout(recipient, invitation).id().toString());
    assertThat(nodeOf(change).path("resolution").asString()).isEqualTo("WITHDRAWN");
    assertThat(change.path("unreadNotificationCount").asInt()).isZero();
    assertMatchesAFreshQuery(change, recipient);
  }

  /**
   * The recipient's news that Riverside accepted a share request for a new Profile that Theo
   * manages.
   */
  private Row newsFor(TestIdentity recipient, String profileName) {
    var shareRequest =
        steps.requestShare(sam, steps.profileManagedBy(profileName, sam, sam, theo), riverside);
    return requestFor(recipient, steps.accept(riverside, shareRequest));
  }

  private void markRead(TestIdentity reader, Row... notifications) throws Exception {
    var ids =
        Stream.of(notifications)
            .map(notification -> "\"%s\"".formatted(notification.id()))
            .collect(Collectors.joining(", "));
    mockMvc
        .perform(graphqlRequest(authTestSupport.accountBearer(reader), MARK.formatted(ids)))
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.markNotificationsRead.userErrors").isEmpty());
  }

  /** The recipient's Notification about the share. */
  private Row requestFor(TestIdentity recipient, ProfileHouseholdShare share) {
    return rows.about(SubjectReference.profileShare(share.getId())).stream()
        .filter(notification -> notification.recipient().equals(accountOf(recipient)))
        .findFirst()
        .orElseThrow();
  }

  private Row stored(Row notification) {
    return rows.of(notification.recipient()).stream()
        .filter(row -> row.id().equals(notification.id()))
        .findFirst()
        .orElseThrow();
  }

  private List<String> idsOf(TestIdentity recipient) {
    return rows.of(accountOf(recipient)).stream().map(row -> row.id().toString()).toList();
  }

  /** The change takes exactly the Notifications off the list, once each. */
  private static void assertDismissed(JsonNode change, List<String> notificationIds) {
    assertThat(change.path("notifications").valueStream())
        .allSatisfy(notification -> assertThat(isRemoved(notification)).isTrue())
        .extracting(NotificationsSubscriptionIT::idOf)
        .containsExactlyInAnyOrderElementsOf(notificationIds);
    assertThat(change.path("unreadNotificationCount").asInt()).isZero();
  }

  /** Tells each recipient news about a new share, and answers each one's Notification. */
  private Map<RecipientReference, UUID> tellSentinel(TestIdentity... recipients) {
    var subject = SubjectReference.profileShare(UUID.randomUUID());
    publish(
        TellNotificationEvent.builder()
            .kind(SharingNotificationKinds.PROFILE_SHARE_ANSWERED)
            .subject(subject)
            .recipients(
                Stream.of(recipients)
                    .map(NotificationsSubscriptionIT::accountOf)
                    .collect(Collectors.toSet()))
            .snapshot(answeredShare("Ash", ProfileShareAnswer.ACCEPTED))
            .at(Instant.now())
            .build());
    return rows.about(subject).stream().collect(Collectors.toMap(Row::recipient, Row::id));
  }

  private void publish(Object event) {
    transactionTemplate.executeWithoutResult(_ -> eventPublisher.publishEvent(event));
  }

  private static RecipientReference accountOf(TestIdentity identity) {
    return RecipientReference.account(identity.account().getId());
  }

  /**
   * The change resolves the recipient's Notification request about the share request as withdrawn,
   * as a fresh query reads it.
   */
  private void assertWithdrawn(
      JsonNode change, TestIdentity recipient, ProfileHouseholdShare shareRequest)
      throws Exception {
    assertThat(changedId(change)).isEqualTo(requestFor(recipient, shareRequest).id().toString());
    assertThat(nodeOf(change).path("resolution").asString()).isEqualTo("WITHDRAWN");
    assertMatchesAFreshQuery(change, recipient);
  }

  /** Each pushed edge, and the pushed unread count, are the ones a fresh query reads. */
  private void assertMatchesAFreshQuery(JsonNode change, TestIdentity reader) throws Exception {
    var response =
        mockMvc
            .perform(graphqlRequest(authTestSupport.accountBearer(reader), FRESH_QUERY))
            .andReturn()
            .getResponse()
            .getContentAsString();
    var fresh = JSON.readTree(response).path("data");
    assertThat(change.path("unreadNotificationCount"))
        .isEqualTo(fresh.path("unreadNotificationCount"));
    for (var pushed : change.path("notifications")) {
      var id = idOf(pushed);
      var freshEdge =
          fresh
              .path("notifications")
              .path("edges")
              .valueStream()
              .filter(edge -> edge.path("node").path("id").asString().equals(id))
              .findFirst()
              .orElseThrow();
      assertThat(pushed).isEqualTo(freshEdge);
    }
  }

  private static String textOrNull(JsonNode value) {
    if (value.isNull() || value.isMissingNode()) {
      return null;
    }

    return value.asString();
  }

  private static String changedId(JsonNode change) {
    return idOf(onlyChange(change));
  }

  /** The id a placement names: its edge's Notification, or the one taken off the list. */
  private static String idOf(JsonNode placement) {
    return isRemoved(placement)
        ? placement.path("nodeId").asString()
        : placement.path("node").path("id").asString();
  }

  private static boolean isRemoved(JsonNode placement) {
    return "RemovedFromList".equals(placement.path("__typename").asString());
  }

  private static JsonNode onlyChange(JsonNode change) {
    var notifications = change.path("notifications");
    assertThat(notifications.size()).as("notifications in %s", change).isEqualTo(1);
    return notifications.path(0);
  }

  private static JsonNode nodeOf(JsonNode change) {
    return onlyChange(change).path("node");
  }

  private static JsonNode nextChange(GraphQlTransportWsTestClient socket) {
    var message = socket.nextMessageFor(OPERATION);
    assertThat(message.path("type").asString()).as("message %s", message).isEqualTo("next");
    var payload = message.path("payload");
    assertThat(payload.path("errors").isMissingNode()).as("errors in %s", payload).isTrue();
    return payload.path("data").path(FIELD);
  }

  private GraphQlTransportWsTestClient subscribedSocket(String bearer) {
    var before = activeSubscriptions.count(FIELD);
    var socket = connect(bearer);
    socket.subscribe(OPERATION, SUBSCRIPTION);
    activeSubscriptions.awaitCount(FIELD, (int) before + 1);
    return socket;
  }

  private GraphQlTransportWsTestClient connect(String bearer) {
    var socket = GraphQlTransportWsTestClient.connectWithBearer(port, bearer);
    sockets.add(socket);
    return socket;
  }

  private TestIdentity track(TestIdentity identity) {
    identities.add(identity);
    return identity;
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class UnreadCountFailureConfiguration {

    /** A kind that the module reads and no schema type shows. */
    @Bean
    NotificationKind householdNews() {
      return SpecifiedOnlyNotificationKinds.HOUSEHOLD_NEWS;
    }

    @Bean
    @Primary
    UnreadCountFailures unreadCountFailures(JooqNotificationRepository stored) {
      return new UnreadCountFailures(stored);
    }
  }

  /** The module's table, whose unread count a test can make fail once. */
  @RequiredArgsConstructor
  static final class UnreadCountFailures implements NotificationRepository {

    private final NotificationRepository stored;
    private final AtomicBoolean failNextCount = new AtomicBoolean();

    void failTheNextCount() {
      failNextCount.set(true);
    }

    @Override
    public int countUnread(RecipientReference recipient, Instant now) {
      if (failNextCount.compareAndSet(true, false)) {
        throw new DataAccessResourceFailureException("The unread count could not be read");
      }

      return stored.countUnread(recipient, now);
    }

    @Override
    public List<ChangedNotification> tellNews(NotificationTell tell) {
      return stored.tellNews(tell);
    }

    @Override
    public List<ChangedNotification> tellRequests(NotificationTell tell) {
      return stored.tellRequests(tell);
    }

    @Override
    public List<ChangedNotification> resolve(ResolvedRequests resolution) {
      return stored.resolve(resolution);
    }

    @Override
    public List<ChangedNotification> dismiss(DismissalSelector selector) {
      return stored.dismiss(selector);
    }

    @Override
    public void deleteOfRecipient(RecipientReference recipient) {
      stored.deleteOfRecipient(recipient);
    }

    @Override
    public int deleteHistoryBefore(Instant cutoff, Instant now, int limit) {
      return stored.deleteHistoryBefore(cutoff, now, limit);
    }

    // The tests' stored rows take the name Row.
    @Override
    @SuppressWarnings("checkstyle:fullyQualifiedName")
    public List<com.streamarr.server.domain.pagination.Row<StoredNotification>> rowsOfRecipient(
        RecipientReference recipient, Seek seek) {
      return stored.rowsOfRecipient(recipient, seek);
    }

    @Override
    @SuppressWarnings("checkstyle:fullyQualifiedName")
    public List<com.streamarr.server.domain.pagination.Row<StoredNotification>>
        rowsOfRecipientWithIds(RecipientReference recipient, Collection<UUID> notificationIds) {
      return stored.rowsOfRecipientWithIds(recipient, notificationIds);
    }

    @Override
    public List<ChangedNotification> markRead(
        RecipientReference recipient, Collection<UUID> notificationIds, Instant now) {
      return stored.markRead(recipient, notificationIds, now);
    }
  }
}
