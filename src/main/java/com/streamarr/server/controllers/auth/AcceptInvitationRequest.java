package com.streamarr.server.controllers.auth;

import com.streamarr.server.services.identity.NameRule;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import lombok.Builder;
import org.hibernate.validator.constraints.CodePointLength;

/** Code and new password are secrets; consumed synchronously, never echoed. */
@Builder
public record AcceptInvitationRequest(
    @NotBlank String code,
    @NotBlank
        @CodePointLength(max = NameRule.MAXIMUM_LENGTH)
        @Schema(maxLength = NameRule.MAXIMUM_LENGTH)
        String displayName,
    @NotBlank String password,
    @Schema(defaultValue = "false") Boolean cookieMode) {

  public AcceptInvitationRequest {
    cookieMode = Boolean.TRUE.equals(cookieMode);
  }

  public static class AcceptInvitationRequestBuilder {

    @Override
    public String toString() {
      return "AcceptInvitationRequestBuilder[code=REDACTED, displayName=%s, password=REDACTED,"
              .formatted(displayName)
          + " cookieMode=%s]".formatted(cookieMode);
    }
  }

  @Override
  public String toString() {
    return "AcceptInvitationRequest[code=REDACTED, displayName=%s, password=REDACTED, cookieMode=%s]"
        .formatted(displayName, cookieMode);
  }
}
