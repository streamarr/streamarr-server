package com.streamarr.server.services.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.SignedJWT;
import com.streamarr.server.config.security.TokenCryptoConfig;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.AccountFixture;
import com.streamarr.server.properties.AuthTokenProperties;
import java.security.Key;
import java.text.ParseException;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

@Tag("UnitTest")
@DisplayName("Known Client Token Service Tests")
class KnownClientTokenServiceTest {

  private static final String TYPE = "known-client+jwt";
  private static final Duration LIFETIME = Duration.ofDays(365);

  private final TokenCryptoConfig config = new TokenCryptoConfig();
  private final MutableClock clock = new MutableClock();
  private final ECKey signingKey = newKey();
  private final KnownClientTokenService service = serviceWith(properties(signingKey).build());
  private final UserAccount account =
      AccountFixture.defaultAccountBuilder().id(UUID.randomUUID()).build();

  @Test
  @DisplayName("Should recognize the client, Account and password when its token is presented")
  void shouldRecognizeClientAccountAndPasswordWhenItsTokenIsPresented() {
    var token = service.issue(account.getId(), account.getPasswordRevision());

    var client = service.verify(token.value()).orElseThrow();

    assertThat(token.accountId()).isEqualTo(account.getId());
    assertThat(client.accountId()).isEqualTo(account.getId());
    assertThat(client.passwordRevision()).isEqualTo(account.getPasswordRevision());
    assertThat(client.issuedAt()).isEqualTo(clock.instant());
  }

  @Test
  @DisplayName("Should name another client when the same Account receives another token")
  void shouldNameAnotherClientWhenSameAccountReceivesAnotherToken() {
    var first = service.verify(issue()).orElseThrow();
    var second = service.verify(issue()).orElseThrow();

    assertThat(first.id()).isNotEqualTo(second.id());
  }

  @Test
  @DisplayName("Should carry no email address and no session when a token is issued")
  void shouldCarryNoEmailAddressAndNoSessionWhenTokenIsIssued() throws ParseException {
    var jwt = SignedJWT.parse(issue());

    assertThat(jwt.getHeader().getType().getType()).isEqualTo(TYPE);
    assertThat(jwt.getJWTClaimsSet().getClaims())
        .containsOnlyKeys("iss", "jti", "sub", "password_revision", "iat", "exp");
  }

  @Test
  @DisplayName("Should refuse the token from the instant when its lifetime ends")
  void shouldRefuseTokenFromInstantWhenItsLifetimeEnds() {
    var token = issue();

    clock.advance(LIFETIME.minusSeconds(1));
    assertThat(service.verify(token)).isPresent();
    clock.advance(Duration.ofSeconds(1));
    assertThat(service.verify(token)).isEmpty();
  }

  @Test
  @DisplayName("Should keep verifying a token when its signing key is retired")
  void shouldKeepVerifyingTokenWhenItsSigningKeyIsRetired() {
    var token = issue();

    var afterRotation = serviceWith(properties(newKey(), signingKey).build());
    var afterRemoval = serviceWith(properties(newKey()).build());

    assertThat(afterRotation.verify(token)).isPresent();
    assertThat(afterRemoval.verify(token)).isEmpty();
  }

