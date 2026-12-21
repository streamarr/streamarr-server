package com.streamarr.server.services.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.auth.AuthSession;
import com.streamarr.server.domain.auth.SecurityAuditEntry;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.DeviceBoundSessionException;
import com.streamarr.server.exceptions.InvalidCredentialsException;
import com.streamarr.server.fakes.FakeAuthSessionRepository;
import com.streamarr.server.fakes.FakeCredentialAttemptRepository;
import com.streamarr.server.fakes.FakeSecurityAuditEventRepository;
import com.streamarr.server.fakes.FakeTransactionManager;
import com.streamarr.server.fakes.FakeUserAccountRepository;
import com.streamarr.server.fakes.PlainPasswordEncoder;
import com.streamarr.server.fixtures.AccountFixture;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("UnitTest")
@DisplayName("Recovery Code Service Tests")
class RecoveryCodeServiceTest {
  private static final String PASSWORD = "current password";
  private final FakeUserAccountRepository accounts = new FakeUserAccountRepository();
  private final FakeAuthSessionRepository sessions = new FakeAuthSessionRepository();
  private final FakeSecurityAuditEventRepository audit = new FakeSecurityAuditEventRepository();
  private final OpaqueOneTimeCodes codes = new OpaqueOneTimeCodes();
  private final PlainPasswordEncoder encoder = new PlainPasswordEncoder();
  private final RecoveryCodeService service =
      new RecoveryCodeService(
          accounts,
          sessions,
          new AccountPasswordVerifier(
              encoder,
              new PasswordTimingEqualizer(encoder),
              new FakeCredentialAttemptRepository()
                  .gate(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC))),
          new RecoveryCodeIssuer(accounts, audit, codes),
          new TransactionTemplate(new FakeTransactionManager()));
  private final UUID accountId =
      accounts
          .save(
              AccountFixture.defaultAccountBuilder().passwordHash(encoder.encode(PASSWORD)).build())
          .getId();

  @Test
  @DisplayName("Should audit the new saved code when its owner verifies the current password")
  void shouldAuditNewSavedCodeWhenItsOwnerVerifiesCurrentPassword() {
    var session = sessions.save(AuthSession.builder().accountId(accountId).build());
    var code = service.replace(identity(session).build(), verification(PASSWORD));

    var presented = codes.parse(code).orElseThrow();
    assertThat(accounts.findRecoveryCode(presented.publicId()).orElseThrow().accountId())
        .isEqualTo(accountId);
    assertThat(audit.entries())
        .containsExactly(
            SecurityAuditEntry.builder()
                .operation("issueRecoveryCode")
                .actorAccountId(accountId)
                .resource("accountId", accountId)
                .build());
  }

  @Test
  @DisplayName("Should preserve the saved code when the current password is wrong")
  void shouldPreserveSavedCodeWhenCurrentPasswordIsWrong() {
    var session = sessions.save(AuthSession.builder().accountId(accountId).build());
    var caller = identity(session).build();
    var original = codes.parse(service.replace(caller, verification(PASSWORD))).orElseThrow();
    var saved = accounts.findRecoveryCode(original.publicId()).orElseThrow();
    var wrong = verification("incorrect");

    assertThatThrownBy(() -> service.replace(caller, wrong))
        .isInstanceOf(InvalidCredentialsException.class);
    assertThat(accounts.findRecoveryCode(original.publicId())).contains(saved);
    assertThat(audit.entries()).hasSize(1);
  }

  @Test
  @DisplayName("Should refuse code issuance when the caller has a viewing-only Device session")
  void shouldRefuseCodeIssuanceWhenCallerHasViewingOnlyDeviceSession() {
    var registration = UUID.randomUUID();
    var session =
        sessions.save(
            AuthSession.builder().accountId(accountId).registrationId(registration).build());
    var caller = identity(session).registrationId(Optional.of(registration)).build();
    var command = verification(PASSWORD);

    assertThatThrownBy(() -> service.replace(caller, command))
        .isInstanceOf(DeviceBoundSessionException.class);
    assertThat(audit.entries()).isEmpty();
  }

  @Test
  @DisplayName("Should refuse code issuance when the session belongs to another Account")
  void shouldRefuseCodeIssuanceWhenSessionBelongsToAnotherAccount() {
    var other =
        accounts.save(AccountFixture.defaultAccountBuilder().email("other@example.com").build());
    var session = sessions.save(AuthSession.builder().accountId(other.getId()).build());
    var caller = identity(session).build();
    var command = verification(PASSWORD);

    assertThatThrownBy(() -> service.replace(caller, command))
        .isInstanceOf(AuthenticationRequiredException.class);
    assertThat(audit.entries()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should refuse code issuance when the session has a Device registration absent from the token")
  void shouldRefuseCodeIssuanceWhenSessionHasDeviceRegistrationAbsentFromToken() {
    var session =
        sessions.save(
            AuthSession.builder().accountId(accountId).registrationId(UUID.randomUUID()).build());
    var caller = identity(session).build();
    var command = verification(PASSWORD);

    assertThatThrownBy(() -> service.replace(caller, command))
        .isInstanceOf(AuthenticationRequiredException.class);
    assertThat(audit.entries()).isEmpty();
  }

  private AuthenticatedIdentity.AuthenticatedIdentityBuilder identity(AuthSession session) {
    return AuthenticatedIdentityFixture.accountScopedBuilder()
        .accountId(accountId)
        .authSessionId(session.getId());
  }

  private static ReauthenticationCommand verification(String password) {
    return ReauthenticationCommand.builder().password(password).ipAddress("192.0.2.18").build();
  }
}
