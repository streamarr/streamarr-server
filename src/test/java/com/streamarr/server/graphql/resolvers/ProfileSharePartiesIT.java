package com.streamarr.server.graphql.resolvers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.ChangedShare;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileKind;
import com.streamarr.server.domain.auth.ProfileManager;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.ShareAction;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.services.auth.ProfileShareLifecycle;
import com.streamarr.server.services.events.auth.ProfileShareChangedEvent;
import com.streamarr.server.services.identity.ProfileSharingService;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.ProfileCastSupport;
import com.streamarr.server.support.StatementCount;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Who sees the Profile, the requester and the Household that a share names, whether its reader made
 * the share request, and who is handed a change of the share.
 */
@Tag("IntegrationTest")
@DisplayName("Profile Share Parties Integration Tests")
class ProfileSharePartiesIT extends AbstractIntegrationTest {

  private static final String PARTIES =
      """
      edges { node { id status householdId
        profile { id name picture kind personalProfile restricted }
        visitingProfile
        requestedByDisplayName
        requestedByReader
        household { id name } } }
      """;

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private ProfileCastSupport cast;
  @Autowired private ProfileRepository profileRepository;
  @Autowired private ProfileManagerRepository profileManagerRepository;
  @Autowired private ProfileHouseholdShareRepository shareRepository;
  @Autowired private ProfileSharingService profileSharingService;
  @Autowired private ProfileShareLifecycle shareLifecycle;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private StatementCount statementCount;

  private final List<AuthTestSupport.TestIdentity> identities = new ArrayList<>();
  private AuthTestSupport.TestIdentity manager;
  private AuthTestSupport.TestIdentity host;

  @BeforeEach
  void setUp() {
    manager = identity();
    host = identity();
  }

  @AfterEach
  void tearDown() {
    identities.reversed().forEach(authTestSupport::deleteIdentity);
  }

  @Test
  @DisplayName(
      "Should name the Profile and the requester but not the Household when the target"
          + " HouseholdAdmin lists the share requests")
  void shouldNameProfileAndRequesterButNotHouseholdWhenTargetHouseholdAdminListsShareRequests()
      throws Exception {
    var orphan = managedProfile(ProfileFixture.defaultProfileBuilder().picture("lantern"));
    var shareId = requestShare(manager, orphan, host);

    var share = onlyShare(householdShares(host, host, "[PENDING]"));

    assertThat(share.path("id").asString()).isEqualTo(shareId);
    assertThat(share.path("profile").path("id").asString()).isEqualTo(orphan.getId().toString());
    assertThat(share.path("profile").path("name").asString()).isEqualTo(orphan.getName());
    assertThat(share.path("profile").path("picture").asString()).isEqualTo("lantern");
    assertThat(share.path("profile").path("kind").asString()).isEqualTo("ADULT");
    assertThat(share.path("profile").path("personalProfile").asBoolean()).isFalse();
    assertThat(share.path("profile").path("restricted").asBoolean()).isFalse();
    assertThat(share.path("requestedByDisplayName").asString())
        .isEqualTo(manager.account().getDisplayName());
    // The Household's name on a share is for the Profile's managers and ServerAdmins.
    assertThat(share.path("household").isNull()).isTrue();
  }

  @Test
  @DisplayName(
      "Should name the Household when a self-managed Account lists the shares of its own Profile")
  void shouldNameHouseholdWhenSelfManagedAccountListsSharesOfItsOwnProfile() throws Exception {
    var shareId = requestShare(manager, manager.profile(), host);

    var share = shareWithId(profileShares(manager, manager.profile(), "[PENDING]"), shareId);

    assertThat(share.path("household").path("name").asString())
        .isEqualTo(host.household().getName());
    assertThat(
            profileSharingService.shareChange(
                authTestSupport.identityOf(manager), changeOf(UUID.fromString(shareId))))
        .isPresent();
  }

  @Test
  @DisplayName(
      "Should show a supervised person no share of their own Profile when they list its shares or"
          + " follow its changes")
  void shouldShowSupervisedPersonNoShareOfTheirOwnProfileWhenTheyListItsSharesOrFollowItsChanges()
      throws Exception {
    var supervised = supervisedMemberOf(manager);
    var shareId = requestShare(manager, supervised.profile(), host);
    var requested = changeOf(UUID.fromString(shareId));

    var forSupervised = profileShares(supervised, supervised.profile(), "[]");
    var forManager = shareWithId(profileShares(manager, supervised.profile(), "[]"), shareId);

    // An Account whose Personal Profile is supervised is not one of its ProfileManagers.
    assertThat(edges(forSupervised)).isEmpty();
    assertThat(profileSharingService.shareChange(authTestSupport.identityOf(supervised), requested))
        .isEmpty();
    assertThat(forManager.path("household").path("name").asString())
        .isEqualTo(host.household().getName());
    assertThat(profileSharingService.shareChange(authTestSupport.identityOf(manager), requested))
        .isPresent();
  }

