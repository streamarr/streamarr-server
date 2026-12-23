package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.domain.streaming.DolbyVisionProfile.PROFILE_10_0;
import static com.streamarr.server.domain.streaming.DolbyVisionProfile.PROFILE_10_1;
import static com.streamarr.server.domain.streaming.DolbyVisionProfile.PROFILE_5;
import static com.streamarr.server.domain.streaming.DolbyVisionProfile.PROFILE_8_1;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.hevcEntryBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.AudioCapabilityEntry;
import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.DolbyVisionProfileCapability;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.SubtitleLayerFormat;
import com.streamarr.server.domain.streaming.VideoCapabilityEntry;
import com.streamarr.server.domain.streaming.VideoCodecProfile;
import com.streamarr.server.domain.streaming.VideoCodecProfileCapability;
import com.streamarr.server.domain.streaming.VideoSampleEntry;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.AudioChannelsNotPositive;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.AudioDeliveryMissing;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.AudioEntriesMissing;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.CodecLevelNotPositive;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.CodecProfileOutsideCodecFamily;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.CodecProfilesMissing;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.CompatibleBasesMissing;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.DirectPlaySampleEntriesMissing;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.DolbyVisionLevelNotPositive;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.DolbyVisionProfileOutsideCodecFamily;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.HlsAacEntryMissing;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.MinBlockSizeNotApplicable;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.MinBlockSizeOutsideFlacBlockSizes;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.TooManyAudioDirectPlayContainers;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.TooManyAudioEntries;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.TooManyCodecProfiles;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.TooManyCompatibleBases;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.TooManyDirectPlaySampleEntries;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.TooManyDolbyVisionProfiles;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.TooManySubtitleLayerFormats;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.TooManyVideoDirectPlayContainers;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.TooManyVideoEntries;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.VideoDeliveryMissing;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.VideoEntriesMissing;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.VideoEntryMaximum;
import com.streamarr.server.services.streaming.CapabilityDeclarationRejection.VideoMaximumInvalid;
import com.streamarr.server.services.streaming.StartPlaybackSessionRejection;
import java.util.Collections;
import java.util.List;
import java.util.OptionalInt;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Playback Session Capability Declaration Tests")
class PlaybackSessionCapabilityDeclarationTest {

  // A list one value longer than a declaration may hold.
  private static final int OVERLONG = 33;

  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final FakePlaybackAuthorityGate authority = new FakePlaybackAuthorityGate();
  private final PlaybackSessionService service =
      playbackServiceBuilder(streams).authorityGate(authority).build();

  @Test
  @DisplayName("Should start playback when every capability entry is valid")
  void shouldStartPlaybackWhenEveryCapabilityEntryIsValid() {
    var declaration =
        defaultDeclarationBuilder()
            .video(
                List.of(
                    h264EntryBuilder().build(),
                    hevcEntryBuilder()
                        .dolbyVisionProfiles(List.of(dolbyVision(PROFILE_8_1)))
                        .build(),
                    av1EntryBuilder()
                        .dolbyVisionProfiles(List.of(dolbyVision(PROFILE_10_1)))
                        .build()))
            .build();

    var outcome = start(declaration);

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(streams.getAllSessions()).hasSize(1);
  }

