package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.upToLevel;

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
import com.streamarr.server.domain.streaming.VideoSampleEntry;
import java.util.List;
import java.util.OptionalInt;
import java.util.stream.Stream;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * The six clients of the Dolby Vision conformance matrix (streamarr/streamarr-server#399). Each
 * declaration is the one that the client's code on its main branch sends from its platform with an
 * HDR display, under the platform answers that {@link #provenance()} states. The server keeps no
 * copy of the clients' code, so a change on a client's main branch does not change these
 * declarations: update the declaration and its provenance together.
 */
@Getter
@RequiredArgsConstructor
public enum ConformanceClient {
  TVOS(
      "tvOS",
      "streamarr/streamarr-apple `Shared/Networking/SystemPlaybackCapabilityProvider.swift`,"
          + " `Shared/Models/VideoCapabilityEntry.swift` and"
          + " `Shared/Models/PlaybackHDRCapability.swift`. Assumed answers on an Apple TV 4K (3rd"
          + " generation) with a Dolby Vision display: HEVC hardware decode, no AV1 hardware decode,"
          + " `AVPlayer.eligibleForHDRPlayback` true, the display's HDR modes include HDR10 and HLG,"
          + " `dvh1.05.07` and `dvh1.08.07` play, and the HDMI output has 8 channels."),
  IOS(
      "iOS",
      "streamarr/streamarr-apple, the same files as tvOS. Assumed answers on an iPhone 15 Pro:"
          + " HEVC and AV1 hardware decode, `AVPlayer.eligibleForHDRPlayback` true, the display's"
          + " HDR modes include HDR10 and HLG, `dvh1.05.09`, `dvh1.08.09` and `dav1.10.09` play,"
          + " and the built-in speaker has 2 channels without Spatial Audio."),
  SAFARI(
      "Safari",
      "streamarr/streamarr-web `src/streaming/playbackCapabilities.ts`. Assumed answers in Safari"
          + " on a Mac with an M3 chip or later and an HDR display: `(dynamic-range: high)`"
          + " matches, `decodingInfo` answers HEVC smooth up to level 6.2 in SDR, PQ and HLG,"
          + " `dvh1.05.09` and `dvh1.08.09` supported and smooth, AV1 10-bit in SDR, PQ and HLG, no"
          + " `dav1`, and a stereo output."),
  CHROMIUM(
      "Chromium",
      "streamarr/streamarr-web `src/streaming/playbackCapabilities.ts`. Assumed answers in"
          + " Chromium with hardware HEVC decode and an HDR display: `(dynamic-range: high)`"
          + " matches, HEVC Main 10 and AV1 10-bit smooth in SDR, PQ and HLG, no `dvh1` and no"
          + " `dav1`, Opus and FLAC, and a stereo output."),
  FIREFOX(
      "Firefox on macOS",
      "streamarr/streamarr-web `src/streaming/playbackCapabilities.ts` at 4e022c1d. Measured"
          + " answers, from that code run in Playwright's build of Firefox 157 on macOS 26.6 on"
          + " 2026-11-30: `(video-dynamic-range: high)` matches in a headed window on a screen"
          + " that reports HDR, and not in a headless one, and `(dynamic-range: high)` never"
          + " matches."
          + " `decodingInfo` answers supported, smooth and power-efficient for H.264 High under"
          + " `avc1` and `avc3`, HEVC Main and Main 10 in SDR, and HEVC Main 10 in PQ and HLG, the"
          + " HEVC questions under `hvc1` and `hev1`, each up to 3840x2160 at 60 fps. It answers"
          + " supported and smooth for AV1 8-bit and 10-bit in SDR and AV1 10-bit in PQ and HLG, up"
          + " to 3840x2160 at 60 fps, from MP4 and Matroska files. It refuses every `dvh1` and"
          + " `dav1` question, answers AAC, Opus and FLAC supported and refuses AC-3, E-AC-3 and"
          + " ALAC. The audio output has 2 channels. Firefox on other operating systems is not"
          + " measured."),
  MEDIA3(
      "Media3 test app",
      "Assumed declaration; no client yet. No Android client exists, so this column assumes what a"
          + " Media3 test app on a SHIELD TV Pro (2019) with its stock software and a Dolby Vision"
          + " display would declare: H.264 and HEVC Main 10 up to 3840x2160 at 60 fps, SDR, PQ and"
          + " HLG, Dolby Vision profiles 5, 8.1 and 8.4 at level 9, no AV1, no HDR10+, and AAC,"
          + " AC-3 and E-AC-3 over 8 channels.");

  private static final List<CompatibleBase> SDR = List.of(CompatibleBase.SDR);
  private static final List<CompatibleBase> PQ_AND_HLG =
      List.of(CompatibleBase.PQ, CompatibleBase.HLG);
  private static final List<SourceContainer> MP4 = List.of(SourceContainer.MP4);
  private static final List<SourceContainer> MP4_AND_MOV =
      List.of(SourceContainer.MP4, SourceContainer.MOV);
  private static final List<SourceContainer> MP4_AND_MATROSKA =
      List.of(SourceContainer.MP4, SourceContainer.MATROSKA);

  /** The column's heading. */
  private final String title;

  /** The client file that the declaration follows and the platform answers that it assumes. */
  private final String provenance;

  /** The declaration that the client sends when it starts a stream session. */
  public ClientCapabilityDeclaration declaration() {
    return switch (this) {
      case TVOS -> tvos();
      case IOS -> ios();
      case SAFARI -> safari();
      case CHROMIUM -> chromium();
      case FIREFOX -> firefox();
      case MEDIA3 -> media3();
    };
  }

  // An Apple TV entry per codec family and range, up to 3840x2160 at 60 fps; the HDR entry lists
  // the Dolby Vision profiles of the HLS Authoring Specification at the highest level that plays.
  private static ClientCapabilityDeclaration tvos() {
    return ClientCapabilityDeclaration.builder()
        .video(
            List.of(
                appleH264(51).maxWidth(3840).maxHeight(2160).build(),
                appleHevcSdr(51).maxWidth(3840).maxHeight(2160).build(),
                appleHevcHdr(51)
                    .maxWidth(3840)
                    .maxHeight(2160)
                    .dolbyVisionProfiles(
                        dolbyVision(
                            7,
                            DolbyVisionProfile.PROFILE_5,
                            DolbyVisionProfile.PROFILE_8_1,
                            DolbyVisionProfile.PROFILE_8_4))
                    .build()))
        .audio(
            List.of(
                audio(AudioCodec.AAC, 8, MP4_AND_MOV),
                audio(AudioCodec.ALAC, 8, MP4_AND_MOV),
                audio(AudioCodec.FLAC, 8, MP4),
                audio(AudioCodec.AC3, 6, MP4_AND_MOV),
                audio(AudioCodec.EAC3, 8, MP4_AND_MOV),
                directPlayAudio(AudioCodec.OPUS, 8, MP4)))
        .selectsAudioTrackInDirectPlay(true)
        .build();
  }

  // The iPhone's entries stop at 1920x1080. Each audio codec splits into an HLS entry at the
  // speaker's 2 channels and a direct-play entry at the codec's maximum.
  private static ClientCapabilityDeclaration ios() {
    return ClientCapabilityDeclaration.builder()
        .video(
            List.of(
                appleH264(42).build(),
                appleHevcSdr(41).build(),
                appleHevcHdr(41)
                    .dolbyVisionProfiles(
                        dolbyVision(
                            9,
                            DolbyVisionProfile.PROFILE_5,
                            DolbyVisionProfile.PROFILE_8_1,
                            DolbyVisionProfile.PROFILE_8_4))
                    .build(),
                entry(ProbedCodecFamily.AV1)
                    .codecProfiles(List.of(upToLevel(VideoCodecProfile.AV1_MAIN, 41)))
                    .maxBitDepth(10)
                    .build(),
                entry(ProbedCodecFamily.AV1)
                    .codecProfiles(List.of(upToLevel(VideoCodecProfile.AV1_MAIN, 41)))
                    .maxBitDepth(10)
                    .compatibleBases(PQ_AND_HLG)
                    .dolbyVisionProfiles(
                        dolbyVision(
                            9,
                            DolbyVisionProfile.PROFILE_10_0,
                            DolbyVisionProfile.PROFILE_10_1,
                            DolbyVisionProfile.PROFILE_10_4))
                    .build()))
        .audio(
            Stream.of(
                    splitAudio(AudioCodec.AAC, 8, MP4_AND_MOV),
                    splitAudio(AudioCodec.ALAC, 8, MP4_AND_MOV),
                    splitAudio(AudioCodec.FLAC, 8, MP4),
                    splitAudio(AudioCodec.AC3, 6, MP4_AND_MOV),
                    splitAudio(AudioCodec.EAC3, 8, MP4_AND_MOV),
                    List.of(directPlayAudio(AudioCodec.OPUS, 8, MP4)))
                .flatMap(List::stream)
                .toList())
        .selectsAudioTrackInDirectPlay(true)
        .build();
  }

  // The web client splits an HEVC HDR entry that lists Dolby Vision into an HLS entry with the
  // profiles and a direct-play entry without them.
  private static ClientCapabilityDeclaration safari() {
    var hevcProfiles = List.of(upToLevel(VideoCodecProfile.HEVC_MAIN_10, 62));
    return ClientCapabilityDeclaration.builder()
        .video(
            List.of(
                webH264(List.of(VideoSampleEntry.AVC1)),
                webEntry(ProbedCodecFamily.HEVC)
                    .codecProfiles(
                        List.of(
                            upToLevel(VideoCodecProfile.HEVC_MAIN, 62),
                            upToLevel(VideoCodecProfile.HEVC_MAIN_10, 62)))
                    .maxBitDepth(10)
                    .directPlaySampleEntries(List.of(VideoSampleEntry.HVC1))
                    .build(),
                entry(ProbedCodecFamily.HEVC)
                    .codecProfiles(hevcProfiles)
                    .maxBitDepth(10)
                    .compatibleBases(PQ_AND_HLG)
                    .dolbyVisionProfiles(
                        dolbyVision(
                            9,
                            DolbyVisionProfile.PROFILE_5,
                            DolbyVisionProfile.PROFILE_8_1,
                            DolbyVisionProfile.PROFILE_8_4))
                    .build(),
                webEntry(ProbedCodecFamily.HEVC)
                    .codecProfiles(hevcProfiles)
                    .maxBitDepth(10)
                    .compatibleBases(PQ_AND_HLG)
                    .hls(false)
                    .directPlaySampleEntries(List.of(VideoSampleEntry.HVC1))
                    .build(),
                webAv1(SDR, MP4),
                webAv1(PQ_AND_HLG, MP4)))
        .audio(
            List.of(
                audio(AudioCodec.AAC, 2, MP4),
                audio(AudioCodec.AC3, 2, MP4),
                audio(AudioCodec.EAC3, 2, MP4)))
        .selectsAudioTrackInDirectPlay(true)
        .build();
  }

  private static ClientCapabilityDeclaration chromium() {
    return ClientCapabilityDeclaration.builder()
        .video(
            Stream.of(
                    List.of(webH264(List.of(VideoSampleEntry.AVC1, VideoSampleEntry.AVC3))),
                    webHevc(),
                    List.of(webAv1(SDR, MP4), webAv1(PQ_AND_HLG, MP4)))
                .flatMap(List::stream)
                .toList())
        .audio(webAudio(MP4))
        .build();
  }

  // Chromium's entries, except that AV1 and Opus direct-play from Matroska files as well.
  private static ClientCapabilityDeclaration firefox() {
    return ClientCapabilityDeclaration.builder()
        .video(
            Stream.of(
                    List.of(webH264(List.of(VideoSampleEntry.AVC1, VideoSampleEntry.AVC3))),
                    webHevc(),
                    List.of(webAv1(SDR, MP4_AND_MATROSKA), webAv1(PQ_AND_HLG, MP4_AND_MATROSKA)))
                .flatMap(List::stream)
                .toList())
        .audio(webAudio(MP4_AND_MATROSKA))
        .build();
  }

  private static ClientCapabilityDeclaration media3() {
    return ClientCapabilityDeclaration.builder()
        .video(
            List.of(
                entry(ProbedCodecFamily.H264)
                    .codecProfiles(h264Profiles(52))
                    .maxWidth(3840)
                    .maxHeight(2160)
                    .build(),
                entry(ProbedCodecFamily.HEVC)
                    .codecProfiles(
                        List.of(
                            upToLevel(VideoCodecProfile.HEVC_MAIN, 51),
                            upToLevel(VideoCodecProfile.HEVC_MAIN_10, 51)))
                    .maxBitDepth(10)
                    .maxWidth(3840)
                    .maxHeight(2160)
                    .compatibleBases(
                        List.of(CompatibleBase.SDR, CompatibleBase.PQ, CompatibleBase.HLG))
                    .dolbyVisionProfiles(
                        dolbyVision(
                            9,
                            DolbyVisionProfile.PROFILE_5,
                            DolbyVisionProfile.PROFILE_8_1,
                            DolbyVisionProfile.PROFILE_8_4))
                    .build()))
        .audio(
            List.of(
                audio(AudioCodec.AAC, 8, List.of()),
                audio(AudioCodec.AC3, 6, List.of()),
                audio(AudioCodec.EAC3, 8, List.of())))
        .selectsAudioTrackInDirectPlay(true)
        .build();
  }

  private static VideoCapabilityEntry.VideoCapabilityEntryBuilder appleH264(int level) {
    return entry(ProbedCodecFamily.H264)
        .codecProfiles(h264Profiles(level))
        .directPlayContainers(MP4_AND_MOV)
        .directPlaySampleEntries(List.of(VideoSampleEntry.AVC1));
  }

  private static VideoCapabilityEntry.VideoCapabilityEntryBuilder appleHevcSdr(int level) {
    return entry(ProbedCodecFamily.HEVC)
        .codecProfiles(hevcProfiles(level))
        .maxBitDepth(10)
        .directPlayContainers(MP4_AND_MOV)
        .directPlaySampleEntries(List.of(VideoSampleEntry.HVC1));
  }

  private static VideoCapabilityEntry.VideoCapabilityEntryBuilder appleHevcHdr(int level) {
    return entry(ProbedCodecFamily.HEVC)
        .codecProfiles(hevcProfiles(level))
        .maxBitDepth(10)
        .compatibleBases(PQ_AND_HLG);
  }

  private static VideoCapabilityEntry webH264(List<VideoSampleEntry> sampleEntries) {
    return webEntry(ProbedCodecFamily.H264)
        .codecProfiles(h264Profiles(52))
        .directPlaySampleEntries(sampleEntries)
        .build();
  }

  // An HEVC SDR entry of Main and Main 10, then an HDR entry of Main 10 in PQ and HLG without Dolby
  // Vision, both up to level 5.1 and direct-playing hvc1 and hev1.
  private static List<VideoCapabilityEntry> webHevc() {
    var sampleEntries = List.of(VideoSampleEntry.HVC1, VideoSampleEntry.HEV1);
    return List.of(
        webEntry(ProbedCodecFamily.HEVC)
            .codecProfiles(
                List.of(
                    upToLevel(VideoCodecProfile.HEVC_MAIN, 51),
                    upToLevel(VideoCodecProfile.HEVC_MAIN_10, 51)))
            .maxBitDepth(10)
            .directPlaySampleEntries(sampleEntries)
            .build(),
        webEntry(ProbedCodecFamily.HEVC)
            .codecProfiles(List.of(upToLevel(VideoCodecProfile.HEVC_MAIN_10, 51)))
            .maxBitDepth(10)
            .compatibleBases(PQ_AND_HLG)
            .directPlaySampleEntries(sampleEntries)
            .build());
  }

  private static VideoCapabilityEntry webAv1(
      List<CompatibleBase> bases, List<SourceContainer> containers) {
    return webEntry(ProbedCodecFamily.AV1)
        .codecProfiles(List.of(upToLevel(VideoCodecProfile.AV1_MAIN, 51)))
        .maxBitDepth(10)
        .compatibleBases(bases)
        .directPlayContainers(containers)
        .directPlaySampleEntries(List.of(VideoSampleEntry.AV01))
        .build();
  }

  // A web entry up to 3840x2160 at 60 fps that direct-plays MP4.
  private static VideoCapabilityEntry.VideoCapabilityEntryBuilder webEntry(
      ProbedCodecFamily family) {
    return entry(family).maxWidth(3840).maxHeight(2160).directPlayContainers(MP4);
  }

  // An 8-bit SDR HLS entry up to 1920x1080 at 60 fps without Dolby Vision or HDR10+.
  private static VideoCapabilityEntry.VideoCapabilityEntryBuilder entry(ProbedCodecFamily family) {
    return VideoCapabilityEntry.builder()
        .codecFamily(family)
        .maxBitDepth(8)
        .maxWidth(1920)
        .maxHeight(1080)
        .maxFrameRate(60)
        .compatibleBases(SDR)
        .dolbyVisionProfiles(List.of())
        .hdr10Plus(false)
        .hls(true);
  }

  private static List<VideoCodecProfileCapability> h264Profiles(int level) {
    return List.of(
        upToLevel(VideoCodecProfile.H264_HIGH, level),
        upToLevel(VideoCodecProfile.H264_MAIN, level),
        upToLevel(VideoCodecProfile.H264_CONSTRAINED_BASELINE, level));
  }

  private static List<VideoCodecProfileCapability> hevcProfiles(int level) {
    return List.of(
        upToLevel(VideoCodecProfile.HEVC_MAIN, level),
        upToLevel(VideoCodecProfile.HEVC_MAIN_10, level));
  }

  private static List<DolbyVisionProfileCapability> dolbyVision(
      int maxLevel, DolbyVisionProfile... profiles) {
    return Stream.of(profiles)
        .map(
            profile ->
                DolbyVisionProfileCapability.builder().profile(profile).maxLevel(maxLevel).build())
        .toList();
  }

  // AAC and FLAC direct-play MP4, and Opus the containers given.
  private static List<AudioCapabilityEntry> webAudio(List<SourceContainer> opusContainers) {
    return List.of(
        audio(AudioCodec.AAC, 2, MP4),
        audio(AudioCodec.OPUS, 2, opusContainers),
        audio(AudioCodec.FLAC, 2, MP4));
  }

  // The HLS entry at the speaker's channels, then the direct-play entry at the codec's maximum.
  private static List<AudioCapabilityEntry> splitAudio(
      AudioCodec codec, int maxChannels, List<SourceContainer> containers) {
    return List.of(audio(codec, 2, List.of()), directPlayAudio(codec, maxChannels, containers));
  }

  private static AudioCapabilityEntry audio(
      AudioCodec codec, int maxChannels, List<SourceContainer> containers) {
    return AudioCapabilityEntry.builder()
        .codec(codec)
        .maxChannels(maxChannels)
        .hls(true)
        .directPlayContainers(containers)
        .minBlockSize(OptionalInt.empty())
        .build();
  }

  private static AudioCapabilityEntry directPlayAudio(
      AudioCodec codec, int maxChannels, List<SourceContainer> containers) {
    return AudioCapabilityEntry.builder()
        .codec(codec)
        .maxChannels(maxChannels)
        .hls(false)
        .directPlayContainers(containers)
        .minBlockSize(OptionalInt.empty())
        .build();
  }
}
