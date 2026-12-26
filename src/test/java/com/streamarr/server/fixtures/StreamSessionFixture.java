package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.directPlayDeclarationBuilder;
import static com.streamarr.server.fixtures.Registrations.reg;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.EncodeCodecProfile;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.LowerVariantEncode;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.SubtitleDecision;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.PlaybackTokenGrant;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.PlaybackRequest;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.UUID;
import java.util.stream.Stream;

public final class StreamSessionFixture {

  private static final Duration DEFAULT_MEDIA_DURATION = Duration.ofMinutes(120);

  // Keyframes every 2 s place one in every interval of any whole-second period of 2 s or more.
  private static final KeyframeKnowledge DEFAULT_KEYFRAMES =
      ProbeFixture.keyframesEvery(Duration.ofSeconds(2), DEFAULT_MEDIA_DURATION);

  private StreamSessionFixture() {}

  public static StreamSession.StreamSessionBuilder defaultSessionBuilder() {
    return StreamSession.builder()
        .playbackSessionId(UUID.randomUUID())
        .registration(reg(UUID.randomUUID()))
        .mediaFileId(UUID.randomUUID())
        .authority(defaultPlaybackAuthorityBuilder().build())
        .sourcePath(Path.of("/media/movie.mkv"))
        .mediaProbe(defaultProbeBuilder().build())
        .transcodeDecision(remuxDecision())
        .options(StreamingOptions.builder().build())
        .createdAt(Instant.now());
  }

  /** A direct-play stream session that serves an MP4 source file. */
  public static StreamSession.StreamSessionBuilder directPlaySessionBuilder() {
    return defaultSessionBuilder()
        .delivery(StreamDelivery.DIRECT_PLAY)
        .sourceContainer(SourceContainer.MP4)
        .sourcePath(Path.of("/media/movie.mp4"));
  }

  /** An encoding session whose ladder lists 1080p, then 720p. */
  public static StreamSession.StreamSessionBuilder abrSessionBuilder() {
    return defaultSessionBuilder()
        .transcodeDecision(fullTranscodeDecision("h264"))
        .variants(
            List.of(
                defaultVariantBuilder()
                    .width(1920)
                    .height(1080)
                    .videoBitrate(5_000_000L)
                    .label("1080p")
                    .build(),
                defaultVariantBuilder()
                    .width(1280)
                    .height(720)
                    .videoBitrate(3_000_000L)
                    .label("720p")
                    .build()));
  }

  /** A copying session that lists the default ladder's encoded lower variants after its copy. */
  public static StreamSession.StreamSessionBuilder copyLadderSessionBuilder() {
    return defaultLadderSessionBuilder()
        .transcodeDecision(
            remuxDecisionBuilder()
                .lowerVariantEncode(
                    Optional.of(
                        new LowerVariantEncode(
                            EncodeCodecProfile.H264_HIGH, EncodeFormat.SDR_8_BIT)))
                .build());
  }

  /**
   * An encoding session with the default ladder in the multivariant playlist's order: 480p first,
   * then 1080p, 720p and 360p.
   */
  public static StreamSession.StreamSessionBuilder defaultLadderSessionBuilder() {
    return defaultSessionBuilder()
        .transcodeDecision(fullTranscodeDecision("h264"))
        .variants(
            List.of(
                defaultVariantBuilder()
                    .width(854)
                    .height(480)
                    .videoBitrate(1_500_000L)
                    .label("480p")
                    .build(),
                defaultVariantBuilder()
                    .width(1920)
                    .height(1080)
                    .videoBitrate(5_000_000L)
                    .label("1080p")
                    .build(),
                defaultVariantBuilder()
                    .width(1280)
                    .height(720)
                    .videoBitrate(3_000_000L)
                    .label("720p")
                    .build(),
                defaultVariantBuilder()
                    .width(640)
                    .height(360)
                    .videoBitrate(800_000L)
                    .label("360p")
                    .build()));
  }

