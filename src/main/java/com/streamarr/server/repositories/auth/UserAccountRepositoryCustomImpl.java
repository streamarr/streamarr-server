package com.streamarr.server.repositories.auth;

import static com.streamarr.server.jooq.generated.enums.HouseholdRole.ADMIN;
import static com.streamarr.server.jooq.generated.enums.HouseholdRole.MEMBER;
import static com.streamarr.server.jooq.generated.enums.HouseholdRole.valueOf;
import static com.streamarr.server.jooq.generated.tables.AccountInvitation.ACCOUNT_INVITATION;
import static com.streamarr.server.jooq.generated.tables.AuthSession.AUTH_SESSION;
import static com.streamarr.server.jooq.generated.tables.DeviceRegistration.DEVICE_REGISTRATION;
import static com.streamarr.server.jooq.generated.tables.HouseholdGuard.HOUSEHOLD_GUARD;
import static com.streamarr.server.jooq.generated.tables.PasswordResetCode.PASSWORD_RESET_CODE;
import static com.streamarr.server.jooq.generated.tables.Profile.PROFILE;
import static com.streamarr.server.jooq.generated.tables.ProfileHouseholdShare.PROFILE_HOUSEHOLD_SHARE;
import static com.streamarr.server.jooq.generated.tables.ProfileManager.PROFILE_MANAGER;
import static com.streamarr.server.jooq.generated.tables.ProfileManagerInvitation.PROFILE_MANAGER_INVITATION;
import static com.streamarr.server.jooq.generated.tables.ServerSettings.SERVER_SETTINGS;
import static com.streamarr.server.jooq.generated.tables.UserAccount.USER_ACCOUNT;
import static org.jooq.impl.DSL.inline;
import static org.jooq.impl.DSL.lower;
import static org.jooq.impl.DSL.row;

import com.streamarr.server.domain.auth.AccountAuthorityFacts;
import com.streamarr.server.domain.auth.AccountShareFacts;
import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.auth.ProfileManagerEligibility;
import com.streamarr.server.domain.auth.SourceHouseholdAccess;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.exceptions.ServerSettingsMissingException;
import com.streamarr.server.jooq.generated.enums.ProfileShareStatus;
import com.streamarr.server.jooq.generated.tables.records.UserAccountRecord;
import com.streamarr.server.repositories.JooqQueryHelper;
import com.streamarr.server.repositories.Keyset;
import com.streamarr.server.repositories.PostgresTransactionLocks;
import jakarta.persistence.EntityManager;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.RequiredArgsConstructor;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.Record1;
import org.jooq.Record2;
import org.jooq.Select;
import org.jooq.SelectConditionStep;
import org.jooq.SelectOnConditionStep;
import org.jooq.TableField;
import org.jooq.impl.DSL;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@RequiredArgsConstructor
public class UserAccountRepositoryCustomImpl implements UserAccountRepositoryCustom {

  // Order keys compare bytes, so the list does too, whatever the database's collation.
  private static final Keyset<String> OWN_ACCOUNT_THEN_BY_NAME =
      Keyset.<String>builder()
          .sortValue(
              DSL.when(USER_ACCOUNT.PERSONAL_PROFILE_ID.eq(PROFILE.ID), inline(""))
                  .otherwise(lower(USER_ACCOUNT.DISPLAY_NAME).collate("C")))
          .itemId(USER_ACCOUNT.ID)
          .build();

  private final DSLContext dsl;
  private final PostgresTransactionLocks transactionLocks;
  private final EntityManager entityManager;

  @Override
  public void refresh(UserAccount account) {
    entityManager.refresh(account);
  }

  @Override
  public UUID unknownEmailLoginTarget(String email) {
    // Use the same case folding as the Account lookup. Only this pseudonym reaches the journal.
    var target =
        dsl.select(SERVER_SETTINGS.UNKNOWN_EMAIL_LOGIN_KEY, lower(DSL.val(email)))
            .from(SERVER_SETTINGS)
            .fetchOptional()
            .orElseThrow(ServerSettingsMissingException::new);
    try {
      var mac = Mac.getInstance("HmacSHA256");
      mac.init(
          new SecretKeySpec(
              target.value1().toString().getBytes(StandardCharsets.UTF_8), mac.getAlgorithm()));
      var bytes = ByteBuffer.wrap(mac.doFinal(target.value2().getBytes(StandardCharsets.UTF_8)));
      return new UUID(bytes.getLong(), bytes.getLong());
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("HMAC-SHA256 is required but unavailable.", e);
    }
  }

