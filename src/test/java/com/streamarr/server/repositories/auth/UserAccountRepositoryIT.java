package com.streamarr.server.repositories.auth;

import static com.streamarr.server.jooq.generated.tables.UserAccount.USER_ACCOUNT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupportConfig;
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
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.InvalidDataAccessApiUsageException;

@Tag("IntegrationTest")
@DisplayName("User Account Repository Integration Tests")
@Import(AuthTestSupportConfig.class)
class UserAccountRepositoryIT extends AbstractIntegrationTest {

  @Autowired private UserAccountRepository repository;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private DSLContext dsl;

  private final List<UUID> accounts = new ArrayList<>();

  @AfterEach
  void deleteAccounts() {
    accounts.forEach(authTestSupport::deleteAccount);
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
}
