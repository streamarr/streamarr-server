package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.hevcEntryBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.STEREO;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.declaring;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.sessionWith;

import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.DolbyVisionConfiguration;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.DolbyVisionProfileCapability;
import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.ProbedCodecFamily;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.SubtitleLayerFormat;
import com.streamarr.server.domain.streaming.VideoCodecProfile;
import com.streamarr.server.domain.streaming.VideoCodecTier;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoStreamProperties;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.services.streaming.decision.VideoFormatConstraint;
import com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SessionRequest;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.stream.Stream;

/** Files with subtitle tracks, and worker encoders that burn in, for an {@link AudioSessionRig}. */
public final class ImageSubtitleSessions {

  public static final Set<VideoEncodeFeature> EVERY_BURN_IN_FORMAT =
      Set.of(
          VideoEncodeFeature.BURN_IN_PGS,
          VideoEncodeFeature.BURN_IN_VOBSUB,
          VideoEncodeFeature.BURN_IN_DVB);

  // English stereo AAC at index 1, then each subtitle track from index 2.
  public static SessionRequest.SessionRequestBuilder fileWith(
      StreamInfo.StreamInfoBuilder... subtitleTracks) {
    var tracks =
        Stream.concat(Stream.of(english("aac", STEREO).isDefault(true)), Stream.of(subtitleTracks))
            .toList();
    return sessionWith(tracks).declaration(declaring());
  }

  public static SessionRequest.SessionRequestBuilder directPlayableFileWith(
      StreamInfo.StreamInfoBuilder... subtitleTracks) {
    var facts =
        VideoPlaybackFactsFixture.sdrH264FactsBuilder()
            .streamIndex(0)
            .videoProperties(
                Optional.of(VideoPlaybackFactsFixture.h264HighPropertiesBuilder().build()))
            .build();
    return fileWith(subtitleTracks)
        .probe(
            defaultProbeBuilder()
                .containerFormat(Optional.of("matroska,webm"))
                .videoPlaybackFacts(Optional.of(facts)))
        .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL))
        .videoFormatConstraint(VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE)
        .declaration(directPlayDeclarationBuilder().build());
  }

  // HEVC Main 10 with a Dolby Vision profile 8.1 record on a PQ base, for a client whose HEVC entry
  // declares profile 8.1 and whose H.264 entry takes an encode.
  public static SessionRequest.SessionRequestBuilder dolbyVisionFileWith(
      StreamInfo.StreamInfoBuilder... subtitleTracks) {
    var dolbyVision =
        DolbyVisionConfiguration.builder()
            .profile(OptionalInt.of(8))
            .level(OptionalInt.of(6))
            .baseLayerCompatibilityId(OptionalInt.of(1))
            .baseLayer(true)
            .rpu(true)
            .build();
    var facts =
        VideoPlaybackFactsFixture.sdrH264FactsBuilder()
            .streamIndex(0)
            .codecFamily(Optional.of(ProbedCodecFamily.fromProbedName("hevc")))
            .dynamicRange(
                new VideoDynamicRange(
                    CompatibleBase.PQ,
                    Presence.ABSENT,
                    new DolbyVision.Present(Optional.of(dolbyVision), Presence.PRESENT)))
            .bitDepth(OptionalInt.of(10))
            .codecString(Optional.of("hvc1.2.4.L150.90"))
            .videoProperties(
                Optional.of(
                    VideoStreamProperties.builder()
                        .codecProfile(Optional.of(VideoCodecProfile.HEVC_MAIN_10))
                        .codecLevel(OptionalInt.of(40))
                        .codecTier(Optional.of(VideoCodecTier.MAIN))
                        .firstFramesRead(true)
                        .build()))
            .build();
    var profile81 =
        DolbyVisionProfileCapability.builder()
            .profile(DolbyVisionProfile.PROFILE_8_1)
            .maxLevel(13)
            .build();
    var client =
        defaultDeclarationBuilder()
            .video(
                List.of(
                    hevcEntryBuilder()
                        .compatibleBases(List.of(CompatibleBase.SDR, CompatibleBase.PQ))
                        .dolbyVisionProfiles(List.of(profile81))
                        .build(),
                    h264EntryBuilder().build()))
            .build();
    return fileWith(subtitleTracks)
        .probe(
            defaultProbeBuilder()
                .containerFormat(Optional.of("matroska,webm"))
                .videoCodec("hevc")
                .videoPlaybackFacts(Optional.of(facts)))
        .declaration(client);
  }

  // H.264 and AAC entries that direct-play Matroska, from a player that selects its audio track.
  public static ClientCapabilityDeclaration.ClientCapabilityDeclarationBuilder
      directPlayDeclarationBuilder() {
    var matroska = List.of(SourceContainer.MATROSKA);
    return ClientCapabilityDeclaration.builder()
        .video(List.of(h264EntryBuilder().directPlayContainers(matroska).build()))
        .audio(List.of(aacEntryBuilder().directPlayContainers(matroska).build()))
        .selectsAudioTrackInDirectPlay(true);
  }

  public static ClientCapabilityDeclaration declaringALayerThatDraws(
      SubtitleLayerFormat... formats) {
    return defaultDeclarationBuilder().subtitleLayerFormats(List.of(formats)).build();
  }

  public static StreamInfo.StreamInfoBuilder subtitleTrack(String codec) {
    return StreamInfo.builder()
        .codecType("subtitle")
        .codec(Optional.of(codec))
        .language(Optional.of("eng"));
  }

  public static WorkerVerifiedEncoder libx264(Set<VideoEncodeFeature> features) {
    return softwareEncoder(
        EncoderBackend.builder().codecFamily("h264").encoder("libx264"), features);
  }

  public static WorkerVerifiedEncoder nvenc(Set<VideoEncodeFeature> features) {
    return WorkerVerifiedEncoder.builder()
        .backend(
            EncoderBackend.builder()
                .codecFamily("h264")
                .encoder("h264_nvenc")
                .kind(EncoderBackend.Kind.HARDWARE)
                .build())
        .keyframeVerified(true)
        .encodeFeatures(features)
        .build();
  }

  static WorkerVerifiedEncoder softwareEncoder(
      EncoderBackend.EncoderBackendBuilder backend, Set<VideoEncodeFeature> features) {
    return WorkerVerifiedEncoder.builder()
        .backend(backend.kind(EncoderBackend.Kind.SOFTWARE).build())
        .keyframeVerified(true)
        .encodeFeatures(features)
        .build();
  }

  private ImageSubtitleSessions() {}
}
