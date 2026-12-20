package com.streamarr.server.repositories.auth;

import com.streamarr.server.domain.auth.DeviceRegistration;
import com.streamarr.server.domain.auth.DeviceRegistrationStatus;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface DeviceRegistrationRepositoryCustom {

  /** The Household's registrations in one status beyond the seek, by creation time, then ID. */
  List<Row<DeviceRegistration>> rowsInHousehold(
      UUID householdId, DeviceRegistrationStatus status, Seek seek);

  /** Revokes one ACTIVE registration. Returns false if it is missing or already revoked. */
  boolean tryRevoke(UUID registrationId, UUID actorAccountId, String reason, Instant now);

  /** Serializes pairing and block writes for this ESN until the caller's transaction ends. */
  void lockEsn(String esn);

  /**
   * Revokes ACTIVE registrations for the locked ESN, optionally scoped to one Household. Returns
   * the IDs so the caller can revoke their sessions in the same transaction.
   */
  List<UUID> revokeAllByEsn(
      String esn, UUID householdId, UUID actorAccountId, String reason, Instant now);

  List<UUID> revokeAllByAccountAndHousehold(
      UUID authorizingAccountId, UUID householdId, String reason, Instant now);

  List<UUID> revokeAllByAccount(UUID authorizingAccountId, String reason, Instant now);

  /** Revokes every ACTIVE registration bound to a deleted Household. */
  List<UUID> revokeAllByHousehold(UUID householdId, String reason, Instant now);
}