  @Test
  @DisplayName("Should refuse a token when another issuer signed it with the same key")
  void shouldRefuseTokenWhenAnotherIssuerSignedItWithSameKey() {
    var elsewhere = serviceWith(properties(signingKey).issuer("https://other.example").build());

    assertThat(service.verify(elsewhere.issue(account.getId(), UUID.randomUUID()).value()))
        .isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("incompleteClaims")
  @DisplayName("Should refuse a signed token when a claim is missing or malformed")
  void shouldRefuseSignedTokenWhenClaimIsMissingOrMalformed(
      String problem, UnaryOperator<JwtClaimsSet.Builder> spoil) {
    var complete = sign(TYPE, knownClientClaims());
    var spoiled = sign(TYPE, spoil.apply(knownClientClaims()));

    assertThat(service.verify(complete)).isPresent();
    assertThat(service.verify(spoiled)).as(problem).isEmpty();
  }

  private static Stream<Arguments> incompleteClaims() {
    return Stream.of(
        spoiled("no expiry", claims -> claims.claims(all -> all.remove("exp"))),
        spoiled("no issue time", claims -> claims.claims(all -> all.remove("iat"))),
        spoiled("no issuer", claims -> claims.claims(all -> all.remove("iss"))),
        spoiled("no known-client ID", claims -> claims.claims(all -> all.remove("jti"))),
        spoiled("no Account", claims -> claims.claims(all -> all.remove("sub"))),
        spoiled("an Account that is not a UUID", claims -> claims.subject("someone")),
        spoiled(
            "no password revision",
            claims -> claims.claims(all -> all.remove("password_revision"))),
        spoiled(
            "a password revision that is not text",
            claims -> claims.claim("password_revision", 7)));
  }

  private static Arguments spoiled(String problem, UnaryOperator<JwtClaimsSet.Builder> spoil) {
    return Arguments.of(problem, spoil);
  }

  @ParameterizedTest(name = "typ={0}")
  @NullSource
  @ValueSource(strings = {"JWT", "at+jwt", "signed-decisions+jwt"})
  @DisplayName("Should refuse a token when its type is not a known-client token's")
  void shouldRefuseTokenWhenItsTypeIsNotKnownClientTokens(String type) {
    assertThat(service.verify(sign(type, knownClientClaims()))).isEmpty();
  }

  @ParameterizedTest(name = "\"{0}\"")
  @NullSource
  @ValueSource(strings = {"", "not-a-token", "a.b.c", "eyJhbGciOiJub25lIn0.e30."})
  @DisplayName("Should refuse the text when it is no signed token")
  void shouldRefuseTextWhenItIsNoSignedToken(String text) {
    assertThat(service.verify(text)).isEmpty();
  }

  @Test
  @DisplayName("Should refuse a token when its type is right and its signature is not")
  void shouldRefuseTokenWhenItsTypeIsRightAndItsSignatureIsNot() {
    var parts = issue().split("\\.", -1);
    var otherSignature = sign(TYPE, knownClientClaims()).split("\\.", -1)[2];

    assertThat(service.verify(parts[0] + "." + parts[1] + "." + otherSignature)).isEmpty();
  }

  private String issue() {
    return service.issue(account.getId(), account.getPasswordRevision()).value();
  }

  private JwtClaimsSet.Builder knownClientClaims() {
    return JwtClaimsSet.builder()
        .issuer("streamarr")
        .id(UUID.randomUUID().toString())
        .subject(account.getId().toString())
        .claim("password_revision", account.getPasswordRevision().toString())
        .issuedAt(clock.instant())
        .expiresAt(clock.instant().plus(LIFETIME));
  }

  private String sign(String type, JwtClaimsSet.Builder claims) {
    var header = JwsHeader.with(SignatureAlgorithm.ES256);
    if (type != null) {
      header.type(type);
    }

    return encoder(properties(signingKey).build())
        .encode(JwtEncoderParameters.from(header.build(), claims.build()))
        .getTokenValue();
  }

  private KnownClientTokenService serviceWith(AuthTokenProperties properties) {
    return new KnownClientTokenService(
        encoder(properties), config.tokenSigningKeys(properties), properties, clock);
  }

  private JwtEncoder encoder(AuthTokenProperties properties) {
    return config.jwtEncoder(config.tokenSigningKeys(properties));
  }

  private static AuthTokenProperties.AuthTokenPropertiesBuilder properties(
      ECKey signingKey, ECKey... retired) {
    return AuthTokenProperties.builder()
        .signingKey(base64(signingKey, ECKey::toECPrivateKey))
        .verificationKeys(Stream.of(retired).map(key -> base64(key, ECKey::toECPublicKey)).toList())
        .accessTokenTtl(Duration.ofMinutes(10))
        .refreshTokenTtl(Duration.ofDays(30))
        .knownClientTokenTtl(LIFETIME)
        .rotationGrace(Duration.ofSeconds(30));
  }

  private static String base64(ECKey key, KeyHalf half) {
    try {
      return Base64.getEncoder().encodeToString(half.of(key).getEncoded());
    } catch (JOSEException e) {
      throw new AssertionError("The generated key must convert.", e);
    }
  }

  private static ECKey newKey() {
    try {
      return new ECKeyGenerator(Curve.P_256).generate();
    } catch (JOSEException e) {
      throw new AssertionError("The JDK must generate a P-256 key.", e);
    }
  }

  @FunctionalInterface
  private interface KeyHalf {
    Key of(ECKey key) throws JOSEException;
  }
}
