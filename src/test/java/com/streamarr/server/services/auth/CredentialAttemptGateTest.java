package com.streamarr.server.services.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.auth.CredentialAttemptMetadata;
import com.streamarr.server.domain.auth.CredentialAttemptResult;
import com.streamarr.server.domain.auth.CredentialKind;
import com.streamarr.server.exceptions.CredentialAttemptNotPendingException;
import com.streamarr.server.exceptions.CredentialAttemptUnavailableException;
import com.streamarr.server.exceptions.InvalidCredentialsException;
import com.streamarr.server.exceptions.RetryAfterAware;
import com.streamarr.server.exceptions.TooManyCredentialAttemptsException;
import com.streamarr.server.exceptions.TooManyDeviceAttemptsException;
import com.streamarr.server.exceptions.TooManyLoginAttemptsException;
import com.streamarr.server.fakes.FakeCredentialAttemptRepository;
import com.streamarr.server.support.LogCapture;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;

@Tag("UnitTest")
@DisplayName("Credential Attempt Gate Tests")
class CredentialAttemptGateTest {

  private static final Instant NOW = Instant.parse("2026-08-26T12:00:00Z");
  private static final UUID ACCOUNT_ID = UUID.fromString("10000000-0000-0000-0000-000000000001");
  private static final UUID PASSWORD_REVISION =
      UUID.fromString("30000000-0000-0000-0000-000000000001");
  private static final String CLIENT_ADDRESS = "192.0.2.30";
  private static final CredentialAttemptMetadata LOGIN_METADATA =
      CredentialAttemptMetadata.builder()
          .kind(CredentialKind.ACCOUNT_LOGIN)
          .accountId(ACCOUNT_ID)
          .credentialId(PASSWORD_REVISION)
          .ipAddress(CLIENT_ADDRESS)
          .build();

  private final FakeCredentialAttemptRepository repository = new FakeCredentialAttemptRepository();
  private final CredentialAttemptGate gate = repository.gate(Clock.fixed(NOW, ZoneOffset.UTC));

  @Test
  @DisplayName("Should fail closed when reserving an attempt cannot reach the database")
  void shouldFailClosedWhenReservingAttemptCannotReachDatabase() {
    repository.failWith(new DataAccessResourceFailureException("database unavailable"));

    assertThatThrownBy(() -> gate.reserve(LOGIN_METADATA))
        .isInstanceOf(CredentialAttemptUnavailableException.class)
        .hasCauseInstanceOf(DataAccessResourceFailureException.class);
  }

  @Test
  @DisplayName("Should fail closed when reserving an attempt cannot open a transaction")
  void shouldFailClosedWhenReservingAttemptCannotOpenTransaction() {
    repository.failWith(new CannotCreateTransactionException("pool exhausted"));

    assertThatThrownBy(() -> gate.reserve(LOGIN_METADATA))
        .isInstanceOf(CredentialAttemptUnavailableException.class)
        .hasCauseInstanceOf(CannotCreateTransactionException.class);
  }

  @Test
  @DisplayName("Should fail closed when completing an attempt cannot reach the database")
  void shouldFailClosedWhenCompletingAttemptCannotReachDatabase() {
    var reservation = gate.reserve(LOGIN_METADATA);
    repository.failWith(new DataAccessResourceFailureException("database unavailable"));

    assertThatThrownBy(() -> gate.complete(reservation, CredentialAttemptResult.SUCCEEDED))
        .isInstanceOf(CredentialAttemptUnavailableException.class)
        .hasCauseInstanceOf(DataAccessResourceFailureException.class);
  }

  @Test
  @DisplayName(
      "Should pass the not-pending failure through when the reservation is already completed")
  void shouldPassNotPendingFailureThroughWhenReservationIsAlreadyCompleted() {
    var reservation = gate.reserve(LOGIN_METADATA);
    gate.complete(reservation, CredentialAttemptResult.FAILED);

    assertThatThrownBy(() -> gate.complete(reservation, CredentialAttemptResult.SUCCEEDED))
        .isInstanceOf(CredentialAttemptNotPendingException.class);
  }

