package com.streamarr.server.services.streaming.signed;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecisionBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.streamarr.server.config.security.TokenCryptoConfig;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.VariantEncoder;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.properties.AuthTokenProperties;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.PlaybackTokenIssuer;
import com.streamarr.server.services.auth.TokenSigningKeys;
import com.streamarr.server.services.streaming.signed.SignedDecisionsVerification.Rejected;
import com.streamarr.server.services.streaming.signed.SignedDecisionsVerification.UnknownFormatVersion;
import com.streamarr.server.services.streaming.signed.SignedDecisionsVerification.Verified;
import com.streamarr.server.support.TokenTestSupport;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Signed decisions service")
class SignedDecisionsServiceTest {

  private static final Duration TARGET_SEGMENT_DURATION = Duration.ofSeconds(6);
  private static final StreamingProperties STREAMING_PROPERTIES =
      StreamingProperties.builder().targetSegmentDuration(TARGET_SEGMENT_DURATION).build();
  private static final VariantEncoder NVENC =
      new VariantEncoder(
          WorkerVerifiedEncoder.builder()
              .backend(new EncoderBackend("h264", "h264_nvenc", EncoderBackend.Kind.HARDWARE))
              .keyframeVerified(true)
              .encodeFeatures(Set.of(VideoEncodeFeature.TEN_BIT))
              .build(),
          EncoderPreset.FAST);

  private final TokenCryptoConfig config = new TokenCryptoConfig();
  private final TokenSigningKeys keys = config.tokenSigningKeys(TokenTestSupport.tokenProperties());
  private final SignedDecisionsService service = serviceWith(keys);
  private final UUID playbackSessionId = UUID.randomUUID();

  @Nested
  @DisplayName("Signed decisions of a stream session")
  class SignedDecisionsOfAStreamSession {

    @Test
    @DisplayName("Should read the same decisions when verifying an encoded ladder that was signed")
    void shouldReadTheSameDecisionsWhenVerifyingAnEncodedLadderThatWasSigned() {
      var attemptId = UUID.randomUUID();
      var session =
          defaultLadderSessionBuilder()
              .mediaProbe(
                  defaultProbeBuilder()
                      .sourceSnapshot(
                          Optional.of(
                              new SourceFileSnapshot(
                                  4_000_000_000L, Instant.parse("2026-03-01T10:15:30.123456Z"))))
                      .build())
              .startPosition(Duration.ofMillis(90_500))
              .subtitles(StreamSessionSubtitles.of(attemptId, List.of()))
              .variantEncoders(Map.of("480p", NVENC, "1080p", NVENC, "720p", NVENC, "360p", NVENC))
              .build();

      var verification = verify(service.signedDecisionsOf(session, playbackSessionId), session);

      var authority = session.getAuthority();
      assertThat(verification)
          .isEqualTo(
              new Verified(
                  SignedDecisions.builder()
                      .playbackSessionId(playbackSessionId)
                      .streamSessionId(session.getSessionId())
                      .accountId(authority.accountId())
                      .profileId(authority.profileId())
                      .mediaFileId(session.getMediaFileId())
                      .source(
                          Optional.of(
                              new SignedDecisions.Source(
                                  4_000_000_000L,
                                  Instant.parse("2026-03-01T10:15:30Z").getEpochSecond(),
                                  123_456_000)))
                      .subtitleExtractionAttemptId(Optional.of(attemptId))
                      .startingSubtitleTrackNumber(OptionalInt.empty())
                      .startPositionNanos(OptionalLong.of(90_500_000_000L))
                      .delivery(
                          SignedDecisions.Hls.builder()
                              .transcodeMode(TranscodeMode.FULL_TRANSCODE)
                              .video(
                                  SignedDecisions.Video.builder()
                                      .codecFamily("h264")
                                      .encodeCodecProfile(Optional.empty())
                                      .encodeRange(VideoRange.SDR)
                                      .encodeBitDepth(8)
                                      .softwareEncoder(false)
                                      .bitstreamRewrites(List.of())
                                      .dolbyVisionOutput(Optional.empty())
                                      .assumedSourceMatrix(Optional.empty())
                                      .build())
                              .audioStreamIndex(OptionalInt.empty())
                              .audio(Optional.of(stereoAac()))
                              .audioRenditions(Optional.empty())
                              .burnedInSubtitle(Optional.empty())
                              .ladder(
                                  List.of(
                                      encodedVariant("480p", 854, 480, 1_500_000L),
                                      encodedVariant("1080p", 1920, 1080, 5_000_000L),
                                      encodedVariant("720p", 1280, 720, 3_000_000L),
                                      encodedVariant("360p", 640, 360, 800_000L)))
                              .segments(
                                  SignedDecisions.Segments.builder()
                                      .targetDurationNanos(TARGET_SEGMENT_DURATION.toNanos())
                                      .mediaEndNanos(Duration.ofMinutes(120).toNanos())
                                      .keyframesFingerprint(Optional.empty())
                                      .build())
                              .build())
                      .build()));
    }

