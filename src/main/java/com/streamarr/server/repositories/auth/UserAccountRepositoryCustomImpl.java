package com.streamarr.server.repositories.auth;

import static com.streamarr.server.jooq.generated.enums.HouseholdRole.ADMIN;
import static com.streamarr.server.jooq.generated.enums.HouseholdRole.MEMBER;
import static com.streamarr.server.jooq.generated.enums.HouseholdRole.valueOf;
import static com.streamarr.server.jooq.generated.tables.HouseholdGuard.HOUSEHOLD_GUARD;
import static com.streamarr.server.jooq.generated.tables.Profile.PROFILE;
import static com.streamarr.server.jooq.generated.tables.ProfileHouseholdShare.PROFILE_HOUSEHOLD_SHARE;
import static com.streamarr.server.jooq.generated.tables.ServerSettings.SERVER_SETTINGS;
import static com.streamarr.server.jooq.generated.tables.UserAccount.USER_ACCOUNT;
import static org.jooq.impl.DSL.lower;
import static org.jooq.impl.DSL.row;

import com.streamarr.server.domain.auth.AccountAuthorityFacts;
import com.streamarr.server.domain.auth.AccountShareFacts;
import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.auth.ProfileManagerEligibility;
import com.streamarr.server.domain.auth.RecoveryCode;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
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
import org.jooq.Record1;
import org.jooq.Record2;
import org.jooq.Records;
import org.jooq.SelectConditionStep;
import org.jooq.TableField;
import org.jooq.impl.DSL;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@RequiredArgsConstructor
public class UserAccountRepositoryCustomImpl implements UserAccountRepositoryCustom {

  private final DSLContext dsl;
  private final PostgresTransactionLocks transactionLocks;
  private final EntityManager entityManager;

  @Override
  public void refresh(UserAccount account) {
    entityManager.refresh(account);
  }

  @Override
  public UUID unresolvedLoginTarget(String email) {
    // Use the same case folding as the Account lookup. Only this pseudonym reaches the journal.
    var target =
        dsl.select(SERVER_SETTINGS.UNRESOLVED_LOGIN_KEY, lower(DSL.val(email)))
            .from(SERVER_SETTINGS)
            .fetchSingle();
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
  public Optional<RecoveryCode> findRecoveryCode(String publicId) {
    return dsl.select(USER_ACCOUNT.ID, USER_ACCOUNT.RECOVERY_ID, USER_ACCOUNT.RECOVERY_DIGEST)
        .from(USER_ACCOUNT)
        .where(USER_ACCOUNT.RECOVERY_PUBLIC_ID.eq(publicId))
        .fetchOptional(Records.mapping(RecoveryCode::new));
  }

  @Override
  public void replaceRecoveryCode(UUID accountId, String publicId, byte[] digest) {
    var updated =
        dsl.update(USER_ACCOUNT)
            .set(USER_ACCOUNT.RECOVERY_ID, UUID.randomUUID())
            .set(USER_ACCOUNT.RECOVERY_PUBLIC_ID, publicId)
            .set(USER_ACCOUNT.RECOVERY_DIGEST, digest)
            .where(USER_ACCOUNT.ID.eq(accountId))
            .execute();
    if (updated != 1) {
      throw new IllegalStateException("Recovery code write for locked Account changed no row");
    }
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
