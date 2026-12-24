package com.streamarr.server.properties;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

@Tag("UnitTest")
@DisplayName("Auth Token Properties Tests")
class AuthTokenPropertiesTest {

  private static final Validator VALIDATOR =
      Validation.buildDefaultValidatorFactory().getValidator();

  @Test
  @DisplayName("Should accept configuration when all durations are valid")
  void shouldAcceptConfigurationWhenAllDurationsAreValid() {
    assertThat(VALIDATOR.validate(validProperties().build())).isEmpty();
  }

  @Test
  @DisplayName("Should accept configuration when rotation grace is zero")
  void shouldAcceptConfigurationWhenRotationGraceIsZero() {
    var properties = validProperties().rotationGrace(Duration.ZERO).build();

    assertThat(VALIDATOR.validate(properties)).isEmpty();
  }

  @Test
  @DisplayName("Should reject configuration when access token ttl is zero")
  void shouldRejectConfigurationWhenAccessTokenTtlIsZero() {
    var properties = validProperties().accessTokenTtl(Duration.ZERO).build();

    assertThat(VALIDATOR.validate(properties))
        .extracting(violation -> violation.getPropertyPath().toString())
        .containsExactly("accessTokenTtl");
  }

  @Test
  @DisplayName("Should reject configuration when access token ttl exceeds maximum")
  void shouldRejectConfigurationWhenAccessTokenTtlExceedsMaximum() {
    var properties = validProperties().accessTokenTtl(Duration.ofMinutes(16)).build();

    // Bounded API staleness is a security property: the ADR promises a minutes-scale
    // ceiling, so configuration cannot silently raise it.
    assertThat(VALIDATOR.validate(properties))
        .extracting(violation -> violation.getPropertyPath().toString())
        .containsExactly("accessTokenTtl");
  }

  @Test
  @DisplayName("Should accept configuration when access token ttl is at maximum")
  void shouldAcceptConfigurationWhenAccessTokenTtlIsAtMaximum() {
    var properties = validProperties().accessTokenTtl(Duration.ofMinutes(15)).build();

    assertThat(VALIDATOR.validate(properties)).isEmpty();
  }

  @Test
  @DisplayName("Should reject configuration when refresh token ttl is negative")
  void shouldRejectConfigurationWhenRefreshTokenTtlIsNegative() {
    var properties = validProperties().refreshTokenTtl(Duration.ofDays(-1)).build();

    assertThat(VALIDATOR.validate(properties))
        .extracting(violation -> violation.getPropertyPath().toString())
        .containsExactly("refreshTokenTtl");
  }

  @Test
  @DisplayName("Should reject configuration when rotation grace is negative")
  void shouldRejectConfigurationWhenRotationGraceIsNegative() {
    var properties = validProperties().rotationGrace(Duration.ofSeconds(-1)).build();

    assertThat(VALIDATOR.validate(properties))
        .extracting(violation -> violation.getPropertyPath().toString())
        .containsExactly("rotationGrace");
  }

  @Test
  @DisplayName("Should keep a client known for a year when no lifetime is configured")
  void shouldKeepClientKnownForYearWhenNoLifetimeIsConfigured() {
    assertThat(validProperties().build().knownClientTokenTtl()).isEqualTo(Duration.ofDays(365));
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"PT0S", "PT719H", "PT720H"})
  @DisplayName("Should fail startup when a known-client token does not outlive the refresh token")
  void shouldFailStartupWhenKnownClientTokenDoesNotOutliveRefreshToken(String knownClientTtl) {
    applicationWith("auth.token.known-client-token-ttl=" + knownClientTtl)
        .run(context ->
            assertThat(context)
                .hasFailed()
                .getFailure()
                .rootCause()
                .hasMessageContaining(
                    "known-client-token-ttl must be longer than the refresh token's lifetime"));
  }

  @Test
  @DisplayName("Should start when a known-client token outlives the refresh token by one second")
  void shouldStartWhenKnownClientTokenOutlivesRefreshTokenByOneSecond() {
    applicationWith("auth.token.known-client-token-ttl=PT720H1S")
        .run(context ->
            assertThat(context.getBean(AuthTokenProperties.class).knownClientTokenTtl())
                .isEqualTo(Duration.ofDays(30).plusSeconds(1)));
  }

  private static ApplicationContextRunner applicationWith(String property) {
    return new ApplicationContextRunner()
        .withUserConfiguration(TokenPropertiesConfiguration.class)
        .withPropertyValues(
            "auth.token.access-token-ttl=10m",
            "auth.token.refresh-token-ttl=30d",
            "auth.token.rotation-grace=30s",
            property);
  }

  @EnableConfigurationProperties(AuthTokenProperties.class)
  private static final class TokenPropertiesConfiguration {}

  @Test
  @DisplayName("Should not expose signing key in string representation")
  void shouldNotExposeSigningKeyInStringRepresentation() {
    var secret = UUID.randomUUID().toString();
    var properties = validProperties().signingKey(secret).build();

    assertThat(properties.toString()).doesNotContain(secret);
  }

  @Test
  @DisplayName("Should not expose signing key in builder string representation")
  void shouldNotExposeSigningKeyInBuilderStringRepresentation() {
    var secret = UUID.randomUUID().toString();
    var propertiesBuilder = validProperties().signingKey(secret);

    assertThat(propertiesBuilder.toString()).doesNotContain(secret);
  }

  private static AuthTokenProperties.AuthTokenPropertiesBuilder validProperties() {
    return AuthTokenProperties.builder()
        .signingKey("")
        .accessTokenTtl(Duration.ofMinutes(10))
        .refreshTokenTtl(Duration.ofDays(30))
        .rotationGrace(Duration.ofSeconds(30));
  }
}
