package com.streamarr.server.services.streaming.signed;

import static com.streamarr.server.fixtures.StreamSessionFixture.copyLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.playbackTokenGrantFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecisionBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.junit.jupiter.api.Named.named;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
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
import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.BurnedInSubtitle;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.DolbyVisionConfiguration;
import com.streamarr.server.domain.streaming.DolbyVisionEnhancementLayer;
import com.streamarr.server.domain.streaming.DolbyVisionOutput;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.EncodeCodecProfile;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.ImageSubtitleFormat;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.ProbedCodecFamily;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.VariantEncoder;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoPlaybackFacts;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.domain.streaming.WrittenSamples;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.properties.AuthTokenProperties;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.PlaybackTokenIssuer;
import com.streamarr.server.services.auth.TokenSigningKeys;
import com.streamarr.server.services.streaming.StreamRequestUrl;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatChange;
import com.streamarr.server.services.streaming.playbacksession.SignedChoice;
import com.streamarr.server.services.streaming.signed.SignedDecisionsVerification.Rejected;
import com.streamarr.server.services.streaming.signed.SignedDecisionsVerification.UnknownFormatVersion;
import com.streamarr.server.services.streaming.signed.SignedDecisionsVerification.Verified;
import com.streamarr.server.support.TokenTestSupport;
import java.nio.file.Path;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.security.oauth2.jwt.JwtEncoder;

@Tag("UnitTest")
@DisplayName("Signed decisions service")
class SignedDecisionsServiceTest {

  private static final Duration TARGET_SEGMENT_DURATION = Duration.ofSeconds(6);
  private static final SignedChoice IN_AUTO = SignedChoice.of(VideoQuality.AUTO);
  private static final JOSEObjectType SIGNED_DECISIONS_TYPE =
      new JOSEObjectType("signed-decisions+jwt");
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
              .transcodeDecision(
                  fullTranscodeDecision("h264").toBuilder()
                      .encodeCodecProfile(Optional.of(EncodeCodecProfile.H264_HIGH))
                      .build())
              .startPosition(Duration.ofMillis(90_500))
              .networkRoute(NetworkRoute.LOCAL_NETWORK)
              .subtitles(StreamSessionSubtitles.of(attemptId, List.of()))
              .variantEncoders(Map.of("480p", NVENC, "1080p", NVENC, "720p", NVENC, "360p", NVENC))
              .build();

      var verification = verify(service.signedDecisionsOf(session, IN_AUTO), session);

