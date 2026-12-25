package com.streamarr.server.controllers.auth;

import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.exceptions.CredentialAttemptUnavailableException;
import com.streamarr.server.exceptions.HouseholdAccessDeniedException;
import com.streamarr.server.exceptions.HouseholdRequiredException;
import com.streamarr.server.exceptions.ResourceBusyException;
import com.streamarr.server.exceptions.TooManyAttemptsException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.method.HandlerMethod;

/**
 * The handlers every auth advice shares. Not an advice itself: each subclass binds its own
 * controllers through {@code assignableTypes}, and Spring resolves the inherited handlers.
 */
@Slf4j
public abstract class AuthExceptionHandlerSupport {

  private static final String RESOURCE_BUSY = "Another change is in progress; try again shortly.";

  @ExceptionHandler(TooManyAttemptsException.class)
  public ResponseEntity<AuthErrorResponse> handleTooManyAttempts(TooManyAttemptsException e) {
    return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
        .header(HttpHeaders.RETRY_AFTER, Long.toString(e.retryAfterSeconds()))
        .body(new AuthErrorResponse("TOO_MANY_ATTEMPTS", e.getMessage()));
  }

  @ExceptionHandler(HouseholdRequiredException.class)
  public ResponseEntity<AuthErrorResponse> handleHouseholdRequired(HouseholdRequiredException e) {
    return respond(HttpStatus.BAD_REQUEST, "HOUSEHOLD_REQUIRED", e);
  }

  @ExceptionHandler(HouseholdAccessDeniedException.class)
  public ResponseEntity<AuthErrorResponse> handleHouseholdDenied(HouseholdAccessDeniedException e) {
    return respond(HttpStatus.FORBIDDEN, "HOUSEHOLD_ACCESS_DENIED", e);
  }

  @ExceptionHandler(CredentialAttemptUnavailableException.class)
  public ResponseEntity<AuthErrorResponse> handleCredentialAttemptUnavailable(
      CredentialAttemptUnavailableException e) {
    return respond(HttpStatus.SERVICE_UNAVAILABLE, "CREDENTIAL_VERIFICATION_UNAVAILABLE", e);
  }

  @ExceptionHandler(AuthorizationUnavailableException.class)
  public ResponseEntity<AuthErrorResponse> handleAuthorizationUnavailable(
      AuthorizationUnavailableException e) {
    return respond(HttpStatus.SERVICE_UNAVAILABLE, "AUTHORIZATION_UNAVAILABLE", e);
  }

  /** A lock wait that ran out is contention, not a defect: retry, and no stack trace. */
  @ExceptionHandler({PessimisticLockingFailureException.class, ResourceBusyException.class})
  public ResponseEntity<AuthErrorResponse> handleLockContention(
      RuntimeException e, HandlerMethod endpoint) {
    // The message stays out of the log: PostgreSQL can quote parameters in it, such as a digest.
    log.warn(
        "{} gave up waiting for a lock: {}",
        endpoint.getShortLogMessage(),
        e.getClass().getSimpleName());
    return respond(HttpStatus.SERVICE_UNAVAILABLE, "RESOURCE_BUSY", RESOURCE_BUSY);
  }

  protected static ResponseEntity<AuthErrorResponse> respond(
      HttpStatus status, String code, RuntimeException e) {
    return respond(status, code, e.getMessage());
  }

  protected static ResponseEntity<AuthErrorResponse> respond(
      HttpStatus status, String code, String message) {
    return ResponseEntity.status(status).body(new AuthErrorResponse(code, message));
  }
}