  @Override
  public Optional<UserAccount> findByEmailIgnoreCase(String email) {
    var query =
        dsl.selectFrom(USER_ACCOUNT).where(lower(USER_ACCOUNT.EMAIL).eq(lower(DSL.val(email))));

    return JooqQueryHelper.nativeQuery(entityManager, query, UserAccount.class).stream()
        .findFirst();
  }

  @Override
  public Map<UUID, List<Row<UserAccount>>> rowsBeyond(Map<UUID, Seek> seeksByHousehold) {
    var rows = new LinkedHashMap<UUID, List<Row<UserAccount>>>();
    seeksByHousehold.keySet().forEach(householdId -> rows.put(householdId, new ArrayList<>()));
    var keyset =
        Keyset.<String>builder()
            .sortValue(lower(USER_ACCOUNT.DISPLAY_NAME))
            .itemId(USER_ACCOUNT.ID)
            .build();
    for (var query :
        keyset.rowsBeyondEach(dsl, USER_ACCOUNT, USER_ACCOUNT.HOUSEHOLD_ID, seeksByHousehold)) {
      JooqQueryHelper.nativeRows(entityManager, query, UserAccount.class, keyset)
          .forEach(row -> rows.get(row.item().getHouseholdId()).add(row));
    }

    return rows;
  }

  @Override
  public List<Row<UserAccount>> rowsManaging(UUID profileId, Seek seek) {
    var query =
        OWN_ACCOUNT_THEN_BY_NAME.rowsBeyond(
            accountsJoinedToProfile(profileId),
            ProfileAuthorityConditions.managedBy(USER_ACCOUNT.ID),
            seek);
    return JooqQueryHelper.nativeRows(
        entityManager, query, UserAccount.class, OWN_ACCOUNT_THEN_BY_NAME);
  }

  @Override
  public Optional<Row<UserAccount>> findRowManaging(UUID profileId, UUID accountId) {
    var query =
        accountsJoinedToProfile(profileId)
            .where(ProfileAuthorityConditions.managedBy(USER_ACCOUNT.ID))
            .and(USER_ACCOUNT.ID.eq(accountId));
    return JooqQueryHelper.nativeRows(
            entityManager, query, UserAccount.class, OWN_ACCOUNT_THEN_BY_NAME)
        .stream()
        .findFirst();
  }

  private SelectOnConditionStep<Record> accountsJoinedToProfile(UUID profileId) {
    return OWN_ACCOUNT_THEN_BY_NAME
        .selectFrom(dsl, USER_ACCOUNT)
        .join(PROFILE)
        .on(PROFILE.ID.eq(profileId));
  }

  @Override
  public Optional<AccountAuthorityFacts> findAuthorityFacts(UUID accountId) {
    return authorityFacts(accountId).fetchOptional(UserAccountRepositoryCustomImpl::authorityOf);
  }

  @Override
  public Optional<AccountAuthorityFacts> lockAuthorityFacts(UUID accountId) {
    return authorityFacts(accountId)
        .forShare()
        .fetchOptional(UserAccountRepositoryCustomImpl::authorityOf);
  }

  private SelectConditionStep<Record2<Boolean, Boolean>> authorityFacts(UUID accountId) {
    return dsl.select(USER_ACCOUNT.ENABLED, USER_ACCOUNT.SERVER_ADMIN)
        .from(USER_ACCOUNT)
        .where(USER_ACCOUNT.ID.eq(accountId));
  }

  private static AccountAuthorityFacts authorityOf(Record2<Boolean, Boolean> row) {
    return new AccountAuthorityFacts(row.value1(), row.value2());
  }

  @Override
  public Optional<AccountShareFacts> lockShareFacts(UUID accountId) {
    return dsl.select(
            USER_ACCOUNT.HOUSEHOLD_ID,
            USER_ACCOUNT.HOUSEHOLD_ROLE,
            USER_ACCOUNT.PERSONAL_PROFILE_ID)
        .from(USER_ACCOUNT)
        .where(USER_ACCOUNT.ID.eq(accountId))
        .forShare()
        .fetchOptional(row ->
            new AccountShareFacts(
                row.value1(), HouseholdRole.valueOf(row.value2().name()), row.value3()));
  }

  @Override
  public Set<UUID> lockHouseholdAdminIds(UUID householdId) {
    return dsl.select(USER_ACCOUNT.ID)
        .from(USER_ACCOUNT)
        .where(USER_ACCOUNT.HOUSEHOLD_ID.eq(householdId))
        .and(USER_ACCOUNT.HOUSEHOLD_ROLE.eq(ADMIN))
        .orderBy(USER_ACCOUNT.ID)
        .forShare()
        .fetchSet(USER_ACCOUNT.ID);
  }

