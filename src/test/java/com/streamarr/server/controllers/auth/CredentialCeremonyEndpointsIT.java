package com.streamarr.server.controllers.auth;

import static com.streamarr.server.jooq.generated.tables.PasswordResetCode.PASSWORD_RESET_CODE;
import static com.streamarr.server.jooq.generated.tables.SecurityAuditEvent.SECURITY_AUDIT_EVENT;
import static com.streamarr.server.jooq.generated.tables.UserAccount.USER_ACCOUNT;
import static com.streamarr.server.support.AuthTestSupport.remoteAddr;
import static com.streamarr.server.support.GraphQlTestSupport.graphqlRequest;
import static com.streamarr.server.support.PostgresLockTestSupport.lockRow;
import static com.streamarr.server.support.PostgresLockTestSupport.waitersBehind;
import static com.streamarr.server.support.ServerSettingsTestSupport.resetServerSettings;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.auth.AccountInvitation;
import com.streamarr.server.domain.auth.AccountInvitationStatus;
import com.streamarr.server.domain.auth.AuthSession;
import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.auth.PasswordResetCodeStatus;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileKind;
import com.streamarr.server.domain.auth.ProfileManager;
import com.streamarr.server.domain.auth.ProfileManagerInvitation;
import com.streamarr.server.domain.auth.ProfileManagerInvitationStatus;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.pagination.Position;
import com.streamarr.server.domain.pagination.SortValue;
import com.streamarr.server.domain.streaming.SessionProgress;
import com.streamarr.server.domain.streaming.WatchHistory;
import com.streamarr.server.fixtures.AccountFixture;
import com.streamarr.server.fixtures.HouseholdFixture;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.graphql.cursor.PositionCursorCodec;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.auth.AccountInvitationRepository;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.HouseholdRepository;
import com.streamarr.server.repositories.auth.PasswordResetCodeRepository;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileManagerInvitationRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.streaming.SessionProgressRepository;
import com.streamarr.server.repositories.streaming.WatchHistoryRepository;
import com.streamarr.server.services.auth.KnownClientTokenService;
import com.streamarr.server.services.auth.PasswordResetService;
import com.streamarr.server.services.auth.RedeemPasswordResetCommand;
import com.streamarr.server.services.pagination.ListIdentity;
import com.streamarr.server.services.pagination.ServerScope;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.CredentialAttemptSource;
import com.streamarr.server.support.HibernateWorkCounter;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import com.streamarr.server.web.AuthCookies;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javax.sql.DataSource;
import lombok.Builder;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * The whole credential loop against real PostgreSQL and Cedar, from a ServerAdmin's GraphQL issue
 * to the recipient's REST requests by code alone.
 */
