package com.streamarr.server.exceptions;

/** A credential mutation could not acquire its row lock before making any changes. */
public class CredentialMutationBusyException extends ResourceBusyException {

  public CredentialMutationBusyException(Throwable cause) {
    super(cause);
  }
}
