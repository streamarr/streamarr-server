package com.streamarr.server.repositories.auth;

import static com.streamarr.server.jooq.generated.enums.ProfileKind.ADULT;
import static com.streamarr.server.jooq.generated.enums.ProfileKind.KID;
import static com.streamarr.server.jooq.generated.tables.HouseholdGuard.HOUSEHOLD_GUARD;
import static com.streamarr.server.jooq.generated.tables.Profile.PROFILE;
import static com.streamarr.server.jooq.generated.tables.ProfileHouseholdShare.PROFILE_HOUSEHOLD_SHARE;
import static com.streamarr.server.jooq.generated.tables.UserAccount.USER_ACCOUNT;
import static org.jooq.impl.DSL.lower;

import com.streamarr.server.domain.auth.HouseholdProfilesFilter;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileAuthority;
import com.streamarr.server.domain.auth.ProfileKind;
import com.streamarr.server.domain.auth.ProfilePolicySnapshot;
import com.streamarr.server.domain.auth.ProfilePolicyTarget;
import com.streamarr.server.domain.auth.ProfileReaderRelation;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.jooq.generated.enums.ProfileShareStatus;
import com.streamarr.server.jooq.generated.tables.records.ProfileRecord;
import com.streamarr.server.repositories.JooqQueryHelper;
import com.streamarr.server.repositories.Keyset;
import jakarta.persistence.EntityManager;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record1;
import org.jooq.SelectSeekStep1;
import org.jooq.UpdateConditionStep;
import org.jooq.UpdateSetFirstStep;
import org.jooq.UpdateSetMoreStep;
import org.jooq.impl.DSL;

@RequiredArgsConstructor
public class ProfileRepositoryCustomImpl implements ProfileRepositoryCustom {

  private final DSLContext dsl;
  private final EntityManager entityManager;

  @Override
  public boolean lockByShareId(UUID shareId) {
    return dsl.selectOne()
        .from(PROFILE)
        .join(PROFILE_HOUSEHOLD_SHARE)
        .on(PROFILE_HOUSEHOLD_SHARE.PROFILE_ID.eq(PROFILE.ID))
        .where(PROFILE_HOUSEHOLD_SHARE.ID.eq(shareId))
        .forUpdate()
        .of(PROFILE)
        .fetchOptional()
        .isPresent();
  }

  @Override
  public boolean lockSharedByShareId(UUID shareId) {
    return dsl.selectOne()
        .from(PROFILE)
        .join(PROFILE_HOUSEHOLD_SHARE)
        .on(PROFILE_HOUSEHOLD_SHARE.PROFILE_ID.eq(PROFILE.ID))
        .where(PROFILE_HOUSEHOLD_SHARE.ID.eq(shareId))
        .forShare()
        .of(PROFILE)
        .fetchOptional()
        .isPresent();
  }

  @Override
  public Optional<ProfilePolicySnapshot> lockPolicyById(UUID profileId) {
    return dsl.select(PROFILE.KIND, PROFILE.MAXIMUM_ALLOWED_RATING_AGE, USER_ACCOUNT.ID)
        .from(PROFILE)
        .leftJoin(USER_ACCOUNT)
        .on(USER_ACCOUNT.PERSONAL_PROFILE_ID.eq(PROFILE.ID))
        .where(PROFILE.ID.eq(profileId))
        .forUpdate()
        .of(PROFILE)
        .fetchOptional(row ->
            new ProfilePolicySnapshot(
                ProfileKind.valueOf(row.value1().name()), row.value2(), row.value3()));
  }

  @Override
  public boolean lockIfUnrestricted(UUID profileId) {
    return dsl.select(PROFILE.ID)
        .from(PROFILE)
        .where(PROFILE.ID.eq(profileId))
        .and(PROFILE.KIND.eq(ADULT))
        .and(PROFILE.MAXIMUM_ALLOWED_RATING_AGE.isNull())
        .forShare()
        .fetchOptional()
        .isPresent();
  }

