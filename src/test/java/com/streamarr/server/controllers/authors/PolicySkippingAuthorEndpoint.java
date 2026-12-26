package com.streamarr.server.controllers.authors;

import org.springframework.web.bind.annotation.GetMapping;

/** For {@code TitleSurfaceTest}: its package only starts like the one of the sign-in endpoints. */
public final class PolicySkippingAuthorEndpoint {

  @GetMapping("/author-poster")
  public byte[] poster() {
    return new byte[0];
  }
}
