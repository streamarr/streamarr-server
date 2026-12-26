package com.streamarr.server.services.identity;

import com.streamarr.server.domain.auth.ProfileManagerSource;
import com.streamarr.server.domain.auth.UserAccount;
import java.util.UUID;
import lombok.NonNull;

/** An Account that manages a Profile, where its authority comes from, and whether it is reading. */
public record ManagingAccountDetails(
    @NonNull UserAccount account, @NonNull ProfileManagerSource source, boolean reader) {

  /** An Account that manages the Profile, as the reader with the Account id reads it. */
  static ManagingAccountDetails of(UserAccount account, UUID profileId, UUID readerAccountId) {
    var source =
        profileId.equals(account.getPersonalProfileId())
            ? ProfileManagerSource.DERIVED
            : ProfileManagerSource.DIRECT;
    return new ManagingAccountDetails(account, source, readerAccountId.equals(account.getId()));
  }
}