  @Override
  public boolean lockById(UUID profileId) {
    return dsl.select(PROFILE.ID)
        .from(PROFILE)
        .where(PROFILE.ID.eq(profileId))
        .forUpdate()
        .fetchOptional()
        .isPresent();
  }

  @Override
  public void lockWhileReferenced(UUID profileId) {
    dsl.select(PROFILE.ID).from(PROFILE).where(PROFILE.ID.eq(profileId)).forNoKeyUpdate().execute();
  }

  @Override
  public void lockHomeProfilesWithPersonalProfilesOf(UUID householdId, List<UUID> accountIds) {
    lockInOrder(PROFILE.HOUSEHOLD_ID.eq(householdId).or(personalProfileOf(accountIds)));
  }

  private static Condition personalProfileOf(List<UUID> accountIds) {
    return PROFILE.ID.in(
        DSL.select(USER_ACCOUNT.PERSONAL_PROFILE_ID)
            .from(USER_ACCOUNT)
            .where(USER_ACCOUNT.ID.in(accountIds)));
  }

  private void lockInOrder(Condition condition) {
    dsl.select(PROFILE.ID).from(PROFILE).where(condition).orderBy(PROFILE.ID).forUpdate().fetch();
  }

  @Override
  public Optional<String> findNameById(UUID profileId) {
    return dsl.select(PROFILE.NAME)
        .from(PROFILE)
        .where(PROFILE.ID.eq(profileId))
        .fetchOptional(PROFILE.NAME);
  }

  @Override
  public void lockProfileAvailabilityAcrossHouseholds(UUID profileId) {
    var householdIds =
        profileHouseholdIds(
            profileId, PROFILE_HOUSEHOLD_SHARE.STATUS.eq(DSL.inline(ProfileShareStatus.ACTIVE)));
    var guards = orderedHouseholdGuards(householdIds);
    guards.forShare().fetch();
  }

  @Override
  public void lockProfileTransitionAcrossHouseholds(
      UUID profileId, List<UUID> additionalHouseholdIds) {
    var householdIds =
        profileHouseholdIds(
            profileId,
            PROFILE_HOUSEHOLD_SHARE.STATUS.in(
                DSL.inline(ProfileShareStatus.ACTIVE), DSL.inline(ProfileShareStatus.PENDING)));
    householdIds.addAll(additionalHouseholdIds);
    var guards = orderedHouseholdGuards(householdIds);
    guards.forUpdate().fetch();
  }

  @Override
  public void lockProfileDeletionAcrossHouseholds(UUID profileId) {
    var guards = orderedHouseholdGuards(profileHouseholdIds(profileId, DSL.noCondition()));
    guards.forUpdate().fetch();
  }

  private Set<UUID> profileHouseholdIds(UUID profileId, Condition shareCondition) {
    var householdIds =
        new HashSet<>(
            dsl.select(PROFILE.HOUSEHOLD_ID)
                .from(PROFILE)
                .where(PROFILE.ID.eq(profileId))
                .fetchSet(PROFILE.HOUSEHOLD_ID));
    householdIds.addAll(
        dsl.select(PROFILE_HOUSEHOLD_SHARE.HOUSEHOLD_ID)
            .from(PROFILE_HOUSEHOLD_SHARE)
            .where(PROFILE_HOUSEHOLD_SHARE.PROFILE_ID.eq(profileId))
            .and(shareCondition)
            .fetchSet(PROFILE_HOUSEHOLD_SHARE.HOUSEHOLD_ID));
    return householdIds;
  }

  private SelectSeekStep1<Record1<UUID>, UUID> orderedHouseholdGuards(Set<UUID> householdIds) {
    return dsl.select(HOUSEHOLD_GUARD.HOUSEHOLD_ID)
        .from(HOUSEHOLD_GUARD)
        .where(HOUSEHOLD_GUARD.HOUSEHOLD_ID.in(householdIds))
        .orderBy(HOUSEHOLD_GUARD.HOUSEHOLD_ID);
  }

