package com.streamarr.server.services.identity;

import static com.streamarr.server.support.GraphQlTestSupport.graphqlRequest;
import static com.streamarr.server.support.PostgresLockTestSupport.awaitWaitersBehind;
import static com.streamarr.server.support.PostgresLockTestSupport.lockRow;
import static com.streamarr.server.support.ServerSettingsTestSupport.resetServerSettings;
import static com.streamarr.server.support.StoredNotificationRows.document;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.domain.notification.SubjectReference;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.ProfileShareExpirySweeper;
import com.streamarr.server.services.events.notification.ProfileShareAnswer;
import com.streamarr.server.services.events.notification.ProfileShareRequestedSnapshot;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.ControlledClockConfiguration;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import com.streamarr.server.support.ShareSteps;
import com.streamarr.server.support.StoredNotificationRows;
import com.streamarr.server.support.StoredNotificationRows.Row;
import com.streamarr.server.support.TestFixtureWork;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The Notification requests about a share request whose time runs out (ADR 0063 §Requests), on a
 * clock the tests move past its expiry. A share request waits longer than an access token lives, so
 * a test opens a socket only once the clock is a second from that expiry.
 */
@Tag("IntegrationTest")
@DisplayName("Share Request Expiry Notifications Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import(ControlledClockConfiguration.class)
class ShareRequestExpiryNotificationsIT extends AbstractIntegrationTest {

  private static final String FIELD = "notificationsChanged";
  private static final String OPERATION = "notifications";
  private static final String REQUESTED = "PROFILE_SHARE_REQUESTED";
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
                ... on RequestNotification { expiresAt resolution resolvedAt }
              }
            }
          }
        }
      }
      """;

  // The same edge fields as SUBSCRIPTION, read through the notifications query.
  private static final String NOTIFICATIONS =
      """
      query {
        unreadNotificationCount
        notifications(first: 10) {
          edges {
            __typename cursor orderKey
            node {
              __typename id unread message
              ... on RequestNotification { expiresAt resolution resolvedAt }
            }
          }
        }
      }
      """;

  private static final ObjectMapper JSON = new ObjectMapper();

  @LocalServerPort private int port;
  @Autowired private MutableClock clock;
  @Autowired private MockMvc mockMvc;
  @Autowired private ProfileSharingService sharing;
  @Autowired private ProfileShareExpirySweeper expirySweeper;
  @Autowired private AccountAdministrationService accountAdministration;
  @Autowired private ProfileHouseholdShareRepository shareRepository;
  @Autowired private ProfileRepository profileRepository;
  @Autowired private ProfileManagerRepository profileManagerRepository;
  @Autowired private UserAccountRepository userAccountRepository;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private DSLContext dsl;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbcTemplate;

  private final List<TestIdentity> identities = new ArrayList<>();
  private final List<GraphQlTransportWsTestClient> sockets = new ArrayList<>();
  private ActiveSubscriptions activeSubscriptions;
  private ShareSteps steps;
  private StoredNotificationRows rows;
  private TestIdentity sam;
  private TestIdentity riverside;
  private TestIdentity riversideAdmin;

  @BeforeEach
  void setUp() {
    resetServerSettings(dsl);
    clock.advance(Duration.between(clock.instant(), Instant.now()));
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
    sam = track(authTestSupport.createIdentity());
    riverside = track(authTestSupport.createIdentity());
    riversideAdmin =
        steps.promoted(track(authTestSupport.createHouseholdMemberIdentity(riverside)));
  }

  @AfterEach
  void tearDown() {
    sockets.forEach(GraphQlTransportWsTestClient::close);
    activeSubscriptions.awaitNoneActive();
    rows.deleteOf(identities.stream().map(ShareRequestExpiryNotificationsIT::accountOf).toList());
    identities.reversed().forEach(authTestSupport::deleteIdentity);
  }

  @Test
  @DisplayName(
      "Should resolve the Notification requests as expired at the share request's expiry when the"
          + " expiry sweep stores it")
  void shouldResolveTheNotificationRequestsAsExpiredAtTheShareRequestsExpiryWhenTheSweepStoresIt() {
    var shareRequest = steps.requestShare(sam, sam.profile(), riverside);
    runOut(shareRequest);

    expirySweeper.sweep();

    assertThat(stored(shareRequest).getStatus()).isEqualTo(ProfileShareStatus.EXPIRED);
    assertExpiredAtTheExpiry(shareRequest);
  }

  @Test
  @DisplayName(
      "Should resolve the Notification requests as expired at the share request's expiry when a"
          + " decline comes after the share request's time ran out")
  void
      shouldResolveTheNotificationRequestsAsExpiredAtTheShareRequestsExpiryWhenADeclineComesAfterItsTimeRanOut() {
    var shareRequest = steps.requestShare(sam, sam.profile(), riverside);
    runOut(shareRequest);
    // A ServerAdmin still reads a share request whose time ran out, so its decline reaches the
    // share request.
    var serverAdmin = track(authTestSupport.createAdminIdentity());

    var outcome = sharing.declineProfileShare(identityOf(serverAdmin), shareRequest.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(stored(shareRequest).getStatus()).isEqualTo(ProfileShareStatus.EXPIRED);
    assertExpiredAtTheExpiry(shareRequest);
  }

  @Test
  @DisplayName("Should tell nobody anything new when the share request expires")
  void shouldTellNobodyAnythingNewWhenTheShareRequestExpires() {
    var shareRequest = steps.requestShare(sam, sam.profile(), riverside);
    runOut(shareRequest);

    expirySweeper.sweep();

    assertThat(stored(shareRequest).getStatus()).isEqualTo(ProfileShareStatus.EXPIRED);
    assertThat(rows.about(SubjectReference.profileShare(shareRequest.getId())))
        .extracting(Row::kind)
        .containsOnly(REQUESTED);
  }

  @Test
  @DisplayName(
      "Should tell nobody anything new when a decline comes after the share request's time ran out")
  void shouldTellNobodyAnythingNewWhenADeclineComesAfterTheShareRequestsTimeRanOut() {
    var shareRequest = steps.requestShare(sam, sam.profile(), riverside);
    runOut(shareRequest);
    var serverAdmin = track(authTestSupport.createAdminIdentity());

    sharing.declineProfileShare(identityOf(serverAdmin), shareRequest.getId());

    assertThat(stored(shareRequest).getStatus()).isEqualTo(ProfileShareStatus.EXPIRED);
    assertThat(rows.about(SubjectReference.profileShare(shareRequest.getId())))
        .extracting(Row::kind)
        .containsOnly(REQUESTED);
  }

  @Test
  @DisplayName(
      "Should leave a Notification request out of the count and read it as expired at its expiry"
          + " when its share request's time ran out and the sweep has not stored it")
  void
      shouldLeaveANotificationRequestOutOfTheCountAndReadItAsExpiredWhenItsShareRequestsTimeRanOutBeforeTheSweep()
          throws Exception {
    var shareRequest = steps.requestShare(sam, kai(), riverside);
    runOut(shareRequest);

    mockMvc
        .perform(graphqlRequest(authTestSupport.accountBearer(riversideAdmin), NOTIFICATIONS))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.unreadNotificationCount").value(0))
        .andExpect(jsonPath("$.data.notifications.edges", hasSize(1)))
        .andExpect(jsonPath("$.data.notifications.edges[0].node.unread").value(false))
        .andExpect(jsonPath("$.data.notifications.edges[0].node.resolution").value("EXPIRED"))
        .andExpect(
            jsonPath("$.data.notifications.edges[0].node.resolvedAt")
                .value(stored(shareRequest).getExpiresAt().toString()));
  }

  @Test
  @DisplayName(
      "Should keep a Notification request that reads as expired when its recipient is demoted, as"
          + " the history of a share request that is over")
  void shouldKeepANotificationRequestThatReadsAsExpiredWhenItsRecipientIsDemoted()
      throws Exception {
    var shareRequest = steps.requestShare(sam, kai(), riverside);
    runOut(shareRequest);

    demote(riversideAdmin);

    mockMvc
        .perform(graphqlRequest(authTestSupport.accountBearer(riversideAdmin), NOTIFICATIONS))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.notifications.edges", hasSize(1)))
        .andExpect(jsonPath("$.data.notifications.edges[0].node.resolution").value("EXPIRED"));
  }

  @Test
  @DisplayName(
      "Should deliver the Notification request's expiry when the sweep stores the share request's"
          + " expiry")
  void shouldDeliverTheNotificationRequestsExpiryWhenTheSweepStoresTheShareRequestsExpiry()
      throws Exception {
    var shareRequest = steps.requestShare(sam, kai(), riverside);
    runAlmostOut(shareRequest);
    var socket = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));
    runOut(shareRequest);

    expirySweeper.sweep();

    var expired = nextChange(socket);
    assertThat(nodeOf(expired).path("id").asString())
        .isEqualTo(requestFor(riversideAdmin, shareRequest).id().toString());
    assertThat(nodeOf(expired).path("resolution").asString()).isEqualTo("EXPIRED");
    assertThat(expired.path("unreadNotificationCount").asInt()).isZero();
    assertMatchesAFreshQuery(expired, riversideAdmin);
  }

  /**
   * The acceptance takes its instant a second before the share request's expiry, then waits behind
   * the share's row while the clock moves past it. The Notification request reads as expired until
   * the acceptance commits, and is then decided at the instant the acceptance took.
   */
  @Test
  @DisplayName(
      "Should resolve the Notification requests as decided at the acceptance, and push the"
          + " decision, when the acceptance waited past the share request's expiry")
  void
      shouldResolveTheNotificationRequestsAsDecidedAtTheAcceptanceWhenTheAcceptanceWaitedPastTheExpiry()
          throws Exception {
    var shareRequest = steps.requestShare(sam, kai(), riverside);
    runAlmostOut(shareRequest);
    var socket = subscribedSocket(authTestSupport.accountBearer(riversideAdmin));
    var shareRow =
        RowLockTarget.builder()
            .dataSource(dataSource)
            .table("profile_household_share")
            .rowId(shareRequest.getId())
            .build();

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var share = lockRow(shareRow)) {
      var acceptance = executor.submit(() -> steps.accept(riverside, shareRequest));
      awaitWaitersBehind(jdbcTemplate, share.backendPid(), 1);
      runOut(shareRequest);
      mockMvc
          .perform(graphqlRequest(authTestSupport.accountBearer(riversideAdmin), NOTIFICATIONS))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.errors").doesNotExist())
          .andExpect(jsonPath("$.data.notifications.edges[0].node.resolution").value("EXPIRED"));

      share.release();
      acceptance.get(10, TimeUnit.SECONDS);
    }

    var accepted = stored(shareRequest);
    assertThat(accepted.getStatus()).isEqualTo(ProfileShareStatus.ACTIVE);
    assertThat(accepted.getDecidedAt()).isBefore(accepted.getExpiresAt());
    assertThat(requestsAbout(shareRequest))
        .hasSize(2)
        .allSatisfy(request -> {
          assertThat(request.resolution()).contains("DECIDED");
          assertThat(request.resolvedAt()).contains(accepted.getDecidedAt());
          assertThat(request.snapshot())
              .isEqualTo(
                  document(
                      new ProfileShareRequestedSnapshot(
                          "Kai", Optional.of(ProfileShareAnswer.ACCEPTED))));
        });
    var decided = nextChange(socket);
    assertThat(nodeOf(decided).path("resolution").asString()).isEqualTo("DECIDED");
    assertMatchesAFreshQuery(decided, riversideAdmin);
  }

  private Profile kai() {
    return steps.profileManagedBy("Kai", sam, sam);
  }

  /** Moves the clock a second past the share request's expiry, as if its time ran out. */
  private void runOut(ProfileHouseholdShare shareRequest) {
    clock.advance(
        Duration.between(clock.instant(), stored(shareRequest).getExpiresAt().plusSeconds(1)));
  }

  /**
   * Moves the clock to a second before the share request's expiry, while the share request still
   * waits.
   */
  private void runAlmostOut(ProfileHouseholdShare shareRequest) {
    clock.advance(
        Duration.between(clock.instant(), stored(shareRequest).getExpiresAt().minusSeconds(1)));
  }

  private void demote(TestIdentity householdAdmin) {
    var serverAdmin = track(authTestSupport.createAdminIdentity());
    assertThat(
            accountAdministration.revokeHouseholdAdmin(
                authTestSupport.freshIdentityOf(serverAdmin), householdAdmin.account().getId()))
        .isInstanceOf(Outcome.Accepted.class);
  }

  // Every recipient's Notification request resolves at once, as expired, at the share request's
  // expiry.
  private void assertExpiredAtTheExpiry(ProfileHouseholdShare shareRequest) {
    var stored = stored(shareRequest);
    var profileName = profileRepository.findById(stored.getProfileId()).orElseThrow().getName();
    assertThat(requestsAbout(shareRequest))
        .hasSize(2)
        .allSatisfy(request -> {
          assertThat(request.resolution()).contains("EXPIRED");
          assertThat(request.resolvedAt()).contains(stored.getExpiresAt());
          assertThat(request.snapshot())
              .isEqualTo(
                  document(new ProfileShareRequestedSnapshot(profileName, Optional.empty())));
        });
  }

  private ProfileHouseholdShare stored(ProfileHouseholdShare share) {
    return shareRepository.findById(share.getId()).orElseThrow();
  }

  private List<Row> requestsAbout(ProfileHouseholdShare share) {
    return rows.about(SubjectReference.profileShare(share.getId())).stream()
        .filter(row -> row.kind().equals(REQUESTED))
        .toList();
  }

  private Row requestFor(TestIdentity recipient, ProfileHouseholdShare share) {
    return requestsAbout(share).stream()
        .filter(row -> row.recipient().equals(accountOf(recipient)))
        .findFirst()
        .orElseThrow();
  }

  /** Each pushed edge, and the pushed unread count, are the ones a fresh query reads. */
  private void assertMatchesAFreshQuery(JsonNode change, TestIdentity reader) throws Exception {
    var response =
        mockMvc
            .perform(graphqlRequest(authTestSupport.accountBearer(reader), NOTIFICATIONS))
            .andReturn()
            .getResponse()
            .getContentAsString();
    var fresh = JSON.readTree(response).path("data");
    assertThat(change.path("unreadNotificationCount"))
        .isEqualTo(fresh.path("unreadNotificationCount"));
    for (var pushed : change.path("notifications")) {
      var id = pushed.path("node").path("id").asString();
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
    var socket = GraphQlTransportWsTestClient.connectWithBearer(port, bearer);
    sockets.add(socket);
    socket.subscribe(OPERATION, SUBSCRIPTION);
    activeSubscriptions.awaitCount(FIELD, (int) before + 1);
    return socket;
  }

  private AuthenticatedIdentity identityOf(TestIdentity identity) {
    return authTestSupport.identityOf(identity);
  }

  private static RecipientReference accountOf(TestIdentity identity) {
    return RecipientReference.account(identity.account().getId());
  }

  private TestIdentity track(TestIdentity identity) {
    identities.add(identity);
    return identity;
  }
}
