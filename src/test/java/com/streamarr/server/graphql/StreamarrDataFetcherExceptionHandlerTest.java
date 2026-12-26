package com.streamarr.server.graphql;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.exceptions.CredentialAttemptUnavailableException;
import com.streamarr.server.exceptions.DeviceCodeNotFoundException;
import com.streamarr.server.exceptions.HouseholdRequiredException;
import com.streamarr.server.exceptions.InvalidIdException;
import com.streamarr.server.exceptions.InvalidPaginationArgumentException;
import com.streamarr.server.exceptions.InvalidPaginationCursorException;
import com.streamarr.server.exceptions.LibraryNotFoundException;
import com.streamarr.server.exceptions.LibraryOperationNotStartedException;
import com.streamarr.server.exceptions.MediaFileNotFoundException;
import com.streamarr.server.exceptions.ProfileRequiredException;
import com.streamarr.server.exceptions.ResourceBusyException;
import com.streamarr.server.exceptions.SeasonNotFoundException;
import com.streamarr.server.exceptions.SeriesNotFoundException;
import com.streamarr.server.exceptions.ServerInstanceUnreachableException;
import com.streamarr.server.exceptions.SessionNotFoundException;
import com.streamarr.server.exceptions.TooManyCredentialAttemptsException;
import com.streamarr.server.exceptions.TooManyDeviceAttemptsException;
import com.streamarr.server.exceptions.UnsupportedMediaTypeException;
import com.streamarr.server.graphql.cursor.InvalidCursorException;
import graphql.GraphQLError;
import graphql.Scalars;
import graphql.execution.DataFetcherExceptionHandlerParameters;
import graphql.execution.ExecutionStepInfo;
import graphql.execution.MergedField;
import graphql.execution.ResultPath;
import graphql.language.Field;
import graphql.schema.DataFetchingEnvironmentImpl;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.security.access.AccessDeniedException;

@Tag("UnitTest")
@DisplayName("Streamarr Data Fetcher Exception Handler Tests")
class StreamarrDataFetcherExceptionHandlerTest {

  private final StreamarrDataFetcherExceptionHandler handler =
      new StreamarrDataFetcherExceptionHandler();

  @Test
  @DisplayName("Should map profile required to code when profile missing")
  void shouldMapProfileRequiredToCodeWhenProfileMissing() {
    assertThat(codeFor(new ProfileRequiredException())).isEqualTo("PROFILE_REQUIRED");
  }

  @Test
  @DisplayName("Should map household required to code when household missing")
  void shouldMapHouseholdRequiredToCodeWhenHouseholdMissing() {
    assertThat(codeFor(new HouseholdRequiredException())).isEqualTo("HOUSEHOLD_REQUIRED");
  }

  @Test
  @DisplayName("Should map authentication required to code when identity missing")
  void shouldMapAuthenticationRequiredToCodeWhenIdentityMissing() {
    assertThat(codeFor(new AuthenticationRequiredException())).isEqualTo("AUTHENTICATION_REQUIRED");
  }

  @Test
  @DisplayName("Should map access denied to forbidden when authorization fails")
  void shouldMapAccessDeniedToForbiddenWhenAuthorizationFails() {
    assertThat(codeFor(new AccessDeniedException("denied"))).isEqualTo("FORBIDDEN");
  }

  @Test
  @DisplayName("Should map authorization unavailable when no decision could be made")
  void shouldMapAuthorizationUnavailableWhenNoDecisionCouldBeMade() {
    assertThat(codeFor(new AuthorizationUnavailableException()))
        .isEqualTo("AUTHORIZATION_UNAVAILABLE");
  }

  @Test
  @DisplayName("Should map session not found to code when session missing")
  void shouldMapSessionNotFoundToCodeWhenSessionMissing() {
    // Routine, not internal: the reaper retires idle sessions and ownership misses read as
    // missing — clients key the recreate-session path on this code.
    assertThat(codeFor(new SessionNotFoundException(UUID.randomUUID())))
        .isEqualTo("SESSION_NOT_FOUND");
  }