  @Override
  public boolean tryApplyPolicy(UUID profileId, ProfilePolicyTarget target) {
    return dsl.update(PROFILE)
            .set(PROFILE.KIND, jooqKind(target.kind()))
            .set(PROFILE.MAXIMUM_ALLOWED_RATING_AGE, target.maximumAllowedRatingAge())
            .where(PROFILE.ID.eq(profileId))
            .execute()
        > 0;
  }

  @Override
  public boolean tryRehome(UUID profileId, UUID expectedHouseholdId, UUID destinationHouseholdId) {
    return rehomeWhileIn(profileId, expectedHouseholdId, destinationHouseholdId).execute() > 0;
  }

  @Override
  public void rehomePersonalProfile(
      UUID profileId, UUID expectedHouseholdId, UUID destinationHouseholdId) {
    rehomeWhileIn(profileId, expectedHouseholdId, destinationHouseholdId)
        .returning(PROFILE.ID)
        .fetchSingle();
  }

  private UpdateConditionStep<ProfileRecord> rehomeWhileIn(
      UUID profileId, UUID expectedHouseholdId, UUID destinationHouseholdId) {
    return dsl.update(PROFILE)
        .set(PROFILE.HOUSEHOLD_ID, destinationHouseholdId)
        .where(PROFILE.ID.eq(profileId))
        .and(PROFILE.HOUSEHOLD_ID.eq(expectedHouseholdId));
  }

  @Override
  public boolean tryDeleteUnlinked(UUID profileId) {
    var profileExists =
        dsl.select(PROFILE.ID)
            .from(PROFILE)
            .where(PROFILE.ID.eq(profileId))
            .forUpdate()
            .fetchOptional()
            .isPresent();
    if (!profileExists || hasLinkedAccount(profileId)) {
      return false;
    }

    return dsl.deleteFrom(PROFILE).where(PROFILE.ID.eq(profileId)).execute() > 0;
  }

  private boolean hasLinkedAccount(UUID profileId) {
    return dsl.fetchExists(
        dsl.selectOne().from(USER_ACCOUNT).where(USER_ACCOUNT.PERSONAL_PROFILE_ID.eq(profileId)));
  }

  @Override
  public boolean tryRename(UUID profileId, String name) {
    return updateColumn(profileId, update -> update.set(PROFILE.NAME, name));
  }

  @Override
  public boolean trySetPicture(UUID profileId, String picture) {
    return updateColumn(profileId, update -> update.set(PROFILE.PICTURE, picture));
  }

  @Override
  public boolean trySetPinHash(UUID profileId, String pinHash) {
    return updateColumn(profileId, update -> update.set(PROFILE.PIN_HASH, pinHash));
  }

  private boolean updateColumn(
      UUID profileId,
      Function<UpdateSetFirstStep<ProfileRecord>, UpdateSetMoreStep<ProfileRecord>> change) {
    return change.apply(dsl.update(PROFILE)).where(PROFILE.ID.eq(profileId)).execute() > 0;
  }