      var authority = session.getAuthority();
      assertThat(verification)
          .isEqualTo(
              new Verified(
                  SignedDecisions.builder()
                      .playbackSessionId(session.getPlaybackSessionId())
                      .streamSessionId(session.getStreamSessionId())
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
                      .networkRoute(NetworkRoute.LOCAL_NETWORK)
                      .requestedChoice(VideoQuality.AUTO)
                      .formatChange(Optional.empty())
                      .formatChangeUploadMegabitsPerSecond(OptionalInt.empty())
                      .delivery(
                          SignedDecisions.Hls.builder()
                              .transcodeMode(TranscodeMode.FULL_TRANSCODE)
                              .video(
                                  SignedDecisions.Video.builder()
                                      .encodeCodecProfile(Optional.of(EncodeCodecProfile.H264_HIGH))
                                      .encodeRange(VideoRange.SDR)
                                      .encodeBitDepth(8)
                                      .softwareEncoder(false)
                                      .bitstreamRewrites(List.of())
                                      .dolbyVisionOutput(Optional.empty())
                                      .build())
                              .audioStreamIndex(OptionalInt.empty())
                              .audio(Optional.of(stereoAac()))
                              .audioRenditions(Optional.empty())
                              .burnedInSubtitle(Optional.empty())
                              .encoder(
                                  Optional.of(
                                      SignedDecisions.Encoder.builder()
                                          .name("h264_nvenc")
                                          .kind(EncoderBackend.Kind.HARDWARE)
                                          .keyframeVerified(true)
                                          .preset(EncoderPreset.FAST)
                                          .build()))
                              .ladder(
                                  List.of(
                                      variantBuilder()
                                          .label("480p")
                                          .width(854)
                                          .height(480)
                                          .videoBitrate(1_500_000L)
                                          .build(),
                                      variantBuilder()
                                          .label("1080p")
                                          .width(1920)
                                          .height(1080)
                                          .videoBitrate(5_000_000L)
                                          .build(),
                                      variantBuilder()
                                          .label("720p")
                                          .width(1280)
                                          .height(720)
                                          .videoBitrate(3_000_000L)
                                          .build(),
                                      variantBuilder()
                                          .label("360p")
                                          .width(640)
                                          .height(360)
                                          .videoBitrate(800_000L)
                                          .build()))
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
      var copiedAac =
          AudioDecision.builder()
              .mode(AudioMode.COPY)
              .codec("aac")
              .channels(6)
              .bitrate(384_000L)
              .sourceCodecString(Optional.of("mp4a.40.2"))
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
                                  new AudioRendition(2, copiedAac)),
                              List.of(3)))
                      .build())
              .build();

      var hls = hlsOf(verify(service.signedDecisionsOf(session, IN_AUTO), session));

      assertThat(hls.audioStreamIndex()).hasValue(1);
      assertThat(hls.audioRenditions())
          .contains(
              SignedDecisions.AudioRenditions.builder()
                  .renditions(
                      List.of(
                          new SignedDecisions.AudioRendition(1, stereoAac().decision()),
                          new SignedDecisions.AudioRendition(
                              2,
                              SignedDecisions.Audio.builder()
                                  .mode(AudioMode.COPY)
                                  .channels(OptionalInt.of(6))
                                  .bitrate(OptionalLong.of(384_000L))
                                  .channelLayout(Optional.empty())
                                  .writtenSamples(Optional.empty())
                                  .build())))
                  .replacementAudioTrackStreamIndexes(List.of(3))
                  .build());
    }

    // ADR 0043: an encode of the default track pads the session's copy of it that runs short.
    @Test
    @DisplayName(
        "Should keep the default track's own rendition when it pads a copy that runs short")
    void shouldKeepTheDefaultTracksOwnRenditionWhenItPadsACopyThatRunsShort() {
      var shortCopy =
          AudioDecision.builder()
              .mode(AudioMode.COPY)
              .codec("aac")
              .channels(2)
              .bitrate(128_000L)
              .sourceCodecString(Optional.of("mp4a.40.2"))
              .build();
      var session =
          defaultLadderSessionBuilder()
              .transcodeDecision(
                  fullTranscodeDecision("h264").toBuilder()
                      .transcodeMode(TranscodeMode.VIDEO_TRANSCODE)
                      .audioDecision(shortCopy)
                      .audioStreamIndex(OptionalInt.of(1))
                      .audioDelivery(
                          new SessionAudioDelivery.Renditions(
                              1,
                              List.of(new AudioRendition(1, AudioDecision.stereoAac())),
                              List.of()))
                      .build())
              .build();

      var hls = hlsOf(verify(service.signedDecisionsOf(session, IN_AUTO), session));

      assertThat(hls.audio().map(audio -> audio.decision().mode())).contains(AudioMode.COPY);
      assertThat(hls.audioRenditions().map(SignedDecisions.AudioRenditions::renditions))
          .contains(List.of(new SignedDecisions.AudioRendition(1, stereoAac().decision())));
    }

    @Test
    @DisplayName(
        "Should read the encode's profile, burned-in track and lossless audio when the stream"
            + " session encodes them")
    void shouldReadTheEncodesProfileBurnedInTrackAndLosslessAudioWhenTheStreamSessionEncodesThem() {
      var stereoFlac = flacDecision(ChannelLayout.STEREO);
      var session =
          defaultLadderSessionBuilder()
              .fixedMediaEnd(Optional.of(Duration.ofMinutes(95)))
              .transcodeDecision(
                  fullTranscodeDecision("hevc").toBuilder()
                      .encodeCodecProfile(Optional.of(EncodeCodecProfile.HEVC_MAIN_10))
                      .videoEncodeFormat(EncodeFormat.hdr(VideoRange.PQ))
                      .burnedInSubtitle(
                          Optional.of(new BurnedInSubtitle(3, ImageSubtitleFormat.PGS)))
                      .audioDecision(stereoFlac)
                      .audioStreamIndex(OptionalInt.of(1))
                      .audioDelivery(
                          SessionAudioDelivery.Renditions.builder()
                              .defaultTrackStreamIndex(1)
                              .renditions(
                                  List.of(
                                      new AudioRendition(1, stereoFlac),
                                      new AudioRendition(
                                          2, flacDecision(ChannelLayout.FIVE_POINT_ONE))))
                              .replacementAudioTrackStreamIndexes(List.of())
                              .build())
                      .build())
              .build();

      var hls = hlsOf(verify(service.signedDecisionsOf(session, IN_AUTO), session));

      assertThat(hls.video().encodeCodecProfile()).contains(EncodeCodecProfile.HEVC_MAIN_10);
      assertThat(hls.video().encodeRange()).isEqualTo(VideoRange.PQ);
      assertThat(hls.video().encodeBitDepth()).isEqualTo(10);
      assertThat(hls.burnedInSubtitle())
          .contains(new SignedDecisions.BurnedIn(3, ImageSubtitleFormat.PGS));
      assertThat(hls.audio())
          .contains(new SignedDecisions.SessionAudio("flac", flacEncode(ChannelLayout.STEREO)));
      assertThat(hls.audioRenditions())
          .contains(
              new SignedDecisions.AudioRenditions(
                  List.of(
                      new SignedDecisions.AudioRendition(1, flacEncode(ChannelLayout.STEREO)),
                      new SignedDecisions.AudioRendition(
                          2, flacEncode(ChannelLayout.FIVE_POINT_ONE))),
                  List.of()));
      assertThat(hls.segments().mediaEndNanos()).isEqualTo(Duration.ofMinutes(95).toNanos());
    }

    @Test
    @DisplayName(
        "Should read the bitstream rewrites and Dolby Vision output when the stream session copies"
            + " the video")
    void shouldReadTheBitstreamRewritesAndDolbyVisionOutputWhenTheStreamSessionCopiesTheVideo() {
      var hevc =
          defaultProbeBuilder()
              .videoCodec("hevc")
              .videoPlaybackFacts(Optional.of(hevcProfileSevenPqFacts()))
              .build();
      var session =
          defaultSessionBuilder()
              .mediaProbe(hevc)
              .transcodeDecision(
                  remuxDecisionBuilder()
                      .videoCodecFamily("hevc")
                      .videoSource(hevc.videoPlaybackFacts())
                      .videoBitstreamRewrites(
                          List.of(
                              BitstreamRewrite.CONVERT_DOLBY_VISION_PROFILE_7_TO_8_1,
                              BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD))
                      .videoDolbyVisionOutput(
                          Optional.of(new DolbyVisionOutput(DolbyVisionProfile.PROFILE_8_1, 6)))
                      .build())
              .build();

      var video = hlsOf(verify(service.signedDecisionsOf(session, IN_AUTO), session)).video();

      assertThat(video.bitstreamRewrites())
          .containsExactly(
              BitstreamRewrite.CONVERT_DOLBY_VISION_PROFILE_7_TO_8_1,
              BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD);
      assertThat(video.dolbyVisionOutput())
          .contains(new SignedDecisions.DolbyVision(DolbyVisionProfile.PROFILE_8_1, 6));
    }

    @Test
    @DisplayName(
        "Should read the encode and the encoder of the lower variants when the stream session lists"
            + " them beside its copy")
    void shouldReadTheEncodeAndTheEncoderOfTheLowerVariantsWhenTheSessionListsThemBesideItsCopy() {
      var session =
          copyLadderSessionBuilder()
              .variantEncoders(Map.of("480p", NVENC, "1080p", NVENC, "720p", NVENC, "360p", NVENC))
              .build();

      var hls = hlsOf(verify(service.signedDecisionsOf(session, IN_AUTO), session));

      assertThat(hls.transcodeMode()).isEqualTo(TranscodeMode.REMUX);
      assertThat(hls.video().encodeCodecProfile()).contains(EncodeCodecProfile.H264_HIGH);
      assertThat(hls.encoder().map(SignedDecisions.Encoder::name)).contains("h264_nvenc");
      assertThat(hls.ladder())
          .extracting(SignedDecisions.Variant::label)
          .containsExactly("480p", "1080p", "720p", "360p");
    }

    @Test
    @DisplayName(
        "Should keep the file's path and track titles out of the claims when the decisions are"
            + " signed")
    void shouldKeepTheFilesPathAndTrackTitlesOutOfTheClaimsWhenTheDecisionsAreSigned()
        throws Exception {
      var session =
          defaultLadderSessionBuilder()
              .sourcePath(Path.of("/media/Distinctive Film (2026)/film.mkv"))
              .mediaProbe(
                  defaultProbeBuilder()
                      .streams(
                          List.of(
                              ProbeFixture.audioStreamBuilder("aac")
                                  .index(1)
                                  .title(Optional.of("Distinctive Commentary"))
                                  .build()))
                      .build())
              .build();

      var signed = SignedJWT.parse(service.signedDecisionsOf(session, IN_AUTO));

      assertThat(signed.getPayload().toString()).doesNotContain("Distinctive");
    }

    @Test
    @DisplayName("Should read no audio when the stream session delivers video alone")
    void shouldReadNoAudioWhenTheStreamSessionDeliversVideoAlone() {
      var session =
          defaultLadderSessionBuilder()
              .mediaProbe(defaultProbeBuilder().audioCodec(null).build())
              .transcodeDecision(
                  fullTranscodeDecision("h264").toBuilder()
                      .transcodeMode(TranscodeMode.VIDEO_TRANSCODE)
                      .audioDecision(AudioDecision.none())
                      .build())
              .build();

      var hls = hlsOf(verify(service.signedDecisionsOf(session, IN_AUTO), session));

      assertThat(hls.audio()).isEmpty();
    }

    @Test
    @DisplayName(
        "Should fingerprint the stored keyframes when a stream copy opens segments at them")
    void shouldFingerprintTheStoredKeyframesWhenAStreamCopyOpensSegmentsAtThem() {
      var session = defaultSessionBuilder().build();

      var segments = hlsOf(verify(service.signedDecisionsOf(session, IN_AUTO), session)).segments();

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
    @DisplayName("Should read the audio track position when the stream session plays directly")
    void shouldReadTheAudioTrackPositionWhenTheStreamSessionPlaysDirectly() {
      var session =
          directPlaySessionBuilder().directPlayAudioTrackPosition(OptionalInt.of(1)).build();

      var verification = verify(service.signedDecisionsOf(session, IN_AUTO), session);

      assertThat(verification)
          .isInstanceOfSatisfying(
              Verified.class,
              verified ->
                  assertThat(verified.decisions().delivery())
                      .isEqualTo(new SignedDecisions.DirectPlay(OptionalInt.of(1))));
    }

    @Test
    @DisplayName(
        "Should read the requested choice and the format change with its upload speed when they were"
            + " signed")
    void shouldReadTheRequestedChoiceAndTheFormatChangeWithItsUploadSpeedWhenTheyWereSigned() {
      var session = defaultLadderSessionBuilder().build();
      var choice =
          new SignedChoice(
              VideoQuality.HIGH_720P,
              Optional.of(PlaybackFormatChange.HDR_NOT_KEPT),
              Optional.of(new UploadBudgetCause(11)));

      var verification = verify(service.signedDecisionsOf(session, choice), session);

      assertThat(verification)
          .isInstanceOfSatisfying(
              Verified.class,
              verified -> {
                var decisions = verified.decisions();
                assertThat(decisions.requestedChoice()).isEqualTo(VideoQuality.HIGH_720P);
                assertThat(decisions.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
                assertThat(decisions.formatChangeUploadMegabitsPerSecond()).hasValue(11);
              });
    }

    // The stream URL carries every claim, so an absent decision takes no room in it.
    @Test
    @DisplayName("Should leave absent decisions out of the claims when the decisions are signed")
    void shouldLeaveAbsentDecisionsOutOfTheClaimsWhenTheDecisionsAreSigned() throws Exception {
      var session =
          defaultLadderSessionBuilder()
              .transcodeDecision(
                  fullTranscodeDecision("h264").toBuilder()
                      .audioStreamIndex(OptionalInt.of(1))
                      .audioDelivery(
                          new SessionAudioDelivery.Renditions(
                              1,
                              List.of(new AudioRendition(1, AudioDecision.stereoAac())),
                              List.of()))
                      .build())
              .build();

      var signed = SignedJWT.parse(service.signedDecisionsOf(session, IN_AUTO));

      assertThat(signed.getPayload().toString()).doesNotContain("null").doesNotContain("[]");
    }

    @Test
    @DisplayName("Should refuse to sign when the stream session or its choice is missing")
    void shouldRefuseToSignWhenTheStreamSessionOrItsChoiceIsMissing() {
      var session = defaultLadderSessionBuilder().build();

      assertThatNullPointerException()
          .isThrownBy(() -> service.signedDecisionsOf(null, IN_AUTO))
          .withMessageContaining("session is marked non-null");
      assertThatNullPointerException()
          .isThrownBy(() -> service.signedDecisionsOf(session, null))
          .withMessageContaining("choice is marked non-null");
    }

    @Test
    @DisplayName(
        "Should refuse the decisions when nothing says whether the format change or its upload speed"
            + " is absent")
    void shouldRefuseTheDecisionsWhenNothingSaysWhetherTheFormatChangeOrItsSpeedIsAbsent() {
      var session = defaultLadderSessionBuilder().build();
      var decisions =
          SignedDecisions.builder()
              .playbackSessionId(session.getPlaybackSessionId())
              .streamSessionId(session.getStreamSessionId())
              .accountId(session.getAuthority().accountId())
              .profileId(session.getAuthority().profileId())
              .mediaFileId(session.getMediaFileId())
              .source(Optional.empty())
              .subtitleExtractionAttemptId(Optional.empty())
              .startingSubtitleTrackNumber(OptionalInt.empty())
              .startPositionNanos(OptionalLong.empty())
              .networkRoute(NetworkRoute.INTERNET)
              .requestedChoice(VideoQuality.AUTO)
              .delivery(new SignedDecisions.DirectPlay(OptionalInt.empty()));

      assertThatNullPointerException()
          .isThrownBy(decisions::build)
          .withMessageContaining("formatChange is marked non-null");
      decisions.formatChange(Optional.empty());
      assertThatNullPointerException()
          .isThrownBy(decisions::build)
          .withMessageContaining("formatChangeUploadMegabitsPerSecond is marked non-null");
    }

    @Test
    @DisplayName("Should hand out the same signed decisions when the stream session is read again")
    void shouldHandOutTheSameSignedDecisionsWhenTheStreamSessionIsReadAgain() {
      var session = defaultLadderSessionBuilder().build();

      var first = service.signedDecisionsOf(session, IN_AUTO);

      assertThat(service.signedDecisionsOf(session, IN_AUTO)).isEqualTo(first);
    }

    @Test
    @DisplayName("Should hand out the same signed decisions when two first reads overlap")
    void shouldHandOutTheSameSignedDecisionsWhenTwoFirstReadsOverlap() throws Exception {
      var firstSigned = new CompletableFuture<Void>();
      var release = new CompletableFuture<Void>();
      var pausingFirst = new AtomicBoolean(true);
      var signer = config.jwtEncoder(keys);
      JwtEncoder pausingFirstSigning =
          parameters -> {
            var signed = signer.encode(parameters);
            if (pausingFirst.getAndSet(false)) {
              firstSigned.complete(null);
              release.orTimeout(5, TimeUnit.SECONDS).join();
            }

            return signed;
          };
      var overlapping = new SignedDecisionsService(pausingFirstSigning, keys, STREAMING_PROPERTIES);
      var session = defaultLadderSessionBuilder().build();

      try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
        var first = executor.submit(() -> overlapping.signedDecisionsOf(session, IN_AUTO));
        firstSigned.get(5, TimeUnit.SECONDS);
        var second = overlapping.signedDecisionsOf(session, IN_AUTO);
        release.complete(null);

        assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(second);
        assertThat(overlapping.signedDecisionsOf(session, IN_AUTO)).isEqualTo(second);
      }
    }
  }

  @Nested
  @DisplayName("Binding to the request")
  class BindingToTheRequest {

    // Its hexadecimal letters have an uppercase form.
    private static final UUID PLAYBACK_SESSION_ID =
        UUID.fromString("5e474efa-df47-407a-9716-b97fb2f04e12");

    private final StreamSession session =
        defaultLadderSessionBuilder().playbackSessionId(PLAYBACK_SESSION_ID).build();
    private final String signedDecisions = service.signedDecisionsOf(session, IN_AUTO);

    @Test
    @DisplayName("Should reject the signed decisions when the playback token names another Account")
    void shouldRejectTheSignedDecisionsWhenThePlaybackTokenNamesAnotherAccount() {
      var token = playbackIdentityBuilderFor(session).accountId(UUID.randomUUID()).build();

      assertThat(service.verify(urlOf(session, signedDecisions), token))
          .isInstanceOf(Rejected.class);
    }

    @Test
    @DisplayName("Should reject the signed decisions when the playback token names another Profile")
    void shouldRejectTheSignedDecisionsWhenThePlaybackTokenNamesAnotherProfile() {
      var token = playbackIdentityBuilderFor(session).profileId(UUID.randomUUID()).build();

      assertThat(service.verify(urlOf(session, signedDecisions), token))
          .isInstanceOf(Rejected.class);
    }

    @Test
    @DisplayName("Should reject the signed decisions when the path names another stream session")
    void shouldRejectTheSignedDecisionsWhenThePathNamesAnotherStreamSession() {
      var url =
          new StreamRequestUrl(
              UUID.randomUUID(), signedDecisions, Optional.of(playbackSessionIdOf(session)));

      assertThat(service.verify(url, playbackIdentityFor(session))).isInstanceOf(Rejected.class);
    }

    // Envoy hashes the raw text of ps, so only the exact text that the server wrote routes the
    // playback session's requests to one server instance (ADR 0119).
    @ParameterizedTest(name = "{0}")
    @MethodSource("psOtherThanTheSignedPlaybackSessionId")
    @DisplayName(
        "Should reject the signed decisions when ps differs from the signed playback session ID")
    void shouldRejectTheSignedDecisionsWhenPsDiffersFromTheSignedPlaybackSessionId(
        Optional<String> ps) {
      var url = new StreamRequestUrl(session.getStreamSessionId(), signedDecisions, ps);

      assertThat(service.verify(url, playbackIdentityFor(session))).isInstanceOf(Rejected.class);
    }

    static Stream<Named<Optional<String>>> psOtherThanTheSignedPlaybackSessionId() {
      return Stream.of(
          named("another playback session", Optional.of(UUID.randomUUID().toString())),
          named("the signed ID in uppercase", Optional.of("5E474EFA-DF47-407A-9716-B97FB2F04E12")),
          named("no ps", Optional.empty()));
    }

    @Test
    @DisplayName(
        "Should reject the signed decisions when the playback token names another stream session")
    void shouldRejectTheSignedDecisionsWhenThePlaybackTokenNamesAnotherStreamSession() {
      var token = playbackIdentityBuilderFor(session).streamSessionId(UUID.randomUUID()).build();

      assertThat(service.verify(urlOf(session, signedDecisions), token))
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
              .issue(identity, playbackTokenGrantFor(session).build())
              .value();

      assertThat(service.verify(urlOf(session, playbackToken), playbackIdentityFor(session)))
          .isInstanceOf(Rejected.class);
    }

    @Test
    @DisplayName("Should sign with ES256 under their own type when the decisions are signed")
    void shouldSignWithEs256UnderTheirOwnTypeWhenTheDecisionsAreSigned() throws Exception {
      var session = defaultLadderSessionBuilder().build();

      var header = SignedJWT.parse(service.signedDecisionsOf(session, IN_AUTO)).getHeader();

      assertThat(header.getAlgorithm()).isEqualTo(JWSAlgorithm.ES256);
      assertThat(header.getType()).isEqualTo(SIGNED_DECISIONS_TYPE);
    }

    @Test
    @DisplayName("Should verify the signed decisions when they are signed again under their type")
    void shouldVerifyTheSignedDecisionsWhenTheyAreSignedAgainUnderTheirType() throws Exception {
      var session = defaultLadderSessionBuilder().build();
      var signed = service.signedDecisionsOf(session, IN_AUTO);

      assertThat(verify(resignedAs(signed, SIGNED_DECISIONS_TYPE), session))
          .isInstanceOf(Verified.class);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("typesOtherThanSignedDecisions")
    @DisplayName("Should reject the signed decisions when their header names another type")
    void shouldRejectTheSignedDecisionsWhenTheirHeaderNamesAnotherType(JOSEObjectType type)
        throws Exception {
      var session = defaultLadderSessionBuilder().build();
      var signed = service.signedDecisionsOf(session, IN_AUTO);

      assertThat(verify(resignedAs(signed, type), session)).isInstanceOf(Rejected.class);
    }

    static Stream<Named<JOSEObjectType>> typesOtherThanSignedDecisions() {
      return Stream.of(
          named("no type", null),
          named("JWT", JOSEObjectType.JWT),
          named("an unrelated type", new JOSEObjectType("media+jwt")));
    }

    @Test
    @DisplayName("Should verify the signed decisions when a retired verification key signed them")
    void shouldVerifyTheSignedDecisionsWhenARetiredVerificationKeySignedThem() throws Exception {
      var retired = newKey();
      var retiredKeys = keysOf(retired, List.of());
      var session = defaultLadderSessionBuilder().build();
      var signedDecisions = serviceWith(retiredKeys).signedDecisionsOf(session, IN_AUTO);

      var rotated = serviceWith(keysOf(newKey(), List.of(retired)));

      assertThat(rotated.verify(urlOf(session, signedDecisions), playbackIdentityFor(session)))
          .isInstanceOf(Verified.class);
    }

    @Test
    @DisplayName("Should reject the signed decisions when no verification key signed them")
    void shouldRejectTheSignedDecisionsWhenNoVerificationKeySignedThem() throws Exception {
      var session = defaultLadderSessionBuilder().build();
      var signedDecisions =
          serviceWith(keysOf(newKey(), List.of())).signedDecisionsOf(session, IN_AUTO);

      assertThat(service.verify(urlOf(session, signedDecisions), playbackIdentityFor(session)))
          .isInstanceOf(Rejected.class);
    }

    @Test
    @DisplayName("Should reject the signed decisions when they are not a signed token")
    void shouldRejectTheSignedDecisionsWhenTheyAreNotASignedToken() {
      var session = defaultLadderSessionBuilder().build();

      assertThat(service.verify(urlOf(session, "decisions"), playbackIdentityFor(session)))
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
      var signed = service.signedDecisionsOf(session, IN_AUTO);

      var otherVersion = resignedWith(signed, Map.of("v", 2));

      assertThat(service.verify(urlOf(session, otherVersion), playbackIdentityFor(session)))
          .isInstanceOf(UnknownFormatVersion.class);
    }

    @Test
    @DisplayName("Should reject the signed decisions when their claims do not form decisions")
    void shouldRejectTheSignedDecisionsWhenTheirClaimsDoNotFormDecisions() throws Exception {
      var session = defaultLadderSessionBuilder().build();
      var signed = service.signedDecisionsOf(session, IN_AUTO);

      var unreadable = resignedWith(signed, Map.of("d", "hls"));

      assertThat(service.verify(urlOf(session, unreadable), playbackIdentityFor(session)))
          .isInstanceOf(Rejected.class);
    }

    // Another release signed them before clients attested their network route (ADR 0104).
    @Test
    @DisplayName("Should reject the signed decisions when they name no network route")
    void shouldRejectTheSignedDecisionsWhenTheyNameNoNetworkRoute() throws Exception {
      var session = defaultLadderSessionBuilder().build();
      var signed = service.signedDecisionsOf(session, IN_AUTO);

      var withoutRoute = resignedWithout(signed, "nr");

      assertThat(verify(withoutRoute, session)).isInstanceOf(Rejected.class);
    }

    // Another release signed them before they held the playback session's choice (ADR 0119).
    @Test
    @DisplayName("Should reject the signed decisions when they name no requested choice")
    void shouldRejectTheSignedDecisionsWhenTheyNameNoRequestedChoice() throws Exception {
      var session = defaultLadderSessionBuilder().build();
      var signed = service.signedDecisionsOf(session, IN_AUTO);

      var withoutChoice = resignedWithout(signed, "rc");

      assertThat(verify(withoutChoice, session)).isInstanceOf(Rejected.class);
    }

    // Only the upload budget has a speed, and it causes no other format change (ADR 0106).
    @ParameterizedTest
    @MethodSource("uploadSpeedsWithoutHdrNotKept")
    @DisplayName(
        "Should reject the signed decisions when they name an upload speed without HDR_NOT_KEPT")
    void shouldRejectTheSignedDecisionsWhenTheyNameAnUploadSpeedWithoutHdrNotKept(
        Map<String, Object> claims) throws Exception {
      var session = defaultLadderSessionBuilder().build();
      var signed = service.signedDecisionsOf(session, IN_AUTO);

      var withASpeed = resignedWith(signed, claims);

      assertThat(verify(withASpeed, session)).isInstanceOf(Rejected.class);
    }

    static Stream<Map<String, Object>> uploadSpeedsWithoutHdrNotKept() {
      return Stream.of(Map.of("fs", 11), Map.of("fc", "COPY_FAILED", "fs", 11));
    }

    @Test
    @DisplayName(
        "Should reject the signed decisions when their format change differs from the one that was"
            + " signed")
    void shouldRejectTheSignedDecisionsWhenTheirFormatChangeDiffersFromTheSignedOne()
        throws Exception {
      var session = defaultLadderSessionBuilder().build();
      var copyFailed =
          new SignedChoice(
              VideoQuality.ORIGINAL,
              Optional.of(PlaybackFormatChange.COPY_FAILED),
              Optional.empty());
      var original = SignedJWT.parse(service.signedDecisionsOf(session, copyFailed));
      var signedAgain =
          SignedJWT.parse(resignedWith(original.serialize(), Map.of("fc", "HDR_NOT_KEPT")));

      var changed =
          new SignedJWT(
              original.getHeader().toBase64URL(),
              signedAgain.getPayload().toBase64URL(),
              original.getSignature());

      assertThat(verify(signedAgain.serialize(), session)).isInstanceOf(Verified.class);
      assertThat(verify(changed.serialize(), session)).isInstanceOf(Rejected.class);
    }

    @Test
    @DisplayName("Should reject the signed decisions when their claims hold an unexpected field")
    void shouldRejectTheSignedDecisionsWhenTheirClaimsHoldAnUnexpectedField() throws Exception {
      var session = defaultLadderSessionBuilder().build();
      var signed = service.signedDecisionsOf(session, IN_AUTO);

      var extended = resignedWith(signed, Map.of("x", 1));

      assertThat(verify(extended, session)).isInstanceOf(Rejected.class);
    }
  }

  private SignedDecisionsVerification verify(String signedDecisions, StreamSession session) {
    return service.verify(urlOf(session, signedDecisions), playbackIdentityFor(session));
  }

  // The URL that the server hands out for the stream session, with these signed decisions.
  private static StreamRequestUrl urlOf(StreamSession session, String signedDecisions) {
    return new StreamRequestUrl(
        session.getStreamSessionId(), signedDecisions, Optional.of(playbackSessionIdOf(session)));
  }

  private static String playbackSessionIdOf(StreamSession session) {
    return session.getPlaybackSessionId().toString();
  }

  private String fingerprintOf(StreamSession session) {
    return hlsOf(verify(service.signedDecisionsOf(session, IN_AUTO), session))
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
        .streamSessionId(session.getStreamSessionId());
  }

  // The layout of an encode holds its channel count.
  private static SignedDecisions.SessionAudio stereoAac() {
    return new SignedDecisions.SessionAudio(
        "aac",
        SignedDecisions.Audio.builder()
            .mode(AudioMode.TRANSCODE)
            .channels(OptionalInt.empty())
            .bitrate(OptionalLong.of(128_000L))
            .channelLayout(Optional.of(ChannelLayout.STEREO))
            .writtenSamples(Optional.empty())
            .build());
  }

  // A FLAC encode's written samples and channels give its bitrate.
  private static SignedDecisions.Audio flacEncode(ChannelLayout layout) {
    return SignedDecisions.Audio.builder()
        .mode(AudioMode.TRANSCODE)
        .channels(OptionalInt.empty())
        .bitrate(OptionalLong.empty())
        .channelLayout(Optional.of(layout))
        .writtenSamples(Optional.of(new SignedDecisions.WrittenSamples(48_000, 16)))
        .build();
  }

  private static AudioDecision flacDecision(ChannelLayout layout) {
    var samples = new WrittenSamples(48_000, 16);
    return AudioDecision.builder()
        .mode(AudioMode.TRANSCODE)
        .codec("flac")
        .channels(layout.getChannels())
        .bitrate(samples.averageBitrate(layout.getChannels()))
        .channelLayout(Optional.of(layout))
        .writtenSamples(Optional.of(samples))
        .build();
  }

  private static SignedDecisions.Variant.VariantBuilder variantBuilder() {
    return SignedDecisions.Variant.builder().frameRateNumerator(24).frameRateDenominator(1);
  }

  // Signs the claims again with the current key, with some of them replaced.
  private String resignedWith(String signed, Map<String, Object> replaced)
      throws ParseException, JOSEException {
    var original = SignedJWT.parse(signed);
    var claims = new JWTClaimsSet.Builder(original.getJWTClaimsSet());
    replaced.forEach(claims::claim);
    return signedWithTheCurrentKey(original.getHeader(), claims.build());
  }

  private String resignedWithout(String signed, String claim) throws ParseException, JOSEException {
    var original = SignedJWT.parse(signed);
    var claims = new HashMap<>(original.getJWTClaimsSet().getClaims());
    assertThat(claims.remove(claim)).isNotNull();
    return signedWithTheCurrentKey(original.getHeader(), JWTClaimsSet.parse(claims));
  }

  // A Dolby Vision profile 7 source: a 10-bit PQ base layer with a full enhancement layer.
  private static VideoPlaybackFacts hevcProfileSevenPqFacts() {
    var profileSeven =
        DolbyVision.Present.builder()
            .declared(
                Optional.of(
                    DolbyVisionConfiguration.builder()
                        .profile(OptionalInt.of(7))
                        .level(OptionalInt.of(6))
                        .baseLayerCompatibilityId(OptionalInt.of(6))
                        .baseLayer(true)
                        .enhancementLayer(true)
                        .rpu(true)
                        .build()))
            .observedRpu(Presence.PRESENT)
            .enhancementLayer(DolbyVisionEnhancementLayer.FEL)
            .build();
    return VideoPlaybackFactsFixture.sdrH264FactsBuilder()
        .streamIndex(0)
        .codecFamily(Optional.of(ProbedCodecFamily.HEVC))
        .codecString(Optional.of("hvc1.2.4.L153.B0"))
        .dynamicRange(new VideoDynamicRange(CompatibleBase.PQ, Presence.ABSENT, profileSeven))
        .bitDepth(OptionalInt.of(10))
        .build();
  }

  // Signs the claims again with the current key, under a header that names the given type.
  private String resignedAs(String signed, JOSEObjectType type)
      throws ParseException, JOSEException {
    var original = SignedJWT.parse(signed);
    var header = new JWSHeader.Builder(original.getHeader()).type(type).build();
    return signedWithTheCurrentKey(header, original.getJWTClaimsSet());
  }

  private String signedWithTheCurrentKey(JWSHeader header, JWTClaimsSet claims)
      throws JOSEException {
    var resigned = new SignedJWT(header, claims);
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
