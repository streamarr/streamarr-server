package com.streamarr.server.repositories.auth;

import com.streamarr.server.domain.auth.ChangedShare;
import com.streamarr.server.domain.auth.HouseholdShareFilter;
import com.streamarr.server.domain.auth.MembershipShareChanges;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ShareStatusFilter;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface ProfileHouseholdShareRepositoryCustom {

  /** Whether the Profile is available in the Household right now, read as a scalar. */
  boolean isActivelyShared(UUID profileId, UUID householdId);

  /** Which of the Profiles are available in the Household right now, read as scalars. */
  Set<UUID> findProfileIdsActivelySharedInto(UUID householdId, Collection<UUID> profileIds);

  /** Locks and reports the active share used as authorization authority. */
  boolean lockActiveShare(UUID profileId, UUID householdId);

  /** Whether the Profile has any ACTIVE share or unexpired PENDING share, read as a scalar. */
  boolean hasActiveOrPendingShares(UUID profileId, Instant now);

  /**
   * The ids of the share requests to the Household that are pending and unexpired at the instant.
   */
  List<UUID> findPendingShareRequestIdsInto(UUID householdId, Instant now);

  /** The shares the filter keeps into its Household, beyond the seek, by creation, then ID. */
  List<Row<ProfileHouseholdShare>> rowsIntoHousehold(HouseholdShareFilter filter, Seek seek);

  /** The Profile's shares that the filter keeps, beyond the seek, by creation time, then ID. */
  List<Row<ProfileHouseholdShare>> rowsOfProfile(
      UUID profileId, ShareStatusFilter filter, Seek seek);

  /** The share where the shares the filter keeps into its Household list it; empty if not kept. */
  Optional<Row<ProfileHouseholdShare>> findRowIntoHousehold(
      HouseholdShareFilter filter, UUID shareId);

  /** The share where the Profile's shares that the filter keeps list it; empty if not kept. */
  Optional<Row<ProfileHouseholdShare>> findRowOfProfile(
      UUID profileId, ShareStatusFilter filter, UUID shareId);

  /**
   * How many shares the filter keeps into each of the Households, in one statement; a Household
   * with none is left out.
   */
  Map<UUID, Integer> countIntoHouseholds(Set<UUID> householdIds, ShareStatusFilter filter);

  /**
   * The PENDING share of the Profile into the Household becomes CANCELED (EXPIRED when already
   * past) so that a new share request can replace it; answers the shares that changed.
   */
  List<ChangedShare> supersedePending(UUID profileId, UUID householdId, Instant now);

  /** One PENDING share becomes INVALIDATED with the reason it will later explain. */
  Optional<ChangedShare> tryInvalidatePending(UUID shareId, String reason, Instant now);

  /**
   * Every unexpired PENDING share that the Account requested becomes INVALIDATED with the reason.
   */
  List<ChangedShare> invalidatePendingRequestedBy(
      UUID requesterAccountId, String reason, Instant now);

  /**
   * Re-reads the share past the first-level cache after jOOQ DML in this transaction or another
   * transaction's commit changed it; empty once another transaction deleted it.
   */
  Optional<ProfileHouseholdShare> findByIdAndReloadFromDatabase(UUID shareId);

  /** The Profile's shares as stored now, past the copies the first-level cache holds. */
  List<ProfileHouseholdShare> findByProfileIdAndReloadFromDatabase(UUID profileId);

  /** The shares into the Household as stored now, past the copies the first-level cache holds. */
  List<ProfileHouseholdShare> findByHouseholdIdAndReloadFromDatabase(UUID householdId);

  /** PENDING and unexpired becomes ACTIVE; a raced decision has exactly one winner. */
  Optional<ChangedShare> tryAcceptPending(UUID shareId, Instant now);

  /** PENDING becomes DECLINED — or EXPIRED when its time has already passed. */
  Optional<ChangedShare> tryDeclinePending(UUID shareId, Instant now);

  /** PENDING becomes CANCELED — or EXPIRED when its time has already passed. */
  Optional<ChangedShare> tryCancelPending(UUID shareId, Instant now);

  /**
   * ACTIVE becomes ENDED. At commit, the database rejects ending a share required by membership.
   */
  Optional<ChangedShare> tryEndActive(UUID shareId, Instant now);

  /**
   * Linking makes the Profile someone's Personal Profile: its home availability becomes the
   * structural share, whether it was active, pending or missing. A pending share request to the
   * Household stopped waiting: its time ran out, or the structural share took its place.
   */
  MembershipShareChanges ensureActiveMembershipShare(UUID profileId, UUID householdId, Instant now);

  /** Stores EXPIRED on every PENDING share whose time has run out. */
  List<ChangedShare> expirePending(Instant now);

  /**
   * Every PENDING share of the Profile becomes INVALIDATED (linked, transferred, or deleted), or
   * EXPIRED when its time has already run out.
   */
  List<ChangedShare> invalidatePendingByProfileId(UUID profileId, String reason, Instant now);

  /**
   * Every PENDING share into the Household becomes INVALIDATED (the Household is deleted), or
   * EXPIRED when its time has already run out.
   */
  List<ChangedShare> invalidatePendingByHouseholdId(UUID householdId, String reason, Instant now);

  /**
   * KEEP_AS_VISITOR and PRESERVE_PROFILE cleanup turn the old structural share into an ordinary one
   * instead of ending it.
   */
  List<ChangedShare> convertMembershipShareToOrdinaryShare(UUID profileId, UUID householdId);

  /**
   * The leaving manager's own PENDING shares of the Profile become INVALIDATED. Every PENDING share
   * of the Profile whose time has already run out becomes EXPIRED, whoever requested it.
   */
  List<ChangedShare> invalidatePendingByProfileIdAndRequesterAccountId(
      UUID profileId, UUID requesterAccountId, String reason, Instant now);
}
