package com.streamarr.server.services.architecturefixture;

import com.streamarr.server.domain.visibility.ContentVisibilityPolicy;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.Unrestricted;

/** A service that decides for itself what a Profile sees. */
public class HomemadeContentPolicyFixture {

  public ContentVisibilityPolicy everything() {
    return new Unrestricted();
  }
}
