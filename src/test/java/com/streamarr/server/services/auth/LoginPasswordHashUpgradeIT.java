package com.streamarr.server.services.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.config.security.PasswordEncoderConfig;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.properties.Argon2Properties;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.CredentialAttemptSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

@Tag("IntegrationTest")
@DisplayName("Login Password Hash Upgrade Integration Tests")
class LoginPasswordHashUpgradeIT extends AbstractIntegrationTest {

  private static final Argon2Properties WEAKER_THAN_CONFIGURED =
      Argon2Properties.builder().memoryKib(1024).iterations(1).parallelism(1).build();

  @Autowired private LoginService loginService;
  @Autowired private PasswordEncoder passwordEncoder;
  @Autowired private UserAccountRepository userAccountRepository;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private JdbcTemplate jdbcTemplate;

  private final CredentialAttemptSource source = new CredentialAttemptSource();
  private UserAccount account;

  @BeforeEach
  void createAccountWithWeakHash() {
    var weakEncoder = new PasswordEncoderConfig().passwordEncoder(WEAKER_THAN_CONFIGURED);
    account =
        authTestSupport.createAccount(
            builder -> builder.passwordHash(weakEncoder.encode(authTestSupport.password())));
  }

  @AfterEach
  void deleteAccountAndAttempts() {
    source.deleteAttempts(jdbcTemplate);
    if (account != null) {
      authTestSupport.deleteAccount(account.getId());
    }
  }

  // Asserts booleans, so a failure prints no hash.
  @Test
  @DisplayName(
      "Should store a stronger hash under the same password revision when the stored hash is weaker"
          + " than configured")
  void shouldStoreStrongerHashUnderSamePasswordRevisionWhenStoredHashIsWeakerThanConfigured() {
    var before = storedAccount();
    assertThat(passwordEncoder.upgradeEncoding(before.getPasswordHash()))
        .as("the stored hash is weaker than configured")
        .isTrue();

    loginService.login(
        LoginCommand.builder()
            .email(account.getEmail())
            .password(authTestSupport.password())
            .deviceName("hash-upgrade")
            .ipAddress(source.address())
            .build());

    var after = storedAccount();
    assertThat(passwordEncoder.upgradeEncoding(after.getPasswordHash()))
        .as("the login left a hash that is weaker than configured")
        .isFalse();
    assertThat(passwordEncoder.matches(authTestSupport.password(), after.getPasswordHash()))
        .as("the stored hash belongs to the password")
        .isTrue();
    assertThat(after.getPasswordRevision()).isEqualTo(before.getPasswordRevision());
  }

  private UserAccount storedAccount() {
    return userAccountRepository.findById(account.getId()).orElseThrow();
  }
}
