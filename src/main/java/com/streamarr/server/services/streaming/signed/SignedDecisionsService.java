package com.streamarr.server.services.streaming.signed;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.proc.BadJOSEException;
import com.nimbusds.jose.proc.DefaultJOSEObjectTypeVerifier;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.TokenSigningKeys;
import com.streamarr.server.services.streaming.StreamRequestUrl;
import com.streamarr.server.services.streaming.playbacksession.SignedChoice;
import com.streamarr.server.services.streaming.signed.SignedDecisionsVerification.Rejected;
import com.streamarr.server.services.streaming.signed.SignedDecisionsVerification.UnknownFormatVersion;
import com.streamarr.server.services.streaming.signed.SignedDecisionsVerification.Verified;
import java.text.ParseException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.NonNull;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Signs a stream session's decisions into its stream URLs and verifies them for a stream session
 * that this process no longer holds (ADR 0119). Signed decisions are a JWT that the playback
 * token's key signs under their own {@code typ}, which the playback token's processor refuses.
 */
@Service
public class SignedDecisionsService {

  private static final String TYPE = "signed-decisions+jwt";
  private static final String FORMAT_VERSION_CLAIM = "v";
  private static final long FORMAT_VERSION = 1;
  // Claims leave out absent decisions and empty lists, which read back as empty, to keep stream
  // URLs short.
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .changeDefaultPropertyInclusion(
              inclusion -> inclusion.withValueInclusion(JsonInclude.Include.NON_ABSENT))
          .withConfigOverride(
              List.class,
              lists ->
                  lists
                      .setInclude(JsonInclude.Value.construct(NON_EMPTY, NON_EMPTY))
                      .setNullHandling(JsonSetter.Value.forValueNulls(Nulls.AS_EMPTY)))
          .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .build();

  private final JwtEncoder jwtEncoder;
  private final StreamingProperties properties;
  private final DefaultJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();

  public SignedDecisionsService(
      JwtEncoder jwtEncoder, TokenSigningKeys keys, StreamingProperties properties) {
    this.jwtEncoder = jwtEncoder;
    this.properties = properties;
    processor.setJWSTypeVerifier(new DefaultJOSEObjectTypeVerifier<>(new JOSEObjectType(TYPE)));
    processor.setJWSKeySelector(
        new JWSVerificationKeySelector<>(
            JWSAlgorithm.ES256, new ImmutableJWKSet<>(keys.verificationKeys())));
    // Signed decisions carry no expiry: they grant nothing without a playback token, which does.
    processor.setJWTClaimsSetVerifier((claims, context) -> {});
  }

  /**
   * The signed decisions that every stream URL of the stream session carries. The first call signs
   * them for the stream session's playback session; every later call returns the same text.
   */
  public String signedDecisionsOf(@NonNull StreamSession session, @NonNull SignedChoice choice) {
    return session.keepSignedDecisions(
        () -> sign(StreamSessionDecisions.of(session, choice, properties)));
  }

  // The length of these signed decisions with the start position, subtitle extraction, starting
  // text track and choice at their longest. Every ES256 signature has one length, so an unkept
  // signing measures it.
  int longestSignedDecisionsLength(StreamSession session) {
    return sign(StreamSessionDecisions.longestInItsPlace(session, properties)).length();
  }

  /** Verifies the signed decisions of a stream URL whose playback token has this identity. */
  public SignedDecisionsVerification verify(
      @NonNull StreamRequestUrl url, @NonNull AuthenticatedIdentity playbackIdentity) {
    var claims = verifiedClaims(url.signedDecisions());
    if (claims.isEmpty()) {
      return new Rejected();
    }

    if (!Long.valueOf(FORMAT_VERSION).equals(claims.get().getClaim(FORMAT_VERSION_CLAIM))) {
      return new UnknownFormatVersion();
    }

    return decisionsIn(claims.get())
        .filter(decisions -> decisions.streamSessionId().equals(url.streamSessionId()))
        .filter(decisions -> carriesItsPlaybackSession(url, decisions))
        .filter(decisions -> isSignedFor(decisions, playbackIdentity))
        .<SignedDecisionsVerification>map(Verified::new)
        .orElseGet(Rejected::new);
  }

  private String sign(SignedDecisions decisions) {
    var fields = JSON.convertValue(decisions, new TypeReference<Map<String, Object>>() {});
    var claims =
        JwtClaimsSet.builder()
            .claims(all -> all.putAll(fields))
            .claim(FORMAT_VERSION_CLAIM, FORMAT_VERSION)
            .build();
    var header = JwsHeader.with(SignatureAlgorithm.ES256).type(TYPE).build();
    return jwtEncoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
  }

  private Optional<JWTClaimsSet> verifiedClaims(String signedDecisions) {
    try {
      return Optional.of(processor.process(signedDecisions, null));
    } catch (ParseException | BadJOSEException | JOSEException _) {
      return Optional.empty();
    }
  }

  private static Optional<SignedDecisions> decisionsIn(JWTClaimsSet claims) {
    var fields = new HashMap<>(claims.toJSONObject());
    fields.remove(FORMAT_VERSION_CLAIM);
    try {
      return Optional.of(JSON.convertValue(fields, SignedDecisions.class));
    } catch (JacksonException _) {
      return Optional.empty();
    }
  }

  // The client chose the playback session ID as a canonical lowercase UUID, which is the text that
  // UUID.toString() writes and the gateway hashes (ADR 0119).
  private static boolean carriesItsPlaybackSession(
      StreamRequestUrl url, SignedDecisions decisions) {
    return url.playbackSessionId()
        .filter(decisions.playbackSessionId().toString()::equals)
        .isPresent();
  }

  private static boolean isSignedFor(
      SignedDecisions decisions, AuthenticatedIdentity playbackIdentity) {
    return decisions.streamSessionId().equals(playbackIdentity.streamSessionId())
        && decisions.accountId().equals(playbackIdentity.accountId())
        && decisions.profileId().equals(playbackIdentity.profileId());
  }
}
