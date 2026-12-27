package com.streamarr.server.services.authorization.cedar;

import static org.assertj.core.api.Assertions.assertThat;

import com.cedarpolicy.BasicAuthorizationEngine;
import com.fasterxml.jackson.databind.JsonNode;
import com.streamarr.server.domain.auth.ProfileKind;
import com.streamarr.server.fakes.FakeProfileRepository;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.services.authorization.Decision;
import com.streamarr.server.services.authorization.Intent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/**
 * The Java action enum, the Cedar schema, the intent planner, and the contributors must describe
 * the same world; a drift in any one of them is a request that fails validation in production.
 */
@Tag("UnitTest")
@DisplayName("Authorization Parity Tests")
class AuthorizationParityTest {

  private static final CedarPolicyBundle BUNDLE =
      new CedarPolicyBundle(
          new BasicAuthorizationEngine(), new PathMatchingResourcePatternResolver());

  @Test
  @DisplayName(
      "Should declare every Java action with its resource type when schema parity is checked")
  void shouldDeclareEveryJavaActionWhenSchemaParityIsChecked() throws Exception {
    var actions = schemaActions();

    for (var action : Action.values()) {
      var declared = actions.get(action.cedarName());
      assertThat(declared).as("schema action for %s", action).isNotNull();
      assertThat(declared.path("appliesTo").path("resourceTypes"))
          .as("resource types of %s", action)
          .extracting(JsonNode::asText)
          .containsExactly(schemaTypeOf(action.resourceKind()));
      assertThat(declared.path("appliesTo").path("principalTypes"))
          .extracting(JsonNode::asText)
          .containsExactly("Account");
    }
  }

  private static String schemaTypeOf(Action.ResourceKind kind) {
    return switch (kind) {
      case SERVER -> "Server";
      case HOUSEHOLD -> "Household";
      case ACCOUNT -> "Account";
      case PROFILE -> "Profile";
      case SHARE -> "Share";
      case MANAGER_INVITATION -> "ManagerInvitation";
      case GRANT -> "Grant";
      case REGISTRATION -> "Registration";
    };
  }

  @Test
  @DisplayName("Should cover every concrete schema action when intent planning parity is checked")
  void shouldCoverEveryConcreteSchemaActionWhenIntentPlanningParityIsChecked() throws Exception {
    assertThat(plannedActions())
        .containsOnlyElementsOf(concreteSchemaActions())
        .containsAll(concreteSchemaActions());
  }

  @Test
  @DisplayName("Should preserve intentional edit fan-in when intent planning parity is checked")
  void shouldPreserveIntentionalEditFanInWhenIntentPlanningParityIsChecked() {
    var planned = plannedActions();

    assertThat(planned).filteredOn("editProfile"::equals).hasSize(6);
    assertThat(planned).filteredOn(action -> !"editProfile".equals(action)).doesNotHaveDuplicates();
  }

  @Test
  @DisplayName("Should match Java actions when concrete schema action parity is checked")
  void shouldMatchJavaActionsWhenConcreteSchemaActionParityIsChecked() throws Exception {
    assertThat(Action.values())
        .extracting(Action::cedarName)
        .containsExactlyInAnyOrderElementsOf(concreteSchemaActions());
  }

  private static List<String> concreteSchemaActions() throws Exception {
    var concrete = new ArrayList<String>();
    schemaActions()
        .properties()
        .forEach(entry -> {
          // Action groups carry an empty appliesTo; only leaf actions name a resource.
          if (!entry.getValue().path("appliesTo").path("resourceTypes").isEmpty()) {
            concrete.add(entry.getKey());
          }
        });
    return List.copyOf(concrete);
  }

  private static List<String> plannedActions() {
    var identity = AuthenticatedIdentityFixture.profileScopedBuilder().build();
    var planner = new IntentPlanner(new ProfilePolicyPlanner(new FakeProfileRepository()));
    var planned = new ArrayList<String>();
    allIntents().stream()
        .map(intent -> planner.plan(identity, intent).check().action().cedarName())
        .forEach(planned::add);
    planned.addAll(policyChangeActions());
    return List.copyOf(planned);
  }

