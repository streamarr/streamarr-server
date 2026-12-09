package com.streamarr.server.config.security;

import com.streamarr.server.properties.AuthCookieProperties;
import com.streamarr.server.web.AuthCookiePolicy;
import java.util.Arrays;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Slf4j
@Configuration
public class AuthCookiePolicyConfiguration {

  private static final Set<String> NON_PRODUCTION_PROFILES = Set.of("dev", "development", "test");

  /**
   * Relaxes cookie security only when the opt-in flag and a development or test profile agree. The
   * flag without such a profile fails startup, so no operator believes a relaxation is active.
   */
  @Bean
  AuthCookiePolicy authCookiePolicy(AuthCookieProperties properties, Environment environment) {
    if (!properties.allowInsecure()) {
      return AuthCookiePolicy.SECURE;
    }

    if (!isNonProductionProfileActive(environment)) {
      throw new IllegalStateException(
          "AUTH_COOKIES_ALLOW_INSECURE requires a development or test profile; a single flag is one"
              + " typo away from sending session cookies in cleartext.");
    }

    log.warn(
        "Auth and CSRF cookies are being issued WITHOUT the Secure attribute so http://localhost"
            + " works in Safari — development only. Session cookies will travel in cleartext, and"
            + " the CSRF cookie cannot use the host-binding prefix.");

    return AuthCookiePolicy.INSECURE_DEVELOPMENT;
  }

  private static boolean isNonProductionProfileActive(Environment environment) {
    return Arrays.stream(environment.getActiveProfiles())
        .anyMatch(NON_PRODUCTION_PROFILES::contains);
  }
}
