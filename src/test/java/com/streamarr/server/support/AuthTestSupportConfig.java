package com.streamarr.server.support;

import com.streamarr.server.properties.AuthTokenProperties;
import com.streamarr.server.repositories.auth.HouseholdRepository;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.ServerBootstrapRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.auth.AccessTokenIssuer;
import com.streamarr.server.services.auth.PlaybackTokenIssuer;
import com.streamarr.server.services.auth.RefreshTokenService;
import org.jooq.DSLContext;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@TestConfiguration
public class AuthTestSupportConfig {

  @Bean
  public AuthTestSupport authTestSupport(
      DSLContext dsl,
      UserAccountRepository userAccountRepository,
      ServerBootstrapRepository serverBootstrapRepository,
      HouseholdRepository householdRepository,
      ProfileRepository profileRepository,
      ProfileHouseholdShareRepository shareRepository,
      ProfileManagerRepository profileManagerRepository,
      RefreshTokenService refreshTokenService,
      AccessTokenIssuer accessTokenIssuer,
      JwtDecoder jwtDecoder,
      PlaybackTokenIssuer playbackTokenIssuer,
      AuthTokenProperties tokenProperties,
      PasswordEncoder passwordEncoder,
      PlatformTransactionManager transactionManager) {
    return new AuthTestSupport(
        dsl,
        userAccountRepository,
        serverBootstrapRepository,
        householdRepository,
        profileRepository,
        shareRepository,
        profileManagerRepository,
        refreshTokenService,
        accessTokenIssuer,
        AuthTestSupport.expiredIssuer(tokenProperties),
        jwtDecoder,
        playbackTokenIssuer,
        passwordEncoder,
        new TransactionTemplate(transactionManager));
  }
}