  /**
   * Every transition classification, planned through the real classifier over one fake so the
   * classification-to-action map stays covered here.
   */
  private static List<String> policyChangeActions() {
    var profiles = new FakeProfileRepository();
    var planner = new IntentPlanner(new ProfilePolicyPlanner(profiles));
    var kid = profiles.save(ProfileFixture.kidProfileBuilder().build());
    var ceilingedKid =
        profiles.save(ProfileFixture.kidProfileBuilder().maximumAllowedRatingAge(12).build());
    var unrestrictedAdult = profiles.save(ProfileFixture.defaultProfileBuilder().build());
    var sovereign = profiles.save(ProfileFixture.defaultProfileBuilder().build());
    profiles.linkTo(sovereign.getId(), UUID.randomUUID());

    return List.of(
        // KID gaining a ceiling: still restricted, same kind — an ordinary edit.
        actionName(
            planner.plan(new Intent.SetProfileContentCeiling(kid.getId(), 12)),
            Action.EDIT_PROFILE),
        // Ceilinged KID losing only the ceiling: still a KID — an ordinary edit.
        actionName(
            planner.plan(new Intent.RemoveProfileContentCeiling(ceilingedKid.getId())),
            Action.EDIT_PROFILE),
        // An UNLINKED unrestricted Adult gaining a ceiling: its managers may restrict it.
        actionName(
            planner.plan(new Intent.SetProfileContentCeiling(unrestrictedAdult.getId(), 12)),
            Action.EDIT_PROFILE),
        // Clearing a ceiling that is not set: unrestricted stays unrestricted.
        actionName(
            planner.plan(new Intent.RemoveProfileContentCeiling(unrestrictedAdult.getId())),
            Action.EDIT_PROFILE),
        // Ceilinged KID becoming a ceilinged ADULT: a kind change, still restricted.
        actionName(
            planner.plan(new Intent.ChangeProfileKind(ceilingedKid.getId(), ProfileKind.ADULT)),
            Action.CHANGE_PROFILE_KIND),
        // KID becoming an unrestricted ADULT: the final restriction lifts.
        actionName(
            planner.plan(new Intent.ChangeProfileKind(kid.getId(), ProfileKind.ADULT)),
            Action.LIFT_FINAL_RESTRICTION),
        // A linked unrestricted Adult gaining a ceiling: restricting a sovereign Adult.
        actionName(
            planner.plan(new Intent.SetProfileContentCeiling(sovereign.getId(), 12)),
            Action.RESTRICT_SOVEREIGN_ADULT));
  }

  private static String actionName(IntentPlan<?> plan, Action expected) {
    assertThat(plan.check().action()).isEqualTo(expected);
    return plan.check().action().cedarName();
  }

  @Test
  @DisplayName(
      "Should keep every Server-resource action in its administration group when action parity is checked")
  void shouldKeepEveryServerResourceActionGroupedWhenActionParityIsChecked() throws Exception {
    var actions = schemaActions();

    for (var action : Action.values()) {
      if (action.resourceKind() != Action.ResourceKind.SERVER) {
        continue;
      }

      var group = administrationGroup(action);
      assertThat(actions.get(action.cedarName()).path("memberOf"))
          .as("group of %s", action)
          .extracting(member -> member.path("id").asText())
          .containsExactly(group);
    }
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {"householdAdministration", "invitationAdministration", "libraryAdministration"})
  @DisplayName(
      "Should keep every administration group under server administration when schema parity is checked")
  void shouldKeepEveryAdministrationGroupUnderServerAdministrationWhenSchemaParityIsChecked(
      String group) throws Exception {
    assertThat(schemaActions().get(group).path("memberOf"))
        .as("parent of %s", group)
        .extracting(member -> member.path("id").asText())
        .containsExactly("serverAdministration");
  }

