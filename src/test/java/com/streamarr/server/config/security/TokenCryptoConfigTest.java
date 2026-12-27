package com.streamarr.server.config.security;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.playbackAuthorityFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.playbackTokenGrantFor;
import static com.streamarr.server.support.TokenTestSupport.TEST_SIGNING_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.core.env.StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.proc.BadJOSEException;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.properties.AuthTokenProperties;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.KnownClientTokenService;
import com.streamarr.server.services.auth.PlaybackTokenIssuer;
import com.streamarr.server.services.auth.TokenClaims;
import com.streamarr.server.services.auth.TokenIdentityValidator;
import com.streamarr.server.services.auth.TokenScope;
import com.streamarr.server.services.auth.TokenSigningKeys;
import com.streamarr.server.services.streaming.playbacksession.SignedChoice;
import com.streamarr.server.services.streaming.signed.SignedDecisionsService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtValidationException;

@Tag("UnitTest")
@DisplayName("Token Crypto Config Tests")
class TokenCryptoConfigTest {

  // Checked-in EC P-256 test keys (base64 PKCS#8 private / SPKI public). Never used outside
  // tests.
  private static final String KEY_A = TEST_SIGNING_KEY;
  private static final String KEY_A_PUBLIC =
      "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEGsDplSjAywDrG6MSi2/ZIRrFsscHCIpLnFwwn19fDBOV/f5Kkktr3TJxX2eikddlP0svxMDsJ3PNsRQMhXTW3g==";
  private static final String KEY_B =
      "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQg0dbDaE369GEdfm2yb8NJzKVe8oX3KJRNxdjqLH09JxqhRANCAARoDCywOrF0R5XSzhpg2X6g4xQJzuaKLQuiu8W9Lbhk3K6p7hqvBoRWzS4fxMGyF+6DLiOtdo3DWq0kd0Rqy5ye";
  private static final String KEY_P384 =
      "MIG2AgEAMBAGByqGSM49AgEGBSuBBAAiBIGeMIGbAgEBBDC4PSzNh3Os1nWuK40T0ft+WMts6aH/b4b2nDLhwhZ6Vy0kV5QpNC+p5IZVWtjFSkqhZANiAATncoQEvs0zcf+wXXsukA+FRFdhcbdukgSeGxoSRB0VDzJvube5FA7FrT3bLtnSAFIYG6BX+y/gh2gndOhFwN164NiGz/Q4ZDVBPrBrB33avKjn5NbuAHWlyCHaqMTSA4U=";

  private final TokenCryptoConfig config = new TokenCryptoConfig();

  private final UUID sessionId = UUID.randomUUID();
  private final UUID householdId = UUID.randomUUID();
  private final UUID accountId = UUID.randomUUID();

  @Test
  @DisplayName("Should sign with ES256 and key id when encoding")
  void shouldSignWithEs256AndKeyIdWhenEncoding() throws Exception {
    var keys = config.tokenSigningKeys(properties(KEY_A, List.of()));

    var token = mint(config.jwtEncoder(keys));

    var parsed = SignedJWT.parse(token);
    assertThat(parsed.getHeader().getAlgorithm()).isEqualTo(JWSAlgorithm.ES256);
    assertThat(parsed.getHeader().getKeyID()).isEqualTo(keys.signingKey().getKeyID());
    assertThat(parsed.getHeader().getType()).isNull();

    var decoded = decoder(keys).decode(token);
    assertThat(decoded.getSubject()).isEqualTo(accountId.toString());
  }

  @Test
  @DisplayName("Should reject ES256 token when signature bytes are tampered")
  void shouldRejectEs256TokenWhenSignatureBytesAreTampered() {
    var keys = config.tokenSigningKeys(properties(KEY_A, List.of()));
    var token = mint(config.jwtEncoder(keys));
    var jwtDecoder = decoder(keys);
    assertThat(jwtDecoder.decode(token).getSubject()).isEqualTo(accountId.toString());

    var tamperedToken = tamperSignature(token);

    assertThatThrownBy(() -> jwtDecoder.decode(tamperedToken)).isInstanceOf(BadJwtException.class);
  }

