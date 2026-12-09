package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.AudioSessionRig.STEREO;
import static com.streamarr.server.services.streaming.AudioSessionRig.declaring;
import static com.streamarr.server.services.streaming.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.AudioSessionRig.sessionWith;

import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.SubtitleLayerFormat;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.services.streaming.AudioSessionRig.SessionRequest;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/** Files with subtitle tracks, and worker encoders that burn in, for an {@link AudioSessionRig}. */
final class ImageSubtitleSessions {

  static final Set<VideoEncodeFeature> EVERY_BURN_IN_FORMAT =
      Set.of(
          VideoEncodeFeature.BURN_IN_PGS,
          VideoEncodeFeature.BURN_IN_VOBSUB,
          VideoEncodeFeature.BURN_IN_DVB);

  // English stereo AAC at index 1, then each subtitle track from index 2.
  static SessionRequest.SessionRequestBuilder fileWith(
      StreamInfo.StreamInfoBuilder... subtitleTracks) {
    var tracks =
        Stream.concat(Stream.of(english("aac", STEREO).isDefault(true)), Stream.of(subtitleTracks))
            .toList();
    return sessionWith(tracks).declaration(declaring());
  }

  static SessionRequest.SessionRequestBuilder directPlayableFileWith(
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

  // H.264 and AAC entries that direct-play Matroska, from a player that selects its audio track.
  static ClientCapabilityDeclaration.ClientCapabilityDeclarationBuilder
      directPlayDeclarationBuilder() {
    var matroska = List.of(SourceContainer.MATROSKA);
    return ClientCapabilityDeclaration.builder()
        .video(List.of(h264EntryBuilder().directPlayContainers(matroska).build()))
        .audio(List.of(aacEntryBuilder().directPlayContainers(matroska).build()))
        .selectsAudioTrackInDirectPlay(true);
  }

  static ClientCapabilityDeclaration declaringALayerThatDraws(SubtitleLayerFormat... formats) {
    return defaultDeclarationBuilder().subtitleLayerFormats(List.of(formats)).build();
  }

  static StreamInfo.StreamInfoBuilder subtitleTrack(String codec) {
    return StreamInfo.builder()
        .codecType("subtitle")
        .codec(Optional.of(codec))
        .language(Optional.of("eng"));
  }

  static WorkerVerifiedEncoder libx264(Set<VideoEncodeFeature> features) {
    return softwareEncoder(
        EncoderBackend.builder().codecFamily("h264").encoder("libx264"), features);
  }

  static WorkerVerifiedEncoder nvenc(Set<VideoEncodeFeature> features) {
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