  public static MediaProbe.MediaProbeBuilder defaultProbeBuilder() {
    return MediaProbe.builder()
        .duration(DEFAULT_MEDIA_DURATION)
        .keyframes(DEFAULT_KEYFRAMES)
        .framerate(OptionalDouble.of(24.0))
        .width(1920)
        .height(1080)
        .videoCodec("h264")
        .audioCodec("aac")
        .bitrate(5_000_000)
        .videoPlaybackFacts(
            Optional.of(
                VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                    .streamIndex(0)
                    .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(new Fraction(24, 1)))
                    .build()));
  }

  public static PlaybackAuthority.PlaybackAuthorityBuilder defaultPlaybackAuthorityBuilder() {
    return PlaybackAuthority.builder()
        .authSessionId(UUID.randomUUID())
        .accountId(UUID.randomUUID())
        .householdId(UUID.randomUUID())
        .profileId(UUID.randomUUID());
  }

  public static PlaybackAuthority playbackAuthorityFor(UUID profileId) {
    return defaultPlaybackAuthorityBuilder().profileId(profileId).build();
  }

  /** Auto quality without viewer limits. */
  public static StreamingOptions defaultOptions() {
    return StreamingOptions.builder().quality(VideoQuality.AUTO).build();
  }

  /** Auto quality, to which a test adds the viewer's limits. */
  public static StreamingOptions.StreamingOptionsBuilder autoOptions() {
    return StreamingOptions.builder().quality(VideoQuality.AUTO);
  }

  /** Viewer's limits below the two pixels in either direction that an encode needs. */
  public static Stream<StreamingOptions> viewerMaximumsThatLeaveNoPicture() {
    return Stream.of(VideoQuality.AUTO, VideoQuality.FULL_HD_1080P)
        .flatMap(quality ->
            Stream.of(
                StreamingOptions.builder().quality(quality).maxHeight(1).build(),
                StreamingOptions.builder().quality(quality).maxWidth(1).build()));
  }

  public static CreateStreamSessionCommand createStreamSessionCommand(
      UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return createStreamSessionCommandBuilder(mediaFileId, profileId).options(options).build();
  }

  /** A command with Auto quality and the default capability declaration, for the profile. */
  public static CreateStreamSessionCommand.CreateStreamSessionCommandBuilder
      createStreamSessionCommandBuilder(UUID mediaFileId, UUID profileId) {
    return newStreamSessionCommandBuilder()
        .mediaFileId(mediaFileId)
        .identity(identityFor(playbackAuthorityFor(profileId)));
  }

  /** A command in Original that may direct-play, for a client that direct-plays Matroska. */
  public static CreateStreamSessionCommand.CreateStreamSessionCommandBuilder directPlayCommand(
      UUID mediaFileId) {
    return createStreamSessionCommandBuilder(mediaFileId, UUID.randomUUID())
        .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
        .capabilityDeclaration(directPlayDeclarationBuilder().build())
        .videoFormatConstraint(VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE);
  }

  /**
   * A command for a new stream session ID with Auto quality and the default capability declaration.
   * The caller names its media file and identity.
   */
  public static CreateStreamSessionCommand.CreateStreamSessionCommandBuilder
      newStreamSessionCommandBuilder() {
    return CreateStreamSessionCommand.builder()
        .playbackSessionId(UUID.randomUUID())
        .registration(StreamSessionRegistration.forNewStreamSession())
        .options(StreamingOptions.builder().quality(VideoQuality.AUTO).build())
        .capabilityDeclaration(
            ClientCapabilityDeclarationFixture.defaultDeclarationBuilder().build())
        .networkRoute(NetworkRoute.INTERNET);
  }

  public static PlaybackRequest playbackRequest(StreamSession session) {
    return PlaybackRequest.builder()
        .streamSessionId(session.getStreamSessionId())
        .identity(identityFor(session.getAuthority()))
        .delivery(session.getDelivery())
        .build();
  }

  public static PlaybackTokenGrant.PlaybackTokenGrantBuilder playbackTokenGrantFor(
      StreamSession session) {
    return PlaybackTokenGrant.builder()
        .streamSessionId(session.getStreamSessionId())
        .ownerProfileId(session.getAuthority().profileId())
        .validity(Duration.ofHours(1));
  }

  public static AuthenticatedIdentity identityFor(PlaybackAuthority authority) {
    return AuthenticatedIdentityFixture.profileScopedBuilder()
        .accountId(authority.accountId())
        .authSessionId(authority.authSessionId())
        .householdId(authority.householdId())
        .contextHouseholdId(authority.householdId())
        .profileId(authority.profileId())
        .build();
  }

  public static TranscodeDecision remuxDecision() {
    return remuxDecisionBuilder().build();
  }

  public static TranscodeDecision.TranscodeDecisionBuilder remuxDecisionBuilder() {
    return TranscodeDecision.builder()
        .transcodeMode(TranscodeMode.REMUX)
        .videoCodecFamily("h264")
        .audioDecision(
            AudioDecision.builder()
                .mode(AudioMode.COPY)
                .codec("aac")
                .channels(2)
                .bitrate(0)
                .sourceCodecString(Optional.of("mp4a.40.2"))
                .build())
        .subtitleDecision(SubtitleDecision.exclude())
        .videoSource(
            Optional.of(
                VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                    .streamIndex(0)
                    .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(new Fraction(24, 1)))
                    .build()));
  }

  /** A session that copies the probe's video, whose decision carries the probe's playback facts. */
  public static StreamSession.StreamSessionBuilder copySessionBuilder(MediaProbe probe) {
    return defaultSessionBuilder()
        .mediaProbe(probe)
        .transcodeDecision(
            remuxDecisionBuilder()
                .videoCodecFamily(probe.videoCodec())
                .videoSource(probe.videoPlaybackFacts())
                .build());
  }

  public static TranscodeDecision fullTranscodeDecision(String videoCodecFamily) {
    return fullTranscodeDecisionBuilder(videoCodecFamily).build();
  }

  public static TranscodeDecision.TranscodeDecisionBuilder fullTranscodeDecisionBuilder(
      String videoCodecFamily) {
    return TranscodeDecision.builder()
        .transcodeMode(TranscodeMode.FULL_TRANSCODE)
        .videoCodecFamily(videoCodecFamily)
        .audioDecision(AudioDecision.stereoAac())
        .subtitleDecision(SubtitleDecision.exclude())
        .videoSource(defaultProbeBuilder().build().videoPlaybackFacts());
  }

  /** A variant that encodes at the default probe's 24 fps output frame rate. */
  public static QualityVariant.QualityVariantBuilder defaultVariantBuilder() {
    return QualityVariant.builder().frameRate(new Fraction(24, 1));
  }

  public static TranscodeHandle mintHandle(long processId, TranscodeStatus status) {
    return new TranscodeHandle(processId, UUID.randomUUID(), status, 0);
  }

  public static StreamSession withActiveVariantHandles(StreamSession session) {
    for (var variant : session.getVariants()) {
      session.setVariantHandle(variant.label(), mintHandle(1L, TranscodeStatus.ACTIVE));
    }
    return session;
  }

  /** The label of the variant that the stream session's multivariant playlist lists first. */
  public static String firstListedVariant(StreamSession session) {
    if (session.listsDefaultVariant()) {
      return StreamSession.defaultVariant();
    }

    return session.getVariants().getFirst().label();
  }

  public static StreamSession buildActiveSession() {
    return buildActiveSessionOwnedBy(UUID.randomUUID());
  }

  public static StreamSession buildActiveSessionOwnedBy(UUID profileId) {
    var session = defaultSessionBuilder().authority(playbackAuthorityFor(profileId)).build();
    session.setHandle(mintHandle(1L, TranscodeStatus.ACTIVE));
    return session;
  }

  public static StreamSession.StreamSessionBuilder sessionWithDurationBuilder(int durationSeconds) {
    return defaultSessionBuilder()
        .mediaProbe(defaultProbeBuilder().duration(Duration.ofSeconds(durationSeconds)).build());
  }

  public static StreamSession.StreamSessionBuilder zeroDurationSessionBuilder() {
    return defaultSessionBuilder()
        .sourcePath(Path.of("/media/corrupt.mkv"))
        .mediaProbe(
            defaultProbeBuilder()
                .duration(Duration.ZERO)
                .framerate(OptionalDouble.empty())
                .width(0)
                .height(0)
                .bitrate(0)
                .build());
  }
}