  @Test
  @DisplayName("Should verify token signed with retired key")
  void shouldVerifyTokenSignedWithRetiredKey() {
    var retiredKeys = config.tokenSigningKeys(properties(KEY_A, List.of()));
    var token = mint(config.jwtEncoder(retiredKeys));

    var rotatedKeys = config.tokenSigningKeys(properties(KEY_B, List.of(KEY_A_PUBLIC)));

    var decoded = decoder(rotatedKeys).decode(token);
    assertThat(decoded.getSubject()).isEqualTo(accountId.toString());
  }

  @Test
  @DisplayName("Should verify with current key when verification keys missing")
  void shouldVerifyWithCurrentKeyWhenVerificationKeysMissing() {
    var keys = config.tokenSigningKeys(properties(KEY_A, null));

    assertThat(keys.verificationKeys().getKeys()).hasSize(1);

    var token = mint(config.jwtEncoder(keys));
    assertThat(decoder(keys).decode(token).getSubject()).isEqualTo(accountId.toString());
  }

  @Test
  @DisplayName("Should reject token from unknown key")
  void shouldRejectTokenFromUnknownKey() {
    var foreignKeys = config.tokenSigningKeys(properties(KEY_B, List.of()));
    var token = mint(config.jwtEncoder(foreignKeys));

    var jwtDecoder = decoder(config.tokenSigningKeys(properties(KEY_A, List.of())));

    assertThatThrownBy(() -> jwtDecoder.decode(token)).isInstanceOf(BadJwtException.class);
  }

  // The playback token's processor accepts only an absent type or JWT, never signed decisions'.
  @Test
  @DisplayName("Should reject signed decisions when they are presented as a token")
  void shouldRejectSignedDecisionsWhenTheyArePresentedAsAToken() {
    var keys = config.tokenSigningKeys(properties(KEY_A, List.of()));
    var signedDecisions =
        new SignedDecisionsService(
                config.jwtEncoder(keys), keys, StreamingProperties.builder().build())
            .signedDecisionsOf(
                defaultLadderSessionBuilder().build(), SignedChoice.of(VideoQuality.AUTO));

    var jwtDecoder = decoder(keys);

    assertRejectedForItsType(jwtDecoder, signedDecisions);
  }

  @Test
  @DisplayName("Should reject a known-client token when it arrives as an access token")
  void shouldRejectKnownClientTokenWhenItArrivesAsAccessToken() {
    var properties = properties(KEY_A, List.of());
    var keys = config.tokenSigningKeys(properties);
    var knownClientTokens =
        new KnownClientTokenService(config.jwtEncoder(keys), keys, properties, Clock.systemUTC());
    var token = knownClientTokens.issue(accountId, UUID.randomUUID()).value();

    assertRejectedForItsType(decoder(keys), token);
  }

  @ParameterizedTest
  @ValueSource(strings = {"JWT", "jwt", "Jwt"})
  @DisplayName("Should verify a token when its type names a JWT in any case")
  void shouldVerifyATokenWhenItsTypeNamesAJwtInAnyCase(String type) {
    var keys = config.tokenSigningKeys(properties(KEY_A, List.of()));
    var token = mint(typed(config.jwtEncoder(keys), type));

    assertThat(decoder(keys).decode(token).getSubject()).isEqualTo(accountId.toString());
  }

  @ParameterizedTest
  @ValueSource(strings = {"signed-decisions+jwt", "known-client+jwt"})
  @DisplayName("Should reject a token when its type names another token of this server")
  void shouldRejectTokenWhenItsTypeNamesAnotherTokenOfThisServer(String type) {
    var keys = config.tokenSigningKeys(properties(KEY_A, List.of()));
    var token = mint(typed(config.jwtEncoder(keys), type));

    assertRejectedForItsType(decoder(keys), token);
  }

  @Test
  @DisplayName("Should reject token signed with HMAC when validated")
  void shouldRejectTokenSignedWithHmacWhenValidated() throws Exception {
    var hmacToken =
        new SignedJWT(
            new JWSHeader(JWSAlgorithm.HS256),
            new JWTClaimsSet.Builder()
                .subject(accountId.toString())
                .issueTime(Date.from(Instant.now()))
                .expirationTime(Date.from(Instant.now().plusSeconds(600)))
                .claim(TokenClaims.SESSION_ID, sessionId.toString())
                .build());
    hmacToken.sign(new MACSigner(new byte[32]));
    var token = hmacToken.serialize();

    var jwtDecoder = decoder(config.tokenSigningKeys(properties(KEY_A, List.of())));

    assertThatThrownBy(() -> jwtDecoder.decode(token)).isInstanceOf(BadJwtException.class);
  }

