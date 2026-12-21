package com.streamarr.server.exceptions;

/**
 * A credential that was checked and refused. {@code CredentialAttemptGate} journals a thrown
 * subclass as a FAILED attempt; unexpected failures leave the reservation pending.
 */
public abstract class CredentialVerificationException extends RuntimeException {

  protected CredentialVerificationException(String message) {
    super(message);
  }
}
