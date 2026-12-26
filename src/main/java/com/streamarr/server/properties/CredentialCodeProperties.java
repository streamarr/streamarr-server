package com.streamarr.server.properties;

import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import lombok.Builder;
import org.hibernate.validator.constraints.time.DurationMax;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Lifetimes of invitation, password-reset and share codes (ADR 0024), the key share codes are
 * recognised by, and how long issuance waits for the replacement lock. Defaults live in
 * application.yml.
 */
@Builder
@Validated
@ConfigurationProperties(prefix = "auth.credential-codes")
public record CredentialCodeProperties(
    @NotNull @DurationMin(minutes = 5) Duration invitationTtl,
    @NotNull @DurationMin(minutes = 5) Duration passwordResetTtl,
    // At most 30 days, so a mistaken setting cannot leave a code open to guessing for months.
    @NotNull @DurationMin(minutes = 5) @DurationMax(days = 30) Duration shareCodeTtl,
    // Base64; blank makes a key for the run, so live share codes stop working on restart.
    String shareCodeKey,
    @NotNull @DurationMin(millis = 1) Duration replacementLockTimeout) {

  public static class CredentialCodePropertiesBuilder {

    @Override
    public String toString() {
      return ("CredentialCodePropertiesBuilder[invitationTtl=%s, passwordResetTtl=%s,"
              + " shareCodeTtl=%s, shareCodeKey=[REDACTED], replacementLockTimeout=%s]")
          .formatted(invitationTtl, passwordResetTtl, shareCodeTtl, replacementLockTimeout);
    }
  }

  @Override
  public String toString() {
    return ("CredentialCodeProperties[invitationTtl=%s, passwordResetTtl=%s, shareCodeTtl=%s,"
            + " shareCodeKey=[REDACTED], replacementLockTimeout=%s]")
        .formatted(invitationTtl, passwordResetTtl, shareCodeTtl, replacementLockTimeout);
  }
}