  @Test
  @DisplayName("Should reject unsigned token when validated")
  void shouldRejectUnsignedTokenWhenValidated() {
    var unsignedToken =
        new PlainJWT(
                new JWTClaimsSet.Builder()
                    .subject(accountId.toString())
                    .issueTime(Date.from(Instant.now()))
                    .expirationTime(Date.from(Instant.now().plusSeconds(600)))
                    .claim(TokenClaims.SESSION_ID, sessionId.toString())
                    .build())
            .serialize();

    var jwtDecoder = decoder(config.tokenSigningKeys(properties(KEY_A, List.of())));

    assertThatThrownBy(() -> jwtDecoder.decode(unsignedToken)).isInstanceOf(BadJwtException.class);
  }

  @Test
  @DisplayName("Should reject token when past expiry within default skew")
  void shouldRejectTokenWhenPastExpiryWithinDefaultSkew() {
    var keys = config.tokenSigningKeys(properties(KEY_A, List.of()));
    var now = Instant.now();
    var token =
        mint(
            config.jwtEncoder(keys),
            claims -> claims.issuedAt(now.minusSeconds(120)).expiresAt(now.minusSeconds(1)));
    var jwtDecoder = decoder(keys);

    assertThatThrownBy(() -> jwtDecoder.decode(token))
        .isInstanceOf(JwtValidationException.class)
        .hasMessageContaining("expired");
  }

  @Test
  @DisplayName("Should reject token when expiry claim missing")
  void shouldRejectTokenWhenExpiryClaimMissing() throws Exception {
    var keys = config.tokenSigningKeys(properties(KEY_A, List.of()));
    var expiryFreeToken =
        new SignedJWT(
            new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(keys.signingKey().getKeyID()).build(),
            new JWTClaimsSet.Builder()
                .issuer("streamarr")
                .audience("streamarr")
                .subject(accountId.toString())
                .issueTime(Date.from(Instant.now()))
                .claim(TokenClaims.SESSION_ID, sessionId.toString())
                .claim(TokenClaims.SCOPE, TokenScope.ACCOUNT.claimValue())
                .claim(TokenClaims.HOUSEHOLD_ID, householdId.toString())
                .claim(TokenClaims.HOUSEHOLD_ROLE, HouseholdRole.MEMBER.name())
                .claim(TokenClaims.CONTEXT_HOUSEHOLD_ID, householdId.toString())
                .build());
    expiryFreeToken.sign(new ECDSASigner(keys.signingKey()));
    var token = expiryFreeToken.serialize();
    var jwtDecoder = decoder(keys);

    assertThatThrownBy(() -> jwtDecoder.decode(token))
        .isInstanceOf(JwtValidationException.class)
        .hasMessageContaining("expiry");
  }

  @Test
  @DisplayName("Should reject token when not yet valid")
  void shouldRejectTokenWhenNotYetValid() {
    var keys = config.tokenSigningKeys(properties(KEY_A, List.of()));
    var now = Instant.now();
    var token = mint(config.jwtEncoder(keys), claims -> claims.notBefore(now.plusSeconds(300)));
    var jwtDecoder = decoder(keys);

    assertThatThrownBy(() -> jwtDecoder.decode(token)).isInstanceOf(JwtValidationException.class);
  }

  @Test
  @DisplayName("Should reject token when issuer is foreign")
  void shouldRejectTokenFromForeignIssuer() {
    var keys = config.tokenSigningKeys(properties(KEY_A, List.of()));
    var token = mint(config.jwtEncoder(keys), "foreign-issuer");
    var jwtDecoder = decoder(keys);

    assertThatThrownBy(() -> jwtDecoder.decode(token)).isInstanceOf(JwtValidationException.class);
  }