    @Test
    @DisplayName("Should read every audio rendition when the stream session lists renditions")
    void shouldReadEveryAudioRenditionWhenTheStreamSessionListsRenditions() {
      var copiedAc3 =
          AudioDecision.builder()
              .mode(AudioMode.COPY)
              .codec("ac3")
              .channels(6)
              .bitrate(640_000L)
              .sourceCodecString(Optional.of("ac-3"))
              .build();
      var session =
          defaultLadderSessionBuilder()
              .transcodeDecision(
                  fullTranscodeDecision("h264").toBuilder()
                      .audioStreamIndex(OptionalInt.of(1))
                      .audioDelivery(
                          new SessionAudioDelivery.Renditions(
                              1,
                              List.of(
                                  new AudioRendition(1, AudioDecision.stereoAac()),
                                  new AudioRendition(2, copiedAc3)),
                              List.of(3)))
                      .build())
              .build();

      var hls = hlsOf(verify(service.signedDecisionsOf(session, playbackSessionId), session));

      assertThat(hls.audioStreamIndex()).hasValue(1);
      assertThat(hls.audioRenditions())
          .contains(
              SignedDecisions.AudioRenditions.builder()
                  .defaultTrackStreamIndex(1)
                  .renditions(
                      List.of(
                          new SignedDecisions.AudioRendition(1, stereoAac()),
                          new SignedDecisions.AudioRendition(
                              2,
                              SignedDecisions.Audio.builder()
                                  .mode(AudioMode.COPY)
                                  .codec("ac3")
                                  .channels(6)
                                  .bitrate(640_000L)
                                  .channelLayout(Optional.empty())
                                  .writtenSamples(Optional.empty())
                                  .build())))
                  .replacementAudioTrackStreamIndexes(List.of(3))
                  .build());
    }

    @Test
    @DisplayName("Should read no audio when the stream session delivers video alone")
    void shouldReadNoAudioWhenTheStreamSessionDeliversVideoAlone() {
      var session =
          defaultLadderSessionBuilder()
              .transcodeDecision(
                  fullTranscodeDecision("h264").toBuilder()
                      .audioDecision(AudioDecision.none())
                      .build())
              .build();

      var hls = hlsOf(verify(service.signedDecisionsOf(session, playbackSessionId), session));

      assertThat(hls.audio()).isEqualTo(Optional.empty());
    }

    @Test
    @DisplayName(
        "Should fingerprint the stored keyframes when a stream copy opens segments at them")
    void shouldFingerprintTheStoredKeyframesWhenAStreamCopyOpensSegmentsAtThem() {
      var session = defaultSessionBuilder().build();

      var segments =
          hlsOf(verify(service.signedDecisionsOf(session, playbackSessionId), session)).segments();

      var keyframes = session.getMediaProbe().keyframes().usablePositions().orElseThrow();
      assertThat(segments.keyframesFingerprint()).contains(keyframes.fingerprint());
      assertThat(segments.mediaEndNanos()).isEqualTo(session.getMediaEnd().toNanos());
    }

