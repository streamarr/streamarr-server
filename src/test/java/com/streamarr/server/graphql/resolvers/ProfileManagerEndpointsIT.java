package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.jooq.generated.enums.ProfileManagerInvitationStatus.PENDING;
import static com.streamarr.server.jooq.generated.tables.CredentialAttempt.CREDENTIAL_ATTEMPT;
import static com.streamarr.server.jooq.generated.tables.Profile.PROFILE;
import static com.streamarr.server.jooq.generated.tables.ProfileManagerInvitation.PROFILE_MANAGER_INVITATION;
import static com.streamarr.server.jooq.generated.tables.SecurityAuditEvent.SECURITY_AUDIT_EVENT;
import static com.streamarr.server.support.AuthTestSupport.remoteAddr;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileManager;
import com.streamarr.server.domain.auth.ProfileManagerInvitation;
import com.streamarr.server.domain.auth.ProfileManagerInvitationStatus;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.pagination.Position;
import com.streamarr.server.domain.pagination.SortValue;
import com.streamarr.server.fixtures.AccountFixture;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.graphql.cursor.PositionCursorCodec;
import com.streamarr.server.jooq.generated.enums.CredentialKind;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileManagerInvitationRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.pagination.ListIdentity;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.PostgresLockTestSupport;
import com.streamarr.server.support.PostgresLockTestSupport.HeldRowLock;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import javax.sql.DataSource;
import lombok.Builder;
import org.awaitility.Awaitility;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Tag("IntegrationTest")
@DisplayName("Profile Manager Endpoints Integration Tests")
class ProfileManagerEndpointsIT extends AbstractIntegrationTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private ProfileRepository profileRepository;
  @Autowired private ProfileManagerRepository profileManagerRepository;
  @Autowired private PositionCursorCodec positionCursors;
  @Autowired private ProfileManagerInvitationRepository invitationRepository;
  @Autowired private ProfileHouseholdShareRepository shareRepository;
  @Autowired private UserAccountRepository userAccountRepository;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private DSLContext dsl;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbcTemplate;

  private AuthTestSupport.TestIdentity manager;
  private AuthTestSupport.TestIdentity recipient;

  @BeforeEach
  void setUp() {
    dsl.deleteFrom(SECURITY_AUDIT_EVENT).execute();
    manager = authTestSupport.createAdminIdentity();
    recipient = authTestSupport.createIdentity();
  }

  @AfterEach
  void tearDown() {
    invitationRepository.deleteAll();
    authTestSupport.deleteIdentity(recipient);
    authTestSupport.deleteIdentity(manager);
  }

  @Test
  @DisplayName(
      "Should give an empty list when asked for the pending invitations of a Profile that does not"
          + " exist")
  void shouldGiveAnEmptyListWhenAskedForThePendingInvitationsOfAProfileThatDoesNotExist()
      throws Exception {
    graphql(
            authTestSupport.accountBearer(manager),
            """
            query { pendingManagerInvitationsForProfile(profileId: "%s") {
              edges { node { id } } } }
            """
                .formatted(UUID.randomUUID()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.pendingManagerInvitationsForProfile.edges").isEmpty());
  }

  @Test
  @DisplayName(
      "Should give a device-bound session an empty list when it asks for the invitations it"
          + " received")
  void shouldGiveADeviceBoundSessionAnEmptyListWhenItAsksForTheInvitationsItReceived()
      throws Exception {
    issueManagerInvitation(managedOrphan());

    graphql(
            authTestSupport.deviceBoundProfileBearer(recipient),
            "query { pendingManagerInvitations { edges { node { id } } } }")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.pendingManagerInvitations.edges").isEmpty());
  }

  @Test
  @DisplayName("Should grant management when the named Account accepts by id without the code")
  void shouldGrantManagementWhenTheNamedAccountAcceptsByIdWithoutTheCode() throws Exception {
    var orphan = managedOrphan();
    var invitationId = issueManagerInvitation(orphan).invitationId();

    graphql(
            authTestSupport.accountBearer(recipient),
            "query { pendingManagerInvitations { edges { node { id profileName } } } }")
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.data.pendingManagerInvitations.edges[0].node.id").value(invitationId));

    graphql(authTestSupport.accountBearer(recipient), acceptManagerInvitation(invitationId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.acceptManagerInvitation.invitation.status").value("ACCEPTED"));

    assertThat(
            profileManagerRepository.existsByAccountIdAndProfileId(
                recipient.account().getId(), orphan.getId()))
        .isTrue();
    assertThat(journaledAddresses(invitationId)).isEmpty();

    // The named Account learns that its own invitation was decided; the inviter learns the same.
    graphql(authTestSupport.accountBearer(recipient), acceptManagerInvitation(invitationId))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.data.acceptManagerInvitation.userErrors[0].__typename")
                .value("InvitationNotPendingError"));
    graphql(
            authTestSupport.accountBearer(manager),
            """
            mutation { cancelManagerInvitation(input: {invitationId: "%s"}) {
              invitation { status } userErrors { __typename } } }
            """
                .formatted(invitationId))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.data.cancelManagerInvitation.userErrors[0].__typename")
                .value("InvitationNotPendingError"));
  }

  @Test
  @DisplayName(
      "Should refuse with ManagerInvitationNotFoundError when another Account decides by id or no"
          + " invitation has the id")
  void
      shouldRefuseWithManagerInvitationNotFoundWhenAnotherAccountDecidesByIdOrNoInvitationHasTheId()
          throws Exception {
    var invitationId = issueManagerInvitation(managedOrphan()).invitationId();
    var inviter = authTestSupport.accountBearer(manager);

    for (var id : List.of(invitationId, UUID.randomUUID().toString())) {
      graphql(inviter, acceptManagerInvitation(id))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.errors").doesNotExist())
          .andExpect(
              jsonPath("$.data.acceptManagerInvitation.userErrors[0].__typename")
                  .value("ManagerInvitationNotFoundError"));
      graphql(inviter, declineManagerInvitation(id))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.errors").doesNotExist())
          .andExpect(
              jsonPath("$.data.declineManagerInvitation.userErrors[0].__typename")
                  .value("ManagerInvitationNotFoundError"));
    }

    assertThat(invitationRepository.findById(UUID.fromString(invitationId)).orElseThrow())
        .extracting(invitation -> invitation.getStatus().name())
        .isEqualTo("PENDING");
  }

  @Test
  @DisplayName(
      "Should refuse with InvitationNotPendingError when the named Account accepts an expired"
          + " invitation")
  void shouldRefuseWithInvitationNotPendingWhenTheNamedAccountAcceptsAnExpiredInvitation()
      throws Exception {
    var invitationId = issueManagerInvitation(managedOrphan()).invitationId();
    transactionTemplate.executeWithoutResult(_ ->
        dsl.update(PROFILE_MANAGER_INVITATION)
            .set(PROFILE_MANAGER_INVITATION.EXPIRES_AT, OffsetDateTime.now().minusMinutes(1))
            .where(PROFILE_MANAGER_INVITATION.ID.eq(UUID.fromString(invitationId)))
            .execute());

    graphql(authTestSupport.accountBearer(recipient), acceptManagerInvitation(invitationId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(
            jsonPath("$.data.acceptManagerInvitation.userErrors[0].__typename")
                .value("InvitationNotPendingError"));
    assertThat(
            profileManagerRepository.existsByAccountIdAndProfileId(
                recipient.account().getId(), manager.profile().getId()))
        .isFalse();
  }

  @Test
  @DisplayName("Should answer the invitation when the named Account looks up its code")
  void shouldAnswerTheInvitationWhenTheNamedAccountLooksUpItsCode() throws Exception {
    var issued = issueManagerInvitation(managedOrphan());

    graphql(authTestSupport.accountBearer(recipient), lookUpManagerInvitationCode(issued.code()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.lookUpManagerInvitationCode.userErrors").isEmpty())
        .andExpect(
            jsonPath("$.data.lookUpManagerInvitationCode.invitation.id")
                .value(issued.invitationId()))
        .andExpect(
            jsonPath("$.data.lookUpManagerInvitationCode.invitation.status").value("PENDING"));

    assertThat(journaledAddresses(issued.invitationId())).containsExactly("198.51.100.42");
  }

  @Test
  @DisplayName(
      "Should count the lookup as a credential attempt when another Account presents the code")
  void shouldCountTheLookupAsACredentialAttemptWhenAnotherAccountPresentsTheCode()
      throws Exception {
    var issued = issueManagerInvitation(managedOrphan());

    graphql(authTestSupport.accountBearer(manager), lookUpManagerInvitationCode(issued.code()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.lookUpManagerInvitationCode.invitation").isEmpty())
        .andExpect(
            jsonPath("$.data.lookUpManagerInvitationCode.userErrors[0].__typename")
                .value("ManagerInvitationNotFoundError"));

    assertThat(journaledAddresses(issued.invitationId())).containsExactly("198.51.100.42");
  }

  @Test
  @DisplayName(
      "Should keep the code out of the answer when a code lookup names a field the input lacks")
  void shouldKeepCodeOutOfAnswerWhenCodeLookupNamesFieldInputLacks() throws Exception {
    var orphan = managedOrphan();
    var code = issueManagerInvitation(orphan).code();

    var response =
        graphql(
                authTestSupport.accountBearer(recipient),
                """
                mutation { lookUpManagerInvitationCode(input: {code: "%s", profileId: "%s"}) {
                  invitation { status } } }
                """
                    .formatted(code, orphan.getId()))
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertThat(response).contains("profileId").doesNotContain(code);
  }

  @Test
  @DisplayName(
      "Should forbid the lookup before counting an attempt when the session is device-bound")
  void shouldForbidTheLookupBeforeCountingAnAttemptWhenTheSessionIsDeviceBound() throws Exception {
    var issued = issueManagerInvitation(managedOrphan());

    graphql(
            authTestSupport.deviceBoundProfileBearer(recipient),
            lookUpManagerInvitationCode(issued.code()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors[0].extensions.errorType").value("PERMISSION_DENIED"))
        .andExpect(jsonPath("$.data.lookUpManagerInvitationCode").isEmpty());

    assertThat(journaledAddresses(issued.invitationId())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should throttle a code lookup with a retry hint when wrong secrets exceed the limit")
  void shouldThrottleACodeLookupWithARetryHintWhenWrongSecretsExceedTheLimit() throws Exception {
    var issued = issueManagerInvitation(managedOrphan());
    var bearer = authTestSupport.accountBearer(recipient);
    var publicId = issued.code().substring(0, issued.code().indexOf('.'));

    for (var attempt = 0; attempt < 5; attempt++) {
      graphql(bearer, lookUpManagerInvitationCode(publicId + ".wrong-secret-" + attempt))
          .andExpect(status().isOk())
          .andExpect(
              jsonPath("$.data.lookUpManagerInvitationCode.userErrors[0].__typename")
                  .value("ManagerInvitationNotFoundError"));
    }

    graphql(bearer, lookUpManagerInvitationCode(issued.code()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors[0].extensions.errorType").value("UNAVAILABLE"))
        .andExpect(jsonPath("$.errors[0].extensions.code").value("TOO_MANY_CREDENTIAL_ATTEMPTS"))
        .andExpect(jsonPath("$.errors[0].extensions.retryAfterSeconds").isNumber());
    assertThat(invitationRepository.findById(UUID.fromString(issued.invitationId())).orElseThrow())
        .extracting(invitation -> invitation.getStatus().name())
        .isEqualTo("PENDING");
  }

  @Test
  @DisplayName("Should hide manager invitations when the caller only supervises by share")
  void shouldHideManagerInvitationsWhenCallerOnlySupervisesByShare() throws Exception {
    var namedRecipientId = transactionTemplate.execute(_ -> secondLocalManagerId());
    var invitation =
        transactionTemplate.execute(_ -> {
          var kid =
              profileRepository.saveAndFlush(
                  ProfileFixture.kidProfileBuilder()
                      .householdId(manager.household().getId())
                      .name("Visiting Kid")
                      .build());
          profileManagerRepository.saveAndFlush(
              ProfileManager.builder()
                  .accountId(manager.account().getId())
                  .profileId(kid.getId())
                  .build());
          shareRepository.saveAndFlush(
              ProfileHouseholdShare.builder()
                  .profileId(kid.getId())
                  .householdId(manager.household().getId())
                  .status(ProfileShareStatus.ACTIVE)
                  .build());
          shareRepository.saveAndFlush(
              ProfileHouseholdShare.builder()
                  .profileId(kid.getId())
                  .householdId(recipient.household().getId())
                  .status(ProfileShareStatus.ACTIVE)
                  .build());
          return invitationRepository.saveAndFlush(
              ProfileManagerInvitation.builder()
                  .profileId(kid.getId())
                  .profileName(kid.getName())
                  .inviterAccountId(manager.account().getId())
                  .inviterDisplayName(manager.account().getDisplayName())
                  .recipientAccountId(namedRecipientId)
                  .recipientEmail("named-recipient@example.com")
                  .expiresAt(Instant.now().plusSeconds(3600))
                  .publicId(UUID.randomUUID().toString())
                  .secretDigest(new byte[] {1})
                  .build());
        });

    graphql(
            authTestSupport.accountBearer(recipient),
            """
            query { pendingManagerInvitationsForProfile(profileId: "%s") {
              edges { node { id recipientEmail } } } }
            """
                .formatted(invitation.getProfileId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.pendingManagerInvitationsForProfile.edges").isEmpty());
  }

  @Test
  @DisplayName(
      "Should reject an invitation cursor when it continues another Account's or Profile's list")
  void shouldRejectAnInvitationCursorWhenItContinuesAnotherAccountsOrProfilesList()
      throws Exception {
    var otherRecipient =
        positionCursors
            .encode(
                new ListIdentity("received-manager-invitations", UUID.randomUUID()),
                new Position(new SortValue.OfInstant(Instant.now()), UUID.randomUUID()))
            .getValue();
    var receivedList =
        positionCursors
            .encode(
                new ListIdentity("received-manager-invitations", manager.profile().getId()),
                new Position(new SortValue.OfInstant(Instant.now()), UUID.randomUUID()))
            .getValue();

    graphql(
            authTestSupport.accountBearer(recipient),
            """
            query { pendingManagerInvitations(after: "%s") { edges { node { id } } } }
            """
                .formatted(otherRecipient))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors[0].extensions.code").value("INVALID_CURSOR"));
    graphql(
            authTestSupport.accountBearer(manager),
            """
            query { pendingManagerInvitationsForProfile(profileId: "%s", after: "%s") {
              edges { node { id } } } }
            """
                .formatted(manager.profile().getId(), receivedList))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors[0].extensions.code").value("INVALID_CURSOR"));
  }

  @Test
  @DisplayName(
      "Should give each received invitation an ascending order key when the Account lists them")
  void shouldGiveEachReceivedInvitationAnAscendingOrderKeyWhenTheAccountListsThem()
      throws Exception {
    persistPendingInvitations(3);

    var page =
        graphql(
                authTestSupport.accountBearer(recipient),
                "query { pendingManagerInvitations(first: 3) { edges { orderKey } } }")
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertThat(
            objectMapper.readTree(page).at("/data/pendingManagerInvitations/edges").valueStream())
        .extracting(edge -> edge.path("orderKey").asString())
        .hasSize(3)
        .doesNotHaveDuplicates()
        .isSorted();
  }

  @Test
  @DisplayName(
      "Should default backward pagination to one hundred when only a before cursor is provided")
  void shouldDefaultBackwardPaginationToOneHundredWhenOnlyBeforeCursorIsProvided()
      throws Exception {
    persistPendingInvitations(102);

    var firstPage =
        graphql(
                authTestSupport.accountBearer(recipient),
                """
                query { pendingManagerInvitations(first: 102) {
                  edges { cursor node { id } } } }
                """)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(jsonPath("$.data.pendingManagerInvitations.edges.length()").value(102))
            .andReturn()
            .getResponse()
            .getContentAsString();
    var edges =
        objectMapper
            .readTree(firstPage)
            .path("data")
            .path("pendingManagerInvitations")
            .path("edges");
    var before = edges.get(edges.size() - 1).path("cursor").asString();

    graphql(
            authTestSupport.accountBearer(recipient),
            """
            query { pendingManagerInvitations(before: "%s") {
              edges { node { id } } } }
            """
                .formatted(before))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.pendingManagerInvitations.edges.length()").value(100));
  }

  @Test
  @DisplayName("Should decline an invitation by id when the named Account declines it")
  void shouldDeclineAnInvitationByIdWhenTheNamedAccountDeclinesIt() throws Exception {
    var invitationId = issueManagerInvitation(managedOrphan()).invitationId();

    graphql(authTestSupport.accountBearer(recipient), declineManagerInvitation(invitationId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.declineManagerInvitation.invitation.status").value("DECLINED"));

    graphql(authTestSupport.accountBearer(recipient), declineManagerInvitation(invitationId))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.data.declineManagerInvitation.userErrors[0].__typename")
                .value("InvitationNotPendingError"));
  }

  @Test
  @DisplayName("Should remove a direct manager when the sovereign account acts")
  void shouldRemoveDirectManagerWhenSovereignAccountActs() throws Exception {
    transactionTemplate.executeWithoutResult(_ ->
        profileManagerRepository.saveAndFlush(
            ProfileManager.builder()
                .accountId(recipient.account().getId())
                .profileId(manager.account().getPersonalProfileId())
                .build()));
    graphql(
            authTestSupport.accountBearer(manager),
            """
            mutation { removeProfileManager(input: {profileId: "%s", accountId: "%s"}) {
              profileId userErrors { __typename } } }
            """
                .formatted(manager.account().getPersonalProfileId(), recipient.account().getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.removeProfileManager.userErrors").isEmpty());
    assertThat(
            profileManagerRepository.existsByAccountIdAndProfileId(
                recipient.account().getId(), manager.account().getPersonalProfileId()))
        .isFalse();
  }

  @Test
  @DisplayName("Should let exactly one decision win when acceptance and decline race")
  void shouldLetExactlyOneDecisionWinWhenAcceptanceAndDeclineRace() throws Exception {
    var orphan = managedOrphan();
    var response =
        graphql(
                authTestSupport.accountBearer(manager),
                """
                mutation { inviteProfileManager(input: {profileId: "%s",
                  recipientEmail: "%s"}) {
                  issued { code invitation { id } } userErrors { __typename } } }
                """
                    .formatted(orphan.getId(), recipient.account().getEmail()))
            .andReturn()
            .getResponse()
            .getContentAsString();
    var issued = objectMapper.readTree(response).at("/data/inviteProfileManager/issued");
    var invitationId = issued.path("invitation").path("id").asString();
    var bearer = authTestSupport.accountBearer(recipient);

    var outcomes =
        raceGraphql(
            new GraphqlRaceLock(RaceLockTarget.INVITATION, persistedInvitationId(issued)),
            new ConcurrentGraphqlCall(bearer, acceptManagerInvitation(invitationId)),
            new ConcurrentGraphqlCall(bearer, declineManagerInvitation(invitationId)));

    var accepted =
        countText(outcomes, "/data/acceptManagerInvitation/invitation/status", "ACCEPTED");
    var declined =
        countText(outcomes, "/data/declineManagerInvitation/invitation/status", "DECLINED");
    var misses =
        countText(
                outcomes,
                "/data/acceptManagerInvitation/userErrors/0/__typename",
                "InvitationNotPendingError")
            + countText(
                outcomes,
                "/data/declineManagerInvitation/userErrors/0/__typename",
                "InvitationNotPendingError");
    assertThat(accepted + declined).isEqualTo(1);
    assertThat(misses).isEqualTo(1);

    var persisted =
        invitationRepository
            .findById(UUID.fromString(issued.path("invitation").path("id").asString()))
            .orElseThrow();
    assertThat(persisted.getStatus())
        .isIn(ProfileManagerInvitationStatus.ACCEPTED, ProfileManagerInvitationStatus.DECLINED);
    assertThat(
            profileManagerRepository.existsByAccountIdAndProfileId(
                recipient.account().getId(), orphan.getId()))
        .isEqualTo(accepted == 1);
    assertThat(dsl.fetchCount(SECURITY_AUDIT_EVENT)).isEqualTo((int) accepted);
  }

  @Test
  @DisplayName("Should reject acceptance when inviter restriction commits first")
  void shouldRejectAcceptanceWhenInviterRestrictionCommitsFirst() throws Exception {
    var replacementManagerId = transactionTemplate.execute(_ -> secondLocalManagerId());
    transactionTemplate.executeWithoutResult(_ -> {
      var replacementManager = userAccountRepository.findById(replacementManagerId).orElseThrow();
      replacementManager.setHouseholdRole(HouseholdRole.ADMIN);
      userAccountRepository.save(replacementManager);
      profileManagerRepository.save(
          ProfileManager.builder()
              .accountId(replacementManagerId)
              .profileId(manager.profile().getId())
              .build());

      var inviter = userAccountRepository.findById(manager.account().getId()).orElseThrow();
      inviter.setHouseholdRole(HouseholdRole.MEMBER);
      inviter.setServerAdmin(false);
      userAccountRepository.save(inviter);

      var acceptingAccount =
          userAccountRepository.findById(recipient.account().getId()).orElseThrow();
      acceptingAccount.setServerAdmin(true);
      userAccountRepository.save(acceptingAccount);
    });
    assertThat(
            profileManagerRepository.existsByAccountIdAndProfileId(
                manager.account().getId(), manager.profile().getId()))
        .as("self-derived management should have no stored grant")
        .isFalse();

    var invitationResponse =
        graphql(
                authTestSupport.accountBearer(manager),
                """
                mutation { inviteProfileManager(input: {profileId: "%s",
                  recipientEmail: "%s"}) {
                  issued { code invitation { id } } userErrors { __typename } } }
                """
                    .formatted(manager.profile().getId(), recipient.account().getEmail()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var issued = objectMapper.readTree(invitationResponse).at("/data/inviteProfileManager/issued");
    var invitationId = issued.path("invitation").path("id").asString();
    var restriction = new AtomicReference<Future<JsonNode>>();
    var acceptance = new AtomicReference<Future<JsonNode>>();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      transactionTemplate.executeWithoutResult(_ -> {
        assertThat(profileRepository.lockPolicyById(manager.profile().getId())).isPresent();
        restriction.set(
            executor.submit(() -> {
              var response =
                  graphql(
                          authTestSupport.freshAccountBearer(recipient),
                          """
                          mutation { setProfileMaximumAllowedRatingAge(input: {
                            profileId: "%s", maximumAllowedRatingAge: 12}) {
                            profile { maximumAllowedRatingAge }
                            userErrors { __typename } } }
                          """
                              .formatted(manager.profile().getId()))
                      .andExpect(status().isOk())
                      .andExpect(jsonPath("$.errors").doesNotExist())
                      .andReturn()
                      .getResponse()
                      .getContentAsString();
              return objectMapper.readTree(response);
            }));
        Awaitility.await()
            .atMost(Duration.ofSeconds(10))
            .untilAsserted(() ->
                assertThat(
                        blockedRaceRequestCount(
                            new GraphqlRaceLock(RaceLockTarget.PROFILE, manager.profile().getId())))
                    .isOne());

        acceptance.set(
            executor.submit(() -> {
              var response =
                  graphql(
                          authTestSupport.accountBearer(recipient),
                          acceptManagerInvitation(invitationId))
                      .andExpect(status().isOk())
                      .andExpect(jsonPath("$.errors").doesNotExist())
                      .andReturn()
                      .getResponse()
                      .getContentAsString();
              return objectMapper.readTree(response);
            }));
        Awaitility.await()
            .atMost(Duration.ofSeconds(10))
            .untilAsserted(() ->
                assertThat(
                        blockedRaceRequestCount(
                            new GraphqlRaceLock(RaceLockTarget.PROFILE, manager.profile().getId())))
                    .isEqualTo(2));
      });
    }

    var restrictionOutcome = restriction.get().get(30, TimeUnit.SECONDS);
    var acceptanceOutcome = acceptance.get().get(30, TimeUnit.SECONDS);
    assertThat(
            restrictionOutcome
                .at("/data/setProfileMaximumAllowedRatingAge/profile/maximumAllowedRatingAge")
                .asInt())
        .isEqualTo(12);
    assertAll(
        () ->
            assertThat(
                    acceptanceOutcome
                        .at("/data/acceptManagerInvitation/userErrors/0/__typename")
                        .asString())
                .isEqualTo("InvitationNotPendingError"),
        () ->
            assertThat(
                    acceptanceOutcome
                        .at("/data/acceptManagerInvitation/invitation/status")
                        .asString())
                .isEmpty(),
        () ->
            assertThat(invitationRepository.findById(UUID.fromString(invitationId)).orElseThrow())
                .extracting(invitation -> invitation.getStatus().name())
                .isEqualTo("INVALIDATED"),
        () ->
            assertThat(
                    profileManagerRepository.existsByAccountIdAndProfileId(
                        recipient.account().getId(), manager.profile().getId()))
                .isFalse());
  }

  @Test
  @DisplayName(
      "Should leave the newest invitation pending when two invitations replace concurrently")
  void shouldLeaveNewestInvitationPendingWhenTwoInvitationsReplaceConcurrently() throws Exception {
    var orphan = managedOrphan();
    var request =
        new ConcurrentGraphqlCall(
            authTestSupport.accountBearer(manager),
            """
            mutation { inviteProfileManager(input: {profileId: "%s",
              recipientEmail: "%s"}) {
              issued { invitation { id status } } userErrors { __typename } } }
            """
                .formatted(orphan.getId(), recipient.account().getEmail()));

    var outcomes =
        raceGraphql(new GraphqlRaceLock(RaceLockTarget.PROFILE, orphan.getId()), request, request);

    assertThat(
            outcomes.stream()
                .map(node -> node.at("/data/inviteProfileManager/issued/invitation/id").asString()))
        .hasSize(2)
        .allSatisfy(id -> assertThat(id).isNotBlank())
        .doesNotHaveDuplicates();
    assertThat(invitationRepository.findAll())
        .filteredOn(invitation -> orphan.getId().equals(invitation.getProfileId()))
        .extracting(ProfileManagerInvitation::getStatus)
        .containsExactlyInAnyOrder(
            ProfileManagerInvitationStatus.INVALIDATED, ProfileManagerInvitationStatus.PENDING);
  }

  @Test
  @DisplayName("Should reject an invitation when the inviter loses management before its write")
  void shouldRejectInvitationWhenInviterLosesManagementBeforeItsWrite() throws Exception {
    var orphan = managedOrphan();
    var remainingManagerId = transactionTemplate.execute(_ -> secondLocalManagerId());
    profileManagerRepository.saveAndFlush(
        ProfileManager.builder().accountId(remainingManagerId).profileId(orphan.getId()).build());
    var response = new AtomicReference<Future<JsonNode>>();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      transactionTemplate.executeWithoutResult(_ -> {
        assertThat(profileRepository.lockPolicyById(orphan.getId())).isPresent();
        response.set(
            executor.submit(() ->
                objectMapper.readTree(
                    graphql(
                            authTestSupport.accountBearer(manager),
                            """
                            mutation { inviteProfileManager(input: {profileId: "%s",
                              recipientEmail: "%s"}) {
                              issued { invitation { id } }
                              userErrors { __typename } } }
                            """
                                .formatted(orphan.getId(), recipient.account().getEmail()))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString())));
        Awaitility.await()
            .atMost(Duration.ofSeconds(10))
            .untilAsserted(() ->
                assertThat(
                        blockedRaceRequestCount(
                            new GraphqlRaceLock(RaceLockTarget.PROFILE, orphan.getId())))
                    .isOne());
        assertThat(
                profileManagerRepository.tryRevokeDirectManagement(
                    manager.account().getId(), orphan.getId()))
            .isTrue();
      });
    }

    var outcome = response.get().get(30, TimeUnit.SECONDS);
    assertThat(outcome.at("/errors/0/extensions/code").asString()).isEqualTo("FORBIDDEN");
    assertThat(outcome.at("/data/inviteProfileManager").isNull()).isTrue();
    assertThat(
            dsl.fetchExists(
                PROFILE_MANAGER_INVITATION,
                PROFILE_MANAGER_INVITATION
                    .PROFILE_ID
                    .eq(orphan.getId())
                    .and(PROFILE_MANAGER_INVITATION.STATUS.eq(PENDING))))
        .isFalse();
  }

  @Test
  @DisplayName("Should let exactly one administrative grant win when two grants race")
  void shouldLetExactlyOneAdministrativeGrantWinWhenTwoGrantsRace() throws Exception {
    var orphan = managedOrphan();
    var bearer = authTestSupport.freshAccountBearer(manager);
    var request =
        new ConcurrentGraphqlCall(
            bearer, grantOverrideMutation(orphan, recipient.account().getId().toString()));

    var outcomes =
        raceGraphql(new GraphqlRaceLock(RaceLockTarget.PROFILE, orphan.getId()), request, request);

    assertThat(
            countText(
                outcomes,
                "/data/administrativelyGrantProfileManager/profileId",
                orphan.getId().toString()))
        .isEqualTo(1);
    assertThat(
            countText(
                outcomes,
                "/data/administrativelyGrantProfileManager/userErrors/0/__typename",
                "AlreadyManagerError"))
        .isEqualTo(1);
    assertThat(
            profileManagerRepository.findByProfileId(orphan.getId()).stream()
                .filter(grant -> grant.getAccountId().equals(recipient.account().getId())))
        .hasSize(1);
    assertThat(
            dsl.fetchCount(
                SECURITY_AUDIT_EVENT,
                SECURITY_AUDIT_EVENT.OPERATION.eq("administrativelyGrantProfileManager")))
        .isEqualTo(1);
  }

  @Test
  @DisplayName("Should let exactly one administrative removal win when two removals race")
  void shouldLetExactlyOneAdministrativeRemovalWinWhenTwoRemovalsRace() throws Exception {
    var orphan = managedOrphan();
    transactionTemplate.executeWithoutResult(_ ->
        profileManagerRepository.saveAndFlush(
            ProfileManager.builder()
                .accountId(recipient.account().getId())
                .profileId(orphan.getId())
                .build()));
    var bearer = authTestSupport.freshAccountBearer(manager);
    var request =
        new ConcurrentGraphqlCall(
            bearer,
            """
            mutation { administrativelyRemoveProfileManager(input: {profileId: "%s", accountId: "%s",
              reason: "abuse report"}) { profileId userErrors { __typename } } }
            """
                .formatted(orphan.getId(), recipient.account().getId()));

    var outcomes =
        raceGraphql(new GraphqlRaceLock(RaceLockTarget.PROFILE, orphan.getId()), request, request);

    assertThat(
            countText(
                outcomes,
                "/data/administrativelyRemoveProfileManager/profileId",
                orphan.getId().toString()))
        .isEqualTo(1);
    assertThat(
            countText(
                outcomes,
                "/data/administrativelyRemoveProfileManager/userErrors/0/__typename",
                "NotAManagerError"))
        .isEqualTo(1);
    assertThat(
            profileManagerRepository.existsByAccountIdAndProfileId(
                recipient.account().getId(), orphan.getId()))
        .isFalse();
    assertThat(
            dsl.fetchCount(
                SECURITY_AUDIT_EVENT,
                SECURITY_AUDIT_EVENT.OPERATION.eq("administrativelyRemoveProfileManager")))
        .isEqualTo(1);
  }

  @Test
  @DisplayName("Should retain an eligible Profile manager when the sole manager relinquishes")
  void shouldRetainEligibleProfileManagerWhenSoleManagerRelinquishes() throws Exception {
    var orphan = managedOrphan();

    graphql(
            authTestSupport.accountBearer(manager),
            """
            mutation { relinquishProfileManagement(input: {profileId: "%s"}) {
              profileId userErrors { __typename } } }
            """
                .formatted(orphan.getId()))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.data.relinquishProfileManagement.userErrors[0].__typename")
                .value("ProfileRequiresEligibleManagerError"));

    // With a second eligible Profile manager in the Household, relinquishing succeeds.
    transactionTemplate.executeWithoutResult(_ ->
        profileManagerRepository.saveAndFlush(
            ProfileManager.builder()
                .accountId(secondLocalManagerId())
                .profileId(orphan.getId())
                .build()));
    graphql(
            authTestSupport.accountBearer(manager),
            """
            mutation { relinquishProfileManagement(input: {profileId: "%s"}) {
              profileId userErrors { __typename } } }
            """
                .formatted(orphan.getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.relinquishProfileManagement.userErrors").isEmpty())
        .andExpect(
            jsonPath("$.data.relinquishProfileManagement.profileId")
                .value(orphan.getId().toString()));
  }

  @Test
  @DisplayName(
      "Should require a fresh ServerAdmin and invalidate restorable proposals when an override"
          + " removes a manager")
  void shouldRequireFreshServerAdminAndInvalidateRestorableProposalsWhenOverrideRemovesManager()
      throws Exception {
    var orphan = managedOrphan();

    graphql(
            authTestSupport.accountBearer(manager),
            grantOverrideMutation(orphan, recipient.account().getId().toString()))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.data.administrativelyGrantProfileManager.userErrors[0].__typename")
                .value("ReauthenticationRequiredError"));

    graphql(
            authTestSupport.freshAccountBearer(manager),
            grantOverrideMutation(orphan, recipient.account().getId().toString()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.administrativelyGrantProfileManager.userErrors").isEmpty());
    assertThat(
            profileManagerRepository.existsByAccountIdAndProfileId(
                recipient.account().getId(), orphan.getId()))
        .isTrue();

    // A rival pending invitation (raced in before the grant) must not restore what the
    // removal disputes; the mutation itself refuses to propose an existing manager.
    var restorable =
        invitationRepository.saveAndFlush(
            ProfileManagerInvitation.builder()
                .profileId(orphan.getId())
                .profileName(orphan.getName())
                .inviterAccountId(manager.account().getId())
                .inviterDisplayName(manager.account().getDisplayName())
                .recipientAccountId(recipient.account().getId())
                .recipientEmail(recipient.account().getEmail())
                .expiresAt(Instant.now().plusSeconds(3600))
                .publicId(UUID.randomUUID().toString())
                .secretDigest(new byte[] {1})
                .build());
    var restorableId = restorable.getId().toString();

    graphql(
            authTestSupport.freshAccountBearer(manager),
            """
            mutation { administrativelyRemoveProfileManager(input: {profileId: "%s", accountId: "%s",
              reason: "abuse report"}) { profileId userErrors { __typename } } }
            """
                .formatted(orphan.getId(), recipient.account().getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.administrativelyRemoveProfileManager.userErrors").isEmpty());

    assertThat(
            profileManagerRepository.existsByAccountIdAndProfileId(
                recipient.account().getId(), orphan.getId()))
        .isFalse();
    // Its Account can no longer answer it; to the Profile's managers it still waits.
    assertThat(
            invitationRepository
                .findById(UUID.fromString(restorableId))
                .orElseThrow()
                .statusToItsAccountAt(Instant.now()))
        .isEqualTo(ProfileManagerInvitationStatus.INVALIDATED);
    assertThat(dsl.fetchCount(SECURITY_AUDIT_EVENT)).isEqualTo(2);
    assertAuditEvent(
        ExpectedAuditEvent.builder()
            .operation("administrativelyGrantProfileManager")
            .reason("support")
            .actorAccountId(manager.account().getId())
            .profileId(orphan.getId())
            .accountId(recipient.account().getId())
            .build());
    assertAuditEvent(
        ExpectedAuditEvent.builder()
            .operation("administrativelyRemoveProfileManager")
            .reason("abuse report")
            .actorAccountId(manager.account().getId())
            .profileId(orphan.getId())
            .accountId(recipient.account().getId())
            .build());
  }

  @ParameterizedTest(name = "Should hide whether the Profile exists when {0} is refused")
  @EnumSource(ManagementMutation.class)
  @DisplayName("Should hide whether a Profile exists when a stranger changes its management")
  void shouldHideWhetherProfileExistsWhenStrangerChangesItsManagement(ManagementMutation mutation)
      throws Exception {
    var stranger = authTestSupport.accountBearer(recipient);

    var forHidden = answer(stranger, mutation, manager.profile().getId());
    var forMissing = answer(stranger, mutation, UUID.randomUUID());

    assertThat(forHidden.at(mutation.refusal()).asString()).isEqualTo("ProfileNotFoundError");
    assertThat(forMissing).isEqualTo(forHidden);
  }

  @ParameterizedTest(name = "Should say that the Profile does not exist when {0} is requested")
  @EnumSource(ManagementMutation.class)
  @DisplayName("Should say that a Profile does not exist when a ServerAdmin changes its management")
  void shouldSayProfileDoesNotExistWhenServerAdminChangesItsManagement(ManagementMutation mutation)
      throws Exception {
    var serverAdmin = authTestSupport.freshAccountBearer(manager);

    var answer = answer(serverAdmin, mutation, UUID.randomUUID());

    assertThat(answer.at(mutation.refusal()).asString()).isEqualTo("ProfileNotFoundError");
  }

  private JsonNode answer(String bearer, ManagementMutation mutation, UUID profileId)
      throws Exception {
    return objectMapper.readTree(
        graphql(bearer, mutation.request(profileId, recipient.account().getId()))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString());
  }

  private enum ManagementMutation {
    RELINQUISH("relinquishProfileManagement", ""),
    REMOVE("removeProfileManager", "accountId: \"%s\""),
    ADMINISTRATIVELY_GRANT(
        "administrativelyGrantProfileManager", "accountId: \"%s\", reason: \"support\""),
    ADMINISTRATIVELY_REMOVE(
        "administrativelyRemoveProfileManager", "accountId: \"%s\", reason: \"support\"");

    private final String field;
    private final String otherInput;

    ManagementMutation(String field, String otherInput) {
      this.field = field;
      this.otherInput = otherInput;
    }

    private String request(UUID profileId, UUID accountId) {
      return """
      mutation { %s(input: {profileId: "%s", %s}) {
        userErrors { __typename
          ... on MutationError { message } ... on InputMutationError { inputPath } } } }
      """
          .formatted(field, profileId, otherInput.formatted(accountId));
    }

    private String refusal() {
      return "/data/%s/userErrors/0/__typename".formatted(field);
    }

    @Override
    public String toString() {
      return field;
    }
  }

  private String grantOverrideMutation(Profile profile, String accountId) {
    return """
    mutation { administrativelyGrantProfileManager(input: {profileId: "%s", accountId: "%s",
      reason: "support"}) { profileId userErrors { __typename } } }
    """
        .formatted(profile.getId(), accountId);
  }

  private void assertAuditEvent(ExpectedAuditEvent expected) throws Exception {
    var event =
        dsl.selectFrom(SECURITY_AUDIT_EVENT)
            .where(SECURITY_AUDIT_EVENT.OPERATION.eq(expected.operation()))
            .fetchSingle();
    assertThat(event.getActorAccountId()).isEqualTo(expected.actorAccountId());
    assertThat(event.getReason()).isEqualTo(expected.reason());
    assertThat(event.getOccurredAt()).isNotNull();
    var resources = objectMapper.readTree(event.getResources().data());
    assertThat(resources.path("profileId").asString()).isEqualTo(expected.profileId().toString());
    assertThat(resources.path("accountId").asString()).isEqualTo(expected.accountId().toString());
  }

  @Builder
  private record ExpectedAuditEvent(
      String operation, String reason, UUID actorAccountId, UUID profileId, UUID accountId) {}

  private void persistPendingInvitations(int count) {
    transactionTemplate.executeWithoutResult(_ -> {
      for (var index = 0; index < count; index++) {
        var profile =
            profileRepository.save(
                ProfileFixture.defaultProfileBuilder()
                    .householdId(manager.household().getId())
                    .name("Managed orphan " + index)
                    .build());
        profileManagerRepository.save(
            ProfileManager.builder()
                .accountId(manager.account().getId())
                .profileId(profile.getId())
                .build());
        shareRepository.save(
            ProfileHouseholdShare.builder()
                .profileId(profile.getId())
                .householdId(manager.household().getId())
                .status(ProfileShareStatus.ACTIVE)
                .build());
        invitationRepository.save(
            ProfileManagerInvitation.builder()
                .profileId(profile.getId())
                .profileName(profile.getName())
                .inviterAccountId(manager.account().getId())
                .inviterDisplayName(manager.account().getDisplayName())
                .recipientAccountId(recipient.account().getId())
                .recipientEmail(recipient.account().getEmail())
                .expiresAt(Instant.now().plusSeconds(3600))
                .publicId(UUID.randomUUID().toString())
                .secretDigest(UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8))
                .build());
      }
    });
  }

  @Test
  @DisplayName(
      "Should issue both invitations when two Accounts invite each other to manage their own"
          + " Profiles at once")
  void shouldIssueBothInvitationsWhenTwoAccountsInviteEachOtherToManageTheirOwnProfilesAtOnce()
      throws Exception {
    try (var heldManagers = lockProfileRow(manager.profile().getId());
        var heldRecipients = lockProfileRow(recipient.profile().getId());
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var managerInvites = executor.submit(() -> inviteToOwnProfile(manager, recipient));
      var recipientInvites = executor.submit(() -> inviteToOwnProfile(recipient, manager));
      awaitWaiters(() -> waitersBehind(heldManagers) + waitersBehind(heldRecipients), 2);

      // In turn: each invite then holds one Profile, and the other waits for it, whatever its
      // order.
      heldManagers.release();
      awaitWaiters(() -> waitersBehind(heldRecipients), 2);
      heldRecipients.release();

      for (var invited : List.of(managerInvites, recipientInvites)) {
        var answer = invited.get(30, TimeUnit.SECONDS);
        assertThat(answer.at("/errors").isMissingNode()).as(answer.toString()).isTrue();
        assertThat(answer.at("/data/inviteProfileManager/issued/invitation/status").asString())
            .isEqualTo("PENDING");
      }
    }
  }

  @Test
  @DisplayName(
      "Should accept an invitation and issue another when a manager invites its inviter to the same"
          + " Profile at once")
  void shouldAcceptAnInvitationAndIssueAnotherWhenAManagerInvitesItsInviterToTheSameProfileAtOnce()
      throws Exception {
    var invitersProfileId = manager.profile().getId();
    // Java compares a UUID's top bit as a sign and PostgreSQL does not, so they order these two
    // ids oppositely.
    var alex =
        managedOrphanWithId(
            new UUID(
                invitersProfileId.getMostSignificantBits() ^ Long.MIN_VALUE,
                invitersProfileId.getLeastSignificantBits()));
    var coManager = authTestSupport.createHouseholdMemberIdentity(manager);
    transactionTemplate.executeWithoutResult(_ ->
        profileManagerRepository.saveAndFlush(
            ProfileManager.builder()
                .accountId(coManager.account().getId())
                .profileId(alex.getId())
                .build()));
    var issued = issueManagerInvitation(alex);
    var lockedLastByPostgres =
        invitersProfileId.getMostSignificantBits() < 0 ? invitersProfileId : alex.getId();

    try (var held = lockProfileRow(lockedLastByPostgres);
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var acceptance =
          executor.submit(() ->
              answer(
                  authTestSupport.accountBearer(recipient),
                  acceptManagerInvitation(issued.invitationId())));
      awaitWaiters(() -> waitersBehind(held), 1);
      var invitation =
          executor.submit(() ->
              answer(
                  authTestSupport.accountBearer(coManager),
                  """
                  mutation { inviteProfileManager(input: {profileId: "%s", recipientEmail: "%s"}) {
                    issued { invitation { status } } userErrors { __typename } } }
                  """
                      .formatted(alex.getId(), manager.account().getEmail())));
      awaitWaiters(() -> waitersBehind(held), 2);
      held.release();

      var accepted = acceptance.get(30, TimeUnit.SECONDS);
      assertThat(accepted.at("/errors").isMissingNode()).as(accepted.toString()).isTrue();
      assertThat(accepted.at("/data/acceptManagerInvitation/invitation/status").asString())
          .isEqualTo("ACCEPTED");
      var invited = invitation.get(30, TimeUnit.SECONDS);
      assertThat(invited.at("/errors").isMissingNode()).as(invited.toString()).isTrue();
      assertThat(invited.at("/data/inviteProfileManager/issued/invitation/status").asString())
          .isEqualTo("PENDING");
    }
  }

  private JsonNode answer(String bearer, String query) throws Exception {
    var response =
        graphql(bearer, query)
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return objectMapper.readTree(response);
  }

  private HeldRowLock lockProfileRow(UUID profileId) throws SQLException {
    return PostgresLockTestSupport.lockRow(
        RowLockTarget.builder().dataSource(dataSource).table("profile").rowId(profileId).build());
  }

  private JsonNode inviteToOwnProfile(
      AuthTestSupport.TestIdentity inviter, AuthTestSupport.TestIdentity invitee) throws Exception {
    var response =
        graphql(
                authTestSupport.accountBearer(inviter),
                """
                mutation { inviteProfileManager(input: {profileId: "%s", recipientEmail: "%s"}) {
                  issued { invitation { status } } userErrors { __typename } } }
                """
                    .formatted(inviter.profile().getId(), invitee.account().getEmail()))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return objectMapper.readTree(response);
  }

  private int waitersBehind(HeldRowLock held) {
    return PostgresLockTestSupport.waitersBehind(jdbcTemplate, held.backendPid(), "%");
  }

  private static void awaitWaiters(IntSupplier waiters, int expected) {
    Awaitility.await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> assertThat(waiters.getAsInt()).isEqualTo(expected));
  }

  private List<JsonNode> raceGraphql(
      GraphqlRaceLock raceLock, ConcurrentGraphqlCall first, ConcurrentGraphqlCall second)
      throws Exception {
    var ready = new CountDownLatch(2);
    var start = new CountDownLatch(1);
    List<Future<JsonNode>> attempts;
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      attempts =
          List.of(first, second).stream()
              .map(call ->
                  executor.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(30, TimeUnit.SECONDS)).isTrue();
                    var response =
                        graphql(call.bearer(), call.query())
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.errors").doesNotExist())
                            .andReturn()
                            .getResponse()
                            .getContentAsString();
                    return objectMapper.readTree(response);
                  }))
              .toList();
      assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
      transactionTemplate.executeWithoutResult(_ -> {
        acquireRaceLock(raceLock);
        start.countDown();
        Awaitility.await()
            .atMost(Duration.ofSeconds(10))
            .untilAsserted(() -> assertThat(blockedRaceRequestCount(raceLock)).isEqualTo(2));
      });
      return List.of(
          attempts.getFirst().get(30, TimeUnit.SECONDS),
          attempts.getLast().get(30, TimeUnit.SECONDS));
    }
  }

  private long countText(List<JsonNode> nodes, String pointer, String expected) {
    return nodes.stream().filter(node -> expected.equals(node.at(pointer).asString())).count();
  }

  private UUID persistedInvitationId(JsonNode issued) {
    return UUID.fromString(issued.path("invitation").path("id").asString());
  }

  private void acquireRaceLock(GraphqlRaceLock raceLock) {
    switch (raceLock.target()) {
      case PROFILE ->
          assertThat(profileRepository.lockPolicyById(raceLock.id()))
              .as("race Profile")
              .isPresent();
      case INVITATION ->
          assertThat(
                  dsl.selectOne()
                      .from(PROFILE_MANAGER_INVITATION)
                      .where(PROFILE_MANAGER_INVITATION.ID.eq(raceLock.id()))
                      .forUpdate()
                      .fetchOptional())
              .as("race invitation")
              .isPresent();
    }
  }

  private int blockedRaceRequestCount(GraphqlRaceLock raceLock) {
    var query = DSL.field("query", String.class);
    var targetQuery =
        switch (raceLock.target()) {
          case PROFILE ->
              query.containsIgnoreCase("profile").and(query.containsIgnoreCase("for update"));
          case INVITATION ->
              query
                  .startsWithIgnoreCase("update")
                  .and(query.containsIgnoreCase("profile_manager_invitation"));
        };
    return dsl.fetchCount(
        dsl.selectOne()
            .from("pg_stat_activity")
            .where(DSL.field("wait_event_type", String.class).eq("Lock"))
            .and(targetQuery));
  }

  private record ConcurrentGraphqlCall(String bearer, String query) {}

  private record GraphqlRaceLock(RaceLockTarget target, UUID id) {}

  private enum RaceLockTarget {
    PROFILE,
    INVITATION
  }

  /** A second eligible member of the manager's Household with its own Personal Profile. */
  private UUID secondLocalManagerId() {
    var personal =
        profileRepository.saveAndFlush(
            ProfileFixture.defaultProfileBuilder()
                .householdId(manager.household().getId())
                .name("Second Manager")
                .build());
    var account =
        userAccountRepository.saveAndFlush(
            AccountFixture.defaultAccountBuilder()
                .householdId(manager.household().getId())
                .householdRole(HouseholdRole.MEMBER)
                .personalProfileId(personal.getId())
                .build());
    shareRepository.saveAndFlush(
        ProfileHouseholdShare.builder()
            .profileId(personal.getId())
            .householdId(manager.household().getId())
            .status(ProfileShareStatus.ACTIVE)
            .structural(true)
            .build());
    return account.getId();
  }

  /** An unlinked Profile the manager manages, available at home. */
  private Profile managedOrphan() {
    return managedOrphan(() ->
        profileRepository
            .saveAndFlush(
                ProfileFixture.defaultProfileBuilder()
                    .householdId(manager.household().getId())
                    .build())
            .getId());
  }

  /** {@link #managedOrphan()} with the id given. */
  private Profile managedOrphanWithId(UUID id) {
    return managedOrphan(() -> {
      dsl.insertInto(PROFILE)
          .set(PROFILE.ID, id)
          .set(PROFILE.HOUSEHOLD_ID, manager.household().getId())
          .set(PROFILE.NAME, "Alex")
          .execute();
      return id;
    });
  }

  private Profile managedOrphan(Supplier<UUID> saved) {
    return transactionTemplate.execute(_ -> {
      var profileId = saved.get();
      profileManagerRepository.saveAndFlush(
          ProfileManager.builder()
              .accountId(manager.account().getId())
              .profileId(profileId)
              .build());
      shareRepository.saveAndFlush(
          ProfileHouseholdShare.builder()
              .profileId(profileId)
              .householdId(manager.household().getId())
              .status(ProfileShareStatus.ACTIVE)
              .build());
      return profileRepository.findById(profileId).orElseThrow();
    });
  }

  private IssuedManagerInvitation issueManagerInvitation(Profile profile) throws Exception {
    var response =
        graphql(
                authTestSupport.accountBearer(manager),
                """
                mutation { inviteProfileManager(input: {profileId: "%s",
                  recipientEmail: "%s"}) {
                  issued { code invitation { id profileName status } }
                  userErrors { __typename } } }
                """
                    .formatted(profile.getId(), recipient.account().getEmail()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(
                jsonPath("$.data.inviteProfileManager.issued.invitation.status").value("PENDING"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    var issued = objectMapper.readTree(response).path("data").path("inviteProfileManager");
    return new IssuedManagerInvitation(
        issued.path("issued").path("code").asString(),
        issued.path("issued").path("invitation").path("id").asString());
  }

  private record IssuedManagerInvitation(String code, String invitationId) {}

  private static String acceptManagerInvitation(String invitationId) {
    return """
    mutation { acceptManagerInvitation(input: {invitationId: "%s"}) {
      invitation { status } userErrors { __typename } } }
    """
        .formatted(invitationId);
  }

  private static String declineManagerInvitation(String invitationId) {
    return """
    mutation { declineManagerInvitation(input: {invitationId: "%s"}) {
      invitation { status } userErrors { __typename } } }
    """
        .formatted(invitationId);
  }

  private static String lookUpManagerInvitationCode(String code) {
    return """
    mutation { lookUpManagerInvitationCode(input: {code: "%s"}) {
      invitation { id status } userErrors { __typename } } }
    """
        .formatted(code);
  }

  private List<String> journaledAddresses(String invitationId) {
    var host = DSL.field("host({0})", String.class, CREDENTIAL_ATTEMPT.IP_ADDRESS);
    return dsl.select(host)
        .from(CREDENTIAL_ATTEMPT)
        .where(CREDENTIAL_ATTEMPT.CREDENTIAL_ID.eq(UUID.fromString(invitationId)))
        .and(CREDENTIAL_ATTEMPT.CREDENTIAL_KIND.eq(CredentialKind.PROFILE_MANAGER_INVITATION_CODE))
        .fetch(host);
  }

  private ResultActions graphql(String bearer, String query) throws Exception {
    return mockMvc.perform(
        post("/graphql")
            .with(remoteAddr("198.51.100.42"))
            .contentType(MediaType.APPLICATION_JSON)
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer)
            .content(objectMapper.writeValueAsString(Map.of("query", query))));
  }
}