  @ParameterizedTest(name = "{1}")
  @MethodSource("missingResources")
  @DisplayName("Should return a safe not found error when a resource is missing")
  void shouldReturnASafeNotFoundErrorWhenAResourceIsMissing(
      RuntimeException missing, String code, String message) {
    var error = errorFor(missing);

    assertThat(error.getExtensions())
        .containsOnlyKeys("errorType", "code", "requestId")
        .containsEntry("errorType", "NOT_FOUND")
        .containsEntry("code", code);
    assertThat((String) error.getExtensions().get("requestId")).matches("req-[0-9a-f]{8}");
    assertThat(error.getMessage()).isEqualTo(message);
    assertThat(error.toSpecification()).containsEntry("extensions", error.getExtensions());
  }

  private static Stream<Arguments> missingResources() {
    var id = UUID.randomUUID();
    var childId = UUID.randomUUID();
    return Stream.of(
        Arguments.of(
            new SeriesNotFoundException(id, childId),
            "SERIES_NOT_FOUND",
            "This show is no longer available."),
        Arguments.of(
            new SeasonNotFoundException(id, childId),
            "SEASON_NOT_FOUND",
            "This season is no longer available."),
        Arguments.of(
            new LibraryNotFoundException(id),
            "LIBRARY_NOT_FOUND",
            "This library is no longer available."),
        Arguments.of(
            new MediaFileNotFoundException(id),
            "MEDIA_FILE_NOT_FOUND",
            "This media file is no longer available."));
  }

  @Test
  @DisplayName("Should keep an unrelated not found exception internal when handled")
  void shouldKeepAnUnrelatedNotFoundExceptionInternalWhenHandled() {
    var error = errorFor(new DeviceCodeNotFoundException());

    assertThat(error.getExtensions())
        .containsEntry("errorType", "INTERNAL")
        .containsEntry("code", "INTERNAL");
    assertThat(error.getMessage()).isEqualTo("The request could not be completed.");
  }

  @Test
  @DisplayName("Should unwrap completion exception when data loader fails async")
  void shouldUnwrapCompletionExceptionWhenDataLoaderFailsAsync() {
    assertThat(codeFor(new CompletionException(new ProfileRequiredException())))
        .isEqualTo("PROFILE_REQUIRED");
  }

  @Test
  @DisplayName("Should sanitize completion exception when no cause is available")
  void shouldSanitizeCompletionExceptionWhenNoCauseIsAvailable() {
    var error = errorFor(new CompletionException((Throwable) null));

    assertThat(error.getMessage()).isEqualTo("The request could not be completed.");
    assertThat(error.getExtensions())
        .containsEntry("errorType", "INTERNAL")
        .containsEntry("code", "INTERNAL");
  }

  @Test
  @DisplayName("Should preserve only the contract extensions when a failure is serialized")
  void shouldPreserveOnlyContractExtensionsWhenFailureIsSerialized() {
    var error = errorFor(new IllegalStateException("private failure detail"));

    assertThat(error.toSpecification()).containsEntry("extensions", error.getExtensions());
  }

  @Test
  @DisplayName("Should sanitize and stamp the contract keys when an exception is unrecognized")
  void shouldSanitizeAndStampContractKeysWhenExceptionIsUnrecognized() {
    var error = errorFor(new IllegalStateException("jdbc: connection refused to 10.0.0.7"));

    assertThat(error.getMessage()).isEqualTo("The request could not be completed.");
    assertThat(error.getExtensions())
        .containsEntry("errorType", "INTERNAL")
        .containsEntry("code", "INTERNAL")
        .containsOnlyKeys("errorType", "code", "requestId");
    assertThat((String) error.getExtensions().get("requestId")).startsWith("req-").hasSize(12);
  }

  @Test
  @DisplayName("Should sanitize illegal argument when an internal value is invalid")
  void shouldSanitizeIllegalArgumentWhenInternalValueIsInvalid() {
    var error = errorFor(new IllegalArgumentException("Invalid filepath URI: file:///srv/media"));

    assertThat(error.getMessage()).isEqualTo("The request could not be completed.");
    assertThat(error.getExtensions())
        .containsEntry("errorType", "INTERNAL")
        .containsEntry("code", "INTERNAL");
  }

  @Test
  @DisplayName("Should stamp errorType, code, and requestId when a gate is classified")
  void shouldStampErrorTypeCodeAndRequestIdWhenGateIsClassified() {
    var error = errorFor(new AccessDeniedException("Not allowed."));

    assertThat(error.getMessage()).isEqualTo("Not allowed.");
    assertThat(error.getExtensions())
        .containsEntry("errorType", "PERMISSION_DENIED")
        .containsEntry("code", "FORBIDDEN")
        .containsOnlyKeys("errorType", "code", "requestId");
  }