  @Test
  @DisplayName("Should reject token with an empty audience claim when validated")
  void shouldRejectTokenWithEmptyAudienceWhenValidated() {
    var keys = config.tokenSigningKeys(properties(KEY_A, List.of()));
    var token = mint(config.jwtEncoder(keys), claims -> claims.audience(List.of()));

    assertRejectedAsInvalidToken(decoder(keys), token);
  }

  @Test
  @DisplayName("Should reject token when the audience claim is absent")
  void shouldRejectTokenWhenAudienceClaimAbsent() {
    var keys = config.tokenSigningKeys(properties(KEY_A, List.of()));
    var token =
        mint(config.jwtEncoder(keys), claims -> claims.claims(c -> c.remove(JwtClaimNames.AUD)));

    assertRejectedAsInvalidToken(decoder(keys), token);
  }

  @Test
  @DisplayName("Should reject token addressed to a different audience when validated")
  void shouldRejectTokenAddressedToDifferentAudienceWhenValidated() {
    var keys = config.tokenSigningKeys(properties(KEY_A, List.of()));
    var token = mint(config.jwtEncoder(keys), claims -> claims.audience(List.of("other-service")));

    assertRejectedAsInvalidToken(decoder(keys), token);
  }

  private void assertRejectedAsInvalidToken(JwtDecoder jwtDecoder, String token) {
    assertThatThrownBy(() -> jwtDecoder.decode(token))
        .isInstanceOfSatisfying(
            JwtValidationException.class,
            ex ->
                assertThat(ex.getErrors())
                    .extracting(OAuth2Error::getErrorCode)
                    .contains(OAuth2ErrorCodes.INVALID_TOKEN));
  }

  @Test
  @DisplayName("Should fail fast when signing key not base64")
  void shouldFailFastWhenSigningKeyNotBase64() {
    var properties = properties("not-valid-base64!!!", List.of());

    assertThatThrownBy(() -> config.tokenSigningKeys(properties))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("base64");
  }

  @Test
  @DisplayName("Should fail fast when signing key not EC private key")
  void shouldFailFastWhenSigningKeyNotEcPrivateKey() {
    var garbage = Base64.getEncoder().encodeToString("definitely-not-a-pkcs8-ec-key".getBytes());
    var properties = properties(garbage, List.of());

    assertThatThrownBy(() -> config.tokenSigningKeys(properties))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("EC private key");
  }

  @Test
  @DisplayName("Should fail fast when curve not P-256")
  void shouldFailFastWhenCurveNotP256() {
    var properties = properties(KEY_P384, List.of());

    assertThatThrownBy(() -> config.tokenSigningKeys(properties))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("P-256");
  }

  @Test
  @DisplayName("Should fail fast when retired key not base64")
  void shouldFailFastWhenRetiredKeyNotBase64() {
    var properties = properties(KEY_A, List.of("not-valid-base64!!!"));

    assertThatThrownBy(() -> config.tokenSigningKeys(properties))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("AUTH_TOKEN_VERIFICATION_KEYS must be valid base64");
  }

  @Test
  @DisplayName("Should fail fast when retired key not EC public key")
  void shouldFailFastWhenRetiredKeyNotEcPublicKey() {
    var garbage = Base64.getEncoder().encodeToString("definitely-not-an-spki-key".getBytes());
    var properties = properties(KEY_A, List.of(garbage));

    assertThatThrownBy(() -> config.tokenSigningKeys(properties))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("SPKI");
  }

  @Test
  @DisplayName("Should fail fast when retired key curve not P-256")
  void shouldFailFastWhenRetiredKeyCurveNotP256() throws Exception {
    var generator = KeyPairGenerator.getInstance("EC");
    generator.initialize(new ECGenParameterSpec("secp384r1"));
    var p384Public =
        Base64.getEncoder().encodeToString(generator.generateKeyPair().getPublic().getEncoded());
    var properties = properties(KEY_A, List.of(p384Public));

    assertThatThrownBy(() -> config.tokenSigningKeys(properties))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("P-256");
  }

  @Test
  @DisplayName("Should ignore blank retired key entries when rotating")
  void shouldIgnoreBlankRetiredKeyEntriesWhenRotating() {
    var keys = config.tokenSigningKeys(properties(KEY_A, List.of("")));

    // A blank env entry is configuration noise, not a key: only the current key is served.
    assertThat(keys.verificationKeys().getKeys()).hasSize(1);
  }