  @Test
  @DisplayName("Should mark a Personal Profile when its own Account requests its share")
  void shouldMarkPersonalProfileWhenItsOwnAccountRequestsItsShare() throws Exception {
    requestShare(manager, manager.profile(), host);

    var profile = onlyShare(householdShares(host, host, "[PENDING]")).path("profile");

    assertThat(profile.path("personalProfile").asBoolean()).isTrue();
    assertThat(profile.path("restricted").asBoolean()).isFalse();
  }

  @Test
  @DisplayName("Should mark a restricted Profile when the share of a Kid is requested")
  void shouldMarkRestrictedProfileWhenShareOfKidIsRequested() throws Exception {
    requestShare(manager, managedProfile(ProfileFixture.kidProfileBuilder()), host);

    var profile = onlyShare(householdShares(host, host, "[PENDING]")).path("profile");

    assertThat(profile.path("kind").asString()).isEqualTo("KID");
    assertThat(profile.path("restricted").asBoolean()).isTrue();
  }

  @Test
  @DisplayName(
      "Should tell a visiting Profile from the Household's own when anyone who sees the Profile"
          + " lists its shares")
  void shouldTellVisitingProfileFromHouseholdsOwnWhenAnyoneWhoSeesProfileListsItsShares()
      throws Exception {
    var orphan = managedProfile(ProfileFixture.defaultProfileBuilder());
    var visitId = requestShare(manager, orphan, host);
    var hostsOwnId = activeShareId(host.profile(), host);
    var orphansOwnId = activeShareId(orphan, manager);
    var serverAdmin = adminIdentity();

    var forHost = householdShares(host, host, "[]");
    var forServerAdmin = householdShares(serverAdmin, host, "[]");
    var forManager = profileShares(manager, orphan, "[]");

    var intoHost = Map.of(visitId, "true", hostsOwnId, "false");
    assertThat(visitingProfileById(forHost)).containsExactlyInAnyOrderEntriesOf(intoHost);
    assertThat(visitingProfileById(forServerAdmin)).containsExactlyInAnyOrderEntriesOf(intoHost);
    assertThat(visitingProfileById(forManager))
        .containsExactlyInAnyOrderEntriesOf(Map.of(visitId, "true", orphansOwnId, "false"));
    // The visiting Profile mark is part of the share's Profile: whoever sees one sees the other.
    assertThat(List.of(forHost, forServerAdmin, forManager))
        .flatMap(ProfileSharePartiesIT::edges)
        .hasSize(6)
        .allSatisfy(node -> assertThat(node.path("profile").isObject()).isTrue());
  }

  @Test
  @DisplayName("Should name every party when a ServerAdmin lists a Household's shares")
  void shouldNameEveryPartyWhenServerAdminListsHouseholdsShares() throws Exception {
    requestShare(manager, managedProfile(ProfileFixture.defaultProfileBuilder()), host);
    var serverAdmin = adminIdentity();

    var share = onlyShare(householdShares(serverAdmin, host, "[PENDING]"));

    assertThat(share.path("profile").isObject()).isTrue();
    assertThat(share.path("requestedByDisplayName").asString())
        .isEqualTo(manager.account().getDisplayName());
    assertThat(share.path("household").path("name").asString())
        .isEqualTo(host.household().getName());
  }

  @Test
  @DisplayName(
      "Should show the Profile's side the Household's name when the share request is declined")
  void shouldShowProfilesSideHouseholdNameWhenShareRequestIsDeclined() throws Exception {
    var orphan = managedProfile(ProfileFixture.defaultProfileBuilder());
    var shareId = requestShare(manager, orphan, host);
    decline(host, shareId);

    var share = shareWithId(profileShares(manager, orphan, "[DECLINED]"), shareId);

    assertThat(share.path("status").asString()).isEqualTo("DECLINED");
    assertThat(share.path("household").path("name").asString())
        .isEqualTo(host.household().getName());
    assertThat(share.path("profile").path("name").asString()).isEqualTo(orphan.getName());
    // The requester's name belongs to the target side.
    assertThat(share.path("requestedByDisplayName").isNull()).isTrue();
  }

