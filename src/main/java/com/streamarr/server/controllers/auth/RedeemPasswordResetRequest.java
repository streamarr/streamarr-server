package com.streamarr.server.controllers.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;

/** Code and new password are secrets; consumed synchronously, never echoed. */
public record RedeemPasswordResetRequest(
    @NotBlank String code,
    @NotBlank String newPassword,
    @Schema(defaultValue = "false") Boolean cookieMode) {
  public RedeemPasswordResetRequest {
    cookieMode = Boolean.TRUE.equals(cookieMode);
  }

  @Override
  public String toString() {
    return "RedeemPasswordResetRequest[code=REDACTED, newPassword=REDACTED]";
  }
}
