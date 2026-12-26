package com.streamarr.server.services.auth;

import com.streamarr.server.domain.auth.ProfileManager;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.services.events.auth.ProfileManagerChangedEvent;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

/**
 * Every write of a direct grant to manage a Profile (ADR 0024 §ProfileManager), called inside the
 * caller's transaction. Each is announced as a {@link ProfileManagerChangedEvent}, as is each
 * change of who manages a Profile that writes no grant, by whoever makes it.
 */
@Service
@RequiredArgsConstructor
public class ProfileManagerLifecycle {

  private final ProfileManagerRepository profileManagerRepository;
  private final ApplicationEventPublisher events;

  /** Grants once: false when the Account already holds the grant. */
  public boolean tryGrantDirectManagement(UUID accountId, UUID profileId) {
    return announced(
        profileManagerRepository.tryGrantDirectManagement(accountId, profileId),
        profileId,
        accountId);
  }

  /** Removes once: false when no grant remains. */
  public boolean tryRevokeDirectManagement(UUID accountId, UUID profileId) {
    return announced(
        profileManagerRepository.tryRevokeDirectManagement(accountId, profileId),
        profileId,
        accountId);
  }

  /** Announces every grant that the Account holds, which the database deletes with the Account. */
  public void announceDeletionWithAccount(UUID accountId) {
    profileManagerRepository.findByAccountId(accountId).stream()
        .map(ProfileManager::getProfileId)
        .forEach(profileId -> announce(profileId, accountId));
  }

  /**
   * Announces that the Account whose own Personal Profile it is starts or stops managing it. An
   * Account manages its own Profile without a grant while the Profile is an unrestricted Adult.
   */
  public void announceOwnAccount(UUID profileId, UUID ownAccountId) {
    announce(profileId, ownAccountId);
  }

  private boolean announced(boolean changed, UUID profileId, UUID accountId) {
    if (changed) {
      announce(profileId, accountId);
    }

    return changed;
  }

  private void announce(UUID profileId, UUID accountId) {
    events.publishEvent(new ProfileManagerChangedEvent(profileId, accountId));
  }
}