  @Test
  @DisplayName("Should classify each gate with its DGS error type when handled")
  void shouldClassifyEachGateWithItsDgsErrorTypeWhenHandled() {
    assertThat(errorTypeFor(new AuthenticationRequiredException())).isEqualTo("UNAUTHENTICATED");
    assertThat(errorTypeFor(new ProfileRequiredException())).isEqualTo("FAILED_PRECONDITION");
    assertThat(errorTypeFor(new HouseholdRequiredException())).isEqualTo("FAILED_PRECONDITION");
    assertThat(errorTypeFor(new AuthorizationUnavailableException())).isEqualTo("UNAVAILABLE");
    assertThat(errorTypeFor(new SessionNotFoundException(UUID.randomUUID())))
        .isEqualTo("NOT_FOUND");
  }

  @Test
  @DisplayName("Should map a journal outage to unavailable when credential verification cannot run")
  void shouldMapJournalOutageToUnavailableWhenCredentialVerificationCannotRun() {
    var error =
        errorFor(new CredentialAttemptUnavailableException(new IllegalStateException("offline")));

    assertThat(error.getExtensions())
        .containsEntry("errorType", "UNAVAILABLE")
        .containsEntry("code", "CREDENTIAL_VERIFICATION_UNAVAILABLE")
        .doesNotContainKey("retryAfterSeconds");
  }

  @Test
  @DisplayName(
      "Should map a credential throttle with its retry hint when attempts exceed the limit")
  void shouldMapCredentialThrottleWithRetryHintWhenAttemptsExceedLimit() {
    var error = errorFor(new TooManyCredentialAttemptsException(Duration.ofSeconds(7)));

    assertThat(error.getExtensions())
        .containsEntry("errorType", "UNAVAILABLE")
        .containsEntry("code", "TOO_MANY_CREDENTIAL_ATTEMPTS")
        .containsEntry("retryAfterSeconds", 7L);
  }

  @Test
  @DisplayName("Should map a busy resource to unavailable when its lock cannot be acquired")
  void shouldMapBusyResourceToUnavailableWhenItsLockCannotBeAcquired() {
    var error = errorFor(new ResourceBusyException(new CannotAcquireLockException("lock timeout")));

    assertThat(error.getExtensions())
        .containsEntry("errorType", "UNAVAILABLE")
        .containsEntry("code", "RESOURCE_BUSY");
    assertThat(error.getMessage()).isEqualTo("Another change is in progress; try again shortly.");
  }

  @Test
  @DisplayName(
      "Should map an unreachable server instance to unavailable when it may play the stream")
  void shouldMapUnreachableServerInstanceToUnavailableWhenItMayPlayTheStream() {
    var error = errorFor(new ServerInstanceUnreachableException());

    assertThat(error.getExtensions())
        .containsEntry("errorType", "UNAVAILABLE")
        .containsEntry("code", "SERVER_INSTANCE_UNREACHABLE");
    assertThat(error.getMessage())
        .isEqualTo(
            "This stream may still be playing on another server that can't be reached right now. Try"
                + " again in a few minutes.");
  }

  @Test
  @DisplayName(
      "Should map a failed library operation start to unavailable when its transaction fails")
  void shouldMapFailedLibraryOperationStartToUnavailableWhenItsTransactionFails() {
    var error =
        errorFor(
            new LibraryOperationNotStartedException(
                new CannotAcquireLockException("lock timeout on library 42")));

    assertThat(error.getExtensions())
        .containsEntry("errorType", "UNAVAILABLE")
        .containsEntry("code", "LIBRARY_OPERATION_NOT_STARTED");
    assertThat(error.getMessage())
        .isEqualTo("No library scan or refresh started. Try again shortly.");
  }

  @Test
  @DisplayName("Should keep the safe ID message when a query ID is invalid")
  void shouldKeepSafeIdMessageWhenQueryIdIsInvalid() {
    var error = errorFor(new InvalidIdException("nope"));

    assertThat(error.getMessage()).isEqualTo("Invalid ID format: nope");
    assertThat(error.getExtensions())
        .containsEntry("errorType", "BAD_REQUEST")
        .containsEntry("code", "INVALID_INPUT");
  }

