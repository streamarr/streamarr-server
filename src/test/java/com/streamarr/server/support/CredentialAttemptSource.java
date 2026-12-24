package com.streamarr.server.support;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

// Code attempts survive Account deletion, including attempts with an unresolved credential ID.
public final class CredentialAttemptSource {
  private final String address;

  public CredentialAttemptSource() {
    var suffix = UUID.randomUUID().toString().substring(24);
    address =
        "2001:db8::%s:%s:%s"
            .formatted(suffix.substring(0, 4), suffix.substring(4, 8), suffix.substring(8));
  }

  public String address() {
    return address;
  }

  public void deleteAttempts(JdbcTemplate jdbc) {
    jdbc.update("DELETE FROM credential_attempt WHERE ip_address = ?::inet", address);
  }
}