    @Test
    @DisplayName("Should sign other keyframes differently when a stream copy opens segments there")
    void shouldSignOtherKeyframesDifferentlyWhenAStreamCopyOpensSegmentsThere() {
      var everyTwoSeconds = defaultSessionBuilder().build();
      var everyFourSecondsProbe =
          defaultProbeBuilder()
              .keyframes(
                  ProbeFixture.keyframesEvery(Duration.ofSeconds(4), Duration.ofMinutes(120)))
              .build();
      var everyFourSeconds =
          defaultSessionBuilder()
              .mediaProbe(everyFourSecondsProbe)
              .transcodeDecision(
                  remuxDecisionBuilder()
                      .videoSource(everyFourSecondsProbe.videoPlaybackFacts())
                      .build())
              .build();

      assertThat(fingerprintOf(everyFourSeconds)).isNotEqualTo(fingerprintOf(everyTwoSeconds));
    }

    @Test
    @DisplayName("Should read the source container and audio track when the session plays directly")
    void shouldReadTheSourceContainerAndAudioTrackWhenTheSessionPlaysDirectly() {
      var session =
          directPlaySessionBuilder().directPlayAudioTrackPosition(OptionalInt.of(1)).build();

      var verification = verify(service.signedDecisionsOf(session, playbackSessionId), session);

      assertThat(verification)
          .isInstanceOfSatisfying(
              Verified.class,
              verified ->
                  assertThat(verified.decisions().delivery())
                      .isEqualTo(
                          new SignedDecisions.DirectPlay(SourceContainer.MP4, OptionalInt.of(1))));
    }

    // The stream URL carries every claim, so an absent decision takes no room in it.
    @Test
    @DisplayName("Should leave absent decisions out of the claims when the decisions are signed")
    void shouldLeaveAbsentDecisionsOutOfTheClaimsWhenTheDecisionsAreSigned() throws Exception {
      var session = defaultLadderSessionBuilder().build();

      var signed = SignedJWT.parse(service.signedDecisionsOf(session, playbackSessionId));

      assertThat(signed.getPayload().toString()).doesNotContain("null");
    }

    @Test
    @DisplayName("Should hand out the same signed decisions when the stream session is read again")
    void shouldHandOutTheSameSignedDecisionsWhenTheStreamSessionIsReadAgain() {
      var session = defaultLadderSessionBuilder().build();

      var first = service.signedDecisionsOf(session, playbackSessionId);

      assertThat(service.signedDecisionsOf(session, playbackSessionId)).isEqualTo(first);
    }
  }

  @Nested
  @DisplayName("Binding to the request")
  class BindingToTheRequest {

    private final StreamSession session = defaultLadderSessionBuilder().build();
    private final String signedDecisions = service.signedDecisionsOf(session, playbackSessionId);

    @Test
    @DisplayName("Should reject the signed decisions when the playback token names another Account")
    void shouldRejectTheSignedDecisionsWhenThePlaybackTokenNamesAnotherAccount() {
      var token = playbackIdentityBuilderFor(session).accountId(UUID.randomUUID()).build();

      assertThat(service.verify(signedDecisions, session.getSessionId(), token))
          .isInstanceOf(Rejected.class);
    }

    @Test
    @DisplayName("Should reject the signed decisions when the playback token names another Profile")
    void shouldRejectTheSignedDecisionsWhenThePlaybackTokenNamesAnotherProfile() {
      var token = playbackIdentityBuilderFor(session).profileId(UUID.randomUUID()).build();

      assertThat(service.verify(signedDecisions, session.getSessionId(), token))
          .isInstanceOf(Rejected.class);
    }

    @Test
    @DisplayName("Should reject the signed decisions when the path names another stream session")
    void shouldRejectTheSignedDecisionsWhenThePathNamesAnotherStreamSession() {
      assertThat(service.verify(signedDecisions, UUID.randomUUID(), playbackIdentityFor(session)))
          .isInstanceOf(Rejected.class);
    }

