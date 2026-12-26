package com.streamarr.server.services.auth;

import com.streamarr.server.domain.auth.ChangedShare;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.ShareAction;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.services.events.auth.ProfileShareChangedEvent;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

/**
 * Every write of a Profile share (ADR 0024 §Profile sharing), called inside the caller's
 * transaction. Each changed share is announced as a {@link ProfileShareChangedEvent}. The database
 * deletes shares with their Profile or Household, so whoever deletes either announces them first.
 */
@Service
@RequiredArgsConstructor
public class ProfileShareLifecycle {

  /**
   * Why the server withdrew a share request that its requester may no longer send. The Profile's
   * other managers read it, so it says nothing about the requester's Account, such as whether that
   * Account was disabled or held ServerAdmin.
   */
  public static final String REQUESTER_NO_LONGER_AUTHORIZED =
      "requester can no longer share this Profile";

  private final ProfileHouseholdShareRepository shareRepository;
  private final ApplicationEventPublisher events;

  /** Stores a new share at the instant; a pending one is announced as a share request sent then. */
  public ProfileHouseholdShare create(ProfileHouseholdShare share, Instant now) {
    var created = shareRepository.saveAndFlush(share);
    events.publishEvent(
        ProfileShareChangedEvent.builder()
            .share(ChangedShare.of(created))
            .liveBefore(created.getStatus().isLive())
            .action(
                created.getStatus() == ProfileShareStatus.PENDING
                    ? new ShareAction.Requested()
                    : new ShareAction.Other())
            .changedAt(Optional.of(now))
            .build());
    return created;
  }

  /**
   * Cancels the Profile's pending share request to the Household, so that a new one can replace it.
   * The write stores EXPIRED instead when its time has already run out.
   */
  public void supersedePending(UUID profileId, UUID householdId, Instant now) {
    announceStoppedWaiting(shareRepository.supersedePending(profileId, householdId, now), now);
  }

  /**
   * Withdraws one pending share request with the reason it will later explain; false when not
   * pending.
   */
  public boolean tryInvalidatePending(UUID shareId, String reason, Instant now) {
    return announced(
        shareRepository.tryInvalidatePending(shareId, reason, now),
        new ShareAction.StoppedWaiting(),
        now);
  }

  /** Withdraws every unexpired pending share request that the Account sent; answers how many. */
  public int invalidatePendingRequestedBy(UUID requesterAccountId, String reason, Instant now) {
    var withdrawn = shareRepository.invalidatePendingRequestedBy(requesterAccountId, reason, now);
    announceStoppedWaiting(withdrawn, now);
    return withdrawn.size();
  }

  /** Stores EXPIRED on every share request whose time ran out; answers how many. */
  public int expirePendingShareRequests(Instant now) {
    var expired = shareRepository.expirePending(now);
    announceStoppedWaiting(expired, now);
    return expired.size();
  }

  /** The Account accepts a pending, unexpired share request; false when another decision won. */
  public boolean tryAcceptPending(UUID shareId, UUID acceptingAccountId, Instant now) {
    return announced(
        shareRepository.tryAcceptPending(shareId, now),
        new ShareAction.Answered(acceptingAccountId),
        now);
  }

  /**
   * The Account declines a pending share request. The write stores EXPIRED instead when its time
   * has already run out; false when it was no longer pending.
   */
  public boolean tryDeclinePending(UUID shareId, UUID decliningAccountId, Instant now) {
    return announced(
        shareRepository.tryDeclinePending(shareId, now),
        new ShareAction.Answered(decliningAccountId),
        now);
  }

  /**
   * Cancels a pending share request. The write stores EXPIRED instead when its time has already run
   * out; false when it was no longer pending.
   */
  public boolean tryCancelPending(UUID shareId, Instant now) {
    return announced(
        shareRepository.tryCancelPending(shareId, now), new ShareAction.StoppedWaiting(), now);
  }

  /** Ends an active share the way the ending says; false when it was not active. */
  public boolean tryEndActive(UUID shareId, ShareAction.Ending ending, Instant now) {
    return announced(shareRepository.tryEndActive(shareId, now), ending, now);
  }

