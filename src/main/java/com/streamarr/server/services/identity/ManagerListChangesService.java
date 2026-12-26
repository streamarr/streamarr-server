package com.streamarr.server.services.identity;

import com.streamarr.server.domain.auth.ProfileManagerInvitation;
import com.streamarr.server.domain.auth.ProfileManagerInvitationsFilter;
import com.streamarr.server.domain.auth.WaitingInvitationChange;
import com.streamarr.server.domain.auth.WaitingInvitationChange.Readers;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.events.auth.ProfileManagerChangedEvent;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * What a change of a Profile's managers, or of the invitations that wait to manage it, is to one
 * reader of those lists, decided as the change is delivered (ADR 0042). A reader who may not read
 * the list then gets nothing, the change that ended their authority included.
 */
@Service
@RequiredArgsConstructor
public class ManagerListChangesService {

  private final AuthorizationService authorizationService;
  private final ProfileRepository profileRepository;
  private final ProfileManagersList managersList;
  private final ProfileManagerInvitationsList invitationsList;

  /** Refuses whoever may not read the Profile's managers now, as if the Profile did not exist. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public void requireViewManagers(AuthenticatedIdentity identity, UUID profileId) {
    refuseUnless(mayViewManagers(identity, profileId));
  }

  /** Refuses whoever may not read the Profile's manager invitations now, in the same way. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public void requireViewInvitations(AuthenticatedIdentity identity, UUID profileId) {
    refuseUnless(mayViewInvitations(identity, profileId));
  }

  // The decision and the row see one snapshot, so no row is read after the authority for it ended.
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Optional<ManagerListChange<ManagingAccountDetails>> managerChange(
      AuthenticatedIdentity identity, ProfileManagerChangedEvent change) {
    var profileId = change.profileId();
    if (!mayViewManagers(identity, profileId)) {
      return Optional.empty();
    }

    var row =
        managersList
            .rowOf(profileId, change.accountId())
            .map(found ->
                found.map(account ->
                    ManagingAccountDetails.of(account, profileId, identity.accountId())));
    return Optional.of(new ManagerListChange<>(profileId, change.accountId(), row));
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Optional<ManagerListChange<ProfileManagerInvitation>> invitationChange(
      AuthenticatedIdentity identity, WaitingInvitationChange change) {
    var profileId = change.profileId();
    if (!mayViewInvitations(identity, profileId)) {
      return Optional.empty();
    }

    // ServerAdmin authority, read live, is what viewing every Household takes.
    var readsAsServerAdmin = authorizationService.isAllowed(identity, new Intent.ViewHouseholds());
    if (change.readers() == Readers.SERVER_ADMINS && !readsAsServerAdmin) {
      return Optional.empty();
    }

    var filter =
        new ProfileManagerInvitationsFilter(profileId, identity.accountId(), !readsAsServerAdmin);
    return Optional.of(
        new ManagerListChange<>(
            profileId,
            change.invitationId(),
            invitationsList.rowOf(filter, change.invitationId())));
  }

  private boolean mayViewManagers(AuthenticatedIdentity identity, UUID profileId) {
    return mayView(identity, profileId, new Intent.ViewProfileManagers(profileId));
  }

  private boolean mayViewInvitations(AuthenticatedIdentity identity, UUID profileId) {
    return mayView(identity, profileId, new Intent.ViewManagerInvitations(profileId));
  }

  // A decision about a Profile that does not exist fails rather than denies.
  private boolean mayView(
      AuthenticatedIdentity identity, UUID profileId, Intent.UnitIntent intent) {
    return profileRepository.existsById(profileId)
        && authorizationService.isAllowed(identity, intent);
  }

  private static void refuseUnless(boolean allowed) {
    if (!allowed) {
      throw new AccessDeniedException("Not allowed.");
    }
  }
}