  // Unavoidable collision: the domain and the generated jOOQ enum share the simple name.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.streamarr.server.jooq.generated.enums.ProfileKind jooqKind(ProfileKind kind) {
    return com.streamarr.server.jooq.generated.enums.ProfileKind.valueOf(kind.name());
  }

  @Override
  public Optional<Profile> findByIdAndReloadFromDatabase(UUID profileId) {
    var entity = entityManager.find(Profile.class, profileId);
    if (entity == null) {
      return Optional.empty();
    }

    entityManager.refresh(entity);
    return Optional.of(entity);
  }

  @Override
  public List<Profile> findAvailableInHousehold(UUID householdId) {
    var query =
        dsl.select(PROFILE.fields())
            .from(PROFILE)
            .join(PROFILE_HOUSEHOLD_SHARE)
            .on(PROFILE_HOUSEHOLD_SHARE.PROFILE_ID.eq(PROFILE.ID))
            .where(availableIn(householdId))
            .orderBy(PROFILE.NAME.asc(), PROFILE.ID.asc());
    return JooqQueryHelper.nativeQuery(entityManager, query, Profile.class);
  }

  @Override
  public List<Row<Profile>> rowsAvailableInHousehold(UUID householdId, Seek seek) {
    var keyset = byName();
    var query =
        keyset.rowsBeyond(
            dsl.select(PROFILE.asterisk(), keyset.selectedSortValue())
                .from(PROFILE)
                .join(PROFILE_HOUSEHOLD_SHARE)
                .on(PROFILE_HOUSEHOLD_SHARE.PROFILE_ID.eq(PROFILE.ID)),
            availableIn(householdId),
            seek);
    return JooqQueryHelper.nativeRows(entityManager, query, Profile.class, keyset);
  }

  @Override
  public List<Row<Profile>> rowsManagedBy(UUID accountId, Seek seek) {
    var keyset = byName();
    var query =
        keyset.rowsBeyond(
            dsl.select(PROFILE.asterisk(), keyset.selectedSortValue()).from(PROFILE),
            ProfileAuthorityConditions.managedBy(DSL.val(accountId)),
            seek);
    return JooqQueryHelper.nativeRows(entityManager, query, Profile.class, keyset);
  }

  @Override
  public List<Row<Profile>> rowsInHousehold(HouseholdProfilesFilter filter, Seek seek) {
    var managedThere =
        PROFILE
            .HOUSEHOLD_ID
            .eq(filter.householdId())
            .and(ProfileAuthorityConditions.managedBy(DSL.val(filter.readerAccountId())));
    var kept =
        filter.everyAvailableProfile()
            ? managedThere.or(
                DSL.exists(
                    DSL.selectOne()
                        .from(PROFILE_HOUSEHOLD_SHARE)
                        .where(PROFILE_HOUSEHOLD_SHARE.PROFILE_ID.eq(PROFILE.ID))
                        .and(availableIn(filter.householdId()))))
            : managedThere;
    var keyset = byName();
    var query =
        keyset.rowsBeyond(
            dsl.select(PROFILE.asterisk(), keyset.selectedSortValue()).from(PROFILE), kept, seek);
    return JooqQueryHelper.nativeRows(entityManager, query, Profile.class, keyset);
  }

  @Override
  public boolean lockForInvitation(UUID profileId, UUID inviterAccountId, String email) {
    return lockWithPersonalProfilesOfAccounts(
        profileId,
        USER_ACCOUNT
            .ID
            .eq(inviterAccountId)
            .or(lower(USER_ACCOUNT.EMAIL).eq(lower(DSL.val(email)))));
  }

  @Override
  public boolean lockWithPersonalProfileOf(UUID profileId, UUID accountId) {
    return lockWithPersonalProfilesOfAccounts(profileId, USER_ACCOUNT.ID.eq(accountId));
  }

  // Whether the Profile exists, having locked it and the Personal Profile of each Account that
  // matches.
  private boolean lockWithPersonalProfilesOfAccounts(UUID profileId, Condition accounts) {
    var accountsProfiles =
        DSL.select(USER_ACCOUNT.PERSONAL_PROFILE_ID).from(USER_ACCOUNT).where(accounts);
    // PostgreSQL locks the rows as the sort returns them, so in id order.
    return dsl.select(PROFILE.ID)
        .from(PROFILE)
        .where(PROFILE.ID.eq(profileId).or(PROFILE.ID.in(accountsProfiles)))
        .orderBy(PROFILE.ID)
        .forUpdate()
        .fetch(PROFILE.ID)
        .contains(profileId);
  }

  @Override
  public Set<UUID> availableAmong(UUID householdId, Collection<UUID> profileIds) {
    if (profileIds.isEmpty()) {
      return Set.of();
    }

    return dsl.select(PROFILE_HOUSEHOLD_SHARE.PROFILE_ID)
        .from(PROFILE_HOUSEHOLD_SHARE)
        .where(availableIn(householdId))
        .and(PROFILE_HOUSEHOLD_SHARE.PROFILE_ID.in(profileIds))
        .fetchSet(PROFILE_HOUSEHOLD_SHARE.PROFILE_ID);
  }

  @Override
  public Set<UUID> availableWhereTheyBelong(Collection<UUID> profileIds) {
    if (profileIds.isEmpty()) {
      return Set.of();
    }

    return dsl.select(PROFILE.ID)
        .from(PROFILE)
        .join(PROFILE_HOUSEHOLD_SHARE)
        .on(PROFILE_HOUSEHOLD_SHARE.PROFILE_ID.eq(PROFILE.ID))
        .and(PROFILE_HOUSEHOLD_SHARE.HOUSEHOLD_ID.eq(PROFILE.HOUSEHOLD_ID))
        .and(PROFILE_HOUSEHOLD_SHARE.STATUS.eq(DSL.inline(ProfileShareStatus.ACTIVE)))
        .where(PROFILE.ID.in(profileIds))
        .fetchSet(PROFILE.ID);
  }

  private static Keyset<String> byName() {
    return Keyset.<String>builder().sortValue(lower(PROFILE.NAME)).itemId(PROFILE.ID).build();
  }

  @Override
  public List<Profile> findAvailableKidsInHousehold(UUID householdId) {
    var query =
        dsl.select(PROFILE.fields())
            .from(PROFILE)
            .join(PROFILE_HOUSEHOLD_SHARE)
            .on(PROFILE_HOUSEHOLD_SHARE.PROFILE_ID.eq(PROFILE.ID))
            .where(availableIn(householdId))
            .and(PROFILE.KIND.eq(DSL.inline(KID)));
    return JooqQueryHelper.nativeQuery(entityManager, query, Profile.class);
  }

  // Inlined: a JPA native query would bind the enum as an ordinal smallint.
  private static Condition availableIn(UUID householdId) {
    return PROFILE_HOUSEHOLD_SHARE
        .HOUSEHOLD_ID
        .eq(householdId)
        .and(PROFILE_HOUSEHOLD_SHARE.STATUS.eq(DSL.inline(ProfileShareStatus.ACTIVE)));
  }

  @Override
  public List<ProfileReaderRelation> relationsTo(UUID accountId, Collection<UUID> profileIds) {
    if (profileIds.isEmpty()) {
      return List.of();
    }

    var reader = DSL.val(accountId);
    var readersHousehold =
        DSL.exists(
            DSL.selectOne()
                .from(USER_ACCOUNT)
                .where(USER_ACCOUNT.ID.eq(reader))
                .and(USER_ACCOUNT.HOUSEHOLD_ID.eq(PROFILE.HOUSEHOLD_ID)));
    return dsl.select(
            PROFILE.ID,
            PROFILE.HOUSEHOLD_ID,
            DSL.field(ProfileAuthorityConditions.managedBy(reader)),
            DSL.field(ProfileAuthorityConditions.supervisedBy(reader)),
            DSL.field(readersHousehold))
        .from(PROFILE)
        .where(PROFILE.ID.in(profileIds))
        .fetch(row ->
            new ProfileReaderRelation(
                row.value1(), row.value2(), authorityOf(row.value3(), row.value4()), row.value5()));
  }

  private static Optional<ProfileAuthority> authorityOf(boolean manages, boolean supervises) {
    if (manages) {
      return Optional.of(ProfileAuthority.MANAGES);
    }

    return supervises ? Optional.of(ProfileAuthority.SUPERVISES) : Optional.empty();
  }

  @Override
  public boolean existsAvailableInHouseholdWithNameIgnoreCase(UUID householdId, String name) {
    return dsl.fetchExists(
        dsl.selectOne()
            .from(PROFILE)
            .join(PROFILE_HOUSEHOLD_SHARE)
            .on(PROFILE_HOUSEHOLD_SHARE.PROFILE_ID.eq(PROFILE.ID))
            .where(PROFILE_HOUSEHOLD_SHARE.HOUSEHOLD_ID.eq(householdId))
            .and(PROFILE_HOUSEHOLD_SHARE.STATUS.eq(DSL.inline(ProfileShareStatus.ACTIVE)))
            .and(PROFILE.NAME.equalIgnoreCase(name)));
  }
}
