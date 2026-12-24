package com.streamarr.server.services.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.auth.AuthSession;
import com.streamarr.server.domain.auth.CredentialAttemptMetadata;
import com.streamarr.server.domain.auth.CredentialAttemptResult;
import com.streamarr.server.domain.auth.CredentialKind;
import com.streamarr.server.domain.auth.SessionRevocationReason;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.DeviceBoundSessionException;
import com.streamarr.server.exceptions.InvalidCredentialsException;
import com.streamarr.server.exceptions.TooManyCredentialAttemptsException;
import com.streamarr.server.exceptions.TooManyLoginAttemptsException;
import com.streamarr.server.fakes.FakeAuthSessionRepository;
import com.streamarr.server.fakes.FakeCredentialAttemptRepository;
import com.streamarr.server.fakes.FakeProfileRepository;
import com.streamarr.server.fakes.FakeRefreshTokenRepository;
import com.streamarr.server.fakes.FakeUserAccountRepository;
import com.streamarr.server.fixtures.AccountFixture;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.UnusableSession;
import com.streamarr.server.properties.AuthTokenProperties;
import com.streamarr.server.support.TokenTestSupport;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.security.crypto.password.PasswordEncoder;

@Tag("UnitTest")
@DisplayName("Password Change Service Tests")
class PasswordChangeServiceTest {

  private final FakeUserAccountRepository accountRepository = new FakeUserAccountRepository();
  private final FakeAuthSessionRepository sessionRepository = new FakeAuthSessionRepository();
  private final FakeRefreshTokenRepository tokenRepository = new FakeRefreshTokenRepository();
  private final PasswordEncoder passwordEncoder = new TestPasswordEncoder();
  private final Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
  private final FakeCredentialAttemptRepository credentialAttempts =
      new FakeCredentialAttemptRepository();
  private final RefreshTokenService refreshTokenService =
      new RefreshTokenService(
          sessionRepository,
          tokenRepository,
          AuthTokenProperties.builder()
              .refreshTokenTtl(Duration.ofDays(30))
              .rotationGrace(Duration.ofSeconds(30))
              .build(),
          clock,
          new TokenReuseRevoker(
              new TokenReuseRevocationWriter(sessionRepository, tokenRepository)));
  private final PasswordChangeCompletionService completionService =
      new PasswordChangeCompletionService(
          accountRepository,
          new FakeProfileRepository(),
          sessionRepository,
          tokenRepository,
          refreshTokenService,
          clock);
  private final PasswordChangeService service = serviceHashingWith(passwordEncoder);
  private final KnownClientTokenService knownClientTokens =
      TokenTestSupport.knownClientTokens(clock);
  private final LoginService loginService =
      new LoginService(
          accountRepository,
          new LoginCompletionService(accountRepository, refreshTokenService),
          passwordEncoder,
          credentialAttempts.gate(clock),
          new PasswordTimingEqualizer(passwordEncoder),
          knownClientTokens);

  @Test
  @DisplayName("Should reject a password change when the identity is device-bound")
  void shouldRejectPasswordChangeWhenIdentityIsDeviceBound() {
    var identity =
        AuthenticatedIdentityFixture.accountScopedBuilder()
            .registrationId(Optional.of(UUID.randomUUID()))
            .build();
    var command = commandBuilder().build();

    assertThatThrownBy(() -> service.changePassword(identity, command))
        .isInstanceOf(DeviceBoundSessionException.class);
  }