  @Override
  public Optional<UUID> lockSelfManagerId(UUID profileId) {
    return dsl.select(USER_ACCOUNT.ID)
        .from(USER_ACCOUNT)
        .join(PROFILE)
        .on(PROFILE.ID.eq(USER_ACCOUNT.PERSONAL_PROFILE_ID))
        .where(PROFILE.ID.eq(profileId))
        .and(PROFILE.RESTRICTED.isFalse())
        .forShare()
        .fetchOptional(USER_ACCOUNT.ID);
  }

  @Override
  public boolean mayUseHousehold(UUID accountId, UUID householdId) {
    var personalProfileShared =
        DSL.exists(
            DSL.selectOne()
                .from(PROFILE_HOUSEHOLD_SHARE)
                .where(PROFILE_HOUSEHOLD_SHARE.PROFILE_ID.eq(USER_ACCOUNT.PERSONAL_PROFILE_ID))
                .and(PROFILE_HOUSEHOLD_SHARE.HOUSEHOLD_ID.eq(householdId))
                .and(PROFILE_HOUSEHOLD_SHARE.STATUS.eq(ProfileShareStatus.ACTIVE)));
    return dsl.fetchExists(
        dsl.selectOne()
            .from(USER_ACCOUNT)
            .where(USER_ACCOUNT.ID.eq(accountId))
            .and(USER_ACCOUNT.HOUSEHOLD_ID.eq(householdId).or(personalProfileShared)));
  }

  @Override
  public List<UUID> findUsableHouseholdIds(UUID accountId) {
    var isMembership = PROFILE_HOUSEHOLD_SHARE.HOUSEHOLD_ID.eq(USER_ACCOUNT.HOUSEHOLD_ID);
    return dsl.selectDistinct(PROFILE_HOUSEHOLD_SHARE.HOUSEHOLD_ID, isMembership)
        .from(USER_ACCOUNT)
        .join(PROFILE_HOUSEHOLD_SHARE)
        .on(PROFILE_HOUSEHOLD_SHARE.PROFILE_ID.eq(USER_ACCOUNT.PERSONAL_PROFILE_ID))
        .where(USER_ACCOUNT.ID.eq(accountId))
        .and(PROFILE_HOUSEHOLD_SHARE.STATUS.eq(ProfileShareStatus.ACTIVE))
        .orderBy(isMembership.desc(), PROFILE_HOUSEHOLD_SHARE.HOUSEHOLD_ID.asc())
        .fetch(Record2::value1);
  }

  @Override
  public Set<UUID> lockByIds(Set<UUID> accountIds, Duration timeout) {
    requireActiveTransaction();
    transactionLocks.limitLockWait(timeout);
    return dsl.select(USER_ACCOUNT.ID)
        .from(USER_ACCOUNT)
        .where(USER_ACCOUNT.ID.in(accountIds))
        .orderBy(USER_ACCOUNT.ID)
        .forUpdate()
        .fetchSet(USER_ACCOUNT.ID);
  }