@Tag("IntegrationTest")
@DisplayName("Credential Ceremony Endpoints Integration Tests")
@Isolated("Cleans shared PostgreSQL credential fixtures")
class CredentialCeremonyEndpointsIT extends AbstractIntegrationTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private UserAccountRepository userAccountRepository;
  @Autowired private AuthSessionRepository authSessionRepository;
  @Autowired private HouseholdRepository householdRepository;
  @Autowired private AccountInvitationRepository invitationRepository;
  @Autowired private PasswordResetCodeRepository resetCodeRepository;
  @Autowired private ProfileRepository profileRepository;
  @Autowired private ProfileManagerRepository profileManagerRepository;
  @Autowired private ProfileManagerInvitationRepository managerInvitationRepository;
  @Autowired private ProfileHouseholdShareRepository shareRepository;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MovieRepository movieRepository;
  @Autowired private SessionProgressRepository sessionProgressRepository;
  @Autowired private WatchHistoryRepository watchHistoryRepository;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private PasswordResetService resets;
  @Autowired private KnownClientTokenService knownClientTokens;
  @Autowired private DSLContext dsl;
  @Autowired private PositionCursorCodec positionCursors;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private HibernateWorkCounter hibernateWork;

  private AuthTestSupport.TestIdentity serverAdmin;

  @BeforeEach
  void setUp() {
    resetServerSettings(dsl);
    dsl.deleteFrom(SECURITY_AUDIT_EVENT).execute();
    serverAdmin = authTestSupport.createAdminIdentity();
  }

  private final CredentialAttemptSource attemptSource = new CredentialAttemptSource();

  @AfterEach
  void tearDown() {
    attemptSource.deleteAttempts(jdbcTemplate);
    resetServerSettings(dsl);
    managerInvitationRepository.deleteAll();
    invitationRepository.deleteAll();
    resetCodeRepository.deleteAll();
    userAccountRepository
        .findByEmailIgnoreCase("invitee@example.com")
        .ifPresent(created -> authTestSupport.deleteAccount(created.getId()));
    authTestSupport.deleteIdentity(serverAdmin);
  }

  @Test
  @DisplayName("Should complete the invitation loop when the code is accepted")
  void shouldCompleteInvitationLoopWhenCodeIsAccepted() throws Exception {
    var code = issueInvitation("invitee@example.com");

    mockMvc
        .perform(lookupRequest(code))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.householdName").value(serverAdmin.household().getName()))
        .andExpect(jsonPath("$.profileName").value("Invitee"));

    var accepted =
        mockMvc
            .perform(acceptWithBodyTokensRequest(code, "Invitee"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.accessToken").isNotEmpty())
            .andExpect(jsonPath("$.refreshToken").isNotEmpty())
            .andExpect(jsonPath("$.scope").value("account"))
            .andReturn()
            .getResponse()
            .getContentAsString();

    var created = userAccountRepository.findByEmailIgnoreCase("invitee@example.com");
    assertThat(created).isPresent();
    assertThat(created.get().getHouseholdId()).isEqualTo(serverAdmin.household().getId());
    var token = objectMapper.readTree(accepted).path("knownClientToken").asString();
    assertThat(knownClientTokens.verify(token))
        .hasValueSatisfying(client ->
            assertThat(client.knowsPasswordOf(created.get())).as("current password").isTrue());

    // The consumed code answers exactly like an unknown one.
    mockMvc
        .perform(lookupRequest(code))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("INVALID_CODE"));

    mockMvc
        .perform(
            post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"email": "invitee@example.com", "password": "a strong passphrase", \
                    "cookieMode": false}
                    """))
        .andExpect(status().isOk());
  }

  @Test
  @DisplayName("Should promote only the first accepted invitation when the Household is empty")
  void shouldPromoteOnlyFirstAcceptedInvitationWhenHouseholdIsEmpty() throws Exception {
    var household =
        householdRepository.saveAndFlush(
            HouseholdFixture.defaultHouseholdBuilder().name("Bootstrap Home").build());
    try {
      var firstCode =
          issueInvitation(
              invitationBuilder("bootstrap-one@example.com")
                  .householdId(household.getId())
                  .profileName("Bootstrap One")
                  .build());
      var secondCode =
          issueInvitation(
              invitationBuilder("bootstrap-two@example.com")
                  .householdId(household.getId())
                  .profileName("Bootstrap Two")
                  .build());

      acceptInvitation(firstCode, "Bootstrap One");
      acceptInvitation(secondCode, "Bootstrap Two");

      assertThat(
              userAccountRepository
                  .findByEmailIgnoreCase("bootstrap-one@example.com")
                  .orElseThrow()
                  .getHouseholdRole())
          .isEqualTo(HouseholdRole.ADMIN);
      assertThat(
              userAccountRepository
                  .findByEmailIgnoreCase("bootstrap-two@example.com")
                  .orElseThrow()
                  .getHouseholdRole())
          .isEqualTo(HouseholdRole.MEMBER);
    } finally {
      deleteAccounts("bootstrap-one@example.com", "bootstrap-two@example.com");
      if (householdRepository.existsById(household.getId())) {
        householdRepository.deleteById(household.getId());
      }
    }
  }

  @Test
  @DisplayName(
      "Should promote exactly one invitation when invitations are accepted concurrently into an"
          + " empty Household")
  void shouldPromoteExactlyOneInvitationWhenAcceptedConcurrentlyIntoEmptyHousehold()
      throws Exception {
    var household =
        householdRepository.saveAndFlush(
            HouseholdFixture.defaultHouseholdBuilder().name("Concurrent Bootstrap Home").build());
    try {
      var firstCode =
          issueInvitation(
              invitationBuilder("concurrent-one@example.com")
                  .householdId(household.getId())
                  .profileName("Concurrent One")
                  .build());
      var secondCode =
          issueInvitation(
              invitationBuilder("concurrent-two@example.com")
                  .householdId(household.getId())
                  .profileName("Concurrent Two")
                  .build());
      var ready = new CountDownLatch(2);
      var start = new CountDownLatch(1);

      try (var executor = Executors.newVirtualThreadPerTaskExecutor();
          var guard = lockRow(householdGuardLock(household.getId()))) {
        var first =
            executor.submit(() ->
                acceptWhenStarted(
                    concurrentAcceptanceBuilder(firstCode, "Concurrent One")
                        .ready(ready)
                        .start(start)
                        .build()));
        var second =
            executor.submit(() ->
                acceptWhenStarted(
                    concurrentAcceptanceBuilder(secondCode, "Concurrent Two")
                        .ready(ready)
                        .start(start)
                        .build()));
        assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
        start.countDown();
        await()
            .atMost(Duration.ofSeconds(10))
            .untilAsserted(() ->
                assertThat(waitersBehind(jdbcTemplate, guard.backendPid(), "%household_guard%"))
                    .isEqualTo(2));
        guard.release();

        assertThat(first.get(20, TimeUnit.SECONDS)).isEqualTo(201);
        assertThat(second.get(20, TimeUnit.SECONDS)).isEqualTo(201);
      }

      assertThat(userAccountRepository.findByHouseholdId(household.getId()))
          .extracting(UserAccount::getHouseholdRole)
          .containsExactlyInAnyOrder(HouseholdRole.ADMIN, HouseholdRole.MEMBER);
    } finally {
      deleteAccounts("concurrent-one@example.com", "concurrent-two@example.com");
      if (householdRepository.existsById(household.getId())) {
        householdRepository.deleteById(household.getId());
      }
    }
  }

  @Test
  @DisplayName("Should sanitize the invitation User-Agent when the session device name is stored")
  void shouldSanitizeInvitationUserAgentWhenSessionDeviceNameIsStored() throws Exception {
    var code = issueInvitation("invitee@example.com");
    var userAgent = "\u202e" + "🎬".repeat(80);

    mockMvc
        .perform(
            acceptWithBodyTokensRequest(code, "Invitee").header(HttpHeaders.USER_AGENT, userAgent))
        .andExpect(status().isCreated());

    var account = userAccountRepository.findByEmailIgnoreCase("invitee@example.com").orElseThrow();
    assertThat(authSessionRepository.findByAccountId(account.getId()))
        .singleElement()
        .extracting(AuthSession::getDeviceName)
        .isEqualTo("🎬".repeat(64));
  }

  @Test
  @DisplayName("Should default the backward invitation page size when only before is provided")
  void shouldDefaultBackwardInvitationPageSizeWhenOnlyBeforeIsProvided() throws Exception {
    issueInvitation("oldest@example.com");
    issueInvitation("middle@example.com");
    issueInvitation("newest@example.com");

    var firstPage =
        graphql(
                authTestSupport.accountBearer(serverAdmin),
                """
                query { accountInvitations(first: 2) {
                  edges { cursor node { recipientEmail } }
                } }
                """)
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var before =
        objectMapper
            .readTree(firstPage)
            .path("data")
            .path("accountInvitations")
            .path("edges")
            .path(1)
            .path("cursor")
            .asString();

    graphql(
            authTestSupport.accountBearer(serverAdmin),
            """
            query { accountInvitations(before: "%s") {
              edges { node { recipientEmail } }
            } }
            """
                .formatted(before))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.data.accountInvitations.edges[0].node.recipientEmail")
                .value("newest@example.com"));
  }

  @ParameterizedTest
  @MethodSource("cursorsOutsideTheInvitationList")
  @DisplayName("Should reject an invitation cursor when it cannot continue the invitation list")
  void shouldRejectAnInvitationCursorWhenItCannotContinueTheInvitationList(
      ListIdentity list, SortValue value) throws Exception {
    var cursor = positionCursors.encode(list, new Position(value, UUID.randomUUID())).getValue();

    graphql(
            authTestSupport.accountBearer(serverAdmin),
            """
            query { accountInvitations(first: 1, after: "%s") { edges { node { id } } } }
            """
                .formatted(cursor))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors[0].extensions.code").value("INVALID_CURSOR"));
  }

  static Stream<Arguments> cursorsOutsideTheInvitationList() {
    var invitations = new ListIdentity("account-invitations", ServerScope.SERVER);
    return Stream.of(
        Arguments.of(invitations, new SortValue.Absent()),
        Arguments.of(invitations, new SortValue.OfText("2026-08-26T16:00:00Z")),
        Arguments.of(
            new ListIdentity("households", ServerScope.SERVER),
            new SortValue.OfInstant(Instant.parse("2026-08-26T16:00:00Z"))));
  }

  @Test
  @DisplayName("Should load only a bounded number of invitations for a small page")
  void shouldLoadOnlyBoundedNumberOfInvitationsForSmallPage() throws Exception {
    issueInvitation("bounded-one@example.com");
    issueInvitation("bounded-two@example.com");
    issueInvitation("bounded-three@example.com");
    issueInvitation("bounded-four@example.com");

    var counted =
        hibernateWork.countAs(
            serverAdmin,
            () ->
                graphql(
                        authTestSupport.accountBearer(serverAdmin),
                        """
                        query { accountInvitations(first: 1) { edges { node { recipientEmail } } } }
                        """)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.errors").doesNotExist())
                    .andExpect(jsonPath("$.data.accountInvitations.edges.length()").value(1)));

    assertThat(counted.loaded(AccountInvitation.class)).isLessThanOrEqualTo(2);
  }

  @Test
  @DisplayName(
      "Should return a typed conflict and preserve the invitation when its email is claimed")
  void shouldReturnTypedConflictAndPreserveInvitationWhenItsEmailIsClaimed() throws Exception {
    var code = issueInvitation("invitee@example.com");
    var competingAccount =
        authTestSupport.createAccount(builder -> builder.email("invitee@example.com"));
    try {
      mockMvc
          .perform(acceptWithBodyTokensRequest(code, "Invitee"))
          .andExpect(status().isConflict())
          .andExpect(jsonPath("$.code").value("INVITATION_EMAIL_ALREADY_USED"));

      authTestSupport.deleteAccount(competingAccount.getId());

      acceptInvitation(code, "Invitee");
      assertThat(userAccountRepository.findByEmailIgnoreCase("invitee@example.com")).isPresent();
    } finally {
      if (userAccountRepository.existsById(competingAccount.getId())) {
        authTestSupport.deleteAccount(competingAccount.getId());
      }
    }
  }

  @Test
  @DisplayName("Should keep the invitation when the display name is longer than 100 characters")
  void shouldKeepTheInvitationWhenTheDisplayNameIsLongerThan100Characters() throws Exception {
    var oneCharacterInTwoCodeUnits = "\uD83E\uDD8A";
    var longestName = oneCharacterInTwoCodeUnits.repeat(100);
    var code = issueInvitation("invitee@example.com");

    mockMvc
        .perform(acceptWithBodyTokensRequest(code, longestName + "N"))
        .andExpect(status().isBadRequest());
    acceptInvitation(code, longestName);

    assertThat(userAccountRepository.findByEmailIgnoreCase("invitee@example.com"))
        .get()
        .extracting(UserAccount::getDisplayName)
        .isEqualTo(longestName);
  }

  @Test
  @DisplayName("Should leave no Account when an invitation is declined")
  void shouldLeaveNoAccountWhenInvitationIsDeclined() throws Exception {
    var code = issueInvitation("invitee@example.com");

    mockMvc.perform(declineRequest(code)).andExpect(status().isNoContent());

    assertThat(invitationRepository.findAll().getFirst().getStatus())
        .isEqualTo(AccountInvitationStatus.DECLINED);
    assertThat(userAccountRepository.findByEmailIgnoreCase("invitee@example.com")).isEmpty();
  }

  @Test
  @DisplayName("Should keep an empty modifier when an invitation is declined")
  void shouldKeepEmptyModifierWhenInvitationIsDeclined() throws Exception {
    var code = issueInvitation("invitee@example.com");

    mockMvc.perform(declineRequest(code)).andExpect(status().isNoContent());

    var declined = invitationRepository.findAll().getFirst();
    assertThat(declined.getCreatedBy()).isEqualTo(serverAdmin.account().getId());
    assertThat(declined.getLastModifiedBy()).isNull();
  }

  @Test
  @DisplayName(
      "Should issue an invitation that lasts the new lifetime when a ServerAdmin changed it before")
  void shouldIssueInvitationThatLastsTheNewLifetimeWhenServerAdminChangedItBefore()
      throws Exception {
    graphql(
            authTestSupport.accountBearer(serverAdmin),
            "mutation { changeInvitationLifetime(input: {hours: 2}) { userErrors { __typename } } }")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist());
    var issuedAfter = Instant.now();

    var code = issueInvitation("invitee@example.com");

    assertThat(invitationRepository.findByPublicId(publicIdOf(code)).orElseThrow().getExpiresAt())
        .isBetween(issuedAfter.plus(Duration.ofHours(2)), Instant.now().plus(Duration.ofHours(2)));
  }

  @Test
  @DisplayName("Should replace the pending invitation when the same email is invited again")
  void shouldReplacePendingInvitationWhenSameEmailInvitedAgain() throws Exception {
    var first = issueInvitation("invitee@example.com");
    var second = issueInvitation("invitee@example.com");

    mockMvc.perform(lookupRequest(first)).andExpect(status().isNotFound());
    mockMvc.perform(lookupRequest(second)).andExpect(status().isOk());
  }

  @Test
  @DisplayName("Should list pending invitations when the caller is ServerAdmin")
  void shouldListPendingInvitationsWhenCallerIsServerAdmin() throws Exception {
    issueInvitation("invitee@example.com");

    graphql(
            authTestSupport.accountBearer(serverAdmin),
            """
            query { accountInvitations(first: 10) { edges { node { recipientEmail status } } } }
            """)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(
            jsonPath("$.data.accountInvitations.edges[0].node.recipientEmail")
                .value("invitee@example.com"))
        .andExpect(jsonPath("$.data.accountInvitations.edges[0].node.status").value("PENDING"));
  }

  @Test
  @DisplayName("Should preserve a deleted Profile snapshot when LINK invitations are listed")
  void shouldPreserveDeletedProfileSnapshotWhenLinkInvitationsAreListed() throws Exception {
    var orphan = restrictedOrphan();
    issueLinkInvitation(
        LinkInvitationSpec.builder()
            .profileId(orphan.getId())
            .profileName(orphan.getName())
            .profileKind(orphan.getKind())
            .maximumAllowedRatingAge(orphan.getMaximumAllowedRatingAge())
            .householdIdsToRequestAgain(List.of())
            .build());
    transactionTemplate.executeWithoutResult(_ -> profileRepository.deleteById(orphan.getId()));
    var profilePath = "$.data.accountInvitations.edges[0].node.profile";

    graphql(
            authTestSupport.accountBearer(serverAdmin),
            """
            query { accountInvitations(first: 10) { edges { node {
              status
              profile {
                __typename
                ... on ExistingAccountInvitationProfile {
                  id name kind maximumAllowedRatingAge deleted
                }
              }
            } } } }
            """)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.accountInvitations.edges[0].node.status").value("INVALIDATED"))
        .andExpect(jsonPath(profilePath + ".__typename").value("ExistingAccountInvitationProfile"))
        .andExpect(jsonPath(profilePath + ".id").doesNotExist())
        .andExpect(jsonPath(profilePath + ".name").value("Grandpa Joe"))
        .andExpect(jsonPath(profilePath + ".kind").value("KID"))
        .andExpect(jsonPath(profilePath + ".maximumAllowedRatingAge").value(10))
        .andExpect(jsonPath(profilePath + ".deleted").value(true));
  }

  @Test
  @DisplayName("Should project a stale pending invitation as expired when it is listed")
  void shouldProjectStalePendingInvitationAsExpiredWhenItIsListed() throws Exception {
    issueInvitation("expired@example.com");
    var invitation = invitationRepository.findAll().getFirst();
    invitation.setExpiresAt(Instant.now().minusSeconds(1));
    invitationRepository.saveAndFlush(invitation);

    graphql(
            authTestSupport.accountBearer(serverAdmin),
            """
            query { accountInvitations(first: 10) { edges { node { recipientEmail status } } } }
            """)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(
            jsonPath("$.data.accountInvitations.edges[0].node.recipientEmail")
                .value("expired@example.com"))
        .andExpect(jsonPath("$.data.accountInvitations.edges[0].node.status").value("EXPIRED"));
    assertThat(invitationRepository.findById(invitation.getId()).orElseThrow().getStatus())
        .isEqualTo(AccountInvitationStatus.PENDING);
  }

  @Test
  @DisplayName("Should cancel a pending invitation when the caller is ServerAdmin")
  void shouldCancelPendingInvitationWhenCallerIsServerAdmin() throws Exception {
    issueInvitation("invitee@example.com");
    var invitationId = invitationRepository.findAll().getFirst().getId();

    graphql(
            authTestSupport.accountBearer(serverAdmin),
            """
            mutation { cancelAccountInvitation(input: {invitationId: "%s"}) {
              invitation { status } userErrors { __typename } } }
            """
                .formatted(invitationId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.cancelAccountInvitation.invitation.status").value("CANCELED"));
    assertThat(invitationRepository.findById(invitationId).orElseThrow().getStatus())
        .isEqualTo(AccountInvitationStatus.CANCELED);
  }

  @Test
  @DisplayName("Should forbid invitation issuance when the caller is not ServerAdmin")
  void shouldForbidInvitationIssuanceWhenCallerIsNotServerAdmin() throws Exception {
    var caller = authTestSupport.createIdentity();
    try {
      graphql(
              authTestSupport.accountBearer(caller),
              """
              mutation { issueAccountInvitationWithNewProfile(input: {recipientEmail: "denied@example.com",
                householdId: "%s", householdRole: MEMBER, profileName: "Denied",
                profileKind: ADULT}) { issued { code } userErrors { __typename } } }
              """
                  .formatted(caller.household().getId()))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.errors[0].extensions.code").value("FORBIDDEN"));
      assertThat(invitationRepository.findAll()).isEmpty();
    } finally {
      authTestSupport.deleteIdentity(caller);
    }
  }

  @Test
  @DisplayName("Should forbid invitation cancellation when the caller is not ServerAdmin")
  void shouldForbidInvitationCancellationWhenCallerIsNotServerAdmin() throws Exception {
    issueInvitation("invitee@example.com");
    var invitation = invitationRepository.findAll().getFirst();
    var caller = authTestSupport.createIdentity();
    try {
      graphql(
              authTestSupport.accountBearer(caller),
              """
              mutation { cancelAccountInvitation(input: {invitationId: "%s"}) {
                invitation { status } userErrors { __typename } } }
              """
                  .formatted(invitation.getId()))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.errors[0].extensions.code").value("FORBIDDEN"));
      assertThat(invitationRepository.findById(invitation.getId()).orElseThrow().getStatus())
          .isEqualTo(AccountInvitationStatus.PENDING);
    } finally {
      authTestSupport.deleteIdentity(caller);
    }
  }

  @Test
  @DisplayName("Should forbid the invitation catalogue when the caller is not ServerAdmin")
  void shouldForbidInvitationCatalogueWhenCallerIsNotServerAdmin() throws Exception {
    var caller = authTestSupport.createIdentity();
    try {
      graphql(
              authTestSupport.accountBearer(caller),
              """
              query { accountInvitations(first: 10) { edges { node { id } } } }
              """)
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.errors[0].extensions.code").value("FORBIDDEN"));
    } finally {
      authTestSupport.deleteIdentity(caller);
    }
  }

  @Test
  @DisplayName("Should forbid password-reset issuance when the caller is not ServerAdmin")
  void shouldForbidPasswordResetIssuanceWhenCallerIsNotServerAdmin() throws Exception {
    var caller = authTestSupport.createIdentity();
    try {
      graphql(
              authTestSupport.freshAccountBearer(caller),
              """
              mutation { issuePasswordReset(input: {accountId: "%s", reason: "locked out"}) {
                issued { code } userErrors { __typename } } }
              """
                  .formatted(caller.account().getId()))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.errors[0].extensions.code").value("FORBIDDEN"));
      assertThat(resetCodeRepository.findAll()).isEmpty();
    } finally {
      authTestSupport.deleteIdentity(caller);
    }
  }

  @Test
  @DisplayName("Should omit token bodies when an invitation is accepted in cookie mode")
  void shouldOmitTokenBodiesWhenInvitationIsAcceptedInCookieMode() throws Exception {
    var code = issueInvitation("invitee@example.com");

    var response =
        mockMvc
            .perform(
                post("/api/auth/invitation/accept")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        """
                        {"code": "%s", "displayName": "Invitee",                         "password": "a strong passphrase", "cookieMode": true}
                        """
                            .formatted(code)))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.accessToken").doesNotExist())
            .andExpect(jsonPath("$.refreshToken").doesNotExist())
            .andExpect(jsonPath("$.knownClientToken").doesNotExist())
            .andReturn()
            .getResponse();
    assertThat(response.getCookie("streamarr_access")).isNotNull();
    assertThat(response.getCookie("streamarr_refresh")).isNotNull();
    var created = userAccountRepository.findByEmailIgnoreCase("invitee@example.com").orElseThrow();
    assertThat(response.getCookie(AuthCookies.knownClientCookie(created.getId()))).isNotNull();
  }

  @Test
  @DisplayName("Should journal no attempt when the reset code or password is blank")
  void shouldJournalNoAttemptWhenResetCodeOrPasswordIsBlank() throws Exception {
    var source = remoteAddr("198.51.100.71");

    mockMvc
        .perform(
            post("/api/auth/password-reset/redeem")
                .with(source)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"code": "", "newPassword": "a brand new passphrase"}
                    """))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(
            post("/api/auth/password-reset/redeem")
                .with(source)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"code": "public.secret", "newPassword": " "}
                    """))
        .andExpect(status().isBadRequest());

    assertThat(journaledAttemptsFrom("198.51.100.71")).isZero();
  }

  @Test
  @DisplayName("Should journal no attempt when the invitation code is blank")
  void shouldJournalNoAttemptWhenInvitationCodeIsBlank() throws Exception {
    var source = remoteAddr("198.51.100.72");

    mockMvc
        .perform(
            post("/api/auth/invitation/lookup")
                .with(source)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"code\": \" \"}"))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(
            post("/api/auth/invitation/accept")
                .with(source)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"code": " ", "displayName": "Invitee", \
                    "password": "a brand new passphrase", "cookieMode": false}
                    """))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(
            post("/api/auth/invitation/decline")
                .with(source)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"code\": \" \"}"))
        .andExpect(status().isBadRequest());

    assertThat(journaledAttemptsFrom("198.51.100.72")).isZero();
  }

  @Test
  @DisplayName("Should keep an empty actor when a password reset is redeemed")
  void shouldKeepEmptyActorWhenPasswordResetIsRedeemed() throws Exception {
    var resetting = authTestSupport.createIdentity();
    try {
      var accountId = resetting.account().getId();
      var code = issuePasswordReset(accountId);

      mockMvc.perform(redeemRequest(code)).andExpect(status().isOk());

      assertThat(
              dsl.select(PASSWORD_RESET_CODE.LAST_MODIFIED_BY)
                  .from(PASSWORD_RESET_CODE)
                  .where(PASSWORD_RESET_CODE.ACCOUNT_ID.eq(accountId))
                  .fetch(PASSWORD_RESET_CODE.LAST_MODIFIED_BY))
          .singleElement()
          .isNull();
      assertThat(
              dsl.select(USER_ACCOUNT.LAST_MODIFIED_BY)
                  .from(USER_ACCOUNT)
                  .where(USER_ACCOUNT.ID.eq(accountId))
                  .fetchSingle(USER_ACCOUNT.LAST_MODIFIED_BY))
          .isNull();
    } finally {
      authTestSupport.deleteIdentity(resetting);
    }
  }

  @Test
  @DisplayName(
      "Should revoke refresh and create no session when a reset is redeemed while disabled")
  void shouldRevokeRefreshAndCreateNoSessionWhenResetIsRedeemedWhileDisabled() throws Exception {
    var locked = authTestSupport.createIdentity();
    try {
      var code = issuePasswordReset(locked.account().getId());
      var sessionIdsBefore =
          authSessionRepository.findByAccountId(locked.account().getId()).stream()
              .map(AuthSession::getId)
              .toList();
      var account = userAccountRepository.findById(locked.account().getId()).orElseThrow();
      account.setEnabled(false);
      userAccountRepository.saveAndFlush(account);

      mockMvc.perform(redeemRequest(code)).andExpect(status().isOk());

      assertThat(authSessionRepository.findByAccountId(locked.account().getId()))
          .hasSameSizeAs(sessionIdsBefore)
          .allSatisfy(session -> {
            assertThat(sessionIdsBefore).contains(session.getId());
            assertThat(session.getRevokedAt()).isNotNull();
          });

      // Refresh authority died with the reset; the Account stays disabled for login.
      mockMvc
          .perform(
              post("/api/auth/refresh")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"refreshToken\": \"%s\"}".formatted(locked.rawRefreshToken())))
          .andExpect(status().isUnauthorized());
      mockMvc
          .perform(
              post("/api/auth/login")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      """
                      {"email": "%s", "password": "a brand new passphrase", "cookieMode": false}
                      """
                          .formatted(locked.account().getEmail())))
          .andExpect(status().isUnauthorized());

      // Re-enabled, the new password signs in.
      var again = userAccountRepository.findById(locked.account().getId()).orElseThrow();
      again.setEnabled(true);
      userAccountRepository.saveAndFlush(again);
      mockMvc
          .perform(
              post("/api/auth/login")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      """
                      {"email": "%s", "password": "a brand new passphrase", "cookieMode": false}
                      """
                          .formatted(locked.account().getEmail())))
          .andExpect(status().isOk());
    } finally {
      authTestSupport.deleteIdentity(locked);
    }
  }

  @Test
  @DisplayName("Should invalidate an issuer's reset codes when the issuer is deleted")
  void shouldInvalidateIssuersResetCodesWhenIssuerIsDeleted() throws Exception {
    var otherAdmin = authTestSupport.createAdminIdentity();
    var target = authTestSupport.createIdentity();
    var backupAdmin = residentOf(serverAdmin.household().getId());
    try {
      var code = issuePasswordReset(target.account().getId());

      graphql(
              authTestSupport.freshAccountBearer(otherAdmin),
              """
              mutation { administrativelyDeleteAccount(input: {accountId: "%s", profileCleanup: ERASE_PROFILE,
                reason: "issuer left"}) { accountId userErrors { __typename } } }
              """
                  .formatted(serverAdmin.account().getId()))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.errors").doesNotExist())
          .andExpect(jsonPath("$.data.administrativelyDeleteAccount.userErrors").isEmpty());

      mockMvc
          .perform(
              post("/api/auth/password-reset/redeem")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      """
                      {"code": "%s", "newPassword": "a brand new passphrase"}
                      """
                          .formatted(code)))
          .andExpect(status().isNotFound());
    } finally {
      authTestSupport.deleteIdentity(target);
      authTestSupport.deleteIdentity(otherAdmin);
      authTestSupport.deleteAccount(backupAdmin.getId());
    }
  }

  @Test
  @DisplayName(
      "Should require reauthentication and audit the successful request when a password reset is"
          + " issued")
  void shouldRequireCeremonyAndAuditWinnerWhenPasswordResetIsIssued() throws Exception {
    var target = authTestSupport.createIdentity();
    try {
      graphql(
              authTestSupport.accountBearer(serverAdmin),
              """
              mutation { issuePasswordReset(input: {accountId: "%s", reason: "locked out"}) {
                issued { code } userErrors { __typename } } }
              """
                  .formatted(target.account().getId()))
          .andExpect(status().isOk())
          .andExpect(
              jsonPath("$.data.issuePasswordReset.userErrors[0].__typename")
                  .value("ReauthenticationRequiredError"));

      graphql(
              authTestSupport.freshAccountBearer(serverAdmin),
              """
              mutation { issuePasswordReset(input: {accountId: "%s", reason: "locked out"}) {
                issued { code } userErrors { __typename } } }
              """
                  .formatted(target.account().getId()))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data.issuePasswordReset.issued.code").isNotEmpty());

      assertThat(
              dsl.fetchCount(
                  SECURITY_AUDIT_EVENT, SECURITY_AUDIT_EVENT.OPERATION.eq("issuePasswordReset")))
          .isEqualTo(1);
    } finally {
      authTestSupport.deleteIdentity(target);
    }
  }

  @Test
  @DisplayName("Should invalidate an issuer's outstanding codes when the issuer is disabled")
  void shouldInvalidateIssuersOutstandingCodesWhenIssuerIsDisabled() throws Exception {
    var otherAdmin = authTestSupport.createAdminIdentity();
    var resetTarget = authTestSupport.createIdentity();
    var invitationCode = issueInvitation("invitee@example.com");
    var resetCode = issuePasswordReset(resetTarget.account().getId());

    try {
      graphql(
              authTestSupport.freshAccountBearer(otherAdmin),
              """
              mutation { disableAccount(input: {accountId: "%s"}) {
                account { enabled } userErrors { __typename } } }
              """
                  .formatted(serverAdmin.account().getId()))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data.disableAccount.account.enabled").value(false));

      mockMvc.perform(lookupRequest(invitationCode)).andExpect(status().isNotFound());
      assertThat(invitationRepository.findAll().getFirst().getStatus())
          .isEqualTo(AccountInvitationStatus.INVALIDATED);

      mockMvc
          .perform(redeemRequest(resetCode))
          .andExpect(status().isNotFound())
          .andExpect(jsonPath("$.code").value("INVALID_CODE"));
      assertThat(resetCodeRepository.findAll().getFirst().getStatus())
          .isEqualTo(PasswordResetCodeStatus.INVALIDATED);
    } finally {
      authTestSupport.deleteIdentity(otherAdmin);
      authTestSupport.deleteIdentity(resetTarget);
    }
  }

  @Test
  @DisplayName("Should create a supervised Profile when a Kid invitation is accepted")
  void shouldCreateSupervisedProfileWhenKidInvitationIsAccepted() throws Exception {
    var code =
        issueInvitation(
            invitationBuilder("invitee@example.com")
                .profileKind(ProfileKind.KID)
                .maximumAllowedRatingAge(7)
                .profileManagerAccountId(serverAdmin.account().getId())
                .build());

    acceptInvitation(code, "Invitee");

    var account = userAccountRepository.findByEmailIgnoreCase("invitee@example.com").orElseThrow();
    var profile = profileRepository.findById(account.getPersonalProfileId()).orElseThrow();
    assertThat(profile.getKind()).isEqualTo(ProfileKind.KID);
    assertThat(profile.getMaximumAllowedRatingAge()).isEqualTo(7);
    assertThat(
            profileManagerRepository.existsByAccountIdAndProfileId(
                serverAdmin.account().getId(), profile.getId()))
        .isTrue();
    assertThat(
            shareRepository.findByProfileIdAndHouseholdIdAndStatus(
                profile.getId(), serverAdmin.household().getId(), ProfileShareStatus.ACTIVE))
        .hasValueSatisfying(share -> assertThat(share.isStructural()).isTrue());
  }

  @Test
  @DisplayName(
      "Should replace the pending invitation when the same email is invited again with different"
          + " case")
  void shouldReplacePendingInvitationWhenSameEmailIsInvitedAgainWithDifferentCase()
      throws Exception {
    var first = issueInvitation("invitee@example.com");
    issueInvitation("Invitee@Example.com");

    assertThat(invitationRepository.findByPublicId(publicIdOf(first)).orElseThrow())
        .satisfies(replaced -> {
          assertThat(replaced.getStatus()).isEqualTo(AccountInvitationStatus.INVALIDATED);
          assertThat(replaced.getInvalidationReason()).isEqualTo("replaced by a newer invitation");
        });
    assertThat(invitationRepository.findAll())
        .filteredOn(invitation -> invitation.getStatus() == AccountInvitationStatus.PENDING)
        .singleElement()
        .extracting(AccountInvitation::getRecipientEmail)
        .isEqualTo("Invitee@Example.com");
  }

  @Test
  @DisplayName("Should return a typed conflict when the claimed email differs only in case")
  void shouldReturnTypedConflictWhenClaimedEmailDiffersOnlyInCase() throws Exception {
    var code = issueInvitation("invitee@example.com");
    var competingAccount =
        authTestSupport.createAccount(builder -> builder.email("Invitee@Example.com"));
    try {
      mockMvc
          .perform(acceptWithBodyTokensRequest(code, "Invitee"))
          .andExpect(status().isConflict())
          .andExpect(jsonPath("$.code").value("INVITATION_EMAIL_ALREADY_USED"));
    } finally {
      authTestSupport.deleteAccount(competingAccount.getId());
    }
  }

  // U+0130, a capital I with a dot, is i under PostgreSQL's lower().
  @ParameterizedTest
  @CsvSource({
    "invitee@example.com, Invitee@Example.COM",
    "invitee@example.com, \u0130nvitee@example.com",
    "\u0130nvitee@example.com, invitee@example.com"
  })
  @DisplayName("Should refuse the invitation when an Account's email differs from it only in case")
  void shouldRefuseInvitationWhenAccountEmailDiffersFromItOnlyInCase(
      String storedEmail, String recipientEmail) throws Exception {
    authTestSupport.createAccount(builder -> builder.email(storedEmail));

    requestInvitation(recipientEmail)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(
            jsonPath("$.data.issueAccountInvitationWithNewProfile.userErrors[0].__typename")
                .value("EmailAlreadyUsedError"));

    assertThat(invitationRepository.findAll()).isEmpty();
  }

  // U+0131, a dotless i, stays itself under lower(): the address is not invitee@example.com.
  @Test
  @DisplayName(
      "Should issue the invitation when the email differs from an Account's by a dotless i")
  void shouldIssueInvitationWhenEmailDiffersFromAccountByDotlessI() throws Exception {
    authTestSupport.createAccount(builder -> builder.email("invitee@example.com"));

    requestInvitation("\u0131nvitee@example.com")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.issueAccountInvitationWithNewProfile.userErrors").isEmpty())
        .andExpect(
            jsonPath("$.data.issueAccountInvitationWithNewProfile.issued.code").isNotEmpty());
  }

  @Test
  @DisplayName("Should throttle reset redemption when a wrong secret is presented repeatedly")
  void shouldThrottleResetRedemptionWhenWrongSecretIsPresentedRepeatedly() throws Exception {
    var target = authTestSupport.createIdentity();
    try {
      var wrongCode = publicIdOf(issuePasswordReset(target.account().getId())) + ".wrong";

      var firstAnswer = rejectedRedemption(wrongCode);
      for (var attempt = 2; attempt <= 5; attempt++) {
        assertThat(rejectedRedemption(wrongCode)).isEqualTo(firstAnswer);
      }

      mockMvc
          .perform(redeemRequest(wrongCode))
          .andExpect(status().isTooManyRequests())
          .andExpect(jsonPath("$.code").value("TOO_MANY_ATTEMPTS"));
    } finally {
      authTestSupport.deleteIdentity(target);
    }
  }

  @Test
  @DisplayName("Should answer not found when an unknown invitation is declined")
  void shouldAnswerNotFoundWhenUnknownInvitationIsDeclined() throws Exception {
    mockMvc
        .perform(declineRequest("unknown.code"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("INVALID_CODE"));
  }

  @Test
  @DisplayName("Should expose only the decision fields when an invitation is looked up")
  void shouldExposeOnlyDecisionFieldsWhenInvitationIsLookedUp() throws Exception {
    var code = issueInvitation("invitee@example.com");

    var preview =
        mockMvc
            .perform(lookupRequest(code))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertThat(objectMapper.readTree(preview).propertyNames())
        .containsExactlyInAnyOrder(
            "recipientEmail",
            "householdName",
            "householdRole",
            "mode",
            "profileName",
            "profileKind",
            "maximumAllowedRatingAge",
            "expiresAt",
            "remainingManagers",
            "householdsLosingProfileAccess",
            "householdsToRequestAgain");
  }

  /** The 404 INVALID_CODE answer, which every miss must repeat verbatim. */
  private String rejectedRedemption(String code) throws Exception {
    return mockMvc
        .perform(redeemRequest(code))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("INVALID_CODE"))
        .andExpect(jsonPath("$.message").value("This code cannot be used."))
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  private static String publicIdOf(String code) {
    return code.substring(0, code.indexOf('.'));
  }

  private void deleteAccounts(String... emails) {
    for (var email : emails) {
      userAccountRepository
          .findByEmailIgnoreCase(email)
          .ifPresent(account -> authTestSupport.deleteAccount(account.getId()));
    }
  }

  @Test
  @DisplayName(
      "Should link the Profile, end visits, request shares again, and invalidate manager"
          + " invitations when a LINK invitation is accepted")
  void
      shouldLinkProfileEndVisitsRequestSharesAgainAndInvalidateManagerInvitationsWhenLinkInvitationIsAccepted()
          throws Exception {
    var previousHost = authTestSupport.createIdentity();
    try {
      var orphan = orphanVisiting(previousHost.household().getId());
      var code =
          issueLinkInvitation(
              LinkInvitationSpec.builder()
                  .profileId(orphan.getId())
                  .profileName(orphan.getName())
                  .profileKind(orphan.getKind())
                  .maximumAllowedRatingAge(orphan.getMaximumAllowedRatingAge())
                  .householdIdsToRequestAgain(List.of(previousHost.household().getId()))
                  .build());
      var managerInvitation =
          managerInvitationRepository.saveAndFlush(
              ProfileManagerInvitation.builder()
                  .profileId(orphan.getId())
                  .profileName(orphan.getName())
                  .inviterAccountId(serverAdmin.account().getId())
                  .inviterDisplayName(serverAdmin.account().getDisplayName())
                  .recipientAccountId(previousHost.account().getId())
                  .recipientEmail(previousHost.account().getEmail())
                  .expiresAt(Instant.now().plusSeconds(3600))
                  .publicId(UUID.randomUUID().toString())
                  .secretDigest(new byte[] {1})
                  .build());

      mockMvc
          .perform(
              post("/api/auth/invitation/lookup")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"code\": \"%s\"}".formatted(code)))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.mode").value("LINK"))
          .andExpect(jsonPath("$.profileName").value("Grandpa Joe"))
          .andExpect(
              jsonPath("$.remainingManagers[0]").value(serverAdmin.account().getDisplayName()))
          .andExpect(
              jsonPath("$.householdsLosingProfileAccess[0]")
                  .value(previousHost.household().getName()))
          .andExpect(
              jsonPath("$.householdsToRequestAgain[0]").value(previousHost.household().getName()));

      mockMvc
          .perform(
              post("/api/auth/invitation/accept")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      """
                      {"code": "%s", "displayName": "Joe", \
                      "password": "a strong passphrase", "cookieMode": false}
                      """
                          .formatted(code)))
          .andExpect(status().isCreated())
          .andExpect(jsonPath("$.accessToken").isNotEmpty());

      var linkedAccount =
          userAccountRepository.findByEmailIgnoreCase("invitee@example.com").orElseThrow();
      assertThat(linkedAccount.getPersonalProfileId()).isEqualTo(orphan.getId());
      var shares = shareRepository.findByProfileId(orphan.getId());
      var home =
          shares.stream()
              .filter(share -> share.getHouseholdId().equals(serverAdmin.household().getId()))
              .findFirst()
              .orElseThrow();
      assertThat(home.getStatus()).isEqualTo(ProfileShareStatus.ACTIVE);
      assertThat(home.isStructural()).isTrue();
      var visits =
          shares.stream()
              .filter(share -> share.getHouseholdId().equals(previousHost.household().getId()))
              .toList();
      assertThat(visits)
          .extracting(ProfileHouseholdShare::getStatus)
          .containsExactlyInAnyOrder(ProfileShareStatus.ENDED, ProfileShareStatus.PENDING);
      var requestedAgain =
          visits.stream()
              .filter(share -> share.getStatus() == ProfileShareStatus.PENDING)
              .findFirst()
              .orElseThrow();
      assertThat(requestedAgain.getRequestedByAccountId()).isEqualTo(linkedAccount.getId());
      assertThat(
              managerInvitationRepository
                  .findById(managerInvitation.getId())
                  .orElseThrow()
                  .getStatus())
          .isEqualTo(ProfileManagerInvitationStatus.INVALIDATED);

      // The linked Profile can never be linked again.
      graphql(
              authTestSupport.accountBearer(serverAdmin),
              """
              mutation { issueAccountInvitationForExistingProfile(input: {
                recipientEmail: "second@example.com", householdRole: MEMBER, profileId: "%s",
                householdIdsToRequestAgain: []}) {
                issued { code } userErrors { __typename } } }
              """
                  .formatted(orphan.getId()))
          .andExpect(status().isOk())
          .andExpect(
              jsonPath("$.data.issueAccountInvitationForExistingProfile.userErrors[0].__typename")
                  .value("ProfileAlreadyLinkedError"));
    } finally {
      managerInvitationRepository.deleteAll();
      userAccountRepository
          .findByEmailIgnoreCase("invitee@example.com")
          .ifPresent(created -> authTestSupport.deleteAccount(created.getId()));
      authTestSupport.deleteIdentity(previousHost);
    }
  }

  @Test
  @DisplayName("Should preserve existing Profile state when a LINK invitation is accepted")
  void shouldPreserveExistingProfileStateWhenLinkInvitationIsAccepted() throws Exception {
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var movie = movieWithFile(library);
    var orphan = restrictedOrphan();
    var history =
        watchHistoryRepository.saveAndFlush(
            WatchHistory.builder()
                .profileId(orphan.getId())
                .collectableId(movie.getId())
                .watchedAt(Instant.parse("2026-08-01T12:00:00Z"))
                .durationSeconds(7200)
                .build());
    var progress =
        sessionProgressRepository.saveAndFlush(
            SessionProgress.builder()
                .sessionId(UUID.randomUUID())
                .profileId(orphan.getId())
                .mediaFileId(movie.getFiles().iterator().next().getId())
                .positionSeconds(1800)
                .percentComplete(25.0)
                .durationSeconds(7200)
                .build());

    try {
      var code =
          issueLinkInvitation(
              LinkInvitationSpec.builder()
                  .profileId(orphan.getId())
                  .profileName(orphan.getName())
                  .profileKind(orphan.getKind())
                  .maximumAllowedRatingAge(orphan.getMaximumAllowedRatingAge())
                  .householdIdsToRequestAgain(List.of())
                  .build());

      acceptInvitation(code, "Joe");

      var preserved = profileRepository.findById(orphan.getId()).orElseThrow();
      assertThat(preserved.getName()).isEqualTo("Grandpa Joe");
      assertThat(preserved.getPicture()).isEqualTo("profile://grandpa-joe");
      assertThat(preserved.getPinHash()).isEqualTo("stored-pin-hash");
      assertThat(preserved.getKind()).isEqualTo(ProfileKind.KID);
      assertThat(preserved.getMaximumAllowedRatingAge()).isEqualTo(10);
      assertThat(
              profileManagerRepository.existsByAccountIdAndProfileId(
                  serverAdmin.account().getId(), orphan.getId()))
          .isTrue();
      assertThat(watchHistoryRepository.findById(history.getId()))
          .hasValueSatisfying(row -> assertThat(row.getProfileId()).isEqualTo(orphan.getId()));
      assertThat(sessionProgressRepository.findById(progress.getId()))
          .hasValueSatisfying(row -> assertThat(row.getProfileId()).isEqualTo(orphan.getId()));
    } finally {
      watchHistoryRepository.deleteById(history.getId());
      sessionProgressRepository.deleteById(progress.getId());
      movieRepository.deleteById(movie.getId());
      libraryRepository.deleteById(library.getId());
    }
  }

  /** An unlinked Profile managed by the admin, at home and actively visiting one Household. */
  private Profile orphanVisiting(UUID visitedHouseholdId) {
    return transactionTemplate.execute(_ -> {
      var profile =
          profileRepository.saveAndFlush(
              ProfileFixture.defaultProfileBuilder()
                  .householdId(serverAdmin.household().getId())
                  .name("Grandpa Joe")
                  .build());
      profileManagerRepository.saveAndFlush(
          ProfileManager.builder()
              .accountId(serverAdmin.account().getId())
              .profileId(profile.getId())
              .build());
      shareRepository.saveAndFlush(
          ProfileHouseholdShare.builder()
              .profileId(profile.getId())
              .householdId(serverAdmin.household().getId())
              .status(ProfileShareStatus.ACTIVE)
              .build());
      shareRepository.saveAndFlush(
          ProfileHouseholdShare.builder()
              .profileId(profile.getId())
              .householdId(visitedHouseholdId)
              .status(ProfileShareStatus.ACTIVE)
              .build());
      return profile;
    });
  }

  private Profile restrictedOrphan() {
    return transactionTemplate.execute(_ -> {
      var profile =
          profileRepository.saveAndFlush(
              ProfileFixture.kidProfileBuilder()
                  .householdId(serverAdmin.household().getId())
                  .name("Grandpa Joe")
                  .picture("profile://grandpa-joe")
                  .pinHash("stored-pin-hash")
                  .maximumAllowedRatingAge(10)
                  .build());
      profileManagerRepository.saveAndFlush(
          ProfileManager.builder()
              .accountId(serverAdmin.account().getId())
              .profileId(profile.getId())
              .build());
      shareRepository.saveAndFlush(
          ProfileHouseholdShare.builder()
              .profileId(profile.getId())
              .householdId(serverAdmin.household().getId())
              .status(ProfileShareStatus.ACTIVE)
              .build());
      return profile;
    });
  }

  private UserAccount residentOf(UUID householdId) {
    return transactionTemplate.execute(_ -> {
      var profile =
          profileRepository.saveAndFlush(
              ProfileFixture.defaultProfileBuilder().householdId(householdId).build());
      var account =
          userAccountRepository.saveAndFlush(
              AccountFixture.defaultAccountBuilder()
                  .householdId(householdId)
                  .householdRole(HouseholdRole.ADMIN)
                  .personalProfileId(profile.getId())
                  .build());
      shareRepository.saveAndFlush(
          ProfileHouseholdShare.builder()
              .profileId(profile.getId())
              .householdId(householdId)
              .status(ProfileShareStatus.ACTIVE)
              .structural(true)
              .build());
      return account;
    });
  }

  private Movie movieWithFile(Library library) {
    var file =
        MediaFile.builder()
            .libraryId(library.getId())
            .status(MediaFileStatus.MATCHED)
            .filename("preserved-profile.mkv")
            .filepathUri("file:///media/preserved-profile.mkv")
            .build();
    return movieRepository.saveAndFlush(
        Movie.builder()
            .title("Preserved Profile")
            .titleSort("Preserved Profile")
            .files(Set.of(file))
            .library(library)
            .build());
  }

  private String issueLinkInvitation(LinkInvitationSpec invitation) throws Exception {
    var issuedPath = "$.data.issueAccountInvitationForExistingProfile.issued";
    var response =
        graphql(
                authTestSupport.accountBearer(serverAdmin),
                """
                mutation { issueAccountInvitationForExistingProfile(input: {
                  recipientEmail: "invitee@example.com", householdRole: MEMBER, profileId: "%s",
                  householdIdsToRequestAgain: %s}) {
                  issued { code invitation { profile {
                    __typename
                    ... on ExistingAccountInvitationProfile {
                      id name kind maximumAllowedRatingAge
                    }
                  } } } userErrors { __typename } } }
                """
                    .formatted(
                        invitation.profileId(),
                        objectMapper.writeValueAsString(invitation.householdIdsToRequestAgain())))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(
                jsonPath(issuedPath + ".invitation" + ".profile" + ".__typename")
                    .value("ExistingAccountInvitationProfile"))
            .andExpect(
                jsonPath(issuedPath + ".invitation" + ".profile" + ".id")
                    .value(invitation.profileId().toString()))
            .andReturn()
            .getResponse()
            .getContentAsString();
    var issued =
        objectMapper
            .readTree(response)
            .path("data")
            .path("issueAccountInvitationForExistingProfile")
            .path("issued");
    var profile = issued.path("invitation").path("profile");
    assertThat(profile.path("name").asString()).isEqualTo(invitation.profileName());
    assertThat(profile.path("kind").asString()).isEqualTo(invitation.profileKind().name());
    if (invitation.maximumAllowedRatingAge() == null) {
      assertThat(profile.path("maximumAllowedRatingAge").isNull()).isTrue();
    } else {
      assertThat(profile.path("maximumAllowedRatingAge").asInt())
          .isEqualTo(invitation.maximumAllowedRatingAge());
    }

    return issued.path("code").asString();
  }

  private String issueInvitation(String email) throws Exception {
    return issueInvitation(invitationBuilder(email).build());
  }

  private InvitationSpec.InvitationSpecBuilder invitationBuilder(String email) {
    return InvitationSpec.builder()
        .email(email)
        .householdId(serverAdmin.household().getId())
        .profileName("Invitee")
        .profileKind(ProfileKind.ADULT);
  }

  /** Issues a MEMBER invitation with a new Adult Profile, leaving the answer to the caller. */
  private ResultActions requestInvitation(String email) throws Exception {
    return graphql(
        authTestSupport.accountBearer(serverAdmin),
        """
        mutation { issueAccountInvitationWithNewProfile(input: {recipientEmail: "%s",
          householdId: "%s", householdRole: MEMBER, profileName: "Invitee",
          profileKind: ADULT}) { issued { code } userErrors { __typename } } }
        """
            .formatted(email, serverAdmin.household().getId()));
  }

  private String issueInvitation(InvitationSpec invitation) throws Exception {
    var issuedPath = "$.data.issueAccountInvitationWithNewProfile.issued";
    var response =
        graphql(
                authTestSupport.accountBearer(serverAdmin),
                """
                mutation { issueAccountInvitationWithNewProfile(input: {recipientEmail: "%s",
                  householdId: "%s", householdRole: MEMBER, profileName: "%s",
                  profileKind: %s%s}) {
                  issued { code invitation { status profile {
                    __typename
                    ... on NewAccountInvitationProfile { name kind maximumAllowedRatingAge }
                  } } } userErrors { __typename } } }
                """
                    .formatted(
                        invitation.email(),
                        invitation.householdId(),
                        invitation.profileName(),
                        invitation.profileKind(),
                        restrictionArguments(invitation)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(
                jsonPath(issuedPath + ".invitation" + ".profile" + ".__typename")
                    .value("NewAccountInvitationProfile"))
            .andExpect(jsonPath(issuedPath + ".code").isNotEmpty())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return objectMapper
        .readTree(response)
        .path("data")
        .path("issueAccountInvitationWithNewProfile")
        .path("issued")
        .path("code")
        .asString();
  }

  private static MockHttpServletRequestBuilder lookupRequest(String code) {
    return codeRequest("/api/auth/invitation/lookup", code);
  }

  private static MockHttpServletRequestBuilder declineRequest(String code) {
    return codeRequest("/api/auth/invitation/decline", code);
  }

  private static MockHttpServletRequestBuilder codeRequest(String path, String code) {
    return post(path)
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"code\": \"%s\"}".formatted(code));
  }

  private static MockHttpServletRequestBuilder acceptWithBodyTokensRequest(
      String code, String displayName) {
    return post("/api/auth/invitation/accept")
        .contentType(MediaType.APPLICATION_JSON)
        .content(
            """
            {"code": "%s", "displayName": "%s", \
            "password": "a strong passphrase", "cookieMode": false}
            """
                .formatted(code, displayName));
  }

  private MockHttpServletRequestBuilder redeemRequest(String code) {
    return post("/api/auth/password-reset/redeem")
        .with(remoteAddr(attemptSource.address()))
        .contentType(MediaType.APPLICATION_JSON)
        .content(
            """
            {"code": "%s", "newPassword": "a brand new passphrase"}
            """
                .formatted(code));
  }

  private void acceptInvitation(String code, String displayName) throws Exception {
    mockMvc.perform(acceptWithBodyTokensRequest(code, displayName)).andExpect(status().isCreated());
  }

  private ConcurrentAcceptance.ConcurrentAcceptanceBuilder concurrentAcceptanceBuilder(
      String code, String displayName) {
    return ConcurrentAcceptance.builder().code(code).displayName(displayName);
  }

  private int acceptWhenStarted(ConcurrentAcceptance acceptance) throws Exception {
    acceptance.ready().countDown();
    if (!acceptance.start().await(10, TimeUnit.SECONDS)) {
      throw new AssertionError("concurrent invitation acceptance did not start");
    }

    return mockMvc
        .perform(acceptWithBodyTokensRequest(acceptance.code(), acceptance.displayName()))
        .andReturn()
        .getResponse()
        .getStatus();
  }

  private RowLockTarget householdGuardLock(UUID householdId) {
    return RowLockTarget.builder()
        .dataSource(dataSource)
        .table("household_guard")
        .keyColumn("household_id")
        .rowId(householdId)
        .build();
  }

  private String issuePasswordReset(UUID accountId) throws Exception {
    var response =
        graphql(
                authTestSupport.freshAccountBearer(serverAdmin),
                """
                mutation { issuePasswordReset(input: {accountId: "%s", reason: "support"}) {
                  issued { code } userErrors { __typename } } }
                """
                    .formatted(accountId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return objectMapper
        .readTree(response)
        .path("data")
        .path("issuePasswordReset")
        .path("issued")
        .path("code")
        .asString();
  }

  private int journaledAttemptsFrom(String ipAddress) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM credential_attempt WHERE host(ip_address) = ?",
        Integer.class,
        ipAddress);
  }

  private ResultActions graphql(String bearer, String query) throws Exception {
    return mockMvc.perform(graphqlRequest(bearer, query));
  }

  /**
   * Optional restriction arguments of the issue mutation, rendered only when the spec sets them.
   */
  private static String restrictionArguments(InvitationSpec invitation) {
    var arguments = new StringBuilder();
    if (invitation.maximumAllowedRatingAge() != null) {
      arguments.append(", maximumAllowedRatingAge: ").append(invitation.maximumAllowedRatingAge());
    }

    if (invitation.profileManagerAccountId() != null) {
      arguments
          .append(", profileManagerAccountId: \"")
          .append(invitation.profileManagerAccountId())
          .append('"');
    }

    return arguments.toString();
  }

  @Builder
  private record LinkInvitationSpec(
      UUID profileId,
      String profileName,
      ProfileKind profileKind,
      Integer maximumAllowedRatingAge,
      List<UUID> householdIdsToRequestAgain) {}

  @Builder
  private record InvitationSpec(
      String email,
      UUID householdId,
      String profileName,
      ProfileKind profileKind,
      Integer maximumAllowedRatingAge,
      UUID profileManagerAccountId) {}

  @Builder
  private record ConcurrentAcceptance(
      String code, String displayName, CountDownLatch ready, CountDownLatch start) {}

  @Test
  @DisplayName("Should admit the new password when a verified reset replaces a throttled password")
  void shouldAdmitNewPasswordWhenVerifiedResetReplacesThrottledPassword() throws Exception {
    var target = authTestSupport.createIdentity();
    try {
      var email = target.account().getEmail();
      var code = issuePasswordReset(target.account().getId());
      exhaustPublicLogin(email);
      mockMvc.perform(redeemRequest(code + "x")).andExpect(status().isNotFound());
      mockMvc.perform(passwordLogin(email, "wrong")).andExpect(status().isTooManyRequests());

      mockMvc.perform(redeemRequest(code)).andExpect(status().is2xxSuccessful());
      mockMvc.perform(passwordLogin(email, "a brand new passphrase")).andExpect(status().isOk());
    } finally {
      authTestSupport.deleteIdentity(target);
    }
  }

  private void exhaustPublicLogin(String email) throws Exception {
    for (var i = 0; i < 5; i++) {
      mockMvc.perform(passwordLogin(email, "wrong")).andExpect(status().isUnauthorized());
    }

    mockMvc.perform(passwordLogin(email, "wrong")).andExpect(status().isTooManyRequests());
  }

  private MockHttpServletRequestBuilder passwordLogin(String email, String password) {
    return loginRequest(LoginRequest.builder().email(email).password(password));
  }

  private MockHttpServletRequestBuilder loginRequest(LoginRequest.LoginRequestBuilder login) {
    return post("/api/auth/login")
        .with(remoteAddr(attemptSource.address()))
        .contentType(MediaType.APPLICATION_JSON)
        .content(objectMapper.writeValueAsString(login.build()));
  }

  @Test
  @DisplayName("Should admit the client that reset the password when public login is used up")
  void shouldAdmitClientThatResetPasswordWhenPublicLoginIsUsedUp() throws Exception {
    var target = authTestSupport.createIdentity();
    try {
      var email = target.account().getEmail();
      var response =
          mockMvc
              .perform(redeemRequest(issuePasswordReset(target.account().getId())))
              .andExpect(status().isOk())
              .andExpect(jsonPath("$.accessToken").doesNotExist())
              .andExpect(jsonPath("$.knownClientToken").isNotEmpty())
              .andReturn()
              .getResponse();
      var token =
          objectMapper.readTree(response.getContentAsString()).path("knownClientToken").asString();

      exhaustPublicLogin(email);
      mockMvc.perform(knownClientLogin(email, token + "x")).andExpect(status().isTooManyRequests());
      mockMvc.perform(knownClientLogin(email, token)).andExpect(status().isOk());
      mockMvc.perform(knownClientLogin(email, token)).andExpect(status().isOk());
      mockMvc.perform(passwordLogin(email, "wrong")).andExpect(status().isTooManyRequests());
    } finally {
      authTestSupport.deleteIdentity(target);
    }
  }

  private MockHttpServletRequestBuilder knownClientLogin(String email, String token) {
    return loginRequest(
        LoginRequest.builder()
            .email(email)
            .password("a brand new passphrase")
            .knownClientToken(token));
  }

  @Test
  @DisplayName("Should require CSRF and count under its own limit when a known browser signs in")
  void shouldRequireCsrfAndCountUnderItsOwnLimitWhenKnownBrowserSignsIn() throws Exception {
    var target = authTestSupport.createIdentity();
    try {
      var email = target.account().getEmail();
      var code = issuePasswordReset(target.account().getId());
      var response =
          mockMvc
              .perform(
                  redeemRequest(code)
                      .content(
                          """
                          {"code":"%s","newPassword":"replacement","cookieMode":true}
                          """
                              .formatted(code)))
              .andExpect(status().isOk())
              .andExpect(jsonPath("$.knownClientToken").doesNotExist())
              .andExpect(cookie().doesNotExist(AuthCookies.ACCESS_COOKIE))
              .andExpect(cookie().doesNotExist(AuthCookies.REFRESH_COOKIE))
              .andReturn()
              .getResponse();
      assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).contains("no-store");
      var knownClient = response.getCookie(AuthCookies.knownClientCookie(target.account().getId()));
      assertThat(knownClient).isNotNull();

      exhaustPublicLogin(email);
      var csrf = response.getCookie(AuthCookies.CSRF_COOKIE);
      mockMvc
          .perform(browserLogin(email, "replacement").cookie(knownClient))
          .andExpect(status().isForbidden());
      mockMvc
          .perform(
              browserLogin(email, "wrong")
                  .cookie(knownClient, csrf)
                  .header(AuthCookies.CSRF_HEADER, csrf.getValue()))
          .andExpect(status().isUnauthorized());
      mockMvc
          .perform(
              browserLogin(email, "replacement")
                  .cookie(knownClient, csrf)
                  .header(AuthCookies.CSRF_HEADER, csrf.getValue()))
          .andExpect(status().isOk());
    } finally {
      authTestSupport.deleteIdentity(target);
    }
  }

  private MockHttpServletRequestBuilder browserLogin(String email, String password) {
    return loginRequest(LoginRequest.builder().email(email).password(password).cookieMode(true));
  }

  @Test
  @DisplayName(
      "Should preserve the public wait and refresh session when a password reset rolls back")
  void shouldPreservePublicWaitAndRefreshSessionWhenPasswordResetRollsBack() throws Exception {
    var target = authTestSupport.createIdentity();
    try {
      var email = target.account().getEmail();
      var code = issuePasswordReset(target.account().getId());
      exhaustPublicLogin(email);
      var command =
          RedeemPasswordResetCommand.builder()
              .code(code)
              .newPassword("a brand new passphrase")
              .ipAddress(attemptSource.address())
              .build();

      var discarded =
          transactionTemplate.execute(status -> {
            var token = resets.redeem(command);
            status.setRollbackOnly();
            return token;
          });

      assertThat(redeemedResetsFor(target.account().getId())).isZero();
      mockMvc
          .perform(knownClientLogin(email, discarded.value()))
          .andExpect(status().isTooManyRequests());
      mockMvc
          .perform(
              post("/api/auth/refresh")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      """
                      {"refreshToken":"%s"}
                      """
                          .formatted(target.rawRefreshToken())))
          .andExpect(status().isOk());
      mockMvc.perform(redeemRequest(code)).andExpect(status().isOk());
      assertThat(redeemedResetsFor(target.account().getId())).isOne();
    } finally {
      authTestSupport.deleteIdentity(target);
    }
  }

  private int redeemedResetsFor(UUID accountId) {
    return dsl.fetchCount(
        SECURITY_AUDIT_EVENT,
        SECURITY_AUDIT_EVENT
            .ACTOR_ACCOUNT_ID
            .eq(accountId)
            .and(SECURITY_AUDIT_EVENT.OPERATION.eq("redeemPasswordReset"))
            .and(SECURITY_AUDIT_EVENT.OUTCOME.eq("SUCCESS")));
  }
}
