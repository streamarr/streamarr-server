package com.streamarr.server.repositories.auth;

import static com.streamarr.server.jooq.generated.tables.ServerSettings.SERVER_SETTINGS;
import static com.streamarr.server.jooq.generated.tables.UserAccount.USER_ACCOUNT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.exceptions.ServerSettingsMissingException;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.ProfileCastSupport;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("User Account Repository Integration Tests")
class UserAccountRepositoryIT extends AbstractIntegrationTest
    implements UserAccountRepositoryContract {

  @Autowired private UserAccountRepository repository;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private ProfileCastSupport cast;
  @Autowired private DSLContext dsl;
  @Autowired private TransactionTemplate transactions;

  private final List<UUID> accounts = new ArrayList<>();
  private final List<TestIdentity> identities = new ArrayList<>();

  @AfterEach
  void tearDown() {
    accounts.forEach(authTestSupport::deleteAccount);
    identities.reversed().forEach(authTestSupport::deleteIdentity);
  }

  @Override
  public UserAccountRepository repository() {
    return repository;
  }

  @Override
  public UserAccount createHouseholdAdmin() {
    return track(authTestSupport.createIdentity()).account();
  }

  @Override
  public UserAccount createServerAdmin(boolean enabled) {
    var admin = track(authTestSupport.createAdminIdentity());
    cast.enable(admin, enabled);
    return admin.account();
  }

  @Override
  public UserAccount createHouseholdMemberBeside(UserAccount account) {
    var householdOf =
        identities.stream()
            .filter(identity -> identity.account().getId().equals(account.getId()))
            .findFirst()
            .orElseThrow();
    return track(authTestSupport.createHouseholdMemberIdentity(householdOf)).account();
  }

  @Test
  @DisplayName("Should read no Accounts when no Households are requested")
  void shouldReadNoAccountsWhenNoHouseholdsAreRequested() {
    assertThat(repository.rowsBeyond(Map.of())).isEmpty();
  }

  @Test
  @DisplayName("Should give each Account its own password revision when the Account is created")
  void shouldGiveEachAccountItsOwnPasswordRevisionWhenAccountIsCreated() {
    var first = createAccount();
    var second = createAccount();

    assertThat(List.of(revisionOf(first), revisionOf(second)))
        .doesNotContainNull()
        .doesNotHaveDuplicates();
  }

  @Test
  @DisplayName("Should refuse an Account when its password revision is missing")
  void shouldRefuseAccountWhenItsPasswordRevisionIsMissing() {
    var account = repository.findById(createAccount()).orElseThrow();
    account.setPasswordRevision(null);

    assertThatThrownBy(() -> repository.saveAndFlush(account))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  private UUID createAccount() {
    var account = authTestSupport.createAccount();
    accounts.add(account.getId());
    return account.getId();
  }

  private UUID revisionOf(UUID accountId) {
    return dsl.select(USER_ACCOUNT.PASSWORD_REVISION)
        .from(USER_ACCOUNT)
        .where(USER_ACCOUNT.ID.eq(accountId))
        .fetchSingle(USER_ACCOUNT.PASSWORD_REVISION);
  }

  @Test
  @DisplayName("Should fail without a new password revision when the Account does not exist")
  void shouldFailWithoutNewPasswordRevisionWhenAccountDoesNotExist() {
    var missing = UUID.randomUUID();

    assertThatThrownBy(() -> repository.replacePassword(missing, "hash"))
        .isInstanceOf(InvalidDataAccessApiUsageException.class)
        .hasMessageContaining(missing.toString());
  }

  @Test
  @DisplayName(
      "Should start a new password revision and change nothing else when a password is replaced")
  void shouldStartNewPasswordRevisionAndChangeNothingElseWhenPasswordIsReplaced() {
    var before = repository.findById(createAccount()).orElseThrow();
    var bystander = repository.findById(createAccount()).orElseThrow();

    var revision =
        transactions.execute(_ -> repository.replacePassword(before.getId(), "a new hash"));

    var after = repository.findById(before.getId()).orElseThrow();
    assertThat(revision).isNotNull().isNotEqualTo(before.getPasswordRevision());
    assertThat(after.getPasswordRevision()).isEqualTo(revision);
    assertThat(after.getPasswordHash()).isEqualTo("a new hash");
    assertThat(after)
        .usingRecursiveComparison()
        .ignoringFields("passwordHash", "passwordRevision", "lastModifiedBy", "lastModifiedOn")
        .isEqualTo(before);
    assertThat(repository.findById(bystander.getId()).orElseThrow())
        .usingRecursiveComparison()
        .isEqualTo(bystander);
  }

  @Test
  @DisplayName("Should give an unknown email one login target when only its letter case differs")
  void shouldGiveUnknownEmailOneLoginTargetWhenOnlyItsLetterCaseDiffers() {
    // PostgreSQL lowers U+0130 to i, as the Account lookup does. Java adds a combining dot.
    var spellings = List.of("issue@example.com", "ISSUE@Example.COM", "\u0130ssue@example.com");

    assertThat(spellings.stream().map(repository::unknownEmailLoginTarget).distinct()).hasSize(1);
  }

  @Test
  @DisplayName("Should give each unknown email its own login target when the addresses differ")
  void shouldGiveEachUnknownEmailItsOwnLoginTargetWhenAddressesDiffer() {
    assertThat(repository.unknownEmailLoginTarget("one@example.com"))
        .isNotEqualTo(repository.unknownEmailLoginTarget("two@example.com"));
  }

  @Test
  @DisplayName("Should give an unknown email another login target when the server key differs")
  void shouldGiveUnknownEmailAnotherLoginTargetWhenServerKeyDiffers() {
    var target = repository.unknownEmailLoginTarget("one@example.com");

    var underAnotherKey =
        transactions.execute(transaction -> {
          transaction.setRollbackOnly();
          dsl.update(SERVER_SETTINGS)
              .set(SERVER_SETTINGS.UNKNOWN_EMAIL_LOGIN_KEY, UUID.randomUUID())
              .execute();
          return repository.unknownEmailLoginTarget("one@example.com");
        });

    assertThat(underAnotherKey).isNotEqualTo(target);
    assertThat(repository.unknownEmailLoginTarget("one@example.com")).isEqualTo(target);
  }

  @Test
  @DisplayName("Should name the missing server settings when an unknown email has no server key")
  void shouldNameMissingServerSettingsWhenUnknownEmailHasNoServerKey() {
    transactions.executeWithoutResult(transaction -> {
      transaction.setRollbackOnly();
      dsl.deleteFrom(SERVER_SETTINGS).execute();

      assertThatThrownBy(() -> repository.unknownEmailLoginTarget("one@example.com"))
          .isInstanceOf(ServerSettingsMissingException.class);
    });
  }

  @Test
  @DisplayName(
      "Should turn a capital I with a dot into i and keep a dotless i when the database lowers an email")
  void shouldTurnCapitalIWithDotIntoIAndKeepDotlessIWhenDatabaseLowersEmail() {
    var lowered =
        dsl.select(DSL.lower(DSL.val("\u0130")), DSL.lower(DSL.val("\u0131"))).fetchSingle();

    assertThat(List.of(lowered.value1(), lowered.value2()))
        .as(
            "The email case tests in AuthEndpointsIT and CredentialCeremonyEndpointsIT rely on"
                + " this database's lower() turning U+0130 into i and keeping U+0131; its locale"
                + " or collation folds them differently")
        .containsExactly("i", "\u0131");
  }

  private TestIdentity track(TestIdentity identity) {
    identities.add(identity);
    return identity;
  }
}