  @Test
  @DisplayName("Should refuse both lists when the declaration has no capability entry")
  void shouldRefuseBothListsWhenTheDeclarationHasNoCapabilityEntry() {
    var declaration =
        ClientCapabilityDeclaration.builder().video(List.of()).audio(List.of()).build();

    assertThat(start(declaration))
        .isEqualTo(
            Outcome.rejected(
                List.of(
                    new VideoEntriesMissing(),
                    new AudioEntriesMissing(),
                    new HlsAacEntryMissing())));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should refuse the caller before checking the declaration when live authority is denied")
  void shouldRefuseTheCallerBeforeCheckingTheDeclarationWhenLiveAuthorityIsDenied() {
    authority.deny();
    var invalid = ClientCapabilityDeclaration.builder().video(List.of()).audio(List.of()).build();

    assertThatThrownBy(() -> start(invalid)).isInstanceOf(AuthenticationRequiredException.class);
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("audioWithoutHlsAac")
  @DisplayName("Should refuse the declaration when no AAC entry applies to HLS")
  void shouldRefuseTheDeclarationWhenNoAacEntryAppliesToHls(
      String scenario, List<AudioCapabilityEntry> audio) {
    var declaration = defaultDeclarationBuilder().audio(audio).build();

    assertThat(start(declaration)).isEqualTo(Outcome.rejected(new HlsAacEntryMissing()));
  }

  static Stream<Arguments> audioWithoutHlsAac() {
    return Stream.of(
        Arguments.of("Opus only", List.of(audioEntryBuilder(AudioCodec.OPUS).build())),
        Arguments.of(
            "AAC for direct play only",
            List.of(
                aacEntryBuilder()
                    .hls(false)
                    .directPlayContainers(List.of(SourceContainer.MP4))
                    .build())));
  }

  @Test
  @DisplayName("Should start playback when an entry applies to direct play alone")
  void shouldStartPlaybackWhenAnEntryAppliesToDirectPlayAlone() {
    var declaration =
        defaultDeclarationBuilder()
            .video(
                List.of(
                    h264EntryBuilder()
                        .hls(false)
                        .directPlayContainers(List.of(SourceContainer.MP4, SourceContainer.MOV))
                        .directPlaySampleEntries(List.of(VideoSampleEntry.AVC1))
                        .build()))
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.EAC3)
                        .hls(false)
                        .directPlayContainers(List.of(SourceContainer.MATROSKA))
                        .build()))
            .build();

