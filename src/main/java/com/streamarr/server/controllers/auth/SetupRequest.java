package com.streamarr.server.controllers.auth;

import com.streamarr.server.services.identity.NameRule;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import org.hibernate.validator.constraints.CodePointLength;

public record SetupRequest(
    @NotBlank String email,
    @NotBlank
        @CodePointLength(max = NameRule.MAXIMUM_LENGTH)
        @Schema(maxLength = NameRule.MAXIMUM_LENGTH)
        String displayName,
    @NotBlank String password,
    @NotBlank
        @CodePointLength(max = NameRule.MAXIMUM_LENGTH)
        @Schema(maxLength = NameRule.MAXIMUM_LENGTH)
        String householdName,
    @NotBlank
        @CodePointLength(max = NameRule.MAXIMUM_LENGTH)
        @Schema(maxLength = NameRule.MAXIMUM_LENGTH)
        String profileName,
    @Schema(defaultValue = "false") Boolean cookieMode) {

  public SetupRequest {
    cookieMode = Boolean.TRUE.equals(cookieMode);
  }

  @Override
  public String toString() {
    return ("SetupRequest[email=%s, displayName=%s, householdName=%s, profileName=%s,"
            + " cookieMode=%s]")
        .formatted(email, displayName, householdName, profileName, cookieMode);
  }
}
