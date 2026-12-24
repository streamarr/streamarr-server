package com.streamarr.server.controllers.auth;

import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

import com.streamarr.server.services.auth.PasswordResetService;
import com.streamarr.server.services.auth.RedeemPasswordResetCommand;
import com.streamarr.server.web.ClientIpAddressResolver;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Redeeming a password-reset code (ADR 0024 §Account): a REST operation authenticated by the code,
 * allowed while the Account is disabled. It changes the password, revokes every refresh session and
 * makes the client a known client, but creates no session.
 */
@RestController
@RequestMapping("/api/auth/password-reset")
@RequiredArgsConstructor
public class PasswordResetController {

  private final PasswordResetService passwordResetService;
  private final AuthCookieWriter cookieWriter;
  private final ClientIpAddressResolver clientIpAddress;

  @PostMapping(value = "/redeem", consumes = APPLICATION_JSON_VALUE)
  public ResponseEntity<PasswordResetResponse> redeem(
      @Valid @RequestBody RedeemPasswordResetRequest request) {
    var knownClientToken =
        passwordResetService.redeem(
            RedeemPasswordResetCommand.builder()
                .code(request.code())
                .newPassword(request.newPassword())
                .ipAddress(clientIpAddress.resolve())
                .build());
    if (!Boolean.TRUE.equals(request.cookieMode())) {
      return ResponseEntity.ok(new PasswordResetResponse(knownClientToken.value()));
    }

    return ResponseEntity.ok()
        .header(HttpHeaders.SET_COOKIE, cookieWriter.knownClientCookie(knownClientToken).toString())
        .body(new PasswordResetResponse(null));
  }
}