  /** Outside a transaction, SET LOCAL only warns and the timeout would silently not apply. */
  private static void requireActiveTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Account row locks require an active transaction.");
    }
  }

  @Override
  public boolean tryGrantServerAdmin(UUID accountId) {
    return transition(
        accountId, USER_ACCOUNT.SERVER_ADMIN, true, USER_ACCOUNT.SERVER_ADMIN.isFalse());
  }

  @Override
  public boolean tryRevokeServerAdmin(UUID accountId) {
    return transition(
        accountId, USER_ACCOUNT.SERVER_ADMIN, false, USER_ACCOUNT.SERVER_ADMIN.isTrue());
  }

  @Override
  public boolean tryPromoteToHouseholdAdmin(UUID accountId) {
    return transition(
        accountId, USER_ACCOUNT.HOUSEHOLD_ROLE, ADMIN, USER_ACCOUNT.HOUSEHOLD_ROLE.ne(ADMIN));
  }

  @Override
  public boolean tryDemoteToHouseholdMember(UUID accountId) {
    return transition(
        accountId, USER_ACCOUNT.HOUSEHOLD_ROLE, MEMBER, USER_ACCOUNT.HOUSEHOLD_ROLE.ne(MEMBER));
  }

  @Override
  public boolean tryDisable(UUID accountId) {
    return transition(accountId, USER_ACCOUNT.ENABLED, false, USER_ACCOUNT.ENABLED.isTrue());
  }

  @Override
  public boolean tryEnable(UUID accountId) {
    return transition(accountId, USER_ACCOUNT.ENABLED, true, USER_ACCOUNT.ENABLED.isFalse());
  }

  @Override
  public boolean tryRename(UUID accountId, String displayName) {
    return transition(accountId, USER_ACCOUNT.DISPLAY_NAME, displayName, DSL.trueCondition());
  }

  @Override
  public UUID replacePassword(UUID accountId, String passwordHash) {
    return dsl.update(USER_ACCOUNT)
        .set(USER_ACCOUNT.PASSWORD_HASH, passwordHash)
        .set(USER_ACCOUNT.PASSWORD_REVISION, UUID.randomUUID())
        .where(USER_ACCOUNT.ID.eq(accountId))
        .returningResult(USER_ACCOUNT.PASSWORD_REVISION)
        .fetchOptional(Record1::value1)
        .orElseThrow(() ->
            new IllegalStateException(
                "Password write for Account %s changed no row".formatted(accountId)));
  }

  private <V> boolean transition(
      UUID accountId, TableField<UserAccountRecord, V> field, V value, Condition transitionable) {
    return dsl.update(USER_ACCOUNT)
            .set(field, value)
            .where(USER_ACCOUNT.ID.eq(accountId))
            .and(transitionable)
            .execute()
        > 0;
  }

  @Override
  public Optional<UserAccount> findByIdAndReloadFromDatabase(UUID accountId) {
    var entity = entityManager.find(UserAccount.class, accountId);
    if (entity == null) {
      return Optional.empty();
    }

    entityManager.refresh(entity);
    return Optional.of(entity);
  }

  @Override
  public boolean tryTransfer(
      UUID accountId, UUID expectedHouseholdId, UUID destinationHouseholdId, HouseholdRole role) {
    return dsl.update(USER_ACCOUNT)
            .set(USER_ACCOUNT.HOUSEHOLD_ID, destinationHouseholdId)
            .set(USER_ACCOUNT.HOUSEHOLD_ROLE, valueOf(role.name()))
            .where(USER_ACCOUNT.ID.eq(accountId))
            .and(USER_ACCOUNT.HOUSEHOLD_ID.eq(expectedHouseholdId))
            .execute()
        > 0;
  }

  @Override
  public void lockSharesAndSessions(AccountTransferLockCommand transfer) {
    var profileId = transfer.personalProfileId();
    var sourceHouseholdId = transfer.sourceHouseholdId();
    var householdIds = List.of(sourceHouseholdId, transfer.destinationHouseholdId());
    lockInOrder(PROFILE_HOUSEHOLD_SHARE.ID, sharesInto(householdIds, profileId));

    var selectsProfile = AUTH_SESSION.SELECTED_PROFILE_ID.eq(profileId);
    var changed =
        transfer.sourceHouseholdAccess() == SourceHouseholdAccess.END
            ? selectsProfile.or(AUTH_SESSION.ACCOUNT_ID.eq(transfer.accountId()))
            : selectsProfile;
    lockInOrder(
        AUTH_SESSION.ID,
        changed
            .and(AUTH_SESSION.CONTEXT_HOUSEHOLD_ID.eq(sourceHouseholdId))
            .and(AUTH_SESSION.REVOKED_AT.isNull()));
  }

  private static Condition sharesInto(List<UUID> householdIds, UUID profileId) {
    return PROFILE_HOUSEHOLD_SHARE
        .PROFILE_ID
        .eq(profileId)
        .and(PROFILE_HOUSEHOLD_SHARE.HOUSEHOLD_ID.in(householdIds));
  }

  @Override
  public void lockForDeletionWithProfile(UUID accountId, UUID personalProfileId) {
    lockForDeletion(
        accountId,
        personalProfileId,
        new ProfileRows(
            PROFILE_HOUSEHOLD_SHARE.PROFILE_ID.eq(personalProfileId),
            AUTH_SESSION.SELECTED_PROFILE_ID.eq(personalProfileId)));
  }

  @Override
  public void lockForDeletionKeepingProfile(
      UUID accountId, UUID personalProfileId, List<UUID> householdIds) {
    lockForDeletion(
        accountId,
        personalProfileId,
        new ProfileRows(sharesInto(householdIds, personalProfileId), DSL.falseCondition()));
  }

  /** The Profile's shares and other people's sessions that the deletion changes. */
  private record ProfileRows(Condition shares, Condition sessions) {}

  private void lockForDeletion(UUID accountId, UUID personalProfileId, ProfileRows profileRows) {
    // A Device revocation holds the Device while its foreign key checks the acting Account, so the
    // full lock on the Account comes after the Devices.
    dsl.select(USER_ACCOUNT.ID)
        .from(USER_ACCOUNT)
        .where(USER_ACCOUNT.ID.eq(accountId))
        .forNoKeyUpdate()
        .fetch();
    lockInOrder(
        ACCOUNT_INVITATION.ID,
        ACCOUNT_INVITATION
            .ISSUER_ACCOUNT_ID
            .eq(accountId)
            .or(ACCOUNT_INVITATION.LOCAL_MANAGER_ACCOUNT_ID.eq(accountId))
            .or(ACCOUNT_INVITATION.PROFILE_ID.eq(personalProfileId)));
    lockInOrder(
        PASSWORD_RESET_CODE.ID,
        PASSWORD_RESET_CODE
            .ACCOUNT_ID
            .eq(accountId)
            .or(PASSWORD_RESET_CODE.ISSUER_ACCOUNT_ID.eq(accountId)));
    lockInOrder(
        PROFILE_MANAGER_INVITATION.ID,
        PROFILE_MANAGER_INVITATION
            .INVITER_ACCOUNT_ID
            .eq(accountId)
            .or(PROFILE_MANAGER_INVITATION.RECIPIENT_ACCOUNT_ID.eq(accountId))
            .or(PROFILE_MANAGER_INVITATION.PROFILE_ID.eq(personalProfileId)));
    lockInOrder(
        PROFILE_MANAGER.ID,
        PROFILE_MANAGER
            .ACCOUNT_ID
            .eq(accountId)
            .or(PROFILE_MANAGER.PROFILE_ID.eq(personalProfileId)));
    var requestedShares = PROFILE_HOUSEHOLD_SHARE.REQUESTED_BY_ACCOUNT_ID.eq(accountId);
    lockInOrder(PROFILE_HOUSEHOLD_SHARE.ID, profileRows.shares().or(requestedShares));
    lockInOrder(
        DEVICE_REGISTRATION.ID,
        DEVICE_REGISTRATION
            .AUTHORIZING_ACCOUNT_ID
            .eq(accountId)
            .or(DEVICE_REGISTRATION.REVOKED_BY_ACCOUNT_ID.eq(accountId)));
    lockInOrder(USER_ACCOUNT.ID, USER_ACCOUNT.ID.eq(accountId));
    lockInOrder(AUTH_SESSION.ID, profileRows.sessions().or(AUTH_SESSION.ACCOUNT_ID.eq(accountId)));

    var householdIds =
        DSL.select(PROFILE_HOUSEHOLD_SHARE.HOUSEHOLD_ID)
            .from(PROFILE_HOUSEHOLD_SHARE)
            .where(PROFILE_HOUSEHOLD_SHARE.PROFILE_ID.eq(personalProfileId).or(requestedShares))
            .union(managedHomes(accountId, personalProfileId))
            .union(managersHouseholds(accountId, personalProfileId));
    lockInOrder(HOUSEHOLD_GUARD.HOUSEHOLD_ID, HOUSEHOLD_GUARD.HOUSEHOLD_ID.in(householdIds));
  }

  private static Select<Record1<UUID>> managedHomes(UUID accountId, UUID personalProfileId) {
    var managedProfileIds =
        DSL.select(PROFILE_MANAGER.PROFILE_ID)
            .from(PROFILE_MANAGER)
            .where(PROFILE_MANAGER.ACCOUNT_ID.eq(accountId));
    return DSL.select(PROFILE.HOUSEHOLD_ID)
        .from(PROFILE)
        .where(PROFILE.ID.eq(personalProfileId).or(PROFILE.ID.in(managedProfileIds)));
  }

  private static Select<Record1<UUID>> managersHouseholds(UUID accountId, UUID personalProfileId) {
    var managerIds =
        DSL.select(PROFILE_MANAGER.ACCOUNT_ID)
            .from(PROFILE_MANAGER)
            .where(PROFILE_MANAGER.PROFILE_ID.eq(personalProfileId));
    return DSL.select(USER_ACCOUNT.HOUSEHOLD_ID)
        .from(USER_ACCOUNT)
        .where(USER_ACCOUNT.ID.eq(accountId).or(USER_ACCOUNT.ID.in(managerIds)));
  }

  private void lockInOrder(TableField<?, UUID> id, Condition condition) {
    dsl.select(id).from(id.getTable()).where(condition).orderBy(id).forUpdate().fetch();
  }

  @Override
  public boolean tryDelete(UUID accountId, UUID expectedHouseholdId) {
    return dsl.deleteFrom(USER_ACCOUNT)
            .where(USER_ACCOUNT.ID.eq(accountId))
            .and(USER_ACCOUNT.HOUSEHOLD_ID.eq(expectedHouseholdId))
            .execute()
        > 0;
  }

  @Override
  public boolean lockIfCredentialsUnchanged(UUID accountId, String expectedPasswordHash) {
    return lockWhere(
        USER_ACCOUNT
            .ID
            .eq(accountId)
            .and(USER_ACCOUNT.PASSWORD_HASH.eq(expectedPasswordHash))
            .and(USER_ACCOUNT.ENABLED.isTrue()));
  }

  @Override
  public boolean tryLockEnabledServerAdmin(UUID accountId) {
    return lockWhere(
        USER_ACCOUNT
            .ID
            .eq(accountId)
            .and(USER_ACCOUNT.ENABLED.isTrue())
            .and(USER_ACCOUNT.SERVER_ADMIN.isTrue()));
  }

  @Override
  public void lockById(UUID accountId) {
    lockWhere(USER_ACCOUNT.ID.eq(accountId));
  }

  /** One row lock, taken only while the condition still holds; false means nothing was locked. */
  private boolean lockWhere(Condition condition) {
    return dsl.select(USER_ACCOUNT.ID)
        .from(USER_ACCOUNT)
        .where(condition)
        .forUpdate()
        .fetchOptional()
        .isPresent();
  }

  @Override
  public Optional<HouseholdRole> roleForNewAccount(UUID householdId, HouseholdRole requestedRole) {
    var locked =
        dsl.select(HOUSEHOLD_GUARD.HOUSEHOLD_ID)
            .from(HOUSEHOLD_GUARD)
            .where(HOUSEHOLD_GUARD.HOUSEHOLD_ID.eq(householdId))
            .forUpdate()
            .fetchOptional()
            .isPresent();
    if (!locked) {
      return Optional.empty();
    }

    var householdHasAccount =
        dsl.fetchExists(
            dsl.selectOne().from(USER_ACCOUNT).where(USER_ACCOUNT.HOUSEHOLD_ID.eq(householdId)));
    return Optional.of(householdHasAccount ? requestedRole : HouseholdRole.ADMIN);
  }

  @Override
  public Optional<UUID> lockAccountThatMayAcceptManagement(UUID profileId, String email) {
    var ownProfile = PROFILE.as("invitee_profile");
    return dsl.select(USER_ACCOUNT.ID)
        .from(USER_ACCOUNT)
        .join(ownProfile)
        .on(ownProfile.ID.eq(USER_ACCOUNT.PERSONAL_PROFILE_ID))
        .where(lower(USER_ACCOUNT.EMAIL).eq(lower(DSL.val(email))))
        .and(ownProfile.RESTRICTED.isFalse())
        .and(USER_ACCOUNT.PERSONAL_PROFILE_ID.ne(profileId))
        .andNotExists(
            DSL.selectOne()
                .from(PROFILE_MANAGER)
                .where(PROFILE_MANAGER.ACCOUNT_ID.eq(USER_ACCOUNT.ID))
                .and(PROFILE_MANAGER.PROFILE_ID.eq(profileId)))
        .forShare()
        .of(ownProfile)
        .fetchOptional(USER_ACCOUNT.ID);
  }

  @Override
  public boolean isEligibleProfileManager(
      UUID accountId, UUID householdId, ProfileManagerEligibility eligibility) {
    var eligible =
        USER_ACCOUNT
            .ID
            .eq(accountId)
            .and(USER_ACCOUNT.HOUSEHOLD_ID.eq(householdId))
            .and(PROFILE.RESTRICTED.isFalse());
    if (eligibility == ProfileManagerEligibility.HOUSEHOLD_ADMIN) {
      eligible = eligible.and(USER_ACCOUNT.HOUSEHOLD_ROLE.eq(ADMIN));
    }

    return dsl.fetchExists(
        dsl.selectOne()
            .from(USER_ACCOUNT)
            .join(PROFILE)
            .on(PROFILE.ID.eq(USER_ACCOUNT.PERSONAL_PROFILE_ID))
            .where(eligible));
  }
}