  private static String administrationGroup(Action action) {
    return switch (action) {
      case CREATE_HOUSEHOLD, VIEW_HOUSEHOLDS -> "householdAdministration";
      case VIEW_PROFILE_SHARE_CHANGES, VIEW_SHARE_CODE_HOUSEHOLD -> "shareAdministration";
      case ISSUE_ACCOUNT_INVITATION, CANCEL_ACCOUNT_INVITATION, VIEW_ACCOUNT_INVITATIONS ->
          "invitationAdministration";
      case ADD_LIBRARY,
          REMOVE_LIBRARY,
          SCAN_LIBRARY,
          REFRESH_LIBRARY,
          STOP_LIBRARY_SCAN,
          STOP_LIBRARY_REFRESH,
          VIEW_LIBRARY_ADMINISTRATION ->
          "libraryAdministration";
      case BLOCK_ESN_SERVER_WIDE, UNBLOCK_ESN_SERVER_WIDE, VIEW_SERVER_DEVICE_ADMINISTRATION ->
          "deviceAdministration";
      case VIEW_SECURITY_AUDIT,
          VIEW_ENCODER_PRESET,
          CHANGE_ENCODER_PRESET,
          VIEW_IDLE_SEGMENT_RETENTION,
          CHANGE_IDLE_SEGMENT_RETENTION,
          VIEW_ACTIVE_STREAMS,
          VIEW_NOTIFICATION_RETENTION,
          CHANGE_NOTIFICATION_RETENTION,
          VIEW_SHARE_CODE_LIFETIME,
          CHANGE_SHARE_CODE_LIFETIME,
          VIEW_INVITATION_LIFETIME,
          CHANGE_INVITATION_LIFETIME,
          VIEW_SHARE_CODE_LIMIT,
          CHANGE_SHARE_CODE_LIMIT ->
          "serverAdministration";
      case VIEW_PROFILE_PICKER,
          SELECT_PROFILE,
          PLAYBACK,
          SET_LANGUAGE_PREFERENCES,
          VIEW_PROFILE_ACTIVITY,
          VIEW_HOUSEHOLD_ADMINISTRATION,
          VIEW_ACCOUNT_ADMINISTRATION,
          VIEW_PROFILE_ADMINISTRATION,
          VIEW_MANAGED_PROFILES,
          VIEW_MANAGER_INVITATIONS,
          VIEW_PROFILE_MANAGERS,
          VIEW_RECEIVED_MANAGER_INVITATIONS,
          VIEW_RECEIVED_MANAGER_INVITATION,
          VIEW_PROFILE_SHARES,
          VIEW_HOUSEHOLD_SHARE_HISTORY,
          GRANT_SERVER_ADMIN,
          REVOKE_SERVER_ADMIN,
          RENAME_HOUSEHOLD,
          RENAME_ACCOUNT,
          GRANT_HOUSEHOLD_ADMIN,
          REVOKE_HOUSEHOLD_ADMIN,
          DISABLE_ACCOUNT,
          ENABLE_ACCOUNT,
          CREATE_PROFILE,
          CREATE_PROFILE_WITH_LOCAL_MANAGER,
          EDIT_PROFILE,
          CHANGE_PROFILE_KIND,
          LIFT_FINAL_RESTRICTION,
          RESTRICT_SOVEREIGN_ADULT,
          MANAGE_PROFILE_PIN,
          ADMINISTRATIVELY_RESET_PROFILE_PIN,
          SET_PROFILE_LANGUAGE_PREFERENCES,
          DELETE_PROFILE,
          ISSUE_PASSWORD_RESET,
          REQUEST_PROFILE_SHARE,
          ACCEPT_PROFILE_SHARE,
          DECLINE_PROFILE_SHARE,
          CANCEL_PROFILE_SHARE,
          END_PROFILE_SHARE,
          ADMINISTRATIVELY_END_PROFILE_SHARE,
          ISSUE_SHARE_CODE,
          VIEW_SHARE_CODES,
          WITHDRAW_SHARE_CODE,
          INVITE_PROFILE_MANAGER,
          CANCEL_MANAGER_INVITATION,
          ACCEPT_MANAGER_INVITATION,
          DECLINE_MANAGER_INVITATION,
          RELINQUISH_PROFILE_MANAGEMENT,
          REMOVE_PROFILE_MANAGER,
          ADMINISTRATIVELY_GRANT_PROFILE_MANAGER,
          ADMINISTRATIVELY_REMOVE_PROFILE_MANAGER,
          LINK_DEVICE,
          REVOKE_DEVICE_REGISTRATION,
          BLOCK_ESN,
          UNBLOCK_ESN,
          VIEW_DEVICE_ADMINISTRATION,
          TRANSFER_ACCOUNT,
          ADMINISTRATIVELY_DELETE_ACCOUNT,
          DELETE_MY_ACCOUNT,
          TRANSFER_PROFILE,
          ADMINISTRATIVELY_DELETE_PROFILE,
          DELETE_HOUSEHOLD,
          VIEW_NOTIFICATIONS,
          MARK_NOTIFICATIONS_READ ->
          throw new AssertionError("not a Server-resource action: " + action);
    };
  }

