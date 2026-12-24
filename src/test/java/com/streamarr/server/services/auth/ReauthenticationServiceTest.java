package com.streamarr.server.services.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.auth.AuthSession;
import com.streamarr.server.domain.auth.CredentialAttemptMetadata;
import com.streamarr.server.domain.auth.CredentialAttemptResult;
import com.streamarr.server.domain.auth.CredentialKind;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.DeviceBoundSessionException;
import com.streamarr.server.exceptions.InvalidCredentialsException;
import com.streamarr.server.exceptions.TooManyCredentialAttemptsException;
import com.streamarr.server.fakes.FakeAuthSessionRepository;
import com.streamarr.server.fakes.FakeCredentialAttemptRepository;
import com.streamarr.server.fakes.FakeUserAccountRepository;
import com.streamarr.server.fixtures.AccountFixture;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.UnusableSession;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.security.crypto.password.PasswordEncoder;

@Tag("UnitTest")
@DisplayName("Reauthentication Service Tests")
class ReauthenticationServiceTest {

  private static final String PASSWORD = "correct horse battery staple";
  private static final String IP_ADDRESS = "192.0.2.23";

  private final FakeUserAccountRepository accounts = new FakeUserAccountRepository();
  private final FakeAuthSessionRepository sessions = new FakeAuthSessionRepository();
  private final PasswordEncoder encoder = new PlainEncoder();
  private final FakeCredentialAttemptRepository credentialAttempts =
      new FakeCredentialAttemptRepository();
  private final Clock clock = Clock.fixed(Instant.parse("2026-08-26T12:00:00Z"), ZoneOffset.UTC);
  private final ReauthenticationService service = serviceCheckingWith(encoder);

  private UserAccount account;
  private AuthSession session;

  @BeforeEach
  void setUp() {
    account =
        accounts.save(
            AccountFixture.defaultAccountBuilder().passwordHash(encoder.encode(PASSWORD)).build());
    session =
        sessions.save(AuthSession.builder().accountId(account.getId()).deviceName("web").build());
  }

