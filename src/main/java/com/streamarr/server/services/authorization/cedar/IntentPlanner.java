package com.streamarr.server.services.authorization.cedar;

import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationUnit;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.authorization.ProfilePolicyTransition;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Compiles a domain intent into the Cedar check and the allowed value. The switch is exhaustive
 * over the sealed {@link Intent}, so a new intent without a plan fails to compile.
 */
@Component
@RequiredArgsConstructor
final class IntentPlanner {

  @NonNull private final ProfilePolicyPlanner profilePolicyPlanner;

  // java:S6878: a record pattern's synthetic branch can never be missed and would break the 100%
  // JaCoCo branch gate. java:S1479: this switch is the one intent-to-action contract, and splitting
  // it would forfeit the sealed exhaustiveness check.
  @SuppressWarnings({"java:S6878", "java:S1479"})
  IntentPlan<AuthorizationUnit> plan(
      @NonNull AuthenticatedIdentity identity, @NonNull Intent.UnitIntent intent) {
    return switch (intent) {
      case Intent.AddLibrary _ -> unitPlan(AuthorizationCheck.onServer(Action.ADD_LIBRARY));
      case Intent.RemoveLibrary _ -> unitPlan(AuthorizationCheck.onServer(Action.REMOVE_LIBRARY));
      case Intent.ScanLibrary _ -> unitPlan(AuthorizationCheck.onServer(Action.SCAN_LIBRARY));
      case Intent.RefreshLibrary _ -> unitPlan(AuthorizationCheck.onServer(Action.REFRESH_LIBRARY));
      case Intent.StopLibraryScan _ ->
          unitPlan(AuthorizationCheck.onServer(Action.STOP_LIBRARY_SCAN));
      case Intent.StopLibraryRefresh _ ->
          unitPlan(AuthorizationCheck.onServer(Action.STOP_LIBRARY_REFRESH));
      case Intent.ViewLibraryAdministration _ ->
          unitPlan(AuthorizationCheck.onServer(Action.VIEW_LIBRARY_ADMINISTRATION));
      case Intent.ViewProfilePicker _ ->
          unitPlan(
              AuthorizationCheck.onHousehold(
                  Action.VIEW_PROFILE_PICKER, identity.contextHouseholdId()));
      case Intent.SelectProfile select ->
          unitPlan(AuthorizationCheck.selectProfile(select.profileId(), select.pinVerified()));
      case Intent.Playback _ ->
          unitPlan(
              AuthorizationCheck.onProfile(
                  Action.PLAYBACK, identity.playbackAuthority().profileId()));
      case Intent.SetLanguagePreferences(var profileId) ->
          unitPlan(AuthorizationCheck.onProfile(Action.SET_LANGUAGE_PREFERENCES, profileId));
      case Intent.ViewProfileActivity(var profileId) ->
          unitPlan(AuthorizationCheck.onProfile(Action.VIEW_PROFILE_ACTIVITY, profileId));
      case Intent.ViewHouseholdAdministration(var householdId) ->
          unitPlan(
              AuthorizationCheck.onHousehold(Action.VIEW_HOUSEHOLD_ADMINISTRATION, householdId));
      case Intent.ViewHouseholds _ -> unitPlan(AuthorizationCheck.onServer(Action.VIEW_HOUSEHOLDS));
      case Intent.ViewAccountAdministration(var accountId) ->
          unitPlan(AuthorizationCheck.onAccount(Action.VIEW_ACCOUNT_ADMINISTRATION, accountId));
      case Intent.ViewProfileAdministration(var profileId) ->
          unitPlan(AuthorizationCheck.onProfile(Action.VIEW_PROFILE_ADMINISTRATION, profileId));
      case Intent.ViewManagedProfiles _ ->
          unitPlan(
              AuthorizationCheck.onAccount(Action.VIEW_MANAGED_PROFILES, identity.accountId()));
      case Intent.ViewManagerInvitations(var profileId) ->
          unitPlan(AuthorizationCheck.onProfile(Action.VIEW_MANAGER_INVITATIONS, profileId));
      case Intent.ViewProfileManagers(var profileId) ->
          unitPlan(AuthorizationCheck.onProfile(Action.VIEW_PROFILE_MANAGERS, profileId));
      case Intent.ViewReceivedManagerInvitations _ ->
          unitPlan(
              AuthorizationCheck.onAccount(
                  Action.VIEW_RECEIVED_MANAGER_INVITATIONS, identity.accountId()));
      case Intent.ViewReceivedManagerInvitation(var invitationId) ->
          unitPlan(
              AuthorizationCheck.onManagerInvitation(
                  Action.VIEW_RECEIVED_MANAGER_INVITATION, invitationId));
      case Intent.ViewProfileShares(var profileId) ->
          unitPlan(AuthorizationCheck.onProfile(Action.VIEW_PROFILE_SHARES, profileId));
      case Intent.ViewHouseholdShareHistory(var householdId) ->
          unitPlan(
              AuthorizationCheck.onHousehold(Action.VIEW_HOUSEHOLD_SHARE_HISTORY, householdId));
      case Intent.ViewProfileShareChanges _ ->
          unitPlan(AuthorizationCheck.onServer(Action.VIEW_PROFILE_SHARE_CHANGES));
      case Intent.GrantServerAdmin(var accountId) ->
          unitPlan(AuthorizationCheck.onAccount(Action.GRANT_SERVER_ADMIN, accountId));
      case Intent.RevokeServerAdmin(var accountId) ->
          unitPlan(AuthorizationCheck.onAccount(Action.REVOKE_SERVER_ADMIN, accountId));
      case Intent.CreateHousehold _ ->
          unitPlan(AuthorizationCheck.onServer(Action.CREATE_HOUSEHOLD));
      case Intent.RenameHousehold(var householdId) ->
          unitPlan(AuthorizationCheck.onHousehold(Action.RENAME_HOUSEHOLD, householdId));
      case Intent.RenameAccount(var accountId) ->
          unitPlan(AuthorizationCheck.onAccount(Action.RENAME_ACCOUNT, accountId));
      case Intent.GrantHouseholdAdmin(var accountId) ->
          unitPlan(AuthorizationCheck.onAccount(Action.GRANT_HOUSEHOLD_ADMIN, accountId));
      case Intent.RevokeHouseholdAdmin(var accountId) ->
          unitPlan(AuthorizationCheck.onAccount(Action.REVOKE_HOUSEHOLD_ADMIN, accountId));
      case Intent.DisableAccount(var accountId) ->
          unitPlan(AuthorizationCheck.onAccount(Action.DISABLE_ACCOUNT, accountId));
      case Intent.EnableAccount(var accountId) ->
          unitPlan(AuthorizationCheck.onAccount(Action.ENABLE_ACCOUNT, accountId));
      case Intent.CreateProfile(var householdId) ->
          unitPlan(AuthorizationCheck.onHousehold(Action.CREATE_PROFILE, householdId));
      case Intent.CreateProfileWithLocalManager(var householdId) ->
          unitPlan(
              AuthorizationCheck.onHousehold(
                  Action.CREATE_PROFILE_WITH_LOCAL_MANAGER, householdId));
      case Intent.RenameProfile(var profileId) ->
          unitPlan(AuthorizationCheck.onProfile(Action.EDIT_PROFILE, profileId));
      case Intent.SetProfilePicture(var profileId) ->
          unitPlan(AuthorizationCheck.onProfile(Action.EDIT_PROFILE, profileId));
      case Intent.ManageProfilePin(var profileId) ->
          unitPlan(AuthorizationCheck.onProfile(Action.MANAGE_PROFILE_PIN, profileId));
      case Intent.AdministrativelyResetProfilePin(var profileId) ->
          unitPlan(
              AuthorizationCheck.onProfile(Action.ADMINISTRATIVELY_RESET_PROFILE_PIN, profileId));
      case Intent.SetProfileLanguagePreferences(var profileId) ->
          unitPlan(
              AuthorizationCheck.onProfile(Action.SET_PROFILE_LANGUAGE_PREFERENCES, profileId));
      case Intent.DeleteProfile(var profileId) ->
          unitPlan(AuthorizationCheck.onProfile(Action.DELETE_PROFILE, profileId));
      case Intent.IssueAccountInvitation _ ->
          unitPlan(AuthorizationCheck.onServer(Action.ISSUE_ACCOUNT_INVITATION));
      case Intent.CancelAccountInvitation _ ->
          unitPlan(AuthorizationCheck.onServer(Action.CANCEL_ACCOUNT_INVITATION));
      case Intent.ViewAccountInvitations _ ->
          unitPlan(AuthorizationCheck.onServer(Action.VIEW_ACCOUNT_INVITATIONS));
      case Intent.IssuePasswordReset(var accountId) ->
          unitPlan(AuthorizationCheck.onAccount(Action.ISSUE_PASSWORD_RESET, accountId));
      case Intent.RequestProfileShare(var profileId) ->
          unitPlan(AuthorizationCheck.onProfile(Action.REQUEST_PROFILE_SHARE, profileId));
      case Intent.AcceptProfileShare(var shareId) ->
          unitPlan(AuthorizationCheck.onShare(Action.ACCEPT_PROFILE_SHARE, shareId));
      case Intent.DeclineProfileShare(var shareId) ->
          unitPlan(AuthorizationCheck.onShare(Action.DECLINE_PROFILE_SHARE, shareId));
      case Intent.CancelProfileShare(var shareId) ->
          unitPlan(AuthorizationCheck.onShare(Action.CANCEL_PROFILE_SHARE, shareId));
      case Intent.EndProfileShare(var shareId) ->
          unitPlan(AuthorizationCheck.onShare(Action.END_PROFILE_SHARE, shareId));
      case Intent.AdministrativelyEndProfileShare(var shareId) ->
          unitPlan(AuthorizationCheck.onShare(Action.ADMINISTRATIVELY_END_PROFILE_SHARE, shareId));
      case Intent.IssueShareCode(var householdId) ->
          unitPlan(AuthorizationCheck.onHousehold(Action.ISSUE_SHARE_CODE, householdId));
      case Intent.ViewShareCodes(var householdId) ->
          unitPlan(AuthorizationCheck.onHousehold(Action.VIEW_SHARE_CODES, householdId));
      case Intent.WithdrawShareCode(var householdId) ->
          unitPlan(AuthorizationCheck.onHousehold(Action.WITHDRAW_SHARE_CODE, householdId));
      case Intent.ViewShareCodeHousehold _ ->
          unitPlan(AuthorizationCheck.onServer(Action.VIEW_SHARE_CODE_HOUSEHOLD));
      case Intent.InviteProfileManager(var profileId) ->
          unitPlan(AuthorizationCheck.onProfile(Action.INVITE_PROFILE_MANAGER, profileId));
      case Intent.CancelManagerInvitation(var invitationId) ->
          unitPlan(
              AuthorizationCheck.onManagerInvitation(
                  Action.CANCEL_MANAGER_INVITATION, invitationId));
      case Intent.AcceptManagerInvitation(var invitationId) ->
          unitPlan(
              AuthorizationCheck.onManagerInvitation(
                  Action.ACCEPT_MANAGER_INVITATION, invitationId));
      case Intent.DeclineManagerInvitation(var invitationId) ->
          unitPlan(
              AuthorizationCheck.onManagerInvitation(
                  Action.DECLINE_MANAGER_INVITATION, invitationId));
      case Intent.RelinquishProfileManagement(var profileId) ->
          unitPlan(AuthorizationCheck.onProfile(Action.RELINQUISH_PROFILE_MANAGEMENT, profileId));
      case Intent.RemoveProfileManager(var profileId) ->
          unitPlan(AuthorizationCheck.onProfile(Action.REMOVE_PROFILE_MANAGER, profileId));
      case Intent.AdministrativelyGrantProfileManager(var profileId) ->
          unitPlan(
              AuthorizationCheck.onProfile(
                  Action.ADMINISTRATIVELY_GRANT_PROFILE_MANAGER, profileId));
      case Intent.AdministrativelyRemoveProfileManager(var profileId) ->
          unitPlan(
              AuthorizationCheck.onProfile(
                  Action.ADMINISTRATIVELY_REMOVE_PROFILE_MANAGER, profileId));
      case Intent.LinkDevice(var grantId) ->
          unitPlan(AuthorizationCheck.onGrant(Action.LINK_DEVICE, grantId));
      case Intent.RevokeDeviceRegistration(var registrationId) ->
          unitPlan(
              AuthorizationCheck.onRegistration(Action.REVOKE_DEVICE_REGISTRATION, registrationId));
      case Intent.BlockEsn(var householdId) ->
          unitPlan(AuthorizationCheck.onHousehold(Action.BLOCK_ESN, householdId));
      case Intent.BlockEsnServerWide _ ->
          unitPlan(AuthorizationCheck.onServer(Action.BLOCK_ESN_SERVER_WIDE));
      case Intent.UnblockEsn(var householdId) ->
          unitPlan(AuthorizationCheck.onHousehold(Action.UNBLOCK_ESN, householdId));
      case Intent.UnblockEsnServerWide _ ->
          unitPlan(AuthorizationCheck.onServer(Action.UNBLOCK_ESN_SERVER_WIDE));
      case Intent.ViewDeviceAdministration(var householdId) ->
          unitPlan(AuthorizationCheck.onHousehold(Action.VIEW_DEVICE_ADMINISTRATION, householdId));
      case Intent.ViewServerDeviceAdministration _ ->
          unitPlan(AuthorizationCheck.onServer(Action.VIEW_SERVER_DEVICE_ADMINISTRATION));
      case Intent.TransferAccount(var accountId) ->
          unitPlan(AuthorizationCheck.onAccount(Action.TRANSFER_ACCOUNT, accountId));
      case Intent.AdministrativelyDeleteAccount(var accountId) ->
          unitPlan(AuthorizationCheck.onAccount(Action.ADMINISTRATIVELY_DELETE_ACCOUNT, accountId));
      case Intent.DeleteMyAccount _ ->
          unitPlan(AuthorizationCheck.onAccount(Action.DELETE_MY_ACCOUNT, identity.accountId()));
      case Intent.TransferProfile(var profileId) ->
          unitPlan(AuthorizationCheck.onProfile(Action.TRANSFER_PROFILE, profileId));
      case Intent.AdministrativelyDeleteProfile(var profileId) ->
          unitPlan(AuthorizationCheck.onProfile(Action.ADMINISTRATIVELY_DELETE_PROFILE, profileId));
      case Intent.DeleteHousehold(var householdId) ->
          unitPlan(AuthorizationCheck.onHousehold(Action.DELETE_HOUSEHOLD, householdId));
      case Intent.ViewSecurityAudit _ ->
          unitPlan(AuthorizationCheck.onServer(Action.VIEW_SECURITY_AUDIT));
      case Intent.ViewEncoderPreset _ ->
          unitPlan(AuthorizationCheck.onServer(Action.VIEW_ENCODER_PRESET));
      case Intent.ChangeEncoderPreset _ ->
          unitPlan(AuthorizationCheck.onServer(Action.CHANGE_ENCODER_PRESET));
      case Intent.ViewIdleSegmentRetention _ ->
          unitPlan(AuthorizationCheck.onServer(Action.VIEW_IDLE_SEGMENT_RETENTION));
      case Intent.ChangeIdleSegmentRetention _ ->
          unitPlan(AuthorizationCheck.onServer(Action.CHANGE_IDLE_SEGMENT_RETENTION));
      case Intent.ViewActiveStreams _ ->
          unitPlan(AuthorizationCheck.onServer(Action.VIEW_ACTIVE_STREAMS));
      case Intent.ViewPlaybackReports _ ->
          unitPlan(AuthorizationCheck.onServer(Action.VIEW_PLAYBACK_REPORTS));
      case Intent.MarkPlaybackReportRead _ ->
          unitPlan(AuthorizationCheck.onServer(Action.MARK_PLAYBACK_REPORT_READ));
      case Intent.ViewNotificationRetention _ ->
          unitPlan(AuthorizationCheck.onServer(Action.VIEW_NOTIFICATION_RETENTION));
      case Intent.ChangeNotificationRetention _ ->
          unitPlan(AuthorizationCheck.onServer(Action.CHANGE_NOTIFICATION_RETENTION));
      case Intent.ViewShareCodeLifetime _ ->
          unitPlan(AuthorizationCheck.onServer(Action.VIEW_SHARE_CODE_LIFETIME));
      case Intent.ChangeShareCodeLifetime _ ->
          unitPlan(AuthorizationCheck.onServer(Action.CHANGE_SHARE_CODE_LIFETIME));
      case Intent.ViewInvitationLifetime _ ->
          unitPlan(AuthorizationCheck.onServer(Action.VIEW_INVITATION_LIFETIME));
      case Intent.ChangeInvitationLifetime _ ->
          unitPlan(AuthorizationCheck.onServer(Action.CHANGE_INVITATION_LIFETIME));
      case Intent.ViewShareCodeLimit _ ->
          unitPlan(AuthorizationCheck.onServer(Action.VIEW_SHARE_CODE_LIMIT));
      case Intent.ChangeShareCodeLimit _ ->
          unitPlan(AuthorizationCheck.onServer(Action.CHANGE_SHARE_CODE_LIMIT));
      case Intent.ViewNotifications _ ->
          unitPlan(AuthorizationCheck.onAccount(Action.VIEW_NOTIFICATIONS, identity.accountId()));
      case Intent.MarkNotificationsRead _ ->
          unitPlan(
              AuthorizationCheck.onAccount(Action.MARK_NOTIFICATIONS_READ, identity.accountId()));
    };
  }

  IntentPlan<ProfilePolicyTransition> plan(@NonNull Intent.ProfilePolicyChange intent) {
    return profilePolicyPlanner.plan(intent);
  }

  private static IntentPlan<AuthorizationUnit> unitPlan(AuthorizationCheck check) {
    return new IntentPlan<>(check, AuthorizationUnit.INSTANCE);
  }
}