  @Test
  @DisplayName("Should require every declared fact when action coverage is checked")
  void shouldRequireEveryDeclaredFactWhenActionCoverageIsChecked() {
    var required = new ArrayList<FactRequirement>();
    for (var action : Action.values()) {
      required.addAll(action.facts());
    }

    assertThat(required).containsOnlyElementsOf(List.of(FactRequirement.values()));
    assertThat(FactRequirement.values()).allMatch(required::contains);
  }

  @Test
  @DisplayName("Should decide every action without parsing again when the server has started")
  void shouldDecideEveryActionWithoutParsingAgainWhenServerHasStarted() throws Exception {
    var decider = parsedOnceDecider(new FakeProfileRepository());
    var identity = AuthenticatedIdentityFixture.profileScopedBuilder().build();

    // Caching the policies for a decision parses them again, and fails here for want of room.
    try (var _ = new FullPolicyCache()) {
      assertThat(allIntents())
          .allSatisfy(intent ->
              assertThat(decider.decide(identity, intent)).isNotInstanceOf(Decision.Failed.class));
    }
  }

  @Test
  @DisplayName(
      "Should decide every Profile policy change without parsing again when the server has started")
  void shouldDecideEveryProfilePolicyChangeWithoutParsingAgainWhenServerHasStarted()
      throws Exception {
    var profiles = new FakeProfileRepository();
    var kid = profiles.save(ProfileFixture.kidProfileBuilder().build()).getId();
    var ceilingedKid =
        profiles
            .save(ProfileFixture.kidProfileBuilder().maximumAllowedRatingAge(12).build())
            .getId();
    var sovereign = profiles.save(ProfileFixture.defaultProfileBuilder().build()).getId();
    profiles.linkTo(sovereign, UUID.randomUUID());
    var decider = parsedOnceDecider(profiles);
    var identity = AuthenticatedIdentityFixture.profileScopedBuilder().build();
    var changes =
        Map.<Action, Intent.ProfilePolicyChange>of(
            Action.EDIT_PROFILE, new Intent.SetProfileContentCeiling(kid, 12),
            Action.CHANGE_PROFILE_KIND,
                new Intent.ChangeProfileKind(ceilingedKid, ProfileKind.ADULT),
            Action.LIFT_FINAL_RESTRICTION, new Intent.ChangeProfileKind(kid, ProfileKind.ADULT),
            Action.RESTRICT_SOVEREIGN_ADULT, new Intent.SetProfileContentCeiling(sovereign, 12));

    try (var _ = new FullPolicyCache()) {
      assertThat(changes)
          .allSatisfy((_, change) ->
              assertThat(decider.decide(identity, change)).isNotInstanceOf(Decision.Failed.class));
    }
  }

  private static CedarAuthorizationDecider parsedOnceDecider(FakeProfileRepository profiles) {
    return new CedarAuthorizationDecider(
        new ParsedOnceEngine(),
        BUNDLE,
        new SliceAssembler(ContributorStubs.allWith()),
        new IntentPlanner(new ProfilePolicyPlanner(profiles)),
        ContributorStubs.systemClockFreshness(),
        new SimpleMeterRegistry());
  }

  private static JsonNode schemaActions() throws Exception {
    return BUNDLE.schema().toJsonFormat().path("Streamarr").path("actions");
  }