    @Test
    @DisplayName(
        "Should reject the signed decisions when the playback token names another stream session")
    void shouldRejectTheSignedDecisionsWhenThePlaybackTokenNamesAnotherStreamSession() {
      var token = playbackIdentityBuilderFor(session).streamSessionId(UUID.randomUUID()).build();

      assertThat(service.verify(signedDecisions, session.getSessionId(), token))
          .isInstanceOf(Rejected.class);
    }
  }

  @Nested
  @DisplayName("Signature and token type")
  class SignatureAndTokenType {

    @Test
    @DisplayName("Should reject a playback token when it is presented as signed decisions")
    void shouldRejectAPlaybackTokenWhenItIsPresentedAsSignedDecisions() {
      var session = defaultLadderSessionBuilder().build();
      var identity = identityFor(session.getAuthority());
      var playbackToken =
          new PlaybackTokenIssuer(config.jwtEncoder(keys), authTokenProperties(), Clock.systemUTC())
              .issue(identity, session, Duration.ofHours(1))
              .value();

      assertThat(
              service.verify(playbackToken, session.getSessionId(), playbackIdentityFor(session)))
          .isInstanceOf(Rejected.class);
    }

    @Test
    @DisplayName("Should verify the signed decisions when a retired verification key signed them")
    void shouldVerifyTheSignedDecisionsWhenARetiredVerificationKeySignedThem() throws Exception {
      var retired = newKey();
      var retiredKeys = keysOf(retired, List.of());
      var session = defaultLadderSessionBuilder().build();
      var signedDecisions = serviceWith(retiredKeys).signedDecisionsOf(session, playbackSessionId);

      var rotated = serviceWith(keysOf(newKey(), List.of(retired)));

      assertThat(
              rotated.verify(signedDecisions, session.getSessionId(), playbackIdentityFor(session)))
          .isInstanceOf(Verified.class);
    }

    @Test
    @DisplayName("Should reject the signed decisions when no verification key signed them")
    void shouldRejectTheSignedDecisionsWhenNoVerificationKeySignedThem() throws Exception {
      var session = defaultLadderSessionBuilder().build();
      var signedDecisions =
          serviceWith(keysOf(newKey(), List.of())).signedDecisionsOf(session, playbackSessionId);

      assertThat(
              service.verify(signedDecisions, session.getSessionId(), playbackIdentityFor(session)))
          .isInstanceOf(Rejected.class);
    }

    @Test
    @DisplayName("Should reject the signed decisions when they are not a signed token")
    void shouldRejectTheSignedDecisionsWhenTheyAreNotASignedToken() {
      var session = defaultLadderSessionBuilder().build();

      assertThat(service.verify("decisions", session.getSessionId(), playbackIdentityFor(session)))
          .isInstanceOf(Rejected.class);
    }
  }

  @Nested
  @DisplayName("Format version")
  class FormatVersion {

    @Test
    @DisplayName(
        "Should report an unknown format version when another release signed the decisions")
    void shouldReportAnUnknownFormatVersionWhenAnotherReleaseSignedTheDecisions() throws Exception {
      var session = defaultLadderSessionBuilder().build();
      var signed = service.signedDecisionsOf(session, playbackSessionId);

      var otherVersion = resignedWith(signed, Map.of("v", 2));

      assertThat(service.verify(otherVersion, session.getSessionId(), playbackIdentityFor(session)))
          .isInstanceOf(UnknownFormatVersion.class);
    }

    @Test
    @DisplayName("Should reject the signed decisions when their claims do not form decisions")
    void shouldRejectTheSignedDecisionsWhenTheirClaimsDoNotFormDecisions() throws Exception {
      var session = defaultLadderSessionBuilder().build();
      var signed = service.signedDecisionsOf(session, playbackSessionId);

      var unreadable = resignedWith(signed, Map.of("d", "hls"));

      assertThat(service.verify(unreadable, session.getSessionId(), playbackIdentityFor(session)))
          .isInstanceOf(Rejected.class);
    }
  }

