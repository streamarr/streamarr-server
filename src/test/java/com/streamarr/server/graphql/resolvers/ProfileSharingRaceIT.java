package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.jooq.generated.tables.SecurityAuditEvent.SECURITY_AUDIT_EVENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileKind;
import com.streamarr.server.domain.auth.ProfileManager;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.fixtures.AccountFixture;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.HouseholdRepository;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.support.AuthTestSupport;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.sql.DataSource;
import org.awaitility.core.ConditionTimeoutException;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Parks each racing request on a row a side connection holds, confirmed through {@code
 * pg_stat_activity}, then runs the competitor and releases the row.
 */
@Tag("IntegrationTest")
@DisplayName("Profile Sharing Race Integration Tests")
class ProfileSharingRaceIT extends AbstractIntegrationTest {

  private static final String LOCK_SHARE_ROW =
      "SELECT id FROM profile_household_share WHERE id = ? FOR UPDATE";
  private static final String LOCK_SESSION_ROW =
      "SELECT id FROM auth_session WHERE id = ? FOR UPDATE";
  private static final String LOCK_HOUSEHOLD_GUARD =
      "SELECT household_id FROM household_guard WHERE household_id = ? FOR UPDATE";
  private static final String WAITING_SHARE_TRANSITION = "update%profile_household_share";
  private static final String WAITING_SESSION_LOCK = "auth_session%for update";
  private static final String WAITING_PROFILE_LOCK = "profile%for share";
  private static final String WAITING_GUARD_LOCK = "household_guard%for share";
  private static final String WAITING_ACCOUNT_DISABLEMENT = "update%user_account";
  private static final String WAITING_MANAGER_REMOVAL = "delete%profile_manager";
  private static final String WAITING_COMMIT = "COMMIT";
  private static final Duration BOUND = Duration.ofSeconds(10);

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private ProfileRepository profileRepository;
  @Autowired private ProfileManagerRepository profileManagerRepository;
  @Autowired private ProfileHouseholdShareRepository shareRepository;
  @Autowired private HouseholdRepository householdRepository;
  @Autowired private AuthSessionRepository authSessionRepository;
  @Autowired private UserAccountRepository userAccountRepository;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private DSLContext dsl;
  @Autowired private DataSource dataSource;

  private AuthTestSupport.TestIdentity manager;
  private AuthTestSupport.TestIdentity host;

  @BeforeEach
  void setUp() {
    manager = authTestSupport.createIdentity();
    host = authTestSupport.createIdentity();
  }

  @AfterEach
  void tearDown() {
    dsl.deleteFrom(SECURITY_AUDIT_EVENT).execute();
    authTestSupport.deleteIdentity(host);
    authTestSupport.deleteIdentity(manager);
  }

  // ---- Selection versus share termination.

  /** The selection holds the guard of its own Household when it waits for that of the visit. */
  @Test
  @DisplayName("Should serialize a Kid share activation when a selection is in flight")
  void shouldSerializeKidShareActivationWhenSelectionIsInFlight() throws Exception {
    makeHostsHouseholdTheFirstToLock();
    shareRepository.saveAndFlush(
        ProfileHouseholdShare.builder()
            .profileId(host.profile().getId())
            .householdId(manager.household().getId())
            .status(ProfileShareStatus.ACTIVE)
            .build());
    var kid = managedKid();
    var shareId = requestShareAsManager(kid, host);
    var hostBearer = authTestSupport.accountBearer(host);

    var racedSelectionStatus =
        whileRowLocked(
            LOCK_HOUSEHOLD_GUARD,
            manager.household().getId(),
            held -> {
              var selection =
                  held.executor().submit(() -> selectProfile(hostBearer, host.profile().getId()));
              awaitWaitingOn(WAITING_GUARD_LOCK, "selection should wait for the second guard");

              var activation =
                  held.executor()
                      .submit(() -> {
                        accept(host, shareId);
                        return null;
                      });
              awaitWaitingOn(
                  WAITING_COMMIT, "Kid share activation should wait behind the selection's guard");

              held.release().run();
              var selectionStatus = outcomeOf(selection, "selection after release");
              outcomeOf(activation, "Kid share activation after selection");
              return selectionStatus;
            });

    assertThat(selectProfile(hostBearer, host.profile().getId()))
        .as("the activated Kid share must lock the PIN-less Adult Profile")
        .isEqualTo(HttpStatus.CONFLICT.value());
    assertThat(racedSelectionStatus)
        .as("the in-flight selection commits before the serialized Kid share activation")
        .isEqualTo(HttpStatus.OK.value());
  }

