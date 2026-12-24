package com.streamarr.server.controllers.auth;

import com.streamarr.server.services.auth.AccessTokenIssuer;
import com.streamarr.server.services.auth.AccountInvitationService;
import com.streamarr.server.services.auth.AccountInvitationService.AcceptInvitationCommand;
import com.streamarr.server.services.auth.AccountInvitationService.InvitationCodeCommand;
import com.streamarr.server.services.auth.DeviceName;
import com.streamarr.server.services.auth.KnownClientTokenService;
import com.streamarr.server.services.auth.TokenContext;
import com.streamarr.server.web.ClientIpAddressResolver;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Invitation operations without an authenticated Account (ADR 0024 §Invitations): the recipient has
 * no Account yet, so these are REST, authenticated by the code alone. POST keeps codes out of URLs
 * and logs.
 */
@RestController
@RequestMapping("/api/auth/invitation")
@RequiredArgsConstructor
public class InvitationController {

  private final AccountInvitationService invitationService;
  private final AccessTokenIssuer accessTokenIssuer;
  private final KnownClientTokenService knownClientTokens;
  private final AuthTokenResponseWriter tokenResponseWriter;
  private final ClientIpAddressResolver clientIpAddress;

  @PostMapping("/lookup")
  public InvitationLookupResponse lookup(@Valid @RequestBody InvitationCodeRequest request) {
    return InvitationLookupResponse.from(
        invitationService.lookup(
            InvitationCodeCommand.builder()
                .code(request.code())
                .ipAddress(clientIpAddress.resolve())
                .build()));
  }

  @ApiResponse(responseCode = "201")
  @PostMapping("/accept")
  public ResponseEntity<AuthTokensResponse> accept(
      @Valid @RequestBody AcceptInvitationRequest request, HttpServletRequest httpRequest) {
    var accepted =
        invitationService.accept(
            AcceptInvitationCommand.builder()
                .code(request.code())
                .displayName(request.displayName())
                .password(request.password())
                .deviceName(DeviceName.sanitize(httpRequest.getHeader(HttpHeaders.USER_AGENT)))
                .ipAddress(clientIpAddress.resolve())
                .build());
    var accessToken =
        accessTokenIssuer.issue(TokenContext.of(accepted.account(), accepted.session()));

    return tokenResponseWriter.withRefreshToken(
        AuthTokenResponseWriter.RefreshResponse.builder()
            .status(HttpStatus.CREATED)
            .accessToken(accessToken)
            .rawRefreshToken(accepted.rawRefreshToken())
            .knownClientToken(knownClientTokens.issueFor(accepted.account()))
            .cookieMode(request.cookieMode())
            .build());
  }

  @ApiResponse(responseCode = "204")
  @PostMapping("/decline")
  public ResponseEntity<Void> decline(@Valid @RequestBody InvitationCodeRequest request) {
    invitationService.decline(
        InvitationCodeCommand.builder()
            .code(request.code())
            .ipAddress(clientIpAddress.resolve())
            .build());
    return ResponseEntity.noContent().build();
  }
}