  @Nested
  @DisplayName("Signing key at startup")
  class SigningKeyAtStartup {

    private static final String KEY_FILE = "AUTH_TOKEN_SIGNING_KEY";

    private final UUID profileId = UUID.randomUUID();

    @TempDir private Path configTree;

    @Test
    @DisplayName("Should sign with the mounted key when the config tree holds the key file")
    void shouldSignWithMountedKeyWhenConfigTreeHoldsKeyFile() throws IOException {
      mountKeyFile(KEY_A);

      server(Map.of()).run(context -> assertThat(publicKey(context)).isEqualTo(KEY_A_PUBLIC));
    }

    @Test
    @DisplayName("Should sign with the environment key when the variable and the key file differ")
    void shouldSignWithEnvironmentKeyWhenVariableAndKeyFileDiffer() throws IOException {
      mountKeyFile(KEY_B);

      server(Map.of("AUTH_TOKEN_SIGNING_KEY", KEY_A))
          .run(context -> assertThat(publicKey(context)).isEqualTo(KEY_A_PUBLIC));
    }

    @Test
    @DisplayName("Should refuse to start when no signing key is configured outside the dev profile")
    void shouldRefuseToStartWhenNoSigningKeyIsConfiguredOutsideDevProfile() {
      server(Map.of())
          .run(context ->
              assertThat(context)
                  .hasFailed()
                  .getFailure()
                  .rootCause()
                  .isInstanceOf(IllegalStateException.class)
                  .hasMessageContaining("AUTH_TOKEN_SIGNING_KEY"));
    }

    @Test
    @DisplayName("Should generate a signing key when the dev profile starts without one")
    void shouldGenerateSigningKeyWhenDevProfileStartsWithoutOne() {
      server(Map.of())
          .withPropertyValues("spring.profiles.active=dev")
          .run(context ->
              assertThat(context.getBean(TokenSigningKeys.class).signingKey().getCurve())
                  .isEqualTo(Curve.P_256));
    }

    @Test
    @DisplayName("Should sign with the mounted key when the dev profile starts with a key file")
    void shouldSignWithMountedKeyWhenDevProfileStartsWithKeyFile() throws IOException {
      mountKeyFile(KEY_A);

      server(Map.of())
          .withPropertyValues("spring.profiles.active=dev")
          .run(context -> assertThat(publicKey(context)).isEqualTo(KEY_A_PUBLIC));
    }

    @Test
    @DisplayName(
        "Should verify a playback token issued before a restart when the key file stays mounted")
    void shouldVerifyPlaybackTokenIssuedBeforeRestartWhenKeyFileStaysMounted() throws IOException {
      mountKeyFile(KEY_B);
      var streamSession =
          defaultSessionBuilder().authority(playbackAuthorityFor(profileId)).build();
      var token = new AtomicReference<String>();

      server(Map.of())
          .run(beforeRestart ->
              token.set(
                  beforeRestart
                      .getBean(PlaybackTokenIssuer.class)
                      .issue(
                          profileIdentity(),
                          playbackTokenGrantFor(streamSession)
                              .validity(Duration.ofHours(2))
                              .build())
                      .value()));

      server(Map.of())
          .run(afterRestart ->
              assertThat(
                      afterRestart
                          .getBean(JwtDecoder.class)
                          .decode(token.get())
                          .getClaimAsString(TokenClaims.STREAM_SESSION_ID))
                  .isEqualTo(streamSession.getStreamSessionId().toString()));
    }

    private void mountKeyFile(String key) throws IOException {
      Files.writeString(configTree.resolve(KEY_FILE), key);
    }

    // The map stands in for the process environment, so a developer's own
    // AUTH_TOKEN_SIGNING_KEY cannot decide which key a test signs with.
    private ApplicationContextRunner server(Map<String, Object> environment) {
      return new ApplicationContextRunner()
          .withInitializer(context ->
              context
                  .getEnvironment()
                  .getPropertySources()
                  .replace(
                      SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                      new SystemEnvironmentPropertySource(
                          SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, environment)))
          .withInitializer(new ConfigDataApplicationContextInitializer())
          .withPropertyValues("spring.config.import=configtree:" + configTree + "/")
          .withUserConfiguration(TokenServerConfiguration.class);
    }