  @Test
  @DisplayName(
      "Should show the Profile's side the Household's name when it cancels the share request")
  void shouldShowProfilesSideHouseholdNameWhenItCancelsShareRequest() throws Exception {
    var orphan = managedProfile(ProfileFixture.defaultProfileBuilder());
    var shareId = requestShare(manager, orphan, host);

    graphql(
            authTestSupport.accountBearer(manager),
            """
            mutation { cancelProfileShare(input: {shareId: "%s"}) {
              share { status household { name } } userErrors { __typename } } }
            """
                .formatted(shareId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.cancelProfileShare.share.status").value("CANCELED"))
        .andExpect(
            jsonPath("$.data.cancelProfileShare.share.household.name")
                .value(host.household().getName()));
  }

  @Test
  @DisplayName(
      "Should not list where else a Profile visits when a hosting HouseholdAdmin lists its shares")
  void shouldNotListWhereElseProfileVisitsWhenHostingHouseholdAdminListsItsShares()
      throws Exception {
    var orphan = managedProfile(ProfileFixture.defaultProfileBuilder());
    var hostedShareId = requestShare(manager, orphan, host);
    accept(host, hostedShareId);
    requestShare(manager, orphan, identity());

    var shares = profileShares(host, orphan, "[]");

    // The host reads the share into its own Household through householdShares, and no other.
    assertThat(edges(shares)).isEmpty();
    assertThat(shareWithId(householdShares(host, host, "[ACTIVE]"), hostedShareId)).isNotNull();
  }

  @Test
  @DisplayName(
      "Should name the Profile and the requester but not the Household when the hosting"
          + " HouseholdAdmin lists a share into its Household")
  void shouldNameProfileAndRequesterButNotHouseholdWhenHostingHouseholdAdminListsShareIntoIt()
      throws Exception {
    var orphan = managedProfile(ProfileFixture.defaultProfileBuilder());
    var shareId = requestShare(manager, orphan, host);
    accept(host, shareId);

    var share = shareWithId(householdShares(host, host, "[ACTIVE]"), shareId);

    assertThat(share.path("profile").path("name").asString()).isEqualTo(orphan.getName());
    assertThat(share.path("requestedByDisplayName").asString())
        .isEqualTo(manager.account().getDisplayName());
    assertThat(share.path("household").isNull()).isTrue();
  }

  @Test
  @DisplayName(
      "Should not say how the requester lost authority when a ServerAdmin disables the requester")
  void shouldNotSayHowRequesterLostAuthorityWhenServerAdminDisablesRequester() throws Exception {
    var shareId =
        requestShare(manager, managedProfile(ProfileFixture.defaultProfileBuilder()), host);
    var serverAdmin = adminIdentity();
    graphql(
            authTestSupport.freshAccountBearer(serverAdmin),
            """
            mutation { disableAccount(input: {accountId: "%s"}) {
              account { enabled } userErrors { __typename } } }
            """
                .formatted(manager.account().getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.disableAccount.account.enabled").value(false));
    var withdrawnQuery =
        """
        query { householdShares(householdId: "%s", statuses: [INVALIDATED]) {
          edges { node { id invalidationReason requestedByDisplayName } } } }
        """
            .formatted(host.household().getId());

    var withdrawn = shareWithId(query(serverAdmin, withdrawnQuery, "householdShares"), shareId);

    // Account status and roles are for the Account's own HouseholdAdmins and ServerAdmins.
    assertThat(withdrawn.path("invalidationReason").asString())
        .isEqualTo("requester can no longer share this Profile");
    assertThat(withdrawn.path("requestedByDisplayName").asString())
        .isEqualTo(manager.account().getDisplayName());
    // The target Household's HouseholdAdmins list only live shares; the change told them.
    assertThat(edges(query(host, withdrawnQuery, "householdShares"))).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = ProfileShareStatus.class,
      names = {"PENDING", "ACTIVE"})
  @DisplayName(
      "Should show the target HouseholdAdmin the Profile and the requester but not the Household"
          + " when the share request is pending or the share is active")
  void
      shouldShowTargetHouseholdAdminProfileAndRequesterButNotHouseholdWhenShareRequestIsPendingOrActive(
          ProfileShareStatus status) throws Exception {
    var orphan = managedProfile(ProfileFixture.defaultProfileBuilder());
    var shareId = shareAt(status, orphan);

    var share = shareWithId(householdShares(host, host, "[]"), shareId);

    assertThat(share.path("status").asString()).isEqualTo(status.name());
    assertThat(share.path("profile").path("name").asString()).isEqualTo(orphan.getName());
    assertThat(share.path("visitingProfile").asBoolean()).isTrue();
    assertThat(share.path("requestedByDisplayName").asString())
        .isEqualTo(manager.account().getDisplayName());
    assertThat(requestedByReader(share)).isFalse();
    assertThat(share.path("household").isNull()).isTrue();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = ProfileShareStatus.class,
      names = {"DECLINED", "CANCELED", "EXPIRED", "INVALIDATED", "ENDED"})
  @DisplayName(
      "Should hide the share from the target HouseholdAdmin and show it whole to a ServerAdmin when"
          + " the share request or the share is over")
  void
      shouldHideShareFromTargetHouseholdAdminAndShowItWholeToServerAdminWhenShareRequestOrShareIsOver(
          ProfileShareStatus status) throws Exception {
    var orphan = managedProfile(ProfileFixture.defaultProfileBuilder());
    var shareId = shareAt(status, orphan);
    var serverAdmin = adminIdentity();
    var named = "[%s]".formatted(status);

    var forHost = householdShares(host, host, "[]");
    var forHostByStatus = householdShares(host, host, named);
    var forServerAdmin = shareWithId(householdShares(serverAdmin, host, named), shareId);
    var forManager = shareWithId(profileShares(manager, orphan, named), shareId);

    // ADR 0024: a Household that turned someone down, or that a person left, sees none of them.
    assertThat(edges(forHost))
        .extracting(node -> node.path("id").asString())
        .hasSize(1)
        .doesNotContain(shareId);
    assertThat(edges(forHostByStatus)).isEmpty();
    assertThat(forServerAdmin.path("status").asString()).isEqualTo(status.name());
    assertThat(forServerAdmin.path("profile").path("name").asString()).isEqualTo(orphan.getName());
    assertThat(forServerAdmin.path("requestedByDisplayName").asString())
        .isEqualTo(manager.account().getDisplayName());
    assertThat(forServerAdmin.path("household").path("name").asString())
        .isEqualTo(host.household().getName());
    assertThat(forManager.path("profile").path("name").asString()).isEqualTo(orphan.getName());
    assertThat(forManager.path("household").path("name").asString())
        .isEqualTo(host.household().getName());
    assertThat(forManager.path("requestedByDisplayName").isNull()).isTrue();
  }

  @Test
  @DisplayName("Should name no requester when the server made the share")
  void shouldNameNoRequesterWhenServerMadeShare() throws Exception {
    graphql(
            authTestSupport.accountBearer(manager),
            """
            query { householdShares(householdId: "%s", statuses: [ACTIVE]) {
              edges { node { requiredByAccountMembership requestedByDisplayName
                profile { personalProfile } household { name } } } } }
            """
                .formatted(manager.household().getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(
            jsonPath("$.data.householdShares.edges[0].node.requiredByAccountMembership")
                .value(true))
        .andExpect(
            jsonPath("$.data.householdShares.edges[0].node.requestedByDisplayName")
                .value(nullValue()))
        .andExpect(
            jsonPath("$.data.householdShares.edges[0].node.profile.personalProfile").value(true))
        .andExpect(
            jsonPath("$.data.householdShares.edges[0].node.household.name")
                .value(manager.household().getName()));
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(ProfileShareStatus.class)
  @DisplayName("Should tell a manager it sent the share request when it lists the Profile's shares")
  void shouldTellManagerItSentShareRequestWhenItListsTheProfilesShares(ProfileShareStatus status)
      throws Exception {
    var orphan = managedProfile(ProfileFixture.defaultProfileBuilder());
    var shareId = shareAt(status, orphan);

    var share = shareWithId(profileShares(manager, orphan, "[%s]".formatted(status)), shareId);

    assertThat(share.path("status").asString()).isEqualTo(status.name());
    assertThat(requestedByReader(share)).isTrue();
    // The requester's name is for the target Household's side, the requester reading its own
    // included.
    assertThat(share.path("requestedByDisplayName").isNull()).isTrue();
  }

  @Test
  @DisplayName(
      "Should tell another manager it did not send the share request when it lists the Profile's"
          + " shares")
  void shouldTellOtherManagerItDidNotSendShareRequestWhenItListsTheProfilesShares()
      throws Exception {
    var orphan = managedProfile(ProfileFixture.defaultProfileBuilder());
    var coManager = identity();
    cast.grant(coManager, orphan);
    var shareId = requestShare(manager, orphan, host);

    var forCoManager = shareWithId(profileShares(coManager, orphan, "[PENDING]"), shareId);
    var forManager = shareWithId(profileShares(manager, orphan, "[PENDING]"), shareId);

    assertThat(requestedByReader(forCoManager)).isFalse();
    assertThat(requestedByReader(forManager)).isTrue();
    // ADR 0024 names the requester to the target Household's HouseholdAdmins and ServerAdmins
    // alone.
    assertThat(forCoManager.path("requestedByDisplayName").isNull()).isTrue();
  }

  @Test
  @DisplayName(
      "Should tell a self-managed Account it sent the share request when it requests to share its"
          + " own Profile")
  void shouldTellSelfManagedAccountItSentShareRequestWhenItRequestsToShareItsOwnProfile()
      throws Exception {
    graphql(
            authTestSupport.accountBearer(manager),
            """
            mutation { requestProfileShare(input: {profileId: "%s", shareCode: "%s"}) {
              share { requestedByReader requestedByDisplayName } userErrors { __typename } } }
            """
                .formatted(manager.profile().getId(), authTestSupport.shareCodeFor(host)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.requestProfileShare.share.requestedByReader").value(true))
        .andExpect(
            jsonPath("$.data.requestProfileShare.share.requestedByDisplayName").value(nullValue()));

    var forManager = onlyShare(profileShares(manager, manager.profile(), "[PENDING]"));
    var forHost = onlyShare(householdShares(host, host, "[PENDING]"));

    assertThat(requestedByReader(forManager)).isTrue();
    assertThat(requestedByReader(forHost)).isFalse();
    assertThat(forHost.path("requestedByDisplayName").asString())
        .isEqualTo(manager.account().getDisplayName());
  }

  @Test
  @DisplayName(
      "Should tell a target HouseholdAdmin it sent the share request when it requested the share as"
          + " a manager")
  void shouldTellTargetHouseholdAdminItSentShareRequestWhenItRequestedAsManager() throws Exception {
    var orphan = managedProfile(ProfileFixture.defaultProfileBuilder());
    cast.grant(host, orphan);
    var otherAdmin = cast.secondAdminOf(host);
    var shareId = requestShare(host, orphan, host);

    var forHost = shareWithId(householdShares(host, host, "[PENDING]"), shareId);
    var forOtherAdmin = shareWithId(householdShares(otherAdmin, host, "[PENDING]"), shareId);
    var forManager = shareWithId(profileShares(manager, orphan, "[PENDING]"), shareId);

    assertThat(requestedByReader(forHost)).isTrue();
    assertThat(requestedByReader(forOtherAdmin)).isFalse();
    assertThat(requestedByReader(forManager)).isFalse();
    assertThat(forOtherAdmin.path("requestedByDisplayName").asString())
        .isEqualTo(host.account().getDisplayName());
    assertThat(forManager.path("requestedByDisplayName").isNull()).isTrue();
  }

  @Test
  @DisplayName(
      "Should tell a ServerAdmin whether it sent each share request when it lists a Household's"
          + " shares")
  void shouldTellServerAdminWhetherItSentEachShareRequestWhenItListsHouseholdsShares()
      throws Exception {
    var serverAdmin = adminIdentity();
    var managersShareRequest =
        requestShare(manager, managedProfile(ProfileFixture.defaultProfileBuilder()), host);
    var otherOrphan = managedProfile(ProfileFixture.defaultProfileBuilder());
    var serverAdminsShareRequest = requestShare(serverAdmin, otherOrphan, host);

    var forServerAdmin = householdShares(serverAdmin, host, "[PENDING]");
    var forManager =
        shareWithId(profileShares(manager, otherOrphan, "[PENDING]"), serverAdminsShareRequest);

    assertThat(requestedByReader(shareWithId(forServerAdmin, serverAdminsShareRequest))).isTrue();
    assertThat(requestedByReader(shareWithId(forServerAdmin, managersShareRequest))).isFalse();
    // The manager learns that it did not send the share request, and not who did.
    assertThat(requestedByReader(forManager)).isFalse();
    assertThat(forManager.path("requestedByDisplayName").isNull()).isTrue();
  }

  @Test
  @DisplayName("Should tell no reader it made the share when the server made it")
  void shouldTellNoReaderItMadeShareWhenServerMadeIt() throws Exception {
    var serverAdmin = adminIdentity();

    var forManager = onlyShare(householdShares(manager, manager, "[ACTIVE]"));
    var forServerAdmin = onlyShare(householdShares(serverAdmin, manager, "[ACTIVE]"));

    assertThat(forManager.path("profile").path("id").asString())
        .isEqualTo(manager.profile().getId().toString());
    assertThat(requestedByReader(forManager)).isFalse();
    assertThat(requestedByReader(forServerAdmin)).isFalse();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Outsider.class)
  @DisplayName("Should show no share request when the reader may not read the shares")
  void shouldShowNoShareRequestWhenReaderMayNotReadShares(Outsider outsider) throws Exception {
    var orphan = managedProfile(ProfileFixture.defaultProfileBuilder());
    requestShare(manager, orphan, host);

    graphql(
            bearerOf(outsider),
            """
            query {
              profileShares(profileId: "%s", statuses: []) { edges { node { id requestedByReader } } }
              householdShares(householdId: "%s", statuses: []) {
                edges { node { id requestedByReader } } } }
            """
                .formatted(orphan.getId(), host.household().getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.profileShares.edges").isEmpty())
        .andExpect(jsonPath("$.data.householdShares.edges").isEmpty());
  }

  /**
   * A reader that may not read the share request: a plain member, or the requester or a target
   * HouseholdAdmin that would read them but for its session or its Account.
   */
  enum Outsider {
    MEMBER_OF_THE_TARGET_HOUSEHOLD,
    REQUESTER_ON_A_DEVICE_BOUND_SESSION,
    TARGET_ADMIN_ON_A_DEVICE_BOUND_SESSION,
    DISABLED_REQUESTER,
    DISABLED_TARGET_ADMIN
  }

  @Test
  @DisplayName(
      "Should read whether the reader sent each share request in the same number of statements when"
          + " the Profile has more shares")
  void shouldReadWhetherReaderSentEachShareRequestInSameNumberOfStatementsWhenProfileHasMoreShares()
      throws Exception {
    var orphan = managedProfile(ProfileFixture.defaultProfileBuilder());
    var coManager = identity();
    cast.grant(coManager, orphan);
    requestShare(manager, orphan, host);
    requestShare(coManager, orphan, identity());
    var query =
        """
        query { profileShares(profileId: "%s", statuses: [PENDING]) {
          edges { node { id requestedByReader } } } }
        """
            .formatted(orphan.getId());
    query(manager, query, "profileShares");
    var forTwoShareRequests =
        statementCount.statementsWhile(() -> query(manager, query, "profileShares"));

    requestShare(manager, orphan, identity());
    requestShare(coManager, orphan, identity());

    assertThat(edges(query(manager, query, "profileShares")))
        .extracting(ProfileSharePartiesIT::requestedByReader)
        .containsExactlyInAnyOrder(true, true, false, false);
    assertThat(statementCount.statementsWhile(() -> query(manager, query, "profileShares")))
        .isEqualTo(forTwoShareRequests);
  }

  @Test
  @DisplayName(
      "Should read every party of a Household's shares for a ServerAdmin in the same number of"
          + " statements when it holds more")
  void shouldReadEveryPartyOfHouseholdsSharesForServerAdminInSameNumberOfStatementsWhenItHoldsMore()
      throws Exception {
    var serverAdmin = adminIdentity();
    requestShare(manager, managedProfile(ProfileFixture.defaultProfileBuilder()), host);
    requestShare(manager, manager.profile(), host);
    householdShares(serverAdmin, host, "[]");
    var forTwoShareRequests =
        statementCount.statementsWhile(() -> householdShares(serverAdmin, host, "[]"));

    var other = identity();
    requestShare(other, other.profile(), host);
    requestShare(manager, managedProfile(ProfileFixture.kidProfileBuilder()), host);

    assertThat(edges(householdShares(serverAdmin, host, "[]")))
        .hasSize(5)
        .allSatisfy(share -> assertThat(share.path("household").path("name").isString()).isTrue());
    assertThat(statementCount.statementsWhile(() -> householdShares(serverAdmin, host, "[]")))
        .isEqualTo(forTwoShareRequests);
  }

  @Test
  @DisplayName(
      "Should read every party of a Household's share requests for its HouseholdAdmin in the same"
          + " number of statements when it holds more")
  void
      shouldReadEveryPartyOfHouseholdsShareRequestsForItsAdminInSameNumberOfStatementsWhenItHoldsMore()
          throws Exception {
    requestShare(manager, managedProfile(ProfileFixture.defaultProfileBuilder()), host);
    requestShare(manager, manager.profile(), host);
    // The first request fills caches that later requests skip.
    householdShares(host, host, "[PENDING]");
    var forTwoShareRequests =
        statementCount.statementsWhile(() -> householdShares(host, host, "[PENDING]"));

    var other = identity();
    requestShare(other, other.profile(), host);
    requestShare(manager, managedProfile(ProfileFixture.defaultProfileBuilder()), host);

    assertThat(edges(householdShares(host, host, "[PENDING]")))
        .hasSize(4)
        .allSatisfy(share -> assertThat(share.path("household").isNull()).isTrue());
    assertThat(statementCount.statementsWhile(() -> householdShares(host, host, "[PENDING]")))
        .isEqualTo(forTwoShareRequests);
  }

  @Test
  @DisplayName(
      "Should read a Profile's shares in the same number of statements when it visits more")
  void shouldReadProfilesSharesInTheSameNumberOfStatementsWhenItVisitsMore() throws Exception {
    var orphan = managedProfile(ProfileFixture.defaultProfileBuilder());
    requestShare(manager, orphan, host);
    requestShare(manager, orphan, identity());
    var query =
        """
        query { profileShares(profileId: "%s", statuses: [PENDING]) {
          edges { node { id profile { name personalProfile } requestedByDisplayName
            household { name } } } } }
        """
            .formatted(orphan.getId());
    query(manager, query, "profileShares");
    var forTwoShareRequests =
        statementCount.statementsWhile(() -> query(manager, query, "profileShares"));

    requestShare(manager, orphan, identity());
    requestShare(manager, orphan, identity());

    assertThat(edges(query(manager, query, "profileShares")))
        .hasSize(4)
        .allSatisfy(share -> assertThat(share.path("household").path("name").isString()).isTrue());
    assertThat(statementCount.statementsWhile(() -> query(manager, query, "profileShares")))
        .isEqualTo(forTwoShareRequests);
  }

  private JsonNode householdShares(
      AuthTestSupport.TestIdentity reader, AuthTestSupport.TestIdentity of, String statuses)
      throws Exception {
    return query(
        reader,
        "query { householdShares(householdId: \"%s\", statuses: %s) { %s } }"
            .formatted(of.household().getId(), statuses, PARTIES),
        "householdShares");
  }

  private JsonNode profileShares(AuthTestSupport.TestIdentity reader, Profile of, String statuses)
      throws Exception {
    return query(
        reader,
        "query { profileShares(profileId: \"%s\", statuses: %s) { %s } }"
            .formatted(of.getId(), statuses, PARTIES),
        "profileShares");
  }

  private JsonNode query(AuthTestSupport.TestIdentity reader, String query, String field)
      throws Exception {
    var response =
        graphql(authTestSupport.accountBearer(reader), query)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return objectMapper.readTree(response).path("data").path(field);
  }

  private static List<JsonNode> edges(JsonNode connection) {
    var nodes = new ArrayList<JsonNode>();
    connection.path("edges").forEach(edge -> nodes.add(edge.path("node")));
    return nodes;
  }

  // Each share's visiting Profile mark as the response reads it: true, false or null.
  private static Map<String, String> visitingProfileById(JsonNode connection) {
    var visitingProfiles = new HashMap<String, String>();
    edges(connection)
        .forEach(node ->
            visitingProfiles.put(
                node.path("id").asString(), node.path("visitingProfile").toString()));
    return visitingProfiles;
  }

  // A missing or null answer fails, so a false is the server's own.
  private static boolean requestedByReader(JsonNode share) {
    var made = share.path("requestedByReader");
    assertThat(made.isBoolean()).as("requestedByReader of %s", share).isTrue();
    return made.asBoolean();
  }

  private String bearerOf(Outsider outsider) {
    return switch (outsider) {
      case MEMBER_OF_THE_TARGET_HOUSEHOLD ->
          authTestSupport.accountBearer(authTestSupport.createHouseholdMemberIdentity(host));
      case REQUESTER_ON_A_DEVICE_BOUND_SESSION -> authTestSupport.deviceBoundProfileBearer(manager);
      case TARGET_ADMIN_ON_A_DEVICE_BOUND_SESSION -> authTestSupport.deviceBoundProfileBearer(host);
      case DISABLED_REQUESTER -> disabledBearer(manager);
      case DISABLED_TARGET_ADMIN -> disabledBearer(host);
    };
  }

  private String disabledBearer(AuthTestSupport.TestIdentity identity) {
    cast.enable(identity, false);
    return authTestSupport.accountBearer(identity);
  }

  private String activeShareId(Profile profile, AuthTestSupport.TestIdentity into) {
    return shareRepository
        .findByProfileIdAndHouseholdIdAndStatus(
            profile.getId(), into.household().getId(), ProfileShareStatus.ACTIVE)
        .orElseThrow()
        .getId()
        .toString();
  }

  private static JsonNode onlyShare(JsonNode connection) {
    var nodes = edges(connection);
    assertThat(nodes).hasSize(1);
    return nodes.getFirst();
  }

  private static JsonNode shareWithId(JsonNode connection, String shareId) {
    return edges(connection).stream()
        .filter(node -> node.path("id").asString().equals(shareId))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no share " + shareId + " in " + connection));
  }

  private String requestShare(
      AuthTestSupport.TestIdentity requester, Profile profile, AuthTestSupport.TestIdentity target)
      throws Exception {
    var response =
        graphql(
                authTestSupport.accountBearer(requester),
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
    return objectMapper
        .readTree(response)
        .path("data")
        .path("requestProfileShare")
        .path("share")
        .path("id")
        .asString();
  }

  private void accept(AuthTestSupport.TestIdentity decider, String shareId) throws Exception {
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

  private void decline(AuthTestSupport.TestIdentity decider, String shareId) throws Exception {
    graphql(
            authTestSupport.accountBearer(decider),
            """
            mutation { declineProfileShare(input: {shareId: "%s"}) {
              share { status } userErrors { __typename } } }
            """
                .formatted(shareId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(jsonPath("$.data.declineProfileShare.share.status").value("DECLINED"));
  }

  /** A Profile that only the manager manages, available in the manager's Household. */
  private Profile managedProfile(Profile.ProfileBuilder<?, ?> builder) {
    return transactionTemplate.execute(_ -> {
      var profile =
          profileRepository.saveAndFlush(builder.householdId(manager.household().getId()).build());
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

  private AuthTestSupport.TestIdentity identity() {
    var identity = authTestSupport.createIdentity();
    identities.add(identity);
    return identity;
  }

  /** A member of the Household whose Personal Profile is a Kid, supervised by its admin. */
  private AuthTestSupport.TestIdentity supervisedMemberOf(AuthTestSupport.TestIdentity admin) {
    var member = authTestSupport.createHouseholdMemberIdentity(admin);
    identities.add(member);
    transactionTemplate.executeWithoutResult(_ -> {
      profileManagerRepository.saveAndFlush(
          ProfileManager.builder()
              .accountId(admin.account().getId())
              .profileId(member.profile().getId())
              .build());
      var profile = profileRepository.findById(member.profile().getId()).orElseThrow();
      profile.setKind(ProfileKind.KID);
      profileRepository.saveAndFlush(profile);
    });
    return member;
  }

  /**
   * The manager's share request for the Profile to the host, taken to the status by the share's own
   * writes.
   */
  private String shareAt(ProfileShareStatus status, Profile profile) throws Exception {
    var shareId = requestShare(manager, profile, host);
    var id = UUID.fromString(shareId);
    var now = Instant.now();
    Runnable move =
        switch (status) {
          case PENDING -> () -> {};
          case ACTIVE -> () -> shareLifecycle.tryAcceptPending(id, host.account().getId(), now);
          case DECLINED -> () -> shareLifecycle.tryDeclinePending(id, host.account().getId(), now);
          case CANCELED -> () -> shareLifecycle.tryCancelPending(id, now);
          case EXPIRED -> () -> lapse(id, now);
          case INVALIDATED ->
              () ->
                  shareLifecycle.tryInvalidatePending(
                      id, ProfileShareLifecycle.REQUESTER_NO_LONGER_AUTHORIZED, now);
          case ENDED ->
              () -> {
                shareLifecycle.tryAcceptPending(id, host.account().getId(), now);
                shareLifecycle.tryEndActive(
                    id, new ShareAction.EndedBySide(host.account().getId()), now);
              };
        };
    transactionTemplate.executeWithoutResult(_ -> move.run());
    return shareId;
  }

  // A share request past its expiry reads as EXPIRED before the sweep stores it.
  private void lapse(UUID shareId, Instant now) {
    var lapsed = shareRepository.findById(shareId).orElseThrow();
    lapsed.setExpiresAt(now.minusSeconds(1));
    shareRepository.saveAndFlush(lapsed);
  }

  // The change the share's last write announced, as a subscriber would be handed it.
  private ProfileShareChangedEvent changeOf(UUID shareId) {
    var share = shareRepository.findById(shareId).orElseThrow();
    return new ProfileShareChangedEvent(ChangedShare.of(share), share.getStatus().isLive());
  }

  private AuthTestSupport.TestIdentity adminIdentity() {
    var identity = authTestSupport.createAdminIdentity();
    identities.add(identity);
    return identity;
  }

  private ResultActions graphql(String bearer, String query) throws Exception {
    return mockMvc.perform(
        post("/graphql")
            .contentType(MediaType.APPLICATION_JSON)
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer)
            .content(objectMapper.writeValueAsString(Map.of("query", query))));
  }
}