  @Test
  @DisplayName("Should refuse the selection when a Kid share activates before it holds the guards")
  void shouldRefuseSelectionWhenKidShareActivatesBeforeItHoldsGuards() throws Exception {
    var kid = managedKid();
    var shareId = requestShareAsManager(kid, host);
    var hostBearer = authTestSupport.accountBearer(host);

    var racedSelectionStatus =
        whileRowLocked(
            LOCK_SESSION_ROW,
            host.session().getId(),
            held -> {
              var selection =
                  held.executor().submit(() -> selectProfile(hostBearer, host.profile().getId()));
              awaitWaitingOn(
                  WAITING_SESSION_LOCK, "selection should wait after its authorization decision");

              accept(host, shareId);

              held.release().run();
              return outcomeOf(selection, "selection after release");
            });

    assertThat(racedSelectionStatus)
        .as("the selection must read the available Profiles after it holds the guards")
        .isEqualTo(HttpStatus.CONFLICT.value());
  }

  /**
   * Selection pins the Profile and its ACTIVE share before it locks the session, so a concurrent
   * end waits and then clears the committed selection.
   */
  @Test
  @DisplayName(
      "Should leave no selection of an ended Profile when selection races share termination")
  void shouldLeaveNoSelectionOfEndedProfileWhenSelectionRacesShareTermination() throws Exception {
    var orphan = managedOrphan();
    var shareId = requestShareAsManager(orphan, host);
    accept(host, shareId);
    var sessionId = host.session().getId();
    var hostBearer = authTestSupport.accountBearer(host);

    var outcome =
        whileRowLocked(
            LOCK_SESSION_ROW,
            sessionId,
            held -> {
              var selection =
                  held.executor().submit(() -> selectProfile(hostBearer, orphan.getId()));
              awaitWaitingOn(WAITING_SESSION_LOCK, "selection should wait on the session row");

              var end =
                  held.executor()
                      .submit(() ->
                          graphql(
                                  hostBearer,
                                  """
                                  mutation { endProfileShare(input: {shareId: "%s"}) {
                                    share { status } userErrors { __typename } } }
                                  """
                                      .formatted(shareId))
                              .andExpect(status().isOk())
                              .andReturn()
                              .getResponse()
                              .getContentAsString());
              await()
                  .atMost(BOUND)
                  .until(() ->
                      waitingOn(WAITING_PROFILE_LOCK) >= 1
                          || waitingOn(WAITING_SHARE_TRANSITION) >= 1);

              held.release().run();
              var selectionStatus = outcomeOf(selection, "selection after release");
              var endResponse = outcomeOf(end, "end after release");
              return new SelectionRace(selectionStatus, endResponse);
            });

    assertThat(
            objectMapper
                .readTree(outcome.endResponse())
                .path("data")
                .path("endProfileShare")
                .path("share")
                .path("status")
                .asString())
        .isEqualTo("ENDED");
    assertThat(authSessionRepository.findById(sessionId).orElseThrow().getSelectedProfileId())
        .as(
            "a session must never end up selecting an ended Profile (selection answered %s)",
            outcome.selectionStatus())
        .isNotEqualTo(orphan.getId());
  }

  // ---- Acceptance versus the requester losing authority.

