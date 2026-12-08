package com.streamarr.server.exceptions;

/**
 * A programming error in the calling service, not a journal outage. It extends RuntimeException
 * directly so repository exception translation and the gate's fail-closed mapping leave it alone.
 */
public class CredentialAttemptNotPendingException extends RuntimeException {

  public CredentialAttemptNotPendingException() {
    super("Credential attempt reservation is not pending");
  }
}
