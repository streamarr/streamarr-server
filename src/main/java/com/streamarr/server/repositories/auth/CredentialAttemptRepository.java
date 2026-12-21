package com.streamarr.server.repositories.auth;

import com.streamarr.server.domain.auth.CredentialAttemptAdmission;
import com.streamarr.server.domain.auth.CredentialAttemptMetadata;
import com.streamarr.server.domain.auth.CredentialAttemptPolicy;
import com.streamarr.server.domain.auth.CredentialAttemptReservation;
import com.streamarr.server.domain.auth.CredentialAttemptResult;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;

public interface CredentialAttemptRepository {

  CredentialAttemptAdmission reserve(
      CredentialAttemptMetadata metadata, CredentialAttemptPolicy policy);

  CredentialAttemptAdmission reserve(
      CredentialAttemptMetadata metadata, CredentialAttemptPolicy policy, byte[] loginProofDigest);

  void protectLogin(UUID accountId, byte[] digest, Duration lifetime);

  void complete(CredentialAttemptReservation reservation, CredentialAttemptResult result);

  /**
   * Commits a database mutation and the successful attempt together under the target lock. The
   * mutation must not perform credential hashing or external I/O.
   */
  <T> T completeWith(CredentialAttemptReservation reservation, Supplier<T> mutation);

  int deleteAttemptedBefore(Instant cutoff);
}