    private static String publicKey(AssertableApplicationContext context) throws JOSEException {
      var signingKey = context.getBean(TokenSigningKeys.class).signingKey();
      return Base64.getEncoder().encodeToString(signingKey.toECPublicKey().getEncoded());
    }

    private AuthenticatedIdentity profileIdentity() {
      return AuthenticatedIdentity.builder()
          .accountId(accountId)
          .authSessionId(sessionId)
          .scope(TokenScope.PROFILE)
          .householdId(householdId)
          .householdRole(HouseholdRole.MEMBER)
          .contextHouseholdId(householdId)
          .profileId(profileId)
          .build();
    }
  }

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(AuthTokenProperties.class)
  @Import({TokenCryptoConfig.class, TokenIdentityValidator.class, PlaybackTokenIssuer.class})
  static class TokenServerConfiguration {

    @Bean
    Clock clock() {
      return Clock.systemUTC();
    }
  }

  private String mint(JwtEncoder encoder) {
    return mint(encoder, "streamarr");
  }

  private String mint(JwtEncoder encoder, String issuer) {
    return mint(encoder, issuer, customizer -> {});
  }

  private String mint(JwtEncoder encoder, Consumer<JwtClaimsSet.Builder> customizer) {
    return mint(encoder, "streamarr", customizer);
  }

  private String mint(
      JwtEncoder encoder, String issuer, Consumer<JwtClaimsSet.Builder> customizer) {
    var now = Instant.now();
    var claims =
        JwtClaimsSet.builder()
            .issuer(issuer)
            .audience(List.of("streamarr"))
            .subject(accountId.toString())
            .issuedAt(now)
            .expiresAt(now.plusSeconds(600))
            .claim(TokenClaims.SESSION_ID, sessionId.toString())
            .claim(TokenClaims.SCOPE, TokenScope.ACCOUNT.claimValue())
            .claim(TokenClaims.HOUSEHOLD_ID, householdId.toString())
            .claim(TokenClaims.HOUSEHOLD_ROLE, HouseholdRole.MEMBER.name())
            .claim(TokenClaims.CONTEXT_HOUSEHOLD_ID, householdId.toString());
    customizer.accept(claims);
    return encoder
        .encode(
            JwtEncoderParameters.from(
                JwsHeader.with(SignatureAlgorithm.ES256).build(), claims.build()))
        .getTokenValue();
  }

  // Encodes under a header that names the given type.
  private static JwtEncoder typed(JwtEncoder encoder, String type) {
    return parameters ->
        encoder.encode(
            JwtEncoderParameters.from(
                JwsHeader.with(SignatureAlgorithm.ES256).type(type).build(),
                parameters.getClaims()));
  }

  // The processor refuses the header's type before Spring validates any claim.
  private static void assertRejectedForItsType(JwtDecoder jwtDecoder, String token) {
    assertThatThrownBy(() -> jwtDecoder.decode(token))
        .isExactlyInstanceOf(BadJwtException.class)
        .cause()
        .isInstanceOf(BadJOSEException.class)
        .hasMessageContaining("typ (type)");
  }

  private JwtDecoder decoder(TokenSigningKeys keys) {
    return config.jwtDecoder(keys, new TokenIdentityValidator(), properties("", List.of()));
  }

  private static String tamperSignature(String token) {
    var parts = token.split("\\.", -1);
    var signature = Base64.getUrlDecoder().decode(parts[2]);
    signature[0] = (byte) (signature[0] ^ 1);
    parts[2] = Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
    return String.join(".", parts);
  }

  private static AuthTokenProperties properties(String signingKey, List<String> verificationKeys) {
    return AuthTokenProperties.builder()
        .signingKey(signingKey)
        .verificationKeys(verificationKeys)
        .accessTokenTtl(Duration.ofMinutes(10))
        .refreshTokenTtl(Duration.ofDays(30))
        .rotationGrace(Duration.ofSeconds(30))
        .build();
  }
}
