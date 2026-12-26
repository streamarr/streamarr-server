package com.streamarr.server.graphql.architecturefixture.controllers.auth;

import org.springframework.web.bind.annotation.GetMapping;

/** For {@code TitleSurfaceTest}: its package only ends like the one of the sign-in endpoints. */
public final class PolicySkippingOtherAuthEndpoint {

  @GetMapping("/other-poster")
  public byte[] poster() {
    return new byte[0];
  }
}
