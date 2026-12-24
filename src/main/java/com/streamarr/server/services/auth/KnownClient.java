package com.streamarr.server.services.auth;

import com.streamarr.server.domain.auth.UserAccount;
import java.time.Instant;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/** What a verified known-client token says: which client knew which password of which Account. */
@Builder
public record KnownClient(
    @NonNull UUID id,
    @NonNull UUID accountId,
    @NonNull UUID passwordRevision,
    @NonNull Instant issuedAt) {

  public boolean knowsPasswordOf(UserAccount account) {
    return accountId.equals(account.getId())
        && passwordRevision.equals(account.getPasswordRevision());
  }
}