  @Test
  @DisplayName(
      "Should fail closed without logging the client address when the journal is unavailable")
  void shouldFailClosedWithoutLoggingClientAddressWhenJournalIsUnavailable() {
    repository.failWith(new DataAccessResourceFailureException("database unavailable"));

    try (var logs = LogCapture.forClass(CredentialAttemptGate.class)) {
      assertThatThrownBy(() -> gate.reserve(LOGIN_METADATA))
          .isInstanceOf(CredentialAttemptUnavailableException.class);

      assertThat(logs.renderedEvents())
          .isNotEmpty()
          .allSatisfy(event -> assertThat(event).doesNotContain(CLIENT_ADDRESS));
    }
  }

  @Test
  @DisplayName("Should refuse without logging the client address when a reservation is blocked")
  void shouldRefuseWithoutLoggingClientAddressWhenReservationIsBlocked() {
    repository.rejectReservations(Duration.ofSeconds(42));

    try (var logs = LogCapture.forClass(CredentialAttemptGate.class)) {
      assertThatThrownBy(() -> gate.reserve(LOGIN_METADATA))
          .isInstanceOf(TooManyLoginAttemptsException.class);

      assertThat(logs.renderedEvents())
          .isNotEmpty()
          .allSatisfy(event -> assertThat(event).doesNotContain(CLIENT_ADDRESS));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("loginTargets")
  @DisplayName(
      "Should keep the password's or the email's ID out of the log when a login is refused")
  void shouldKeepPasswordsOrEmailsIdOutOfLogWhenLoginIsRefused(CredentialAttemptMetadata login) {
    repository.rejectReservations(Duration.ofSeconds(42));

    try (var logs = LogCapture.forClass(CredentialAttemptGate.class)) {
      assertThatThrownBy(() -> gate.reserve(login))
          .isInstanceOf(TooManyLoginAttemptsException.class);

      assertThat(logs.renderedEvents())
          .isNotEmpty()
          .allSatisfy(event -> assertThat(event).doesNotContain(login.credentialId().toString()));
    }
  }

  private static Stream<Named<CredentialAttemptMetadata>> loginTargets() {
    return Stream.of(
        Named.of("a password revision", LOGIN_METADATA),
        Named.of(
            "the pseudonym of an unknown email",
            CredentialAttemptMetadata.builder()
                .kind(CredentialKind.ACCOUNT_LOGIN)
                .credentialId(UUID.fromString("40000000-0000-0000-0000-000000000001"))
                .ipAddress(CLIENT_ADDRESS)
                .build()));
  }

  @Test
  @DisplayName("Should refuse a login with its retry delay when the Account is blocked")
  void shouldRefuseLoginWithRetryDelayWhenAccountIsBlocked() {
    repository.rejectReservations(Duration.ofSeconds(42));

    assertThatThrownBy(() -> gate.reserve(LOGIN_METADATA))
        .isInstanceOf(TooManyLoginAttemptsException.class)
        .extracting(failure -> ((RetryAfterAware) failure).retryAfter())
        .isEqualTo(Duration.ofSeconds(42));
  }

  @Test
  @DisplayName("Should refuse a Profile PIN with its retry delay when the Profile is blocked")
  void shouldRefuseProfilePinWithRetryDelayWhenProfileIsBlocked() {
    repository.rejectReservations(Duration.ofSeconds(42));
    var target =
        CredentialAttemptMetadata.builder()
            .kind(CredentialKind.PROFILE_PIN)
            .accountId(ACCOUNT_ID)
            .profileId(UUID.fromString("20000000-0000-0000-0000-000000000001"))
            .ipAddress("192.0.2.30")
            .build();

    assertThatThrownBy(() -> gate.reserve(target))
        .isInstanceOf(TooManyCredentialAttemptsException.class)
        .extracting(failure -> ((RetryAfterAware) failure).retryAfter())
        .isEqualTo(Duration.ofSeconds(42));
  }

  @Test
  @DisplayName(
      "Should refuse a share code with its retry delay when the presenting Account is blocked")
  void shouldRefuseShareCodeWithRetryDelayWhenPresentingAccountIsBlocked() {
    repository.rejectReservations(Duration.ofSeconds(42));
    var target =
        CredentialAttemptMetadata.builder()
            .kind(CredentialKind.SHARE_CODE)
            .accountId(ACCOUNT_ID)
            .ipAddress("192.0.2.30")
            .build();

    assertThatThrownBy(() -> gate.reserve(target))
        .isInstanceOf(TooManyCredentialAttemptsException.class)
        .extracting(failure -> ((RetryAfterAware) failure).retryAfter())
        .isEqualTo(Duration.ofSeconds(42));
  }

  @Test
  @DisplayName("Should refuse a pairing code with its retry delay when the approver is blocked")
  void shouldRefusePairingCodeWithRetryDelayWhenApproverIsBlocked() {
    repository.rejectReservations(Duration.ofSeconds(42));
    var target =
        CredentialAttemptMetadata.builder()
            .kind(CredentialKind.DEVICE_PAIRING_CODE)
            .accountId(ACCOUNT_ID)
            .ipAddress("192.0.2.30")
            .build();

    assertThatThrownBy(() -> gate.reserve(target))
        .isInstanceOf(TooManyDeviceAttemptsException.class)
        .extracting(failure -> ((RetryAfterAware) failure).retryAfter())
        .isEqualTo(Duration.ofSeconds(42));
  }

  @Test
  @DisplayName("Should journal a success and return the verified value when the verifier returns")
  void shouldJournalSuccessAndReturnVerifiedValueWhenVerifierReturns() {
    var verified =
        gate.attempt(
            LOGIN_METADATA,
            () -> {
              // The reservation is journaled before the verifier runs.
              assertThat(repository.attempts())
                  .singleElement()
                  .extracting(FakeCredentialAttemptRepository.AttemptSnapshot::result)
                  .isNull();
              return "session";
            });

    assertThat(verified).isEqualTo("session");
    assertThat(repository.attempts())
        .singleElement()
        .satisfies(attempt -> {
          assertThat(attempt.metadata()).isEqualTo(LOGIN_METADATA);
          assertThat(attempt.result()).isEqualTo(CredentialAttemptResult.SUCCEEDED);
          assertThat(attempt.completedAt()).isEqualTo(NOW);
        });
  }

  @Test
  @DisplayName("Should journal a failure and rethrow when the verifier refuses the credential")
  void shouldJournalFailureAndRethrowWhenVerifierRefusesCredential() {
    assertThatThrownBy(() ->
            gate.attempt(
                LOGIN_METADATA,
                () -> {
                  throw new InvalidCredentialsException();
                }))
        .isInstanceOf(InvalidCredentialsException.class);

    assertThat(repository.attempts())
        .singleElement()
        .extracting(FakeCredentialAttemptRepository.AttemptSnapshot::result)
        .isEqualTo(CredentialAttemptResult.FAILED);
  }

  @Test
  @DisplayName("Should preserve the credential refusal when journal completion is unavailable")
  void shouldPreserveCredentialRefusalWhenJournalCompletionIsUnavailable() {
    var refused = new InvalidCredentialsException();
    var outage = new DataAccessResourceFailureException("journal unavailable");

    assertThatThrownBy(() ->
            gate.attempt(
                LOGIN_METADATA,
                () -> {
                  repository.failWith(outage);
                  throw refused;
                }))
        .isInstanceOf(CredentialAttemptUnavailableException.class)
        .hasCause(outage)
        .hasSuppressedException(refused);
  }

  @Test
  @DisplayName(
      "Should leave the reservation pending without logging the client address when the verifier"
          + " fails unexpectedly")
  void shouldLeaveReservationPendingWithoutLoggingClientAddressWhenVerifierFailsUnexpectedly() {
    try (var logs = LogCapture.forClass(CredentialAttemptGate.class)) {
      assertThatThrownBy(() ->
              gate.attempt(
                  LOGIN_METADATA,
                  () -> {
                    throw new IllegalStateException("encoder misconfigured");
                  }))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("encoder misconfigured");

      assertThat(repository.attempts())
          .singleElement()
          .satisfies(attempt -> {
            assertThat(attempt.result()).isNull();
            assertThat(attempt.completedAt()).isNull();
          });
      assertThat(logs.renderedEvents())
          .isNotEmpty()
          .allSatisfy(event -> assertThat(event).doesNotContain(CLIENT_ADDRESS));
    }
  }

  @Test
  @DisplayName("Should refuse without running the verifier when the target is blocked")
  void shouldRefuseWithoutRunningVerifierWhenTargetIsBlocked() {
    repository.rejectReservations(Duration.ofSeconds(42));

    assertThatThrownBy(() ->
            gate.attempt(
                LOGIN_METADATA,
                () -> {
                  throw new AssertionError("Blocked attempt reached verification");
                }))
        .isInstanceOf(TooManyLoginAttemptsException.class);

    assertThat(repository.attempts()).isEmpty();
  }
}
