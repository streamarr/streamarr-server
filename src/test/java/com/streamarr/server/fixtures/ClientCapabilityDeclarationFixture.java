package com.streamarr.server.fixtures;

import com.streamarr.server.domain.streaming.AudioCapabilityEntry;
import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.DolbyVisionProfileCapability;
import com.streamarr.server.domain.streaming.ProbedCodecFamily;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.VideoCapabilityEntry;
import com.streamarr.server.domain.streaming.VideoCodecProfile;
import com.streamarr.server.domain.streaming.VideoCodecProfileCapability;
import java.util.Arrays;
import java.util.List;
import lombok.experimental.UtilityClass;

/**
 * Client capability declarations of a player that plays its entries over HLS. The entries are SDR
 * unless a method says otherwise.
 */
@UtilityClass
public class ClientCapabilityDeclarationFixture {

  /** One H.264 video capability entry and one stereo AAC audio capability entry. */
  public static ClientCapabilityDeclaration.ClientCapabilityDeclarationBuilder
      defaultDeclarationBuilder() {
    return ClientCapabilityDeclaration.builder()
        .video(List.of(h264EntryBuilder().build()))
        .audio(List.of(aacEntryBuilder().build()));
  }

  /** One SDR video capability entry for each codec family and one stereo AAC audio entry. */
  public static ClientCapabilityDeclaration.ClientCapabilityDeclarationBuilder
      declarationBuilderFor(ProbedCodecFamily... codecFamilies) {
    return defaultDeclarationBuilder()
        .video(
            Arrays.stream(codecFamilies)
                .map(family -> videoEntryBuilderFor(family).build())
                .toList());
  }

  /** The default declaration with an AV1 and an H.264 video entry, in that order. */
  public static ClientCapabilityDeclaration av1AndH264Declaration() {
    return declarationBuilderFor(ProbedCodecFamily.AV1, ProbedCodecFamily.H264).build();
  }

  /** The default declaration with one AV1 video entry that accepts the compatible bases. */
  public static ClientCapabilityDeclaration av1Declaration(List<CompatibleBase> compatibleBases) {
    return declarationBuilderFor(ProbedCodecFamily.AV1)
        .video(List.of(av1EntryBuilder().compatibleBases(compatibleBases).build()))
        .build();
  }

  /** The default declaration of a player that plays H.264 up to 1920x1080. */
  public static ClientCapabilityDeclaration landscapeHdDeclaration() {
    return defaultDeclarationBuilder()
        .video(List.of(h264EntryBuilder().maxWidth(1920).maxHeight(1080).build()))
        .build();
  }

  /** H.264, HEVC with a PQ base, and stereo AAC. */
  public static ClientCapabilityDeclaration pqDeclaration() {
    return declarationBuilderFor(ProbedCodecFamily.H264)
        .video(
            List.of(
                h264EntryBuilder().build(),
                hevcEntryBuilder()
                    .compatibleBases(List.of(CompatibleBase.SDR, CompatibleBase.PQ))
                    .build()))
        .build();
  }

  /** H.264, HEVC with a PQ base and Dolby Vision profile 8.1, and stereo AAC. */
  public static ClientCapabilityDeclaration profile81Declaration() {
    return declarationBuilderFor(ProbedCodecFamily.H264)
        .video(
            List.of(
                h264EntryBuilder().build(),
                hevcEntryBuilder()
                    .compatibleBases(List.of(CompatibleBase.SDR, CompatibleBase.PQ))
                    .dolbyVisionProfiles(
                        List.of(
                            DolbyVisionProfileCapability.builder()
                                .profile(DolbyVisionProfile.PROFILE_8_1)
                                .maxLevel(6)
                                .build()))
                    .build()))
        .build();
  }

  /** An HEVC entry that lists only Main 10, so it takes no encode of an 8-bit source. */
  public static ClientCapabilityDeclaration.ClientCapabilityDeclarationBuilder
      hevcMain10OnlyDeclarationBuilder() {
    return defaultDeclarationBuilder()
        .video(
            List.of(
                hevcEntryBuilder()
                    .codecProfiles(
                        List.of(
                            VideoCodecProfileCapability.builder()
                                .profile(VideoCodecProfile.HEVC_MAIN_10)
                                .maxLevel(51)
                                .build()))
                    .build()));
  }

