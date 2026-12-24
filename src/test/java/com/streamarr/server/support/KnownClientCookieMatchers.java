package com.streamarr.server.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.web.AuthCookies;
import java.util.stream.Stream;
import lombok.experimental.UtilityClass;
import org.springframework.test.web.servlet.ResultMatcher;

@UtilityClass
public class KnownClientCookieMatchers {

  /**
   * A browser that sends its known-client cookie without a CSRF cookie cannot sign in. The response
   * must therefore set both, and the CSRF cookie must live at least as long.
   */
  public static ResultMatcher csrfCookieLivesAsLongAsKnownClientCookie() {
    return result -> {
      var response = result.getResponse();
      var csrf = response.getCookie(AuthCookies.CSRF_COOKIE);
      assertThat(csrf).as("CSRF cookie").isNotNull();
      assertThat(Stream.of(response.getCookies()))
          .filteredOn(cookie -> AuthCookies.isKnownClientCookie(cookie.getName()))
          .singleElement()
          .satisfies(knownClient ->
              assertThat(csrf.getMaxAge())
                  .as("CSRF cookie lifetime")
                  .isGreaterThanOrEqualTo(knownClient.getMaxAge()));
    };
  }
}
