package com.streamarr.server.services.auth;

import static com.nimbusds.jwt.JWTClaimNames.EXPIRATION_TIME;
import static com.nimbusds.jwt.JWTClaimNames.ISSUED_AT;
import static com.nimbusds.jwt.JWTClaimNames.JWT_ID;
import static com.nimbusds.jwt.JWTClaimNames.SUBJECT;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.proc.BadJOSEException;
import com.nimbusds.jose.proc.DefaultJOSEObjectTypeVerifier;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.properties.AuthTokenProperties;
import java.text.ParseException;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

/**
 * Signs and verifies known-client tokens (ADR 0123). The access token's key signs them under their
 * own {@code typ}, so neither token passes for the other, and the server keeps no copy.
 */
@Service
public class KnownClientTokenService {

  private static final String TYPE = "known-client+jwt";
  private static final String PASSWORD_REVISION_CLAIM = "password_revision";

  private final JwtEncoder jwtEncoder;
  private final AuthTokenProperties properties;
  private final Clock clock;
  private final DefaultJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();

  public KnownClientTokenService(
      JwtEncoder jwtEncoder, TokenSigningKeys keys, AuthTokenProperties properties, Clock clock) {
    this.jwtEncoder = jwtEncoder;
    this.properties = properties;
    this.clock = clock;
    processor.setJWSTypeVerifier(new DefaultJOSEObjectTypeVerifier<>(new JOSEObjectType(TYPE)));
    processor.setJWSKeySelector(
        new JWSVerificationKeySelector<>(
            JWSAlgorithm.ES256, new ImmutableJWKSet<>(keys.verificationKeys())));
    processor.setJWTClaimsSetVerifier(claimsVerifier(properties.issuer(), clock));
  }

  /** For an Account read or written in the transaction that accepted its password. */
  public KnownClientToken issueFor(UserAccount account) {
    return issue(account.getId(), account.getPasswordRevision());
  }

  /** Makes the client that receives the token a new known client of the Account. */
  public KnownClientToken issue(UUID accountId, UUID passwordRevision) {
    var now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
    var claims =
        JwtClaimsSet.builder()
            .issuer(properties.issuer())
            .id(UUID.randomUUID().toString())
            .subject(accountId.toString())
            .claim(PASSWORD_REVISION_CLAIM, passwordRevision.toString())
            .issuedAt(now)
            .expiresAt(now.plus(properties.knownClientTokenTtl()))
            .build();
    var header = JwsHeader.with(SignatureAlgorithm.ES256).type(TYPE).build();
    var jwt = jwtEncoder.encode(JwtEncoderParameters.from(header, claims));
    return new KnownClientToken(accountId, jwt.getTokenValue());
  }

  /** Empty for null and for any text that is not an unexpired known-client token of this server. */
  public Optional<KnownClient> verify(String token) {
    if (token == null) {
      return Optional.empty();
    }

    try {
      return Optional.of(clientIn(processor.process(token, null)));
    } catch (ParseException | BadJOSEException | JOSEException | IllegalArgumentException _) {
      return Optional.empty();
    }
  }

  private static KnownClient clientIn(JWTClaimsSet claims) throws ParseException {
    return KnownClient.builder()
        .id(UUID.fromString(claims.getStringClaim(JWT_ID)))
        .accountId(UUID.fromString(claims.getStringClaim(SUBJECT)))
        .passwordRevision(UUID.fromString(claims.getStringClaim(PASSWORD_REVISION_CLAIM)))
        .issuedAt(claims.getDateClaim(ISSUED_AT).toInstant())
        .build();
  }

  private static DefaultJWTClaimsVerifier<SecurityContext> claimsVerifier(
      String issuer, Clock clock) {
    var verifier =
        new DefaultJWTClaimsVerifier<SecurityContext>(
            new JWTClaimsSet.Builder().issuer(issuer).build(),
            Set.of(JWT_ID, SUBJECT, PASSWORD_REVISION_CLAIM, ISSUED_AT, EXPIRATION_TIME)) {
          @Override
          protected Date currentTime() {
            return Date.from(clock.instant());
          }
        };
    // The default accepts a token for a minute after it expires.
    verifier.setMaxClockSkew(0);
    return verifier;
  }
}
