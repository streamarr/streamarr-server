// Devices (ADR 0024 §Devices): a TV is registered to one Household context by an Account's
// approval, and a device-bound session may watch but never administer. ADR 0021's pairing
// transport (codes, budgets, cadence) stays outside Cedar; the userCode is resolved to a Grant
// before any evaluation, and codes never appear in Cedar context.

// A device-bound session administers nothing, on any resource, in any group — including linking
// further Devices. A forbid beats every permit.
@id("device-bound-sessions-never-administer")
forbid (
  principal,
  action in
    [Streamarr::Action::"serverAdministration",
     Streamarr::Action::"householdAdministration",
     Streamarr::Action::"accountAdministration",
     Streamarr::Action::"profileAdministration",
     Streamarr::Action::"invitationAdministration",
     Streamarr::Action::"shareAdministration",
     Streamarr::Action::"managerAdministration",
     Streamarr::Action::"deviceAdministration"],
  resource
)
when { principal has deviceBound && principal.deviceBound };

// A device-bound session receives no Notifications (ADR 0063): a shared TV runs on the session of
// the Account that linked it while other people use it, and can open none of their subjects.
@id("device-bound-sessions-receive-no-notifications")
forbid (
  principal,
  action in Streamarr::Action::"notifications",
  resource
)
when { principal has deviceBound && principal.deviceBound };

// A device-bound session reads the history and preferences of the Profile it has selected, and of no
// other (ADR 0070): the Account that linked a shared TV may manage Profiles whose history is not for
// whoever uses the TV.
@id("device-bound-sessions-view-only-their-selected-profiles-activity")
forbid (
  principal,
  action == Streamarr::Action::"viewProfileActivity",
  resource
)
when { principal has deviceBound && principal.deviceBound }
unless { principal has selectedProfile && principal.selectedProfile == resource };

// Any enabled Account can approve its own pairing grant. The pairing service checks the chosen
// Household and ESN block outside Cedar. The successful poll rechecks both.
@id("link-device-as-enabled-account")
permit (
  principal,
  action == Streamarr::Action::"linkDevice",
  resource
)
when {
  principal has enabled && principal.enabled
};

// The registered Household's live admin or ServerAdmin revokes a registration.
@id("revoke-device-registration-as-household-admin-or-server-admin")
permit (
  principal,
  action == Streamarr::Action::"revokeDeviceRegistration",
  resource
)
when {
  principal has enabled && principal.enabled &&
  ((resource has principalAdminOfHousehold && resource.principalAdminOfHousehold) ||
   (principal has serverAdmin && principal.serverAdmin))
};

// Household-scoped ESN administration belongs to that Household's live admin or ServerAdmin.
@id("administer-household-esn-as-local-admin-or-server-admin")
permit (
  principal,
  action in
    [Streamarr::Action::"blockEsn",
     Streamarr::Action::"unblockEsn",
     Streamarr::Action::"viewDeviceAdministration"],
  resource
)
when {
  principal has enabled && principal.enabled &&
  ((principal has liveHouseholdRole && principal.liveHouseholdRole == "ADMIN" &&
    principal has liveMembershipHousehold && principal.liveMembershipHousehold == resource) ||
   (principal has serverAdmin && principal.serverAdmin))
};

// A server-wide block is a fresh-reauthenticated ServerAdmin action with an audited reason.
@id("block-esn-server-wide-as-fresh-server-admin")
permit (
  principal,
  action == Streamarr::Action::"blockEsnServerWide",
  resource
)
when {
  principal has enabled && principal.enabled &&
  principal has serverAdmin && principal.serverAdmin &&
  context.freshReauthentication
};

// Unblocking and the server-wide device view are live-ServerAdmin work.
@id("administer-server-devices-as-server-admin")
permit (
  principal,
  action in
    [Streamarr::Action::"unblockEsnServerWide",
     Streamarr::Action::"viewServerDeviceAdministration"],
  resource
)
when {
  principal has enabled && principal.enabled &&
  principal has serverAdmin && principal.serverAdmin
};