  /**
   * Acceptance re-decides the requester inside its own transaction, and the authority facts are
   * read {@code FOR SHARE}, so a disablement waits behind the acceptance: a share request never
   * activates after its requester lost authority, and the ordering invariant holds by construction.
   */
  @Test
  @DisplayName(
      "Should not activate a share request when its requester lost authority before activation"
          + " committed")
  void shouldNotActivateShareRequestWhenRequesterLostAuthorityBeforeActivationCommitted()
      throws Exception {
    var orphan = managedOrphan();
    var requester = authTestSupport.createAdminIdentity();
    var disabler = authTestSupport.createAdminIdentity();
    try {
      var shareId = requestShare(authTestSupport.accountBearer(requester), orphan, host);
      var hostBearer = authTestSupport.accountBearer(host);
      var disablerBearer = authTestSupport.freshAccountBearer(disabler);

      var outcome =
          whileRowLocked(
              LOCK_SHARE_ROW,
              shareId,
              held -> {
                var acceptance =
                    held.executor()
                        .submit(() ->
                            graphql(
                                    hostBearer,
                                    """
                                    mutation { acceptProfileShare(input: {shareId: "%s"}) {
                                      share { status } userErrors { __typename } } }
                                    """
                                        .formatted(shareId))
                                .andExpect(status().isOk())
                                .andReturn()
                                .getResponse()
                                .getContentAsString());
                awaitWaitingOn(
                    WAITING_SHARE_TRANSITION, "acceptance should wait on the share transition");

                var disablement =
                    held.executor()
                        .submit(() ->
                            graphql(
                                    disablerBearer,
                                    """
                                    mutation { disableAccount(input: {accountId: "%s"}) {
                                      account { enabled } userErrors { __typename } } }
                                    """
                                        .formatted(requester.account().getId()))
                                .andExpect(status().isOk())
                                .andReturn()
                                .getResponse()
                                .getContentAsString());
                var revokedBeforeRelease =
                    finishedBeforeWaitingOn(disablement, WAITING_ACCOUNT_DISABLEMENT);
                if (revokedBeforeRelease) {
                  assertThat(
                          objectMapper
                              .readTree(disablement.get())
                              .path("data")
                              .path("disableAccount")
                              .path("account")
                              .path("enabled")
                              .asBoolean(true))
                      .as("the requester must be disabled for the race to mean anything")
                      .isFalse();
                }

                held.release().run();
                var acceptResponse = outcomeOf(acceptance, "acceptance after release");
                var disableResponse = outcomeOf(disablement, "disablement after release");
                assertThat(
                        objectMapper
                            .readTree(disableResponse)
                            .path("data")
                            .path("disableAccount")
                            .path("account")
                            .path("enabled")
                            .asBoolean(true))
                    .as("disablement must succeed after the requester row lock is released")
                    .isFalse();
                return new AcceptanceRace(revokedBeforeRelease, acceptResponse);
              });

      assertThat(outcome.revokedBeforeRelease())
          .as("disablement must wait behind the acceptance's FOR SHARE read of the requester")
          .isFalse();
      assertThat(shareRepository.findById(shareId).orElseThrow().getStatus())
          .as(
              "the acceptance won, so the share is ACTIVE (acceptance answered %s)",
              outcome.acceptResponse())
          .isEqualTo(ProfileShareStatus.ACTIVE);
    } finally {
      authTestSupport.deleteIdentity(requester);
      authTestSupport.deleteIdentity(disabler);
    }
  }

  // ---- Share termination versus direct management removal.

  @Test
  @DisplayName(
      "Should not end a share after the actor's direct management is removed when the removal"
          + " races the end")
  void shouldNotEndShareAfterActorsDirectManagementIsRemovedWhenRemovalRacesEnd() throws Exception {
    var orphan = managedOrphan();
    var shareId = requestShareAsManager(orphan, host);
    accept(host, shareId);
    makeHostMemberWithReplacementAdmin();
    var managerGrant =
        profileManagerRepository.saveAndFlush(
            ProfileManager.builder()
                .accountId(host.account().getId())
                .profileId(orphan.getId())
                .build());
    var hostBearer = authTestSupport.accountBearer(host);

    var removalCommittedBeforeTransition =
        whileRowLocked(
            LOCK_SHARE_ROW,
            shareId,
            held -> {
              var end =
                  held.executor()
                      .submit(() ->
                          graphql(
                                  hostBearer,
                                  """
                                  mutation { endProfileShare(input: {shareId: "%s"}) {
                                    share { status } userErrors { __typename } } }
                                  """
                                      .formatted(shareId))
                              .andExpect(status().isOk())
                              .andReturn()
                              .getResponse()
                              .getContentAsString());
              awaitWaitingOn(
                  WAITING_SHARE_TRANSITION,
                  "share termination should wait after its authorization decision");

              var removal =
                  held.executor()
                      .submit(() -> {
                        transactionTemplate.executeWithoutResult(_ -> {
                          profileManagerRepository.deleteById(managerGrant.getId());
                          profileManagerRepository.flush();
                        });
                        return null;
                      });
              var removedBeforeRelease = finishedBeforeWaitingOn(removal, WAITING_MANAGER_REMOVAL);

              held.release().run();
              outcomeOf(end, "share termination after manager removal");
              outcomeOf(removal, "direct manager removal after release");
              return removedBeforeRelease;
            });

    var ended =
        shareRepository.findById(shareId).orElseThrow().getStatus() == ProfileShareStatus.ENDED;
    assertThat(removalCommittedBeforeTransition && ended)
        .as("a share transition must not commit after its authorizing manager grant is removed")
        .isFalse();
  }