  /** Makes the Profile's availability in its Account's Household the structural share. */
  public void ensureActiveMembershipShare(UUID profileId, UUID householdId, Instant now) {
    var changes = shareRepository.ensureActiveMembershipShare(profileId, householdId, now);
    announceStoppedWaiting(changes.shareRequestsStoppedWaiting(), now);
    changes.otherChanges().forEach(share -> announceWrite(share, new ShareAction.Other(), now));
  }

  /**
   * Withdraws every pending share request for the Profile with the reason. The write stores EXPIRED
   * instead on those whose time has already run out.
   */
  public void invalidatePendingByProfileId(UUID profileId, String reason, Instant now) {
    announceStoppedWaiting(
        shareRepository.invalidatePendingByProfileId(profileId, reason, now), now);
  }

  /**
   * Withdraws every pending share request to the Household with the reason. The write stores
   * EXPIRED instead on those whose time has already run out.
   */
  public void invalidatePendingByHouseholdId(UUID householdId, String reason, Instant now) {
    announceStoppedWaiting(
        shareRepository.invalidatePendingByHouseholdId(householdId, reason, now), now);
  }

  /**
   * Turns the Profile's structural share into the Household into an ordinary one, which can end.
   */
  public void convertMembershipShareToOrdinaryShare(UUID profileId, UUID householdId) {
    shareRepository
        .convertMembershipShareToOrdinaryShare(profileId, householdId)
        .forEach(this::announce);
  }

  /**
   * Withdraws the leaving manager's own pending share requests for the Profile. The write stores
   * EXPIRED on every share request for the Profile whose time has run out, whoever sent it.
   */
  public void invalidatePendingByProfileIdAndRequesterAccountId(
      UUID profileId, UUID requesterAccountId, String reason, Instant now) {
    announceStoppedWaiting(
        shareRepository.invalidatePendingByProfileIdAndRequesterAccountId(
            profileId, requesterAccountId, reason, now),
        now);
  }

  /** Announces every share of the Profile, which the database deletes with the Profile. */
  public void announceDeletionWithProfile(UUID profileId, Instant now) {
    shareRepository
        .findByProfileIdAndReloadFromDatabase(profileId)
        .forEach(share -> announceRemoval(share, now));
  }

  /** Announces every share into the Household, which the database deletes with the Household. */
  public void announceDeletionWithHousehold(UUID householdId, Instant now) {
    shareRepository
        .findByHouseholdIdAndReloadFromDatabase(householdId)
        .forEach(share -> announceRemoval(share, now));
  }

  /**
   * Announces the Profile's shares into the Households it moves between. Whether the Profile is a
   * visiting Profile there changes with the move, even for a share the move does not write.
   */
  public void announceMove(UUID profileId, UUID sourceHouseholdId, UUID destinationHouseholdId) {
    shareRepository.findByProfileId(profileId).stream()
        .filter(share ->
            share.getHouseholdId().equals(sourceHouseholdId)
                || share.getHouseholdId().equals(destinationHouseholdId))
        .forEach(this::announceAsStored);
  }

  private boolean announced(Optional<ChangedShare> changed, ShareAction action, Instant now) {
    changed.ifPresent(share -> announceWrite(share, action, now));
    return changed.isPresent();
  }

  private void announceStoppedWaiting(List<ChangedShare> shareRequests, Instant now) {
    shareRequests.forEach(
        shareRequest -> announceWrite(shareRequest, new ShareAction.StoppedWaiting(), now));
  }

  private void announceWrite(ChangedShare changed, ShareAction action, Instant now) {
    events.publishEvent(
        ProfileShareChangedEvent.builder()
            .share(changed)
            .liveBefore(true)
            .action(action)
            .changedAt(Optional.of(now))
            .build());
  }

  private void announce(ChangedShare changed) {
    events.publishEvent(new ProfileShareChangedEvent(changed, true));
  }

  private void announceAsStored(ProfileHouseholdShare share) {
    events.publishEvent(
        new ProfileShareChangedEvent(ChangedShare.of(share), share.getStatus().isLive()));
  }

  // A share request past its expiry that the sweep has not reached is still stored pending. Its
  // removal is announced as the expiry the sweep would have stored, so its Household hears that it
  // expired and not that its Profile or the Household was deleted.
  private void announceRemoval(ProfileHouseholdShare share, Instant now) {
    var removed = ChangedShare.of(share).toBuilder().status(share.statusAt(now)).build();
    events.publishEvent(new ProfileShareChangedEvent(removed, share.getStatus().isLive(), true));
  }
}