  @Test
  @DisplayName("Should reject before password work when the session is device-bound")
  void shouldRejectBeforePasswordWorkWhenSessionDeviceBound() {
    var device =
        AuthenticatedIdentityFixture.accountScopedBuilder()
            .accountId(account.getId())
            .authSessionId(session.getId())
            .registrationId(Optional.of(UUID.randomUUID()))
            .build();
    var command = command(PASSWORD);

    assertThatThrownBy(() -> service.reauthenticate(device, command))
        .isInstanceOf(DeviceBoundSessionException.class);
    assertThat(credentialAttempts.attempts()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(UnusableSession.class)
  @DisplayName("Should check no password when the caller's session cannot check it")
  void shouldCheckNoPasswordWhenCallerSessionCannotCheckIt(UnusableSession unusable) {
    var identity =
        AuthenticatedIdentityFixture.accountScopedBuilder()
            .accountId(account.getId())
            .authSessionId(unusable.saveFor(account.getId(), sessions))
            .build();
    var command = command(PASSWORD);

    assertThatThrownBy(() -> service.reauthenticate(identity, command))
        .isInstanceOf(AuthenticationRequiredException.class);
    assertThat(credentialAttempts.attempts()).isEmpty();
  }

  @Test
  @DisplayName("Should refuse reauthentication when the journal blocks the attempt")
  void shouldRefuseReauthenticationWhenJournalBlocksAttempt() {
    credentialAttempts.rejectReservations(Duration.ofMinutes(15));
    var identity = identity();
    var command = command(PASSWORD);

    assertThatThrownBy(() -> service.reauthenticate(identity, command))
        .isInstanceOf(TooManyCredentialAttemptsException.class);
  }

  @Test
  @DisplayName("Should journal a failure against the Account when the password is wrong")
  void shouldJournalFailureAgainstAccountWhenPasswordIsWrong() {
    var identity = identity();
    var command = command("not the password");

    assertThatThrownBy(() -> service.reauthenticate(identity, command))
        .isInstanceOf(InvalidCredentialsException.class);

    assertThat(credentialAttempts.attempts())
        .singleElement()
        .satisfies(attempt -> {
          assertThat(attempt.metadata()).isEqualTo(passwordMetadata());
          assertThat(attempt.result()).isEqualTo(CredentialAttemptResult.FAILED);
        });
  }

  @Test
  @DisplayName("Should journal a success against the Account when the password is correct")
  void shouldJournalSuccessAgainstAccountWhenPasswordIsCorrect() {
    var context = service.reauthenticate(identity(), command(PASSWORD));

    assertThat(context.account().getId()).isEqualTo(account.getId());
    assertThat(credentialAttempts.attempts())
        .singleElement()
        .satisfies(attempt -> {
          assertThat(attempt.metadata()).isEqualTo(passwordMetadata());
          assertThat(attempt.result()).isEqualTo(CredentialAttemptResult.SUCCEEDED);
        });
  }

  @Test
  @DisplayName("Should refuse the correct password when five wrong passwords precede it")
  void shouldRefuseCorrectPasswordWhenFiveWrongPasswordsPrecedeIt() {
    var identity = identity();
    useUpLimit(identity);

    var correct = command(PASSWORD);

    assertThatThrownBy(() -> service.reauthenticate(identity, correct))
        .isInstanceOf(TooManyCredentialAttemptsException.class);
  }

  @Test
  @DisplayName("Should keep the new password's wait when a check of the old password succeeds late")
  void shouldKeepNewPasswordsWaitWhenCheckOfOldPasswordSucceedsLate() {
    var identity = identity();
    var replacingDuringCheck =
        new PlainEncoder() {
          @Override
          public boolean matches(CharSequence rawPassword, String encodedPassword) {
            accounts.replacePassword(account.getId(), encode("a new password"));
            useUpLimit(identity);
            return super.matches(rawPassword, encodedPassword);
          }
        };

    serviceCheckingWith(replacingDuringCheck).reauthenticate(identity, command(PASSWORD));

    var correct = command("a new password");
    assertThatThrownBy(() -> service.reauthenticate(identity, correct))
        .isInstanceOf(TooManyCredentialAttemptsException.class);
  }

  private void useUpLimit(AuthenticatedIdentity identity) {
    for (var attempt = 0; attempt < 5; attempt++) {
      var wrong = command("wrong-" + attempt);
      assertThatThrownBy(() -> service.reauthenticate(identity, wrong))
          .isInstanceOf(InvalidCredentialsException.class);
    }
  }

  private ReauthenticationService serviceCheckingWith(PasswordEncoder checkingEncoder) {
    return new ReauthenticationService(
        accounts,
        sessions,
        new AccountPasswordVerifier(
            checkingEncoder,
            new PasswordTimingEqualizer(checkingEncoder),
            credentialAttempts.gate(clock)));
  }

  private CredentialAttemptMetadata passwordMetadata() {
    return CredentialAttemptMetadata.builder()
        .kind(CredentialKind.ACCOUNT_PASSWORD_VERIFICATION)
        .accountId(account.getId())
        .credentialId(account.getPasswordRevision())
        .ipAddress(IP_ADDRESS)
        .build();
  }

  private static ReauthenticationCommand command(String password) {
    return ReauthenticationCommand.builder().password(password).ipAddress(IP_ADDRESS).build();
  }

  private AuthenticatedIdentity identity() {
    return AuthenticatedIdentityFixture.accountScopedBuilder()
        .accountId(account.getId())
        .authSessionId(session.getId())
        .build();
  }

  private static class PlainEncoder implements PasswordEncoder {

    @Override
    public String encode(CharSequence rawPassword) {
      return "plain:" + rawPassword;
    }

    @Override
    public boolean matches(CharSequence rawPassword, String encodedPassword) {
      return encode(rawPassword).equals(encodedPassword);
    }
  }
}