  // Guards are locked in PostgreSQL's uuid order, which is the order of the text form.
  private void makeHostsHouseholdTheFirstToLock() {
    if (host.household().getId().toString().compareTo(manager.household().getId().toString()) < 0) {
      return;
    }

    var formerHost = host;
    host = manager;
    manager = formerHost;
  }

  private int selectProfile(String bearer, UUID profileId) throws Exception {
    return mockMvc
        .perform(
            post("/api/auth/select-profile")
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer)
                .content("{\"profileId\": \"%s\", \"cookieMode\": false}".formatted(profileId)))
        .andReturn()
        .getResponse()
        .getStatus();
  }

  private void accept(AuthTestSupport.TestIdentity decider, UUID shareId) throws Exception {
    graphql(
            authTestSupport.accountBearer(decider),
            """
            mutation { acceptProfileShare(input: {shareId: "%s"}) {
              share { status } userErrors { __typename } } }
            """
                .formatted(shareId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.acceptProfileShare.share.status").value("ACTIVE"));
  }

  /** An unlinked Adult Profile that only the manager manages, with no share at all. */
  private Profile unsharedManagedProfile() {
    return transactionTemplate.execute(_ -> {
      var orphan =
          profileRepository.saveAndFlush(
              ProfileFixture.defaultProfileBuilder()
                  .householdId(manager.household().getId())
                  .kind(ProfileKind.ADULT)
                  .build());
      profileManagerRepository.saveAndFlush(
          ProfileManager.builder()
              .accountId(manager.account().getId())
              .profileId(orphan.getId())
              .build());
      return orphan;
    });
  }

  private <T> T whileRowLocked(String lockStatement, UUID rowId, RaceBody<T> body)
      throws Exception {
    var rowLocked = new CountDownLatch(1);
    var releaseRow = new CountDownLatch(1);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var blocker =
          executor.submit(() -> {
            holdRowLock(lockStatement, rowId, rowLocked, releaseRow);
            return null;
          });
      try {
        assertThat(rowLocked.await(BOUND.toSeconds(), TimeUnit.SECONDS))
            .as("row should be locked before racing")
            .isTrue();
        return body.run(new HeldRow(executor, releaseRow::countDown));
      } finally {
        releaseRow.countDown();
        blocker.get(BOUND.toSeconds(), TimeUnit.SECONDS);
      }
    }
  }

  private void holdRowLock(
      String lockStatement, UUID rowId, CountDownLatch rowLocked, CountDownLatch releaseRow)
      throws Exception {
    try (var connection = dataSource.getConnection()) {
      connection.setAutoCommit(false);
      try (var statement = connection.prepareStatement(lockStatement)) {
        statement.setObject(1, rowId);
        statement.executeQuery();
      }

      rowLocked.countDown();
      // Outlasts every wait inside the race body so a body failure is what surfaces.
      assertThat(releaseRow.await(BOUND.multipliedBy(3).toSeconds(), TimeUnit.SECONDS))
          .as("row should be released by the race")
          .isTrue();
      connection.rollback();
    }
  }

  private void awaitWaitingOn(String queryFragment, String description) {
    try {
      await()
          .atMost(BOUND)
          .untilAsserted(() -> assertThat(waitingOn(queryFragment)).as(description).isPositive());
    } catch (ConditionTimeoutException timeout) {
      throw new AssertionError(
          description
              + " — no backend waiting on '"
              + queryFragment
              + "'. Activity:\n"
              + activity(),
          timeout);
    }
  }

  /** Bounded wait that, on timeout, reports what every other backend is doing. */
  private <T> T outcomeOf(Future<T> future, String description) throws Exception {
    try {
      return future.get(BOUND.toSeconds(), TimeUnit.SECONDS);
    } catch (TimeoutException timeout) {
      throw new AssertionError(description + " timed out. Activity:\n" + activity(), timeout);
    }
  }

  private String activity() {
    return dsl.fetch(
            """
            SELECT pid, state, wait_event_type, wait_event, left(query, 160) AS query
            FROM pg_stat_activity
            WHERE datname = current_database() AND pid <> pg_backend_pid()
            """)
        .format();
  }

  private int waitingOn(String queryFragment) {
    return dsl.fetchOne(
            """
            SELECT count(*)
            FROM pg_stat_activity
            WHERE wait_event_type = 'Lock'
              AND query ILIKE ?
            """,
            "%" + queryFragment + "%")
        .get(0, int.class);
  }

  /**
   * Waits until the work finishes or a backend waits on a lock at the statement it was expected to
   * wait at, and answers whether it finished.
   */
  private boolean finishedBeforeWaitingOn(Future<?> work, String queryFragment) {
    try {
      await().atMost(BOUND).until(() -> work.isDone() || waitingOn(queryFragment) > 0);
    } catch (ConditionTimeoutException timeout) {
      throw new AssertionError(
          "neither finished nor waiting on '" + queryFragment + "'. Activity:\n" + activity(),
          timeout);
    }

    return work.isDone();
  }

  private UUID requestShareAsManager(Profile profile, AuthTestSupport.TestIdentity target)
      throws Exception {
    return requestShare(authTestSupport.accountBearer(manager), profile, target);
  }

  /** Requests to share the Profile, with a code that the target HouseholdAdmin issues. */
  private UUID requestShare(String bearer, Profile profile, AuthTestSupport.TestIdentity target)
      throws Exception {
    var response =
        graphql(
                bearer,
                """
                mutation { requestProfileShare(input: {profileId: "%s", shareCode: "%s"}) {
                  share { id status } userErrors { __typename } } }
                """
                    .formatted(profile.getId(), authTestSupport.shareCodeFor(target)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(jsonPath("$.data.requestProfileShare.share.status").value("PENDING"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    return UUID.fromString(
        objectMapper
            .readTree(response)
            .path("data")
            .path("requestProfileShare")
            .path("share")
            .path("id")
            .asString());
  }

  /** An unlinked Adult Profile that only the manager manages, available at home. */
  private Profile managedOrphan() {
    return transactionTemplate.execute(_ -> {
      var profile = unsharedManagedProfile();
      shareRepository.saveAndFlush(
          ProfileHouseholdShare.builder()
              .profileId(profile.getId())
              .householdId(manager.household().getId())
              .status(ProfileShareStatus.ACTIVE)
              .build());
      return profile;
    });
  }

  private Profile managedKid() {
    return transactionTemplate.execute(_ -> {
      var profile =
          profileRepository.saveAndFlush(
              ProfileFixture.kidProfileBuilder().householdId(manager.household().getId()).build());
      profileManagerRepository.saveAndFlush(
          ProfileManager.builder()
              .accountId(manager.account().getId())
              .profileId(profile.getId())
              .build());
      shareRepository.saveAndFlush(
          ProfileHouseholdShare.builder()
              .profileId(profile.getId())
              .householdId(manager.household().getId())
              .status(ProfileShareStatus.ACTIVE)
              .build());
      return profile;
    });
  }

  private void makeHostMemberWithReplacementAdmin() {
    transactionTemplate.executeWithoutResult(_ -> {
      var replacementProfile =
          profileRepository.saveAndFlush(
              ProfileFixture.defaultProfileBuilder().householdId(host.household().getId()).build());
      userAccountRepository.saveAndFlush(
          AccountFixture.defaultAccountBuilder()
              .householdId(host.household().getId())
              .householdRole(HouseholdRole.ADMIN)
              .personalProfileId(replacementProfile.getId())
              .build());
      shareRepository.saveAndFlush(
          ProfileHouseholdShare.builder()
              .profileId(replacementProfile.getId())
              .householdId(host.household().getId())
              .status(ProfileShareStatus.ACTIVE)
              .structural(true)
              .build());

      var liveHost = userAccountRepository.findById(host.account().getId()).orElseThrow();
      liveHost.setHouseholdRole(HouseholdRole.MEMBER);
      userAccountRepository.saveAndFlush(liveHost);
    });
  }

  private ResultActions graphql(String bearer, String query) throws Exception {
    return mockMvc.perform(
        post("/graphql")
            .contentType(MediaType.APPLICATION_JSON)
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer)
            .content(objectMapper.writeValueAsString(Map.of("query", query))));
  }

  @FunctionalInterface
  private interface RaceBody<T> {
    T run(HeldRow held) throws Exception;
  }

  private record HeldRow(ExecutorService executor, Runnable release) {}

  private record SelectionRace(int selectionStatus, String endResponse) {}

  private record AcceptanceRace(boolean revokedBeforeRelease, String acceptResponse) {}
}