  private static List<Intent.UnitIntent> allIntents() {
    var libraryId = UUID.randomUUID();
    var id = UUID.randomUUID();
    return List.of(
        new Intent.AddLibrary(),
        new Intent.RemoveLibrary(libraryId),
        new Intent.ScanLibrary(libraryId),
        new Intent.RefreshLibrary(libraryId),
        new Intent.StopLibraryScan(libraryId),
        new Intent.StopLibraryRefresh(libraryId),
        new Intent.ViewLibraryAdministration(),
        new Intent.ViewProfilePicker(),
        new Intent.SelectProfile(id, false),
        new Intent.Playback(),
        new Intent.SetLanguagePreferences(id),
        new Intent.ViewProfileActivity(id),
        new Intent.ViewHouseholdAdministration(id),
        new Intent.ViewAccountAdministration(id),
        new Intent.ViewProfileAdministration(id),
        new Intent.ViewManagedProfiles(),
        new Intent.ViewManagerInvitations(id),
        new Intent.ViewProfileManagers(id),
        new Intent.ViewReceivedManagerInvitations(),
        new Intent.ViewReceivedManagerInvitation(id),
        new Intent.ViewProfileShares(id),
        new Intent.ViewHouseholdShareHistory(id),
        new Intent.ViewProfileShareChanges(),
        new Intent.GrantServerAdmin(id),
        new Intent.RevokeServerAdmin(id),
        new Intent.CreateHousehold(),
        new Intent.RenameHousehold(id),
        new Intent.RenameAccount(id),
        new Intent.GrantHouseholdAdmin(id),
        new Intent.RevokeHouseholdAdmin(id),
        new Intent.DisableAccount(id),
        new Intent.EnableAccount(id),
        new Intent.ViewHouseholds(),
        new Intent.CreateProfile(id),
        new Intent.CreateProfileWithLocalManager(id),
        new Intent.RenameProfile(id),
        new Intent.SetProfilePicture(id),
        new Intent.ManageProfilePin(id),
        new Intent.AdministrativelyResetProfilePin(id),
        new Intent.SetProfileLanguagePreferences(id),
        new Intent.DeleteProfile(id),
        new Intent.IssueAccountInvitation(),
        new Intent.CancelAccountInvitation(),
        new Intent.ViewAccountInvitations(),
        new Intent.IssuePasswordReset(id),
        new Intent.RequestProfileShare(id),
        new Intent.AcceptProfileShare(id),
        new Intent.DeclineProfileShare(id),
        new Intent.CancelProfileShare(id),
        new Intent.EndProfileShare(id),
        new Intent.AdministrativelyEndProfileShare(id),
        new Intent.IssueShareCode(id),
        new Intent.ViewShareCodes(id),
        new Intent.WithdrawShareCode(id),
        new Intent.ViewShareCodeHousehold(),
        new Intent.InviteProfileManager(id),
        new Intent.CancelManagerInvitation(id),
        new Intent.AcceptManagerInvitation(id),
        new Intent.DeclineManagerInvitation(id),
        new Intent.RelinquishProfileManagement(id),
        new Intent.RemoveProfileManager(id),
        new Intent.AdministrativelyGrantProfileManager(id),
        new Intent.AdministrativelyRemoveProfileManager(id),
        new Intent.LinkDevice(id),
        new Intent.RevokeDeviceRegistration(id),
        new Intent.BlockEsn(id),
        new Intent.BlockEsnServerWide(),
        new Intent.UnblockEsn(id),
        new Intent.UnblockEsnServerWide(),
        new Intent.ViewDeviceAdministration(id),
        new Intent.ViewServerDeviceAdministration(),
        new Intent.TransferAccount(id),
        new Intent.AdministrativelyDeleteAccount(id),
        new Intent.DeleteMyAccount(),
        new Intent.TransferProfile(id),
        new Intent.AdministrativelyDeleteProfile(id),
        new Intent.DeleteHousehold(id),
        new Intent.ViewSecurityAudit(),
        new Intent.ViewEncoderPreset(),
        new Intent.ChangeEncoderPreset(),
        new Intent.ViewIdleSegmentRetention(),
        new Intent.ChangeIdleSegmentRetention(),
        new Intent.ViewActiveStreams(),
        new Intent.ViewNotifications(),
        new Intent.MarkNotificationsRead(),
        new Intent.ViewNotificationRetention(),
        new Intent.ChangeNotificationRetention(),
        new Intent.ViewShareCodeLifetime(),
        new Intent.ChangeShareCodeLifetime(),
        new Intent.ViewInvitationLifetime(),
        new Intent.ChangeInvitationLifetime(),
        new Intent.ViewShareCodeLimit(),
        new Intent.ChangeShareCodeLimit());
  }
}