    var outcome = start(declaration);

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(streams.getAllSessions()).hasSize(1);
  }

  @Test
  @DisplayName("Should refuse an entry when it applies neither to HLS nor to a source container")
  void shouldRefuseAnEntryWhenItAppliesNeitherToHlsNorToASourceContainer() {
    var declaration =
        defaultDeclarationBuilder()
            .video(List.of(h264EntryBuilder().build(), h264EntryBuilder().hls(false).build()))
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.EAC3).hls(false).build()))
            .build();

    assertThat(start(declaration))
        .isEqualTo(
            Outcome.rejected(List.of(new VideoDeliveryMissing(1), new AudioDeliveryMissing(1))));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  // The player alone knows which sample entries it opens from MP4 or MOV, and a player can open a
  // file under one sample entry and play its sound over a black picture under another (ADR 0045).
  @ParameterizedTest
  @EnumSource(
      value = SourceContainer.class,
      names = {"MP4", "MOV"})
  @DisplayName("Should refuse a video entry when it lists MP4 or MOV without a sample entry")
  void shouldRefuseAVideoEntryWhenItListsMp4OrMovWithoutASampleEntry(SourceContainer container) {
    var declaration =
        defaultDeclarationBuilder()
            .video(
                List.of(
                    h264EntryBuilder().build(),
                    h264EntryBuilder()
                        .directPlayContainers(List.of(SourceContainer.MATROSKA, container))
                        .build()))
            .build();

    assertThat(start(declaration))
        .isEqualTo(Outcome.rejected(new DirectPlaySampleEntriesMissing(1)));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  // The other source containers store no sample entry (ADR 0045).
  @Test
  @DisplayName(
      "Should start playback when a video entry lists no sample entry and no MP4 or MOV container")
  void shouldStartPlaybackWhenAVideoEntryListsNoSampleEntryAndNoMp4OrMovContainer() {
    var everyOtherContainer =
        List.of(
            SourceContainer.MATROSKA,
            SourceContainer.MPEG_TS,
            SourceContainer.MPEG_PS,
            SourceContainer.AVI,
            SourceContainer.ASF,
            SourceContainer.FLV);
    var declaration =
        defaultDeclarationBuilder()
            .video(List.of(h264EntryBuilder().directPlayContainers(everyOtherContainer).build()))
            .build();

    assertThat(start(declaration)).isInstanceOf(Outcome.Accepted.class);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -2})
  @DisplayName("Should refuse every maximum of an entry when the maximums are not positive")
  void shouldRefuseEveryMaximumOfAnEntryWhenTheMaximumsAreNotPositive(int maximum) {
    var declaration =
        defaultDeclarationBuilder()
            .video(
                List.of(
                    h264EntryBuilder().build(),
                    h264EntryBuilder()
                        .maxBitDepth(maximum)
                        .maxWidth(maximum)
                        .maxHeight(maximum)
                        .maxFrameRate(maximum)
                        .build()))
            .audio(
                List.of(aacEntryBuilder().build(), aacEntryBuilder().maxChannels(maximum).build()))
            .build();

    assertThat(start(declaration))
        .isEqualTo(
            Outcome.rejected(
                List.of(
                    new VideoMaximumInvalid(1, VideoEntryMaximum.BIT_DEPTH),
                    new VideoMaximumInvalid(1, VideoEntryMaximum.WIDTH),
                    new VideoMaximumInvalid(1, VideoEntryMaximum.HEIGHT),
                    new VideoMaximumInvalid(1, VideoEntryMaximum.FRAME_RATE),
                    new AudioChannelsNotPositive(1))));
  }

  @ParameterizedTest
  @ValueSource(doubles = {Double.POSITIVE_INFINITY, Double.NaN})
  @DisplayName("Should refuse the frame-rate maximum when it is not a finite number")
  void shouldRefuseTheFrameRateMaximumWhenItIsNotAFiniteNumber(double maximum) {
    var declaration =
        defaultDeclarationBuilder()
            .video(List.of(h264EntryBuilder().maxFrameRate(maximum).build()))
            .build();

    assertThat(start(declaration))
        .isEqualTo(Outcome.rejected(new VideoMaximumInvalid(0, VideoEntryMaximum.FRAME_RATE)));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should refuse a video entry when it lists no codec profile or compatible base")
  void shouldRefuseAVideoEntryWhenItListsNoCodecProfileOrCompatibleBase() {
    var declaration =
        defaultDeclarationBuilder()
            .video(
                List.of(
                    h264EntryBuilder().codecProfiles(List.of()).compatibleBases(List.of()).build()))
            .build();

    assertThat(start(declaration))
        .isEqualTo(
            Outcome.rejected(List.of(new CodecProfilesMissing(0), new CompatibleBasesMissing(0))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("entriesForDolbyVisionWithoutACompatibleBase")
  @DisplayName(
      "Should start playback when a video entry lists no compatible base for Dolby Vision without one")
  void shouldStartPlaybackWhenAVideoEntryListsNoCompatibleBaseForDolbyVisionWithoutOne(
      String scenario, VideoCapabilityEntry entry) {
    var declaration =
        defaultDeclarationBuilder().video(List.of(h264EntryBuilder().build(), entry)).build();

    var outcome = start(declaration);

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(streams.getAllSessions()).hasSize(1);
  }

  static Stream<Arguments> entriesForDolbyVisionWithoutACompatibleBase() {
    return Stream.of(
        Arguments.of(
            "HEVC with Dolby Vision profile 5",
            hevcEntryBuilder()
                .compatibleBases(List.of())
                .dolbyVisionProfiles(List.of(dolbyVision(PROFILE_5)))
                .build()),
        Arguments.of(
            "AV1 with Dolby Vision profile 10.0",
            av1EntryBuilder()
                .compatibleBases(List.of())
                .dolbyVisionProfiles(List.of(dolbyVision(PROFILE_10_0)))
                .build()));
  }

  @Test
  @DisplayName(
      "Should refuse a video entry without a compatible base when each Dolby Vision profile has one")
  void shouldRefuseAVideoEntryWithoutACompatibleBaseWhenEachDolbyVisionProfileHasOne() {
    var declaration =
        defaultDeclarationBuilder()
            .video(
                List.of(
                    hevcEntryBuilder()
                        .compatibleBases(List.of())
                        .dolbyVisionProfiles(List.of(dolbyVision(PROFILE_8_1)))
                        .build()))
            .build();

    assertThat(start(declaration)).isEqualTo(Outcome.rejected(new CompatibleBasesMissing(0)));
  }

  @Test
  @DisplayName("Should refuse each codec profile fault when profiles break their entry's rules")
  void shouldRefuseEachCodecProfileFaultWhenProfilesBreakTheirEntrysRules() {
    var entry =
        hevcEntryBuilder()
            .codecProfiles(
                List.of(
                    codecProfileBuilder(VideoCodecProfile.HEVC_MAIN).maxLevel(51).build(),
                    codecProfileBuilder(VideoCodecProfile.H264_HIGH).maxLevel(0).build(),
                    codecProfileBuilder(VideoCodecProfile.HEVC_MAIN_10).maxLevel(-1).build()))
            .build();
    var declaration = defaultDeclarationBuilder().video(List.of(entry)).build();

    assertThat(start(declaration))
        .isEqualTo(
            Outcome.rejected(
                List.of(
                    new CodecProfileOutsideCodecFamily(0, 1),
                    new CodecLevelNotPositive(0, 1),
                    new CodecLevelNotPositive(0, 2))));
  }

  @Test
  @DisplayName("Should refuse a minimum block size when the audio entry's codec is not FLAC")
  void shouldRefuseAMinimumBlockSizeWhenTheAudioEntrysCodecIsNotFlac() {
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.ALAC).minBlockSize(OptionalInt.of(192)).build(),
                    flacEntryWithMinBlockSize(192),
                    aacEntryBuilder().minBlockSize(OptionalInt.of(65_536)).build()))
            .build();

    assertThat(start(declaration))
        .isEqualTo(
            Outcome.rejected(
                List.of(new MinBlockSizeNotApplicable(1), new MinBlockSizeNotApplicable(3))));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(
      value = AudioCodec.class,
      names = {"TRUEHD", "DTS"})
  @DisplayName("Should refuse a minimum block size when a TrueHD or DTS entry gives one")
  void shouldRefuseAMinimumBlockSizeWhenATrueHdOrDtsEntryGivesOne(AudioCodec codec) {
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(codec).minBlockSize(OptionalInt.of(192)).build()))
            .build();

    assertThat(start(declaration)).isEqualTo(Outcome.rejected(new MinBlockSizeNotApplicable(1)));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(
      value = AudioCodec.class,
      names = {"TRUEHD", "DTS"})
  @DisplayName(
      "Should start playback when the client declares TrueHD or DTS for HLS and Matroska direct"
          + " play")
  void shouldStartPlaybackWhenTheClientDeclaresTrueHdOrDtsForHlsAndMatroskaDirectPlay(
      AudioCodec codec) {
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(codec)
                        .maxChannels(8)
                        .directPlayContainers(List.of(SourceContainer.MATROSKA))
                        .build()))
            .build();

    assertThat(start(declaration)).isInstanceOf(Outcome.Accepted.class);
    assertThat(streams.getAllSessions()).hasSize(1);
  }

  @ParameterizedTest
  @ValueSource(ints = {-192, 0, 15, 65_536})
  @DisplayName(
      "Should refuse a FLAC entry's minimum block size when FLAC allows no block of that size")
  void shouldRefuseAFlacEntrysMinimumBlockSizeWhenFlacAllowsNoBlockOfThatSize(int minBlockSize) {
    var declaration =
        defaultDeclarationBuilder()
            .audio(List.of(aacEntryBuilder().build(), flacEntryWithMinBlockSize(minBlockSize)))
            .build();

    assertThat(start(declaration))
        .isEqualTo(Outcome.rejected(new MinBlockSizeOutsideFlacBlockSizes(1)));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(ints = {16, 192, 65_535})
  @DisplayName("Should start playback when a FLAC entry's minimum block size is one FLAC allows")
  void shouldStartPlaybackWhenAFlacEntrysMinimumBlockSizeIsOneFlacAllows(int minBlockSize) {
    var declaration =
        defaultDeclarationBuilder()
            .audio(List.of(aacEntryBuilder().build(), flacEntryWithMinBlockSize(minBlockSize)))
            .build();

    assertThat(start(declaration)).isInstanceOf(Outcome.Accepted.class);
    assertThat(streams.getAllSessions()).hasSize(1);
  }

  @Test
  @DisplayName("Should refuse a Dolby Vision profile when another codec family carries it")
  void shouldRefuseADolbyVisionProfileWhenAnotherCodecFamilyCarriesIt() {
    var declaration =
        defaultDeclarationBuilder()
            .video(
                List.of(
                    hevcEntryBuilder()
                        .dolbyVisionProfiles(
                            List.of(
                                dolbyVision(PROFILE_5),
                                dolbyVision(PROFILE_10_0),
                                DolbyVisionProfileCapability.builder()
                                    .profile(DolbyVisionProfile.PROFILE_8_4)
                                    .maxLevel(0)
                                    .build()))
                        .build(),
                    av1EntryBuilder()
                        .dolbyVisionProfiles(List.of(dolbyVision(PROFILE_8_1)))
                        .build(),
                    h264EntryBuilder()
                        .dolbyVisionProfiles(List.of(dolbyVision(PROFILE_5)))
                        .build()))
            .build();

    assertThat(start(declaration))
        .isEqualTo(
            Outcome.rejected(
                List.of(
                    new DolbyVisionProfileOutsideCodecFamily(0, 1),
                    new DolbyVisionLevelNotPositive(0, 2),
                    new DolbyVisionProfileOutsideCodecFamily(1, 0),
                    new DolbyVisionProfileOutsideCodecFamily(2, 0))));
  }

  @Test
  @DisplayName("Should refuse a list without checking its values when the list is overlong")
  void shouldRefuseAListWithoutCheckingItsValuesWhenTheListIsOverlong() {
    var overlongEntry =
        h264EntryBuilder()
            .codecProfiles(
                Collections.nCopies(
                    OVERLONG, codecProfileBuilder(VideoCodecProfile.H264_HIGH).maxLevel(0).build()))
            .compatibleBases(Collections.nCopies(OVERLONG, CompatibleBase.SDR))
            .dolbyVisionProfiles(Collections.nCopies(OVERLONG, dolbyVision(PROFILE_8_1)))
            .directPlayContainers(Collections.nCopies(OVERLONG, SourceContainer.MP4))
            .directPlaySampleEntries(Collections.nCopies(OVERLONG, VideoSampleEntry.AVC1))
            .build();
    var declaration =
        defaultDeclarationBuilder()
            .video(List.of(overlongEntry))
            .audio(Collections.nCopies(OVERLONG, aacEntryBuilder().maxChannels(0).build()))
            .build();

    assertThat(start(declaration))
        .isEqualTo(
            Outcome.rejected(
                List.of(
                    new TooManyCodecProfiles(0, 32),
                    new TooManyCompatibleBases(0, 32),
                    new TooManyDolbyVisionProfiles(0, 32),
                    new TooManyVideoDirectPlayContainers(0, 32),
                    new TooManyDirectPlaySampleEntries(0, 32),
                    new TooManyAudioEntries(32))));
  }

  @Test
  @DisplayName("Should refuse the subtitle layer's formats when the list is overlong")
  void shouldRefuseTheSubtitleLayersFormatsWhenTheListIsOverlong() {
    var declaration =
        defaultDeclarationBuilder()
            .subtitleLayerFormats(Collections.nCopies(OVERLONG, SubtitleLayerFormat.PGS))
            .build();

    assertThat(start(declaration))
        .isEqualTo(Outcome.rejected(List.of(new TooManySubtitleLayerFormats(32))));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should start playback when the subtitle layer's list holds 32 formats")
  void shouldStartPlaybackWhenTheSubtitleLayersListHolds32Formats() {
    var declaration =
        defaultDeclarationBuilder()
            .subtitleLayerFormats(Collections.nCopies(32, SubtitleLayerFormat.PGS))
            .build();

    assertThat(start(declaration)).isInstanceOf(Outcome.Accepted.class);
  }

  // The server checks no value of an overlong list, so it cannot tell whether MP4 or MOV is listed.
  @Test
  @DisplayName(
      "Should refuse only the container list when an overlong list lists MP4 without a sample entry")
  void shouldRefuseOnlyTheContainerListWhenAnOverlongListListsMp4WithoutASampleEntry() {
    var declaration =
        defaultDeclarationBuilder()
            .video(
                List.of(
                    h264EntryBuilder()
                        .directPlayContainers(Collections.nCopies(OVERLONG, SourceContainer.MP4))
                        .build()))
            .build();

    assertThat(start(declaration))
        .isEqualTo(Outcome.rejected(new TooManyVideoDirectPlayContainers(0, 32)));
  }

  @Test
  @DisplayName("Should refuse an audio entry's source containers when the list is overlong")
  void shouldRefuseAnAudioEntrysSourceContainersWhenTheListIsOverlong() {
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.AC3)
                        .hls(false)
                        .directPlayContainers(Collections.nCopies(OVERLONG, SourceContainer.MOV))
                        .build()))
            .build();

    assertThat(start(declaration))
        .isEqualTo(Outcome.rejected(new TooManyAudioDirectPlayContainers(1, 32)));
  }

  @Test
  @DisplayName("Should refuse the video list when it holds more entries than the server accepts")
  void shouldRefuseTheVideoListWhenItHoldsMoreEntriesThanTheServerAccepts() {
    var declaration =
        defaultDeclarationBuilder()
            .video(Collections.nCopies(OVERLONG, h264EntryBuilder().maxWidth(0).build()))
            .build();

    assertThat(start(declaration)).isEqualTo(Outcome.rejected(new TooManyVideoEntries(32)));
  }

  @Test
  @DisplayName("Should accept as many values as the server allows when each list is full")
  void shouldAcceptAsManyValuesAsTheServerAllowsWhenEachListIsFull() {
    var fullEntry =
        hevcEntryBuilder()
            .codecProfiles(
                Collections.nCopies(
                    32, codecProfileBuilder(VideoCodecProfile.HEVC_MAIN).maxLevel(51).build()))
            .compatibleBases(Collections.nCopies(32, CompatibleBase.SDR))
            .dolbyVisionProfiles(Collections.nCopies(32, dolbyVision(PROFILE_8_1)))
            .directPlayContainers(Collections.nCopies(32, SourceContainer.MOV))
            .directPlaySampleEntries(Collections.nCopies(32, VideoSampleEntry.HVC1))
            .build();
    var declaration =
        defaultDeclarationBuilder()
            .video(Collections.nCopies(32, fullEntry))
            .audio(
                Collections.nCopies(
                    32,
                    aacEntryBuilder()
                        .directPlayContainers(Collections.nCopies(32, SourceContainer.MP4))
                        .build()))
            .build();

    assertThat(start(declaration)).isInstanceOf(Outcome.Accepted.class);
  }

  private Outcome<PlaybackSessionSnapshot, StartPlaybackSessionRejection> start(
      ClientCapabilityDeclaration declaration) {
    return service.start(startPlaybackBuilder().capabilityDeclaration(declaration).build());
  }

  private static AudioCapabilityEntry flacEntryWithMinBlockSize(int minBlockSize) {
    return audioEntryBuilder(AudioCodec.FLAC).minBlockSize(OptionalInt.of(minBlockSize)).build();
  }

  private static DolbyVisionProfileCapability dolbyVision(DolbyVisionProfile profile) {
    return DolbyVisionProfileCapability.builder().profile(profile).maxLevel(6).build();
  }

  private static VideoCodecProfileCapability.VideoCodecProfileCapabilityBuilder codecProfileBuilder(
      VideoCodecProfile profile) {
    return VideoCodecProfileCapability.builder().profile(profile);
  }
}
