package com.streamarr.server.repositories.auth;

import com.streamarr.server.domain.auth.DeviceAuthorization;
import com.streamarr.server.domain.auth.DeviceAuthorizationStatus;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface DeviceAuthorizationRepositoryCustom {

  /**
   * Loads the authorization for update, serializing every poller and the approver on one row; a
   * chain of conditional updates would let an approval land mid-decision and report a live grant
   * expired.
   */
  Optional<DeviceAuthorization> lockByDeviceCodeDigest(String deviceCodeDigest);

  /**
   * Records a decision on a still-pending, unexpired row in one statement. Returns the affected row
   * count so the caller re-reads only to classify a miss.
   */
  int decide(DeviceAuthorizationDecisionCommand command);

  /** Advances the poll cadence, and with it the interval a caller that polled early must adopt. */
  void updateCadence(UUID id, int pollIntervalSeconds, Instant nextPollAt);

  /** Marks the row consumed once a poll has won it and the session exists. */
  void markConsumed(UUID id);

  /** Denies a locked, approved grant without replacing the original decision details. */
  void markDenied(UUID id);

  /** Counts outstanding pending codes to enforce the issuance limit across server instances. */
  int countOutstanding(Instant now);

  /**
   * Counts and inserts under one advisory lock, since no single statement sees the inserts still in
   * flight and callers could pass the cap together. The result carries the count under the lock.
   *
   * @throws org.springframework.dao.PessimisticLockingFailureException past the bounded lock wait
   */
  DeviceAuthorizationInsertResult tryInsertWithinCap(DeviceAuthorizationInsertCommand command);

  /**
   * The expiry of the oldest outstanding code: with a row-count cap there is no window to measure,
   * so this is the moment capacity provably frees.
   */
  Optional<Instant> findOldestOutstandingExpiry(Instant now);

  /** Deletes every row past its TTL regardless of terminal status. */
  int deleteExpired(Instant cutoff);

  /** Reads a row's status without loading it as a managed entity. */
  Optional<DeviceAuthorizationStatus> findStatusByUserCode(String userCode);
}