  /** The entries of the default declaration, which also direct-play from Matroska. */
  public static ClientCapabilityDeclaration.ClientCapabilityDeclarationBuilder
      directPlayDeclarationBuilder() {
    return ClientCapabilityDeclaration.builder()
        .video(
            List.of(
                h264EntryBuilder().directPlayContainers(List.of(SourceContainer.MATROSKA)).build()))
        .audio(
            List.of(
                aacEntryBuilder().directPlayContainers(List.of(SourceContainer.MATROSKA)).build()));
  }

  /** The SDR video capability entry of this fixture for the codec family. */
  public static VideoCapabilityEntry.VideoCapabilityEntryBuilder videoEntryBuilderFor(
      ProbedCodecFamily codecFamily) {
    return switch (codecFamily) {
      case H264 -> h264EntryBuilder();
      case HEVC -> hevcEntryBuilder();
      case AV1 -> av1EntryBuilder();
      case OTHER -> throw new IllegalArgumentException("No entry names an unknown codec family");
    };
  }

  /** H.264 Constrained Baseline, Main and High up to level 5.2, 8-bit SDR, up to 4K at 60 fps. */
  public static VideoCapabilityEntry.VideoCapabilityEntryBuilder h264EntryBuilder() {
    return sdrEntryBuilder(ProbedCodecFamily.H264)
        .codecProfiles(
            List.of(
                upToLevel(VideoCodecProfile.H264_CONSTRAINED_BASELINE, 52),
                upToLevel(VideoCodecProfile.H264_MAIN, 52),
                upToLevel(VideoCodecProfile.H264_HIGH, 52)));
  }

  /** HEVC Main and Main 10 up to level 5.1, SDR, up to 4K at 60 fps. */
  public static VideoCapabilityEntry.VideoCapabilityEntryBuilder hevcEntryBuilder() {
    return sdrEntryBuilder(ProbedCodecFamily.HEVC)
        .maxBitDepth(10)
        .codecProfiles(
            List.of(
                upToLevel(VideoCodecProfile.HEVC_MAIN, 51),
                upToLevel(VideoCodecProfile.HEVC_MAIN_10, 51)));
  }

  /** AV1 Main up to level 5.1, SDR, up to 4K at 60 fps. */
  public static VideoCapabilityEntry.VideoCapabilityEntryBuilder av1EntryBuilder() {
    return sdrEntryBuilder(ProbedCodecFamily.AV1)
        .maxBitDepth(10)
        .codecProfiles(List.of(upToLevel(VideoCodecProfile.AV1_MAIN, 51)));
  }

  /** A codec profile capability that accepts the codec profile up to the codec level. */
  public static VideoCodecProfileCapability upToLevel(VideoCodecProfile profile, int maxLevel) {
    return VideoCodecProfileCapability.builder().profile(profile).maxLevel(maxLevel).build();
  }

  /** A stereo AAC audio capability entry that applies to HLS. */
  public static AudioCapabilityEntry.AudioCapabilityEntryBuilder aacEntryBuilder() {
    return audioEntryBuilder(AudioCodec.AAC);
  }

  /** A stereo audio capability entry for the codec that applies to HLS. */
  public static AudioCapabilityEntry.AudioCapabilityEntryBuilder audioEntryBuilder(
      AudioCodec codec) {
    return AudioCapabilityEntry.builder().codec(codec).maxChannels(2).hls(true);
  }

  private static VideoCapabilityEntry.VideoCapabilityEntryBuilder sdrEntryBuilder(
      ProbedCodecFamily codecFamily) {
    return VideoCapabilityEntry.builder()
        .codecFamily(codecFamily)
        .maxBitDepth(8)
        .maxWidth(3840)
        .maxHeight(2160)
        .maxFrameRate(60)
        .compatibleBases(List.of(CompatibleBase.SDR))
        .dolbyVisionProfiles(List.of())
        .hdr10Plus(false)
        .hls(true);
  }
}