  private SignedDecisionsVerification verify(String signedDecisions, StreamSession session) {
    return service.verify(signedDecisions, session.getSessionId(), playbackIdentityFor(session));
  }

  private String fingerprintOf(StreamSession session) {
    return hlsOf(verify(service.signedDecisionsOf(session, playbackSessionId), session))
        .segments()
        .keyframesFingerprint()
        .orElseThrow();
  }

  private static SignedDecisions.Hls hlsOf(SignedDecisionsVerification verification) {
    assertThat(verification).isInstanceOf(Verified.class);
    var delivery = ((Verified) verification).decisions().delivery();
    assertThat(delivery).isInstanceOf(SignedDecisions.Hls.class);
    return (SignedDecisions.Hls) delivery;
  }

  private static AuthenticatedIdentity playbackIdentityFor(StreamSession session) {
    return playbackIdentityBuilderFor(session).build();
  }

  // The identity of the playback token that the server issues for the stream session.
  private static AuthenticatedIdentity.AuthenticatedIdentityBuilder playbackIdentityBuilderFor(
      StreamSession session) {
    var authority = session.getAuthority();
    return AuthenticatedIdentityFixture.defaultIdentityBuilder()
        .accountId(authority.accountId())
        .authSessionId(authority.authSessionId())
        .householdId(authority.householdId())
        .contextHouseholdId(authority.householdId())
        .profileId(authority.profileId())
        .streamSessionId(session.getSessionId());
  }

  private static SignedDecisions.Audio stereoAac() {
    return SignedDecisions.Audio.builder()
        .mode(AudioMode.TRANSCODE)
        .codec("aac")
        .channels(2)
        .bitrate(128_000L)
        .channelLayout(Optional.of(ChannelLayout.STEREO))
        .writtenSamples(Optional.empty())
        .build();
  }

  private static SignedDecisions.Variant encodedVariant(
      String label, int width, int height, long videoBitrate) {
    return SignedDecisions.Variant.builder()
        .label(label)
        .width(width)
        .height(height)
        .videoBitrate(videoBitrate)
        .frameRateNumerator(24)
        .frameRateDenominator(1)
        .encoder(
            Optional.of(
                SignedDecisions.Encoder.builder()
                    .name("h264_nvenc")
                    .kind(EncoderBackend.Kind.HARDWARE)
                    .keyframeVerified(true)
                    .encodeFeatures(Set.of(VideoEncodeFeature.TEN_BIT))
                    .preset(EncoderPreset.FAST)
                    .build()))
        .build();
  }

  // Signs the claims again with the current key, with some of them replaced.
  private String resignedWith(String signed, Map<String, Object> replaced)
      throws ParseException, JOSEException {
    var original = SignedJWT.parse(signed);
    var claims = new JWTClaimsSet.Builder(original.getJWTClaimsSet());
    replaced.forEach(claims::claim);
    var resigned = new SignedJWT(original.getHeader(), claims.build());
    resigned.sign(new ECDSASigner(keys.signingKey()));
    return resigned.serialize();
  }

  private SignedDecisionsService serviceWith(TokenSigningKeys signingKeys) {
    return new SignedDecisionsService(
        config.jwtEncoder(signingKeys), signingKeys, STREAMING_PROPERTIES);
  }

  private TokenSigningKeys keysOf(ECKey signingKey, List<ECKey> retired) throws JOSEException {
    var base64 = Base64.getEncoder();
    var retiredPublicKeys = new ArrayList<String>();
    for (var key : retired) {
      retiredPublicKeys.add(base64.encodeToString(key.toECPublicKey().getEncoded()));
    }

    return config.tokenSigningKeys(
        AuthTokenProperties.builder()
            .signingKey(base64.encodeToString(signingKey.toECPrivateKey().getEncoded()))
            .verificationKeys(retiredPublicKeys)
            .build());
  }

  private static AuthTokenProperties authTokenProperties() {
    return TokenTestSupport.tokenProperties();
  }

  private static ECKey newKey() throws JOSEException {
    return new ECKeyGenerator(Curve.P_256).generate();
  }
}
