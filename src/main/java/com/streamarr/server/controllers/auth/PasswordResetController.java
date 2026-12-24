package com.streamarr.server.controllers.auth;

import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.streamarr.server.services.auth.KnownClientToken;
import com.streamarr.server.services.auth.PasswordResetService;
import com.streamarr.server.services.auth.ReauthenticationCommand;
import com.streamarr.server.services.auth.RecoveryCodeService;
import com.streamarr.server.services.auth.RedeemPasswordResetCommand;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.web.ClientIpAddressResolver;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.function.Function;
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
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class PasswordResetController {

  private final PasswordResetService passwordResetService;
  private final RecoveryCodeService recoveryCodes;
  private final AuthorizationService authorizationService;
  private final AuthCookieWriter cookies;
  private final ClientIpAddressResolver clientIpAddress;

  public record RecoveryCodeRequest(@NotBlank String currentPassword) {
    @Override
    public String toString() {
      return "RecoveryCodeRequest[REDACTED]";
    }
  }

  @PostMapping(value = "/recovery-code", consumes = APPLICATION_JSON_VALUE)
  public RecoveryResponse replaceRecoveryCode(@Valid @RequestBody RecoveryCodeRequest request) {
    var code =
        recoveryCodes.replace(
            authorizationService.currentIdentity(),
            ReauthenticationCommand.builder()
                .password(request.currentPassword())
                .ipAddress(clientIpAddress.resolve())
                .build());
    return new RecoveryResponse(null, code);
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record RecoveryResponse(String knownClientToken, String recoveryCode) {
    @Override
    public String toString() {
      return "RecoveryResponse[REDACTED]";
    }
  }

  @PostMapping(value = "/password-reset/redeem", consumes = APPLICATION_JSON_VALUE)
  public ResponseEntity<PasswordResetResponse> redeem(
      @Valid @RequestBody RedeemPasswordResetRequest request) {
    var knownClientToken = passwordResetService.redeem(command(request));
    return carrying(knownClientToken, request.cookieMode(), PasswordResetResponse::new);
  }

  @PostMapping(value = "/recovery-code/redeem", consumes = APPLICATION_JSON_VALUE)
  public ResponseEntity<RecoveryResponse> recover(
      @Valid @RequestBody RedeemPasswordResetRequest request) {
    var result = passwordResetService.recover(command(request));
    return carrying(
        result.knownClientToken(),
        request.cookieMode(),
        token -> new RecoveryResponse(token, result.recoveryCode()));
  }

  private RedeemPasswordResetCommand command(RedeemPasswordResetRequest request) {
    return RedeemPasswordResetCommand.builder()
        .code(request.code())
        .newPassword(request.newPassword())
        .ipAddress(clientIpAddress.resolve())
        .build();
  }

  /** Sends the token to a browser as a cookie and to any other client in the body. */
  private <T> ResponseEntity<T> carrying(
      KnownClientToken token, boolean cookieMode, Function<String, T> body) {
    if (cookieMode) {
      return ResponseEntity.ok()
          .header(HttpHeaders.SET_COOKIE, cookies.knownClientCookie(token).toString())
          .body(body.apply(null));
    }

    return ResponseEntity.ok(body.apply(token.value()));
  }
}