  @Test
  @DisplayName("Should fail closed without issuing a token when account is missing")
  void shouldFailClosedWithoutIssuingTokenWhenAccountMissing() {
    var missing = UUID.randomUUID();
    var caller = sessionRepository.save(AuthSession.builder().accountId(missing).build());
    var identity = identity(missing, caller.getId());
    var command = commandBuilder().build();

    assertThatThrownBy(() -> service.changePassword(identity, command))
        .isInstanceOf(AuthenticationRequiredException.class);
    assertThat(credentialAttempts.attempts()).isEmpty();
    assertThat(tokenRepository.findAll()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(UnusableSession.class)
  @DisplayName("Should check no password when the caller's session cannot change it")
  void shouldCheckNoPasswordWhenCallerSessionCannotChangeIt(UnusableSession unusable) {
    var currentPassword = UUID.randomUUID().toString();
    var account =
        accountRepository.save(
            AccountFixture.defaultAccountBuilder()
                .passwordHash(passwordEncoder.encode(currentPassword))
                .build());
    var identity = identity(account.getId(), unusable.saveFor(account.getId(), sessionRepository));
    var command = commandBuilder().currentPassword(currentPassword).build();

    assertThatThrownBy(() -> service.changePassword(identity, command))
        .isInstanceOf(AuthenticationRequiredException.class);
    assertThat(credentialAttempts.attempts()).isEmpty();
  }

  @Test
  @DisplayName("Should change nothing when the caller's session ends during the password check")
  void shouldChangeNothingWhenCallersSessionEndsDuringPasswordCheck() {
    var account = saveAccountWithPassword("current password");
    var caller = sessionRepository.save(AuthSession.builder().accountId(account.getId()).build());
    var hashBefore = account.getPasswordHash();
    var revisionBefore = account.getPasswordRevision();
    var signingOutDuringCheck =
        new TestPasswordEncoder() {
          @Override
          public boolean matches(CharSequence rawPassword, String encodedPassword) {
            sessionRepository.revoke(
                caller.getId(), SessionRevocationReason.LOGOUT, clock.instant());
            return super.matches(rawPassword, encodedPassword);
          }
        };
    var interrupted = serviceCheckingWith(signingOutDuringCheck);
    var identity = identity(account.getId(), caller.getId());
    var command = commandBuilder().currentPassword("current password").build();

    assertThatThrownBy(() -> interrupted.changePassword(identity, command))
        .isInstanceOf(AuthenticationRequiredException.class);

    assertThat(credentialAttempts.attempts())
        .as("the password itself was right")
        .singleElement()
        .extracting(FakeCredentialAttemptRepository.AttemptSnapshot::result)
        .isEqualTo(CredentialAttemptResult.SUCCEEDED);
    var after = accountRepository.findById(account.getId()).orElseThrow();
    assertThat(after.getPasswordHash()).isEqualTo(hashBefore);
    assertThat(after.getPasswordRevision()).isEqualTo(revisionBefore);
    assertThat(sessionRepository.findAll()).hasSize(1);
    assertThat(tokenRepository.findAll()).isEmpty();
  }

  @Test
  @DisplayName("Should keep the selected Profile when the password changes")
  void shouldKeepSelectedProfileWhenPasswordChanges() {
    var account = saveAccountWithPassword("current password");
    var profileId = UUID.randomUUID();
    var caller =
        sessionRepository.save(
            AuthSession.builder().accountId(account.getId()).selectedProfileId(profileId).build());
    var command = commandBuilder().currentPassword("current password").build();

    var result = service.changePassword(identity(account.getId(), caller.getId()), command);

    assertThat(result.session().getId()).isNotEqualTo(caller.getId());
    assertThat(result.session().getSelectedProfileId()).isEqualTo(profileId);
  }

  @Test
  @DisplayName("Should admit a login at once when the password changes after five failed logins")
  void shouldAdmitLoginAtOnceWhenPasswordChangesAfterFiveFailedLogins() {
    var account = saveAccountWithPassword("current password");
    var wrong = loginTo(account).password("wrong").build();
    useUpLoginLimit(wrong);
    assertThatThrownBy(() -> loginService.login(wrong))
        .isInstanceOf(TooManyLoginAttemptsException.class);

    changePassword(account, "a new password");

    var correct = loginTo(account).password("a new password").build();
    assertThat(loginService.login(correct).account().getId()).isEqualTo(account.getId());
  }

  @Test
  @DisplayName("Should end earlier known-client tokens when the password changes")
  void shouldEndEarlierKnownClientTokensWhenPasswordChanges() {
    var account = saveAccountWithPassword("current password");
    var earlier = knownClientTokens.issueFor(account).value();

    var changed = changePassword(account, "a new password");

    var current = knownClientTokens.issueFor(changed.account()).value();
    useUpLoginLimit(loginTo(account).password("wrong").build());
    var correct = loginTo(account).password("a new password");
    var withEarlier = correct.knownClientTokens(List.of(earlier)).build();
    var withCurrent = correct.knownClientTokens(List.of(current)).build();
    assertThatThrownBy(() -> loginService.login(withEarlier))
        .isInstanceOf(TooManyLoginAttemptsException.class);
    assertThat(loginService.login(withCurrent).account().getId()).isEqualTo(account.getId());
  }

  private UserAccount saveAccountWithPassword(String password) {
    return accountRepository.save(
        AccountFixture.defaultAccountBuilder()
            .passwordHash(passwordEncoder.encode(password))
            .build());
  }

  private PasswordChangeResult changePassword(UserAccount account, String newPassword) {
    var caller = sessionRepository.save(AuthSession.builder().accountId(account.getId()).build());
    var command =
        commandBuilder().currentPassword("current password").newPassword(newPassword).build();
    return service.changePassword(identity(account.getId(), caller.getId()), command);
  }

  private static LoginCommand.LoginCommandBuilder loginTo(UserAccount account) {
    return LoginCommand.builder().email(account.getEmail()).ipAddress("192.0.2.22");
  }

  private void useUpLoginLimit(LoginCommand wrong) {
    for (var i = 0; i < 5; i++) {
      assertThatThrownBy(() -> loginService.login(wrong))
          .isInstanceOf(InvalidCredentialsException.class);
    }
  }

  @Test
  @DisplayName("Should reject a password change when the account is disabled")
  void shouldRejectPasswordChangeWhenAccountDisabled() {
    var currentPassword = UUID.randomUUID().toString();
    var originalPasswordHash = passwordEncoder.encode(currentPassword);
    var account =
        accountRepository.save(
            AccountFixture.defaultAccountBuilder()
                .passwordHash(originalPasswordHash)
                .enabled(false)
                .build());
    var caller =
        sessionRepository.save(
            AuthSession.builder().accountId(account.getId()).deviceName("caller").build());
    var identity = identity(account.getId(), caller.getId());
    var command = commandBuilder().currentPassword(currentPassword).build();

    assertThatThrownBy(() -> service.changePassword(identity, command))
        .isInstanceOf(InvalidCredentialsException.class);
    assertThat(accountRepository.findById(account.getId()).orElseThrow().getPasswordHash())
        .isEqualTo(originalPasswordHash);
    assertThat(tokenRepository.findAll()).isEmpty();
  }

  @Test
  @DisplayName("Should fail closed without changing the password when the encoder returns no hash")
  void shouldFailClosedWithoutChangingThePasswordWhenTheEncoderReturnsNoHash() {
    var currentPassword = UUID.randomUUID().toString();
    var originalPasswordHash = passwordEncoder.encode(currentPassword);
    var account =
        accountRepository.save(
            AccountFixture.defaultAccountBuilder().passwordHash(originalPasswordHash).build());
    var caller =
        sessionRepository.save(
            AuthSession.builder().accountId(account.getId()).deviceName("caller").build());
    var identity = identity(account.getId(), caller.getId());
    var command = commandBuilder().currentPassword(currentPassword).build();
    var hashlessService = serviceHashingWith(new HashlessPasswordEncoder());

    assertThatThrownBy(() -> hashlessService.changePassword(identity, command))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("The password encoder returned no hash");
    assertThat(accountRepository.findById(account.getId()).orElseThrow().getPasswordHash())
        .isEqualTo(originalPasswordHash);
    assertThat(tokenRepository.findAll()).isEmpty();
  }

  @Test
  @DisplayName("Should refuse the password change when the journal blocks the attempt")
  void shouldRefusePasswordChangeWhenJournalBlocksAttempt() {
    var currentPassword = UUID.randomUUID().toString();
    var account =
        accountRepository.save(
            AccountFixture.defaultAccountBuilder()
                .passwordHash(passwordEncoder.encode(currentPassword))
                .build());
    var caller =
        sessionRepository.save(
            AuthSession.builder().accountId(account.getId()).deviceName("caller").build());
    var identity = identity(account.getId(), caller.getId());
    credentialAttempts.rejectReservations(Duration.ofMinutes(15));

    var correctCommand = commandBuilder().currentPassword(currentPassword).build();

    assertThatThrownBy(() -> service.changePassword(identity, correctCommand))
        .isInstanceOf(TooManyCredentialAttemptsException.class);
    assertThat(tokenRepository.findAll()).isEmpty();
  }

  @Test
  @DisplayName("Should share the Account budget when reauthentication and password changes fail")
  void shouldShareAccountBudgetWhenReauthenticationAndPasswordChangesFail() {
    var hash = passwordEncoder.encode("current password");
    var account =
        accountRepository.save(AccountFixture.defaultAccountBuilder().passwordHash(hash).build());
    var caller = sessionRepository.save(AuthSession.builder().accountId(account.getId()).build());
    var identity = identity(account.getId(), caller.getId());
    var reauthentication =
        new ReauthenticationService(
            accountRepository, sessionRepository, verifierUsing(passwordEncoder));
    var wrongReauth =
        ReauthenticationCommand.builder().password("wrong").ipAddress("192.0.2.22").build();
    for (var i = 0; i < 2; i++) {
      assertThatThrownBy(() -> reauthentication.reauthenticate(identity, wrongReauth))
          .isInstanceOf(InvalidCredentialsException.class);
    }

    for (var i = 0; i < 3; i++) {
      var wrongChange = commandBuilder().currentPassword("wrong").build();
      assertThatThrownBy(() -> service.changePassword(identity, wrongChange))
          .isInstanceOf(InvalidCredentialsException.class);
    }

    var correctChange = commandBuilder().currentPassword("current password").build();
    var correctReauth =
        ReauthenticationCommand.builder()
            .password("current password")
            .ipAddress("192.0.2.22")
            .build();
    assertThatThrownBy(() -> service.changePassword(identity, correctChange))
        .isInstanceOf(TooManyCredentialAttemptsException.class);
    assertThatThrownBy(() -> reauthentication.reauthenticate(identity, correctReauth))
        .isInstanceOf(TooManyCredentialAttemptsException.class);
    assertThat(credentialAttempts.attempts()).hasSize(5);
    assertThat(accountRepository.findById(account.getId()).orElseThrow().getPasswordHash())
        .isEqualTo(hash);
    assertThat(tokenRepository.findAll()).isEmpty();
  }

  private ChangePasswordCommand.ChangePasswordCommandBuilder commandBuilder() {
    return ChangePasswordCommand.builder()
        .currentPassword(UUID.randomUUID().toString())
        .newPassword(UUID.randomUUID().toString())
        .ipAddress("192.0.2.22");
  }

  private AuthenticatedIdentity identity(UUID accountId, UUID sessionId) {
    return AuthenticatedIdentityFixture.accountScopedBuilder()
        .accountId(accountId)
        .authSessionId(sessionId)
        .build();
  }

  private PasswordChangeService serviceCheckingWith(PasswordEncoder checkingEncoder) {
    return new PasswordChangeService(
        accountRepository,
        sessionRepository,
        completionService,
        verifierUsing(checkingEncoder),
        passwordEncoder);
  }

  private PasswordChangeService serviceHashingWith(PasswordEncoder hashingEncoder) {
    return new PasswordChangeService(
        accountRepository,
        sessionRepository,
        completionService,
        verifierUsing(passwordEncoder),
        hashingEncoder);
  }

  private AccountPasswordVerifier verifierUsing(PasswordEncoder encoder) {
    return new AccountPasswordVerifier(
        encoder, new PasswordTimingEqualizer(encoder), credentialAttempts.gate(clock));
  }

  private static class TestPasswordEncoder implements PasswordEncoder {

    @Override
    public String encode(CharSequence rawPassword) {
      return "encoded:" + rawPassword;
    }

    @Override
    public boolean matches(CharSequence rawPassword, String encodedPassword) {
      return encode(rawPassword).equals(encodedPassword);
    }
  }

  private static final class HashlessPasswordEncoder implements PasswordEncoder {

    @Override
    public String encode(CharSequence rawPassword) {
      return null;
    }

    @Override
    public boolean matches(CharSequence rawPassword, String encodedPassword) {
      return false;
    }
  }

  @Test
  @DisplayName("Should refuse the correct password when five wrong current passwords precede it")
  void shouldRefuseCorrectPasswordWhenFiveWrongCurrentPasswordsPrecedeIt() {
    var currentPassword = UUID.randomUUID().toString();
    var originalPasswordHash = passwordEncoder.encode(currentPassword);
    var account =
        accountRepository.save(
            AccountFixture.defaultAccountBuilder().passwordHash(originalPasswordHash).build());
    var caller =
        sessionRepository.save(
            AuthSession.builder().accountId(account.getId()).deviceName("caller").build());
    var identity = identity(account.getId(), caller.getId());
    for (var attempt = 0; attempt < 5; attempt++) {
      var wrongCommand = commandBuilder().build();
      assertThatThrownBy(() -> service.changePassword(identity, wrongCommand))
          .isInstanceOf(InvalidCredentialsException.class);
    }

    var correctCommand = commandBuilder().currentPassword(currentPassword).build();

    assertThatThrownBy(() -> service.changePassword(identity, correctCommand))
        .isInstanceOf(TooManyCredentialAttemptsException.class);
    assertThat(accountRepository.findById(account.getId()).orElseThrow().getPasswordHash())
        .isEqualTo(originalPasswordHash);
    assertThat(credentialAttempts.attempts())
        .hasSize(5)
        .allSatisfy(attempt ->
            assertThat(attempt.metadata())
                .isEqualTo(
                    CredentialAttemptMetadata.builder()
                        .kind(CredentialKind.ACCOUNT_PASSWORD_VERIFICATION)
                        .accountId(account.getId())
                        .credentialId(account.getPasswordRevision())
                        .ipAddress("192.0.2.22")
                        .build()));
  }
}