  @Test
  @DisplayName("Should keep the safe cursor message when a query cursor is invalid")
  void shouldKeepSafeCursorMessageWhenQueryCursorIsInvalid() {
    var error = errorFor(new InvalidCursorException("Cursor filter mismatch: startLetter"));

    assertThat(error.getMessage()).isEqualTo("Cursor filter mismatch: startLetter");
    assertThat(error.getExtensions())
        .containsEntry("errorType", "BAD_REQUEST")
        .containsEntry("code", "INVALID_CURSOR");
  }

  @Test
  @DisplayName(
      "Should classify a pagination failure as an invalid cursor when the anchor is absent")
  void shouldClassifyPaginationFailureAsInvalidCursorWhenAnchorIsAbsent() {
    var error =
        errorFor(new InvalidPaginationCursorException("Cursor no longer identifies an item."));

    assertThat(error.getMessage()).isEqualTo("Cursor no longer identifies an item.");
    assertThat(error.getExtensions())
        .containsEntry("errorType", "BAD_REQUEST")
        .containsEntry("code", "INVALID_CURSOR");
  }

  @Test
  @DisplayName("Should keep the safe pagination message when a query page is invalid")
  void shouldKeepSafePaginationMessageWhenQueryPageIsInvalid() {
    var error = errorFor(new InvalidPaginationArgumentException("first must not be negative"));

    assertThat(error.getMessage()).isEqualTo("first must not be negative");
    assertThat(error.getExtensions())
        .containsEntry("errorType", "BAD_REQUEST")
        .containsEntry("code", "INVALID_INPUT");
  }

  @Test
  @DisplayName("Should keep the safe media message when a query media type is unsupported")
  void shouldKeepSafeMediaMessageWhenQueryMediaTypeIsUnsupported() {
    var error = errorFor(new UnsupportedMediaTypeException("OTHER"));

    assertThat(error.getMessage()).isEqualTo("Unsupported media type: OTHER");
    assertThat(error.getExtensions())
        .containsEntry("errorType", "FAILED_PRECONDITION")
        .containsEntry("code", "UNSUPPORTED_MEDIA_TYPE");
  }

  @Test
  @DisplayName("Should add retryAfterSeconds only when the exception knows when to retry")
  void shouldAddRetryAfterSecondsOnlyWhenExceptionKnowsWhenToRetry() {
    var throttled = errorFor(new TooManyDeviceAttemptsException(Duration.ofSeconds(42)));
    var plain = errorFor(new SessionNotFoundException(UUID.randomUUID()));

    assertThat(throttled.getExtensions()).containsEntry("retryAfterSeconds", 42L);
    assertThat(plain.getExtensions()).doesNotContainKey("retryAfterSeconds");
  }

  @ParameterizedTest(name = "{0} seconds")
  @ValueSource(longs = {0, -1})
  @DisplayName("Should report at least one second when the retry delay is not positive")
  void shouldReportAtLeastOneSecondWhenRetryDelayIsNotPositive(long seconds) {
    var error = errorFor(new TooManyDeviceAttemptsException(Duration.ofSeconds(seconds)));

    assertThat(error.getExtensions()).containsEntry("retryAfterSeconds", 1L);
  }

  @Test
  @DisplayName("Should round retry delay up when delay has a fractional second")
  void shouldRoundRetryDelayUpWhenDelayHasFractionalSecond() {
    var error = errorFor(new TooManyDeviceAttemptsException(Duration.ofMillis(1)));

    assertThat(error.getExtensions()).containsEntry("retryAfterSeconds", 1L);
  }

  private String codeFor(Throwable exception) {
    return (String) errorFor(exception).getExtensions().get("code");
  }

  private String errorTypeFor(Throwable exception) {
    return (String) errorFor(exception).getExtensions().get("errorType");
  }

  private GraphQLError errorFor(Throwable exception) {
    var result = handler.handleException(parameters(exception)).join();
    return result.getErrors().getFirst();
  }

  private static DataFetcherExceptionHandlerParameters parameters(Throwable exception) {
    var stepInfo =
        ExecutionStepInfo.newExecutionStepInfo()
            .type(Scalars.GraphQLString)
            .path(ResultPath.parse("/test"))
            .build();
    var environment =
        DataFetchingEnvironmentImpl.newDataFetchingEnvironment()
            .mergedField(MergedField.newMergedField(Field.newField("test").build()).build())
            .executionStepInfo(stepInfo)
            .build();

    return DataFetcherExceptionHandlerParameters.newExceptionParameters()
        .dataFetchingEnvironment(environment)
        .exception(exception)
        .build();
  }
}
