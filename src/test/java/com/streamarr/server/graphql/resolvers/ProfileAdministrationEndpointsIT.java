package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.jooq.generated.tables.Profile.PROFILE;
import static com.streamarr.server.jooq.generated.tables.SecurityAuditEvent.SECURITY_AUDIT_EVENT;
import static com.streamarr.server.support.GraphQlTestSupport.graphqlRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileKind;
import com.streamarr.server.domain.auth.ProfileManager;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.fixtures.AccountFixture;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.TestFixtureWork;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.awaitility.Awaitility;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Tag("IntegrationTest")
@DisplayName("Profile Administration Endpoints Integration Tests")
class ProfileAdministrationEndpointsIT extends AbstractIntegrationTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private ProfileRepository profileRepository;
  @Autowired private ProfileManagerRepository profileManagerRepository;
  @Autowired private ProfileHouseholdShareRepository shareRepository;
  @Autowired private UserAccountRepository userAccountRepository;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private DSLContext dsl;
  @Autowired private JdbcTemplate jdbcTemplate;

  private AuthTestSupport.TestIdentity admin;
  private AuthTestSupport.TestIdentity serverAdmin;

  @BeforeEach
  void setUp() {
    dsl.deleteFrom(SECURITY_AUDIT_EVENT).execute();
    admin = authTestSupport.createIdentity();
    serverAdmin = authTestSupport.createAdminIdentity();
  }

  @AfterEach
  void tearDown() {
    authTestSupport.deleteIdentity(admin);
    authTestSupport.deleteIdentity(serverAdmin);
  }

  @Test
  @DisplayName("Should create a Kid Profile with its relationships when a HouseholdAdmin creates")
  void shouldCreateKidProfileWithItsRelationshipsWhenHouseholdAdminCreates() throws Exception {
    var result =
        graphql(
                authTestSupport.accountBearer(admin),
                """
                mutation { createProfile(input: {householdId: "%s", name: "Kai", kind: KID,
                  maximumAllowedRatingAge: 10}) {
                  profile { id name kind maximumAllowedRatingAge restricted pinConfigured linked }
                  userErrors { __typename } } }
                """
                    .formatted(admin.household().getId()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(jsonPath("$.data.createProfile.profile.kind").value("KID"))
            .andExpect(jsonPath("$.data.createProfile.profile.maximumAllowedRatingAge").value(10))
            .andExpect(jsonPath("$.data.createProfile.profile.restricted").value(true))
            .andExpect(jsonPath("$.data.createProfile.profile.linked").value(false))
            .andExpect(jsonPath("$.data.createProfile.userErrors").isEmpty())
            .andReturn();

    var response = objectMapper.readTree(result.getResponse().getContentAsString());
    var profileId = UUID.fromString(response.at("/data/createProfile/profile/id").asText());
    assertThat(
            profileManagerRepository.existsByAccountIdAndProfileId(
                admin.account().getId(), profileId))
        .isTrue();
    assertThat(shareRepository.isActivelyShared(profileId, admin.household().getId())).isTrue();
  }

  @Test
  @DisplayName("Should reject a negative maximum allowed rating age when creating")
  void shouldRejectNegativeContentCeilingAsTypedInputErrorWhenCreating() throws Exception {
    graphql(
            authTestSupport.accountBearer(admin),
            """
            mutation { createProfile(input: {householdId: "%s", name: "Kai", kind: KID,
              maximumAllowedRatingAge: -1}) {
              profile { id } userErrors { __typename }
            } }
            """
                .formatted(admin.household().getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.createProfile.profile").doesNotExist())
        .andExpect(
            jsonPath("$.data.createProfile.userErrors[0].__typename")
                .value("MaximumAllowedRatingAgeInvalidError"));
  }

  @Test
  @DisplayName("Should refuse a new Kid Profile when it has no maximum allowed rating age")
  void shouldRefuseNewKidProfileWhenItHasNoMaximumAllowedRatingAge() throws Exception {
    var profilesBefore = profileRepository.count();

    graphql(
            authTestSupport.accountBearer(admin),
            """
            mutation { createProfile(input: {householdId: "%s", name: "Kai", kind: KID}) {
              profile { id }
              userErrors { __typename ... on InputMutationError { message inputPath } } } }
            """
                .formatted(admin.household().getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.createProfile.profile").doesNotExist())
        .andExpect(
            jsonPath("$.data.createProfile.userErrors[0].__typename")
                .value("MaximumAllowedRatingAgeRequiredError"))
        .andExpect(
            jsonPath("$.data.createProfile.userErrors[0].message")
                .value("Choose a maximum allowed rating age for the Kid Profile."))
        .andExpect(
            jsonPath("$.data.createProfile.userErrors[0].inputPath[*]")
                .value("maximumAllowedRatingAge"));

    assertThat(profileRepository.count()).isEqualTo(profilesBefore);
  }

  @Test
  @DisplayName("Should refuse a remote ServerAdmin Kid creation when a Profile manager is omitted")
  void shouldRefuseRemoteServerAdminKidCreationWhenProfileManagerIsOmitted() throws Exception {
    var profilesBefore = profileRepository.count();
    var managersBefore = profileManagerRepository.count();
    var sharesBefore = shareRepository.count();

    graphql(
            authTestSupport.accountBearer(serverAdmin),
            """
            mutation { createProfile(input: {householdId: "%s", name: "Kai", kind: KID,
              maximumAllowedRatingAge: 10}) {
              profile { id } userErrors { __typename } } }
            """
                .formatted(admin.household().getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(
            jsonPath("$.data.createProfile.userErrors[0].__typename")
                .value("ProfileRequiresEligibleManagerError"));

    assertThat(profileRepository.count()).isEqualTo(profilesBefore);
    assertThat(profileManagerRepository.count()).isEqualTo(managersBefore);
    assertThat(shareRepository.count()).isEqualTo(sharesBefore);

    graphql(
            authTestSupport.accountBearer(serverAdmin),
            """
            mutation { createProfile(input: {householdId: "%s", name: "Kai", kind: KID,
              maximumAllowedRatingAge: 10, profileManagerAccountId: "%s"}) {
              profile { id } userErrors { __typename } } }
            """
                .formatted(admin.household().getId(), admin.account().getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.createProfile.userErrors").isEmpty());
  }

  @Test
  @DisplayName("Should reject creation when the named Profile manager is ineligible")
  void shouldRejectCreationWhenNamedProfileManagerIsIneligible() throws Exception {
    var ineligibleManager = joinHouseholdAsRestrictedMember();
    var profilesBefore = profileRepository.count();
    var managersBefore = profileManagerRepository.count();
    var sharesBefore = shareRepository.count();

    graphql(
            authTestSupport.accountBearer(serverAdmin),
            """
            mutation { createProfile(input: {householdId: "%s", name: "Kai", kind: KID,
              maximumAllowedRatingAge: 10, profileManagerAccountId: "%s"}) {
              profile { id } userErrors { __typename } } }
            """
                .formatted(admin.household().getId(), ineligibleManager.getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.createProfile.profile").doesNotExist())
        .andExpect(
            jsonPath("$.data.createProfile.userErrors[0].__typename")
                .value("ProfileManagerNotEligibleError"));

    assertThat(profileRepository.count()).isEqualTo(profilesBefore);
    assertThat(profileManagerRepository.count()).isEqualTo(managersBefore);
    assertThat(shareRepository.count()).isEqualTo(sharesBefore);
  }

  @Test
  @DisplayName("Should not grant the named manager when a HouseholdAdmin creates")
  void shouldNotGrantNamedManagerWhenHouseholdAdminCreates() throws Exception {
    var outsider = authTestSupport.createIdentity();
    try {
      graphql(
              authTestSupport.accountBearer(admin),
              """
              mutation { createProfile(input: {householdId: "%s", name: "Kai", kind: ADULT,
                profileManagerAccountId: "%s"}) {
                profile { id } userErrors { __typename } } }
              """
                  .formatted(admin.household().getId(), outsider.account().getId()))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.errors[0].extensions.code").value("FORBIDDEN"))
          .andExpect(jsonPath("$.data.createProfile").doesNotExist());
    } finally {
      authTestSupport.deleteIdentity(outsider);
    }
  }

  @Test
  @DisplayName("Should refuse and roll back creation when an available name is duplicated")
  void shouldRefuseAndRollBackCreationWhenAvailableNameIsDuplicated() throws Exception {
    var profilesBefore = profileRepository.count();
    var managersBefore = profileManagerRepository.count();
    var sharesBefore = shareRepository.count();

    graphql(
            authTestSupport.accountBearer(admin),
            """
            mutation { createProfile(input: {householdId: "%s", name: "%s", kind: ADULT}) {
              profile { id } userErrors { __typename } } }
            """
                .formatted(admin.household().getId(), admin.profile().getName().toUpperCase()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(
            jsonPath("$.data.createProfile.userErrors[0].__typename")
                .value("ProfileNameTakenError"));

    assertThat(profileRepository.count()).isEqualTo(profilesBefore);
    assertThat(profileManagerRepository.count()).isEqualTo(managersBefore);
    assertThat(shareRepository.count()).isEqualTo(sharesBefore);
  }

  @Test
  @DisplayName("Should require fresh reauthentication when lifting the final restriction")
  void shouldRequireFreshReauthenticationWhenLiftingFinalRestriction() throws Exception {
    var restrictedAdult = adultProfileAllowedUpTo(12);

    graphql(
            authTestSupport.accountBearer(admin),
            """
            mutation { removeProfileMaximumAllowedRatingAge(input: {profileId: "%s"}) {
              profile { restricted } userErrors { __typename } } }
            """
                .formatted(restrictedAdult.getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(
            jsonPath("$.data.removeProfileMaximumAllowedRatingAge.userErrors[0].__typename")
                .value("ReauthenticationRequiredError"));

    graphql(
            authTestSupport.freshAccountBearer(admin),
            """
            mutation { removeProfileMaximumAllowedRatingAge(input: {profileId: "%s"}) {
              profile { maximumAllowedRatingAge restricted } userErrors { __typename } } }
            """
                .formatted(restrictedAdult.getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.removeProfileMaximumAllowedRatingAge.userErrors").isEmpty())
        .andExpect(
            jsonPath("$.data.removeProfileMaximumAllowedRatingAge.profile.maximumAllowedRatingAge")
                .doesNotExist())
        .andExpect(
            jsonPath("$.data.removeProfileMaximumAllowedRatingAge.profile.restricted")
                .value(false));
  }

  @Test
  @DisplayName("Should keep the maximum allowed rating age when a Kid Profile becomes an Adult")
  void shouldKeepMaximumAllowedRatingAgeWhenKidProfileBecomesAdult() throws Exception {
    var kid = kidProfile();

    changeKind(kid, "kind: ADULT")
        .andExpect(jsonPath("$.data.changeProfileKind.userErrors").isEmpty())
        .andExpect(jsonPath("$.data.changeProfileKind.profile.kind").value("ADULT"))
        .andExpect(jsonPath("$.data.changeProfileKind.profile.maximumAllowedRatingAge").value(10));
  }

  @Test
  @DisplayName(
      "Should make an Adult a Kid Profile when the change sets a maximum allowed rating age")
  void shouldMakeAdultKidProfileWhenChangeSetsMaximumAllowedRatingAge() throws Exception {
    var adult = managedProfile(ProfileFixture.defaultProfileBuilder());

    changeKind(adult, "kind: KID, maximumAllowedRatingAge: 7")
        .andExpect(jsonPath("$.data.changeProfileKind.userErrors").isEmpty())
        .andExpect(jsonPath("$.data.changeProfileKind.profile.kind").value("KID"))
        .andExpect(jsonPath("$.data.changeProfileKind.profile.maximumAllowedRatingAge").value(7));
  }

  @Test
  @DisplayName(
      "Should make an Adult a Kid Profile when it already has a maximum allowed rating age")
  void shouldMakeAdultKidProfileWhenItAlreadyHasMaximumAllowedRatingAge() throws Exception {
    var adult = adultProfileAllowedUpTo(12);

    changeKind(adult, "kind: KID")
        .andExpect(jsonPath("$.data.changeProfileKind.userErrors").isEmpty())
        .andExpect(jsonPath("$.data.changeProfileKind.profile.kind").value("KID"))
        .andExpect(jsonPath("$.data.changeProfileKind.profile.maximumAllowedRatingAge").value(12));
  }

  @Test
  @DisplayName(
      "Should refuse to make an Adult a Kid Profile when no maximum allowed rating age is set")
  void shouldRefuseToMakeAdultKidProfileWhenNoMaximumAllowedRatingAgeIsSet() throws Exception {
    var adult = managedProfile(ProfileFixture.defaultProfileBuilder());

    changeKind(adult, "kind: KID")
        .andExpect(jsonPath("$.data.changeProfileKind.profile").doesNotExist())
        .andExpect(
            jsonPath("$.data.changeProfileKind.userErrors[0].__typename")
                .value("MaximumAllowedRatingAgeRequiredError"))
        .andExpect(
            jsonPath("$.data.changeProfileKind.userErrors[0].message")
                .value("Choose a maximum allowed rating age for the Kid Profile."))
        .andExpect(
            jsonPath("$.data.changeProfileKind.userErrors[0].inputPath[*]")
                .value("maximumAllowedRatingAge"));

    assertThat(profileRepository.findById(adult.getId()).orElseThrow().getKind())
        .isEqualTo(ProfileKind.ADULT);
  }

  @Test
  @DisplayName("Should reject a negative maximum allowed rating age when changing the kind")
  void shouldRejectNegativeMaximumAllowedRatingAgeWhenChangingKind() throws Exception {
    var kid = kidProfile();

    changeKind(kid, "kind: KID, maximumAllowedRatingAge: -1")
        .andExpect(jsonPath("$.data.changeProfileKind.profile").doesNotExist())
        .andExpect(
            jsonPath("$.data.changeProfileKind.userErrors[0].__typename")
                .value("MaximumAllowedRatingAgeInvalidError"))
        .andExpect(
            jsonPath("$.data.changeProfileKind.userErrors[0].inputPath[*]")
                .value("maximumAllowedRatingAge"));
  }

  @Test
  @DisplayName("Should classify the committed policy when a concurrent transition holds the lock")
  void shouldClassifyCommittedPolicyWhenConcurrentTransitionHoldsLock() throws Exception {
    var restrictedAdult = adultProfileAllowedUpTo(12);
    var transitionPrepared = new CountDownLatch(1);
    var commitTransition = new CountDownLatch(1);
    var transitionBackendPid = new AtomicInteger();

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor()) {
      var transitioning =
          executor.submit(() ->
              transactionTemplate.executeWithoutResult(_ -> {
                dsl.selectOne()
                    .from(PROFILE)
                    .where(PROFILE.ID.eq(restrictedAdult.getId()))
                    .forUpdate()
                    .fetchSingle();
                transitionBackendPid.set(
                    jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class));
                dsl.update(PROFILE)
                    .setNull(PROFILE.MAXIMUM_ALLOWED_RATING_AGE)
                    .where(PROFILE.ID.eq(restrictedAdult.getId()))
                    .execute();
                transitionPrepared.countDown();
                await(commitTransition);
              }));
      assertThat(transitionPrepared.await(30, TimeUnit.SECONDS)).isTrue();

      var removing =
          executor.submit(() ->
              graphql(
                      authTestSupport.accountBearer(admin),
                      """
                      mutation { removeProfileMaximumAllowedRatingAge(input: {profileId: "%s"}) {
                        profile { restricted } userErrors { __typename } } }
                      """
                          .formatted(restrictedAdult.getId()))
                  .andReturn());
      try {
        Awaitility.await()
            .atMost(Duration.ofSeconds(30))
            .until(() -> isWaitingForBackend(transitionBackendPid.get()));
      } finally {
        commitTransition.countDown();
      }

      transitioning.get(30, TimeUnit.SECONDS);
      var result = removing.get(30, TimeUnit.SECONDS);
      var response = objectMapper.readTree(result.getResponse().getContentAsString());
      var payload = response.at("/data/removeProfileMaximumAllowedRatingAge");

      assertThat(response.path("errors").isMissingNode()).isTrue();
      assertThat(payload.path("userErrors")).isEmpty();
      assertThat(payload.at("/profile/restricted").asBoolean(true)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should answer profile-not-found when a ServerAdmin changes a missing Profile policy")
  void shouldAnswerProfileNotFoundWhenServerAdminChangesMissingProfilePolicy() throws Exception {
    graphql(
            authTestSupport.accountBearer(serverAdmin),
            """
            mutation { changeProfileKind(input: {profileId: "%s", kind: ADULT}) {
              profile { id } userErrors { __typename } } }
            """
                .formatted(UUID.randomUUID()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.changeProfileKind.profile").doesNotExist())
        .andExpect(
            jsonPath("$.data.changeProfileKind.userErrors[0].__typename")
                .value("ProfileNotFoundError"));
  }

  @Test
  @DisplayName("Should set the maximum allowed rating age without recent reauthentication")
  void shouldSetMaximumAllowedRatingAgeWithoutRecentReauthentication() throws Exception {
    var kid = kidProfile();

    graphql(
            authTestSupport.accountBearer(admin),
            """
            mutation { setProfileMaximumAllowedRatingAge(input: {profileId: "%s", maximumAllowedRatingAge: 12}) {
              profile { maximumAllowedRatingAge } userErrors { __typename } } }
            """
                .formatted(kid.getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(
            jsonPath("$.data.setProfileMaximumAllowedRatingAge.profile.maximumAllowedRatingAge")
                .value(12));
  }

  @Test
  @DisplayName("Should reject a negative maximum allowed rating age when setting it")
  void shouldRejectNegativeMaximumAllowedRatingAgeWhenSettingIt() throws Exception {
    var kid = kidProfile();

    graphql(
            authTestSupport.accountBearer(admin),
            """
            mutation { setProfileMaximumAllowedRatingAge(input: {profileId: "%s", maximumAllowedRatingAge: -1}) {
              profile { id }
              userErrors { __typename ... on InputMutationError { inputPath } }
            } }
            """
                .formatted(kid.getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.setProfileMaximumAllowedRatingAge.profile").doesNotExist())
        .andExpect(
            jsonPath("$.data.setProfileMaximumAllowedRatingAge.userErrors[0].__typename")
                .value("MaximumAllowedRatingAgeInvalidError"))
        .andExpect(
            jsonPath("$.data.setProfileMaximumAllowedRatingAge.userErrors[0].inputPath[0]")
                .value("maximumAllowedRatingAge"));
  }

  @Test
  @DisplayName(
      "Should return the authority rejection when restricting an Account that holds authority")
  void shouldReturnAuthorityRejectionWhenRestrictingAccountThatHoldsAuthority() throws Exception {
    establishReplacementManagerForAdminProfile();

    graphql(
            authTestSupport.freshAccountBearer(serverAdmin),
            """
            mutation { setProfileMaximumAllowedRatingAge(input: {profileId: "%s", maximumAllowedRatingAge: 12}) {
              profile { id } userErrors { __typename } } }
            """
                .formatted(admin.profile().getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.setProfileMaximumAllowedRatingAge.profile").doesNotExist())
        .andExpect(
            jsonPath("$.data.setProfileMaximumAllowedRatingAge.userErrors[0].__typename")
                .value("RestrictedAccountCannotAdministerError"));
  }

  @Test
  @DisplayName(
      "Should restrict the sovereign Adult when authority is removed and a replacement manager exists")
  void shouldRestrictSovereignAdultWhenAuthorityIsRemovedAndReplacementManagerExists()
      throws Exception {
    establishReplacementManagerForAdminProfile();
    transactionTemplate.executeWithoutResult(_ -> {
      var account = userAccountRepository.findById(admin.account().getId()).orElseThrow();
      account.setHouseholdRole(HouseholdRole.MEMBER);
      userAccountRepository.saveAndFlush(account);
    });

    graphql(
            authTestSupport.freshAccountBearer(serverAdmin),
            """
            mutation { setProfileMaximumAllowedRatingAge(input: {profileId: "%s", maximumAllowedRatingAge: 12}) {
              profile { maximumAllowedRatingAge } userErrors { __typename } } }
            """
                .formatted(admin.profile().getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.setProfileMaximumAllowedRatingAge.userErrors").isEmpty())
        .andExpect(
            jsonPath("$.data.setProfileMaximumAllowedRatingAge.profile.maximumAllowedRatingAge")
                .value(12));
  }

  @Test
  @DisplayName("Should rename a Profile when its manager supplies an available name")
  void shouldRenameProfileWhenManagerSuppliesAvailableName() throws Exception {
    var kid = kidProfile();

    graphql(
            authTestSupport.accountBearer(admin),
            """
            mutation { renameProfile(input: {profileId: "%s", name: "Kai Renamed"}) {
              profile { name } userErrors { __typename } } }
            """
                .formatted(kid.getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.renameProfile.profile.name").value("Kai Renamed"));
  }

  @Test
  @DisplayName("Should reject a rename when another Profile in the Household uses the name")
  void shouldRejectRenameWhenAnotherProfileInHouseholdUsesName() throws Exception {
    var kid = kidProfile();

    graphql(
            authTestSupport.accountBearer(admin),
            """
            mutation { renameProfile(input: {profileId: "%s", name: "%s"}) {
              profile { name } userErrors { __typename } } }
            """
                .formatted(kid.getId(), admin.profile().getName()))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.data.renameProfile.userErrors[0].__typename")
                .value("ProfileNameTakenError"));
  }

  @Test
  @DisplayName("Should set a Profile picture when its manager performs an ordinary edit")
  void shouldSetProfilePictureWhenManagerPerformsOrdinaryEdit() throws Exception {
    var kid = kidProfile();

    graphql(
            authTestSupport.accountBearer(admin),
            """
            mutation { setProfilePicture(input: {profileId: "%s", picture: "kai.png"}) {
              profile { picture } userErrors { __typename } } }
            """
                .formatted(kid.getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.setProfilePicture.profile.picture").value("kai.png"));
  }

  @Test
  @DisplayName("Should refuse to remove the maximum allowed rating age when the Profile is a Kid")
  void shouldRefuseToRemoveMaximumAllowedRatingAgeWhenProfileIsKid() throws Exception {
    var kid = kidProfile();

    graphql(
            authTestSupport.freshAccountBearer(admin),
            """
            mutation { removeProfileMaximumAllowedRatingAge(input: {profileId: "%s"}) {
              profile { id }
              userErrors { __typename ... on InputMutationError { message inputPath } } } }
            """
                .formatted(kid.getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.removeProfileMaximumAllowedRatingAge.profile").doesNotExist())
        .andExpect(
            jsonPath("$.data.removeProfileMaximumAllowedRatingAge.userErrors[0].__typename")
                .value("MaximumAllowedRatingAgeRequiredError"))
        .andExpect(
            jsonPath("$.data.removeProfileMaximumAllowedRatingAge.userErrors[0].message")
                .value(
                    "A Kid Profile always has a maximum allowed rating age. Change the age"
                        + " instead."))
        .andExpect(
            jsonPath("$.data.removeProfileMaximumAllowedRatingAge.userErrors[0].inputPath[*]")
                .value("profileId"));

    assertThat(profileRepository.findById(kid.getId()).orElseThrow().getMaximumAllowedRatingAge())
        .isEqualTo(10);
  }

  @Test
  @DisplayName("Should forbid ordinary PIN management by an unrelated ServerAdmin")
  void shouldForbidOrdinaryPinManagementByUnrelatedServerAdmin() throws Exception {
    var kid = kidProfile();

    graphql(
            authTestSupport.accountBearer(serverAdmin),
            """
            mutation { setProfilePin(input: {profileId: "%s", pin: "4242"}) {
              profile { pinConfigured } userErrors { __typename } } }
            """
                .formatted(kid.getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors[0].extensions.code").value("FORBIDDEN"));
  }

  @Test
  @DisplayName("Should refuse removing a PIN when a Household's safety policy requires it")
  void shouldRefuseRemovingPinWhenHouseholdSafetyPolicyRequiresIt() throws Exception {
    kidProfile();
    graphql(
            authTestSupport.accountBearer(admin),
            """
            mutation { setProfilePin(input: {profileId: "%s", pin: "4242"}) {
              profile { pinConfigured } userErrors { __typename } } }
            """
                .formatted(admin.profile().getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.setProfilePin.profile.pinConfigured").value(true));

    graphql(
            authTestSupport.accountBearer(admin),
            """
            mutation { removeProfilePin(input: {profileId: "%s"}) {
              profile { id } userErrors { __typename ... on ProfilePinRequiredError { householdId message } } } }
            """
                .formatted(admin.profile().getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(
            jsonPath("$.data.removeProfilePin.userErrors[0].__typename")
                .value("ProfilePinRequiredError"))
        .andExpect(
            jsonPath("$.data.removeProfilePin.userErrors[0].householdId")
                .value(admin.household().getId().toString()));
  }

  @Test
  @DisplayName("Should return the removed PIN state when removal succeeds")
  void shouldReturnRemovedPinStateWhenRemovalSucceeds() throws Exception {
    graphql(
            authTestSupport.accountBearer(admin),
            """
            mutation { setProfilePin(input: {profileId: "%s", pin: "4242"}) {
              profile { pinConfigured } userErrors { __typename } } }
            """
                .formatted(admin.profile().getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.setProfilePin.profile.pinConfigured").value(true));

    graphql(
            authTestSupport.accountBearer(admin),
            """
            mutation { removeProfilePin(input: {profileId: "%s"}) {
              profile { pinConfigured } userErrors { __typename } } }
            """
                .formatted(admin.profile().getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.removeProfilePin.userErrors").isEmpty())
        .andExpect(jsonPath("$.data.removeProfilePin.profile.pinConfigured").value(false));
  }

  @Test
  @DisplayName("Should refuse an invalid PIN with its input path")
  void shouldRefuseInvalidPinWithItsInputPath() throws Exception {
    graphql(
            authTestSupport.accountBearer(admin),
            """
            mutation { setProfilePin(input: {profileId: "%s", pin: "abc"}) {
              profile { id } userErrors { __typename ... on InputMutationError { inputPath } } } }
            """
                .formatted(admin.profile().getId()))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.data.setProfilePin.userErrors[0].__typename")
                .value("InvalidProfilePinError"))
        .andExpect(jsonPath("$.data.setProfilePin.userErrors[0].inputPath[0]").value("pin"));
  }

  @Test
  @DisplayName(
      "Should audit the administrative PIN reset once when a fresh ServerAdmin performs it")
  void shouldAuditAdministrativePinResetOnceWhenFreshServerAdminPerformsIt() throws Exception {
    graphql(
            authTestSupport.freshAccountBearer(serverAdmin),
            """
            mutation { administrativelyResetProfilePin(input: {profileId: "%s", pin: "4242", reason: "locked out"}) {
              profile { pinConfigured } userErrors { __typename } } }
            """
                .formatted(admin.profile().getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(
            jsonPath("$.data.administrativelyResetProfilePin.profile.pinConfigured").value(true));

    var audits =
        dsl.selectFrom(SECURITY_AUDIT_EVENT)
            .where(SECURITY_AUDIT_EVENT.OPERATION.eq("administrativelyResetProfilePin"))
            .fetch();
    assertThat(audits).hasSize(1);
    assertThat(audits.getFirst().getReason()).isEqualTo("locked out");
  }

  @Test
  @DisplayName("Should delete an unlinked unshared Profile when its fresh sole manager requests it")
  void shouldDeleteUnlinkedUnsharedProfileWhenFreshSoleManagerRequestsIt() throws Exception {
    var orphan = unsharedManagedProfile();

    graphql(
            authTestSupport.accountBearer(admin),
            """
            mutation { deleteProfile(input: {profileId: "%s"}) {
              deletedProfileId userErrors { __typename } } }
            """
                .formatted(orphan.getId()))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.data.deleteProfile.userErrors[0].__typename")
                .value("ReauthenticationRequiredError"));

    graphql(
            authTestSupport.freshAccountBearer(admin),
            """
            mutation { deleteProfile(input: {profileId: "%s"}) {
              deletedProfileId userErrors { __typename } } }
            """
                .formatted(orphan.getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(
            jsonPath("$.data.deleteProfile.deletedProfileId").value(orphan.getId().toString()));

    assertThat(profileRepository.findById(orphan.getId())).isEmpty();
    assertThat(
            dsl.fetchCount(
                SECURITY_AUDIT_EVENT, SECURITY_AUDIT_EVENT.OPERATION.eq("deleteProfile")))
        .isEqualTo(1);
  }

  @Test
  @DisplayName("Should reject deletion when the Profile has a pending Household share")
  void shouldRejectDeletionWhenProfileHasPendingHouseholdShare() throws Exception {
    var orphan = unsharedManagedProfile();
    transactionTemplate.executeWithoutResult(_ ->
        shareRepository.saveAndFlush(
            ProfileHouseholdShare.builder()
                .profileId(orphan.getId())
                .householdId(serverAdmin.household().getId())
                .status(ProfileShareStatus.PENDING)
                .build()));

    graphql(
            authTestSupport.freshAccountBearer(admin),
            """
            mutation { deleteProfile(input: {profileId: "%s"}) {
              deletedProfileId userErrors { __typename } } }
            """
                .formatted(orphan.getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.deleteProfile.deletedProfileId").doesNotExist())
        .andExpect(
            jsonPath("$.data.deleteProfile.userErrors[0].__typename")
                .value("ProfileNotDeletableError"));

    assertThat(profileRepository.findById(orphan.getId())).isPresent();
    assertThat(
            dsl.fetchCount(
                SECURITY_AUDIT_EVENT, SECURITY_AUDIT_EVENT.OPERATION.eq("deleteProfile")))
        .isZero();
  }

  @Test
  @DisplayName("Should reject deletion when a concurrent share commits first")
  void shouldRejectDeletionWhenConcurrentShareCommitsFirst() throws Exception {
    var orphan = unsharedManagedProfile();
    var sharePrepared = new CountDownLatch(1);
    var commitShare = new CountDownLatch(1);
    var sharingBackendPid = new AtomicInteger();

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor()) {
      var sharing =
          executor.submit(() ->
              transactionTemplate.executeWithoutResult(_ -> {
                dsl.selectOne()
                    .from(PROFILE)
                    .where(PROFILE.ID.eq(orphan.getId()))
                    .forUpdate()
                    .fetchSingle();
                sharingBackendPid.set(
                    jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class));
                shareRepository.saveAndFlush(
                    ProfileHouseholdShare.builder()
                        .profileId(orphan.getId())
                        .householdId(serverAdmin.household().getId())
                        .status(ProfileShareStatus.ACTIVE)
                        .build());
                sharePrepared.countDown();
                await(commitShare);
              }));
      assertThat(sharePrepared.await(30, TimeUnit.SECONDS)).isTrue();

      var deleting =
          executor.submit(() ->
              graphql(
                      authTestSupport.freshAccountBearer(admin),
                      """
                      mutation { deleteProfile(input: {profileId: "%s"}) {
                        deletedProfileId userErrors { __typename } } }
                      """
                          .formatted(orphan.getId()))
                  .andReturn());
      try {
        Awaitility.await()
            .atMost(Duration.ofSeconds(30))
            .until(() -> isWaitingForBackend(sharingBackendPid.get()));
      } finally {
        commitShare.countDown();
      }

      sharing.get(30, TimeUnit.SECONDS);
      var result = deleting.get(30, TimeUnit.SECONDS);
      var response = objectMapper.readTree(result.getResponse().getContentAsString());

      assertThat(response.path("errors").isMissingNode()).isTrue();
      assertThat(response.path("data").path("deleteProfile").path("deletedProfileId").isNull())
          .isTrue();
      assertThat(
              response
                  .path("data")
                  .path("deleteProfile")
                  .path("userErrors")
                  .get(0)
                  .path("__typename")
                  .asText())
          .isEqualTo("ProfileNotDeletableError");
      assertThat(profileRepository.findById(orphan.getId())).isPresent();
      assertThat(
              dsl.fetchCount(
                  SECURITY_AUDIT_EVENT, SECURITY_AUDIT_EVENT.OPERATION.eq("deleteProfile")))
          .isZero();
    }
  }

  @Test
  @DisplayName("Should explain an undeletable Profile when the caller may view it")
  void shouldExplainUndeletableProfileWhenCallerMayViewIt() throws Exception {
    var shared = kidProfile();

    graphql(
            authTestSupport.freshAccountBearer(admin),
            """
            mutation { deleteProfile(input: {profileId: "%s"}) {
              deletedProfileId userErrors { __typename } } }
            """
                .formatted(shared.getId()))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.data.deleteProfile.userErrors[0].__typename")
                .value("ProfileNotDeletableError"));
  }

  @Test
  @DisplayName("Should show or hide Profile administration when caller authority changes")
  void shouldShowOrHideProfileAdministrationWhenCallerAuthorityChanges() throws Exception {
    var kid = kidProfile();

    graphql(
            authTestSupport.accountBearer(admin),
            """
            query { profileAdministration(profileId: "%s") { name kind householdId linked } }
            """
                .formatted(kid.getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.profileAdministration.kind").value("KID"));

    var stranger = authTestSupport.createIdentity();
    try {
      graphql(
              authTestSupport.accountBearer(stranger),
              """
              query { profileAdministration(profileId: "%s") { name } }
              """
                  .formatted(kid.getId()))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.errors").doesNotExist())
          .andExpect(jsonPath("$.data.profileAdministration").doesNotExist());
    } finally {
      authTestSupport.deleteIdentity(stranger);
    }
  }

  private ResultActions graphql(String bearer, String query) throws Exception {
    return mockMvc.perform(graphqlRequest(bearer, query));
  }

  private ResultActions changeKind(Profile profile, String kindAndAge) throws Exception {
    return graphql(
            authTestSupport.accountBearer(admin),
            """
            mutation { changeProfileKind(input: {profileId: "%s", %s}) {
              profile { kind maximumAllowedRatingAge }
              userErrors { __typename ... on InputMutationError { message inputPath } } } }
            """
                .formatted(profile.getId(), kindAndAge))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist());
  }

  private Profile kidProfile() {
    return managedProfile(ProfileFixture.kidProfileBuilder().maximumAllowedRatingAge(10));
  }

  private Profile adultProfileAllowedUpTo(int maximumAllowedRatingAge) {
    return managedProfile(
        ProfileFixture.defaultProfileBuilder().maximumAllowedRatingAge(maximumAllowedRatingAge));
  }

  /** A Profile in the admin's Household, managed by the admin, available there. */
  private Profile managedProfile(Profile.ProfileBuilder<?, ?> profile) {
    return transactionTemplate.execute(_ -> {
      var managed =
          profileRepository.saveAndFlush(profile.householdId(admin.household().getId()).build());
      profileManagerRepository.saveAndFlush(
          ProfileManager.builder()
              .accountId(admin.account().getId())
              .profileId(managed.getId())
              .build());
      shareRepository.saveAndFlush(
          ProfileHouseholdShare.builder()
              .profileId(managed.getId())
              .householdId(admin.household().getId())
              .status(ProfileShareStatus.ACTIVE)
              .build());
      return managed;
    });
  }

  /** An unlinked Adult Profile the admin solely manages, not available anywhere. */
  private Profile unsharedManagedProfile() {
    return transactionTemplate.execute(_ -> {
      var orphan =
          profileRepository.saveAndFlush(
              ProfileFixture.defaultProfileBuilder()
                  .householdId(admin.household().getId())
                  .kind(ProfileKind.ADULT)
                  .build());
      profileManagerRepository.saveAndFlush(
          ProfileManager.builder()
              .accountId(admin.account().getId())
              .profileId(orphan.getId())
              .build());
      return orphan;
    });
  }

  /** Another eligible HouseholdAdmin in the admin's Household. */
  private UserAccount joinHouseholdAsAdmin() {
    return transactionTemplate.execute(_ -> {
      var profile =
          profileRepository.saveAndFlush(
              ProfileFixture.defaultProfileBuilder()
                  .householdId(admin.household().getId())
                  .build());
      var account =
          userAccountRepository.saveAndFlush(
              AccountFixture.defaultAccountBuilder()
                  .householdId(admin.household().getId())
                  .householdRole(HouseholdRole.ADMIN)
                  .personalProfileId(profile.getId())
                  .build());
      shareRepository.saveAndFlush(
          ProfileHouseholdShare.builder()
              .profileId(profile.getId())
              .householdId(admin.household().getId())
              .status(ProfileShareStatus.ACTIVE)
              .structural(true)
              .build());
      return account;
    });
  }

  private UserAccount joinHouseholdAsRestrictedMember() {
    return transactionTemplate.execute(_ -> {
      var profile =
          profileRepository.saveAndFlush(
              ProfileFixture.defaultProfileBuilder()
                  .householdId(admin.household().getId())
                  .maximumAllowedRatingAge(12)
                  .build());
      var account =
          userAccountRepository.saveAndFlush(
              AccountFixture.defaultAccountBuilder()
                  .householdId(admin.household().getId())
                  .householdRole(HouseholdRole.MEMBER)
                  .personalProfileId(profile.getId())
                  .build());
      profileManagerRepository.saveAndFlush(
          ProfileManager.builder()
              .accountId(admin.account().getId())
              .profileId(profile.getId())
              .build());
      shareRepository.saveAndFlush(
          ProfileHouseholdShare.builder()
              .profileId(profile.getId())
              .householdId(admin.household().getId())
              .status(ProfileShareStatus.ACTIVE)
              .structural(true)
              .build());
      return account;
    });
  }

  private void establishReplacementManagerForAdminProfile() {
    var replacementManager = joinHouseholdAsAdmin();
    transactionTemplate.executeWithoutResult(_ ->
        profileManagerRepository.saveAndFlush(
            ProfileManager.builder()
                .accountId(replacementManager.getId())
                .profileId(admin.profile().getId())
                .build()));
  }

  private boolean isWaitingForBackend(int blockingBackendPid) {
    var waiting =
        jdbcTemplate.queryForObject(
            """
            SELECT EXISTS (
              SELECT 1
              FROM pg_stat_activity
              WHERE ? = ANY(pg_blocking_pids(pid))
            )
            """,
            Boolean.class,
            blockingBackendPid);
    return Boolean.TRUE.equals(waiting);
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(30, TimeUnit.SECONDS)) {
        throw new AssertionError("Timed out waiting for the concurrent operation");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while waiting for the concurrent operation", e);
    }
  }
}
