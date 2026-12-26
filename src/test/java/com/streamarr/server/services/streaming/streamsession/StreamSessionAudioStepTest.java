package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.streamsession.StreamSessionServiceRig.streamingProperties;
import static com.streamarr.server.support.HlsPlaylistLines.averageBandwidths;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.PictureSize;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Stream Session Audio Step Tests")
class StreamSessionAudioStepTest {

  private final StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private final StreamSessionService service = rig.service();

  @ParameterizedTest(name = "{0}")
  @MethodSource("audioEncodesAndTheTiersTheyLeave")
  @DisplayName(
      "Should offer a tier only when its video bitrate plus the session's audio bitrate is within"
          + " the viewer's maximum bitrate")
  void shouldOfferATierOnlyWhenItsVideoPlusAudioBitrateIsWithinTheViewersMaximumBitrate(
      TiersBesideEncodedAudio expected) {
    var options =
        StreamingOptions.builder()
            .quality(VideoQuality.AUTO)
            .maxBitrate(expected.maxBitrate())
            .build();

    var session = createDtsSession(expected.sourceChannels(), options);
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().audioDecision().bitrate())
        .isEqualTo(expected.audioBitrate());
    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactlyInAnyOrderElementsOf(expected.labels());
    assertThat(averageBandwidths(playlist))
        .isNotEmpty()
        .allSatisfy(bandwidth -> assertThat(bandwidth).isLessThanOrEqualTo(expected.maxBitrate()));
  }

  // A stereo DTS source encodes 128 kb/s AAC, and a 7.1 one 768 kb/s E-AC-3 5.1. 720p's 3 Mb/s
  // fits 3.1 Mb/s only without audio, and 480p's 1.5 Mb/s fits 1.8 Mb/s only beside less than 300
  // kb/s, which no multichannel step is.
  private static Stream<TiersBesideEncodedAudio> audioEncodesAndTheTiersTheyLeave() {
    var stereo = TiersBesideEncodedAudio.builder().sourceChannels(2).audioBitrate(128_000L);
    var surround = TiersBesideEncodedAudio.builder().sourceChannels(8).audioBitrate(768_000L);
    return Stream.of(
        stereo.maxBitrate(3_100_000).labels(List.of("480p", "360p")).build(),
        stereo.maxBitrate(1_800_000).labels(List.of("480p", "360p")).build(),
        surround.maxBitrate(1_800_000).labels(List.of("360p")).build());
  }

  @Builder
  private record TiersBesideEncodedAudio(
      int sourceChannels, long audioBitrate, int maxBitrate, List<String> labels) {}

  @ParameterizedTest
  @CsvSource({"2, 128000", "8, 768000"})
  @DisplayName(
      "Should advertise a BANDWIDTH of at least the video plus audio bitrate for each encoded"
          + " variant when the audio is encoded")
  void
      shouldAdvertiseABandwidthOfAtLeastTheVideoPlusAudioBitrateForEachEncodedVariantWhenTheAudioIsEncoded(
          int sourceChannels, long audioBitrate) {
    var options = StreamingOptions.builder().quality(VideoQuality.AUTO).build();

    var session = createDtsSession(sourceChannels, options);
    var peakBandwidths =
        peakBandwidthsByVariant(
            new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
                .generateMultivariantPlaylist(session, "t"));

    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(audioBitrate);
    assertThat(session.getVariants())
        .isNotEmpty()
        .hasSize(peakBandwidths.size())
        .allSatisfy(variant ->
            assertThat(peakBandwidths.get(variant.label()))
                .isGreaterThanOrEqualTo(variant.videoBitrate() + audioBitrate));
  }

  // ADR 0050: a 7.1 DTS source encodes E-AC-3 5.1 at 768 kb/s, which leaves less than the 360p
  // tier's 800 kb/s under each of these maximums. The session takes the first audio step that
  // leaves it, and the worker's job and the playlist carry that step.
  @ParameterizedTest(name = "{0}")
  @MethodSource("maximumsAndTheFirstStepThatLeavesThe360pTier")
  @DisplayName(
      "Should take the first audio step that leaves the 360p tier's video bitrate when the"
          + " session's audio leaves less under the maximum bitrate")
  void
      shouldTakeTheFirstAudioStepThatLeavesThe360pTiersVideoBitrateWhenTheSessionsAudioLeavesLessUnderTheMaximumBitrate(
          StepUnderMaximum expected) {
    var options =
        StreamingOptions.builder()
            .quality(VideoQuality.AUTO)
            .maxBitrate(expected.maxBitrate())
            .build();

    var session = createDtsSession(8, options);
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    var audio = session.getTranscodeDecision().audioDecision();
    assertThat(audio)
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate)
        .containsExactly(
            AudioMode.TRANSCODE, expected.codec(), expected.channels(), expected.bitrate());
    assertThat(session.getVariants()).extracting(QualityVariant::label).containsExactly("360p");
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(
            request -> assertThat(request.transcodeDecision().audioDecision()).isEqualTo(audio));
    assertThat(playlist)
        .contains("CHANNELS=\"" + expected.channels() + "\"")
        .contains("," + expected.codecString() + "\"");
    assertThat(averageBandwidths(playlist))
        .isNotEmpty()
        .allSatisfy(bandwidth -> assertThat(bandwidth).isLessThanOrEqualTo(expected.maxBitrate()));
  }

  // Each step fits from the 360p tier's 800 kb/s plus its bitrate: E-AC-3 5.1 at 448 kb/s from
  // 1,248 kb/s, at 384 from 1,184, and stereo AAC at 128 from 928 and at 96 from 896.
  private static Stream<StepUnderMaximum> maximumsAndTheFirstStepThatLeavesThe360pTier() {
    return Stream.of(
        eac351Step().maxBitrate(1_400_000).bitrate(448_000L).build(),
        eac351Step().maxBitrate(1_248_000).bitrate(448_000L).build(),
        eac351Step().maxBitrate(1_247_999).bitrate(384_000L).build(),
        stereoAacStep().maxBitrate(1_000_000).bitrate(128_000L).build(),
        stereoAacStep().maxBitrate(928_000).bitrate(128_000L).build(),
        stereoAacStep().maxBitrate(927_999).bitrate(96_000L).build(),
        stereoAacStep().maxBitrate(896_000).bitrate(96_000L).build());
  }

  private static StepUnderMaximum.StepUnderMaximumBuilder eac351Step() {
    return StepUnderMaximum.builder().codec("eac3").channels(6).codecString("ec-3");
  }

  private static StepUnderMaximum.StepUnderMaximumBuilder stereoAacStep() {
    return StepUnderMaximum.builder().codec("aac").channels(2).codecString("mp4a.40.2");
  }

  @Builder
  private record StepUnderMaximum(
      int maxBitrate, String codec, int channels, long bitrate, String codecString) {}

  // Under 896 kb/s, 800 kb/s of video plus 96 kb/s of AAC, no audio step leaves the 360p tier's
  // video bitrate. The audio takes AAC stereo at 96 kb/s and the video the rest in the 360p box,
  // but never less than 145 kb/s, so only a maximum below 241 kb/s is exceeded.
  @ParameterizedTest(name = "{0}")
  @MethodSource("maximumsBelowEveryStepBesideThe360pTier")
  @DisplayName(
      "Should give the video the rest in the 360p box beside the last audio step when no audio step"
          + " leaves the 360p tier's video bitrate")
  void
      shouldGiveTheVideoTheRestInThe360pBoxBesideTheLastAudioStepWhenNoAudioStepLeavesThe360pTiersVideoBitrate(
          VideoBesideTheLastStep expected) {
    var options =
        StreamingOptions.builder()
            .quality(VideoQuality.AUTO)
            .maxBitrate(expected.maxBitrate())
            .build();

    var session = createDtsSession(8, options);
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly("aac", 2, 96_000L);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(new PictureSize(request.width(), request.height()))
              .isEqualTo(new PictureSize(640, 360));
          assertThat(request.bitrate()).isEqualTo(expected.videoBitrate());
        });
    assertThat(averageBandwidths(playlist)).containsExactly(expected.videoBitrate() + 96_000L);
  }

  private static Stream<VideoBesideTheLastStep> maximumsBelowEveryStepBesideThe360pTier() {
    return Stream.of(
        VideoBesideTheLastStep.builder().maxBitrate(600_000).videoBitrate(504_000L).build(),
        VideoBesideTheLastStep.builder().maxBitrate(241_000).videoBitrate(145_000L).build(),
        VideoBesideTheLastStep.builder().maxBitrate(150_000).videoBitrate(145_000L).build());
  }

  @Builder
  private record VideoBesideTheLastStep(int maxBitrate, long videoBitrate) {}

  // E-AC-3 5.1 at 768 kb/s leaves room for the 360p tier at each maximum. At 2,000 kb/s the 480p
  // tier fits beside 448 kb/s, and at 3,500 kb/s the 720p tier does; 640 kb/s gains neither.
  @ParameterizedTest(name = "{0}")
  @MethodSource("maximumsAtWhichALowerStepGainsATier")
  @DisplayName(
      "Should take the first lower multichannel step that lets a higher top tier fit when the"
          + " viewer picks Auto")
  void shouldTakeTheFirstLowerMultichannelStepThatLetsAHigherTopTierFitWhenTheViewerPicksAuto(
      TopTierBesideAudio expected) {
    assertTopTierBesideTheAudio(expected);
  }

  private static Stream<TopTierBesideAudio> maximumsAtWhichALowerStepGainsATier() {
    return Stream.of(
        TopTierBesideAudio.builder()
            .maxBitrate(2_000_000)
            .audioBitrate(448_000L)
            .labels(List.of("480p", "360p"))
            .build(),
        TopTierBesideAudio.builder()
            .maxBitrate(3_500_000)
            .audioBitrate(448_000L)
            .labels(List.of("720p", "480p", "360p"))
            .build());
  }

  // At 4,000 kb/s 768 kb/s already leaves the 720p tier, and the 1080p tier's 5,000 kb/s fits
  // beside no step. At 1,800 kb/s the 480p tier would fit only beside a stereo step.
  @ParameterizedTest(name = "{0}")
  @MethodSource("maximumsAtWhichNoMultichannelStepGainsATier")
  @DisplayName(
      "Should keep the session's audio when no lower multichannel step lets a higher top tier fit"
          + " in Auto")
  void shouldKeepTheSessionsAudioWhenNoLowerMultichannelStepLetsAHigherTopTierFitInAuto(
      TopTierBesideAudio expected) {
    assertTopTierBesideTheAudio(expected);
  }

  private static Stream<TopTierBesideAudio> maximumsAtWhichNoMultichannelStepGainsATier() {
    var sessionAudio = TopTierBesideAudio.builder().audioBitrate(768_000L);
    return Stream.of(
        sessionAudio.maxBitrate(4_000_000).labels(List.of("720p", "480p", "360p")).build(),
        sessionAudio.maxBitrate(1_800_000).labels(List.of("360p")).build());
  }

  // A 7.1 DTS source in Auto: its E-AC-3 5.1 audio, its tiers and every AVERAGE-BANDWIDTH.
  private void assertTopTierBesideTheAudio(TopTierBesideAudio expected) {
    var options =
        StreamingOptions.builder()
            .quality(VideoQuality.AUTO)
            .maxBitrate(expected.maxBitrate())
            .build();

    var session = createDtsSession(8, options);
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly("eac3", 6, expected.audioBitrate());
    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactlyInAnyOrderElementsOf(expected.labels());
    assertThat(averageBandwidths(playlist))
        .isNotEmpty()
        .allSatisfy(bandwidth -> assertThat(bandwidth).isLessThanOrEqualTo(expected.maxBitrate()));
  }

  @Builder
  private record TopTierBesideAudio(int maxBitrate, long audioBitrate, List<String> labels) {}

  // A fixed 720p quality's variant reaches its full 3,000 kb/s beside E-AC-3 5.1 at 448 kb/s under
  // 3,500 kb/s, but not beside 768 or 640 kb/s.
  @Test
  @DisplayName(
      "Should take a lower multichannel step when it gives a fixed quality's variant its full"
          + " bitrate")
  void shouldTakeALowerMultichannelStepWhenItGivesAFixedQualitysVariantItsFullBitrate() {
    var options =
        StreamingOptions.builder().quality(VideoQuality.HIGH_720P).maxBitrate(3_500_000).build();

    var session = createDtsSession(8, options);

    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(448_000L);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(new PictureSize(request.width(), request.height()))
              .isEqualTo(new PictureSize(1280, 720));
          assertThat(request.bitrate()).isEqualTo(3_000_000L);
        });
  }

  // Under 3,000 kb/s a fixed 1080p quality's variant gets at most 2,616 kb/s beside 384 kb/s, short
  // of its full 5,000 kb/s, so the session keeps 768 kb/s and the variant gets 2,232 kb/s.
  @Test
  @DisplayName(
      "Should keep the session's audio when no lower multichannel step gives a fixed quality's"
          + " variant its full bitrate")
  void
      shouldKeepTheSessionsAudioWhenNoLowerMultichannelStepGivesAFixedQualitysVariantItsFullBitrate() {
    var options =
        StreamingOptions.builder()
            .quality(VideoQuality.FULL_HD_1080P)
            .maxBitrate(3_000_000)
            .build();

    var session = createDtsSession(8, options);

    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(768_000L);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(new PictureSize(request.width(), request.height()))
              .isEqualTo(new PictureSize(1920, 1080));
          assertThat(request.bitrate()).isEqualTo(2_232_000L);
        });
  }

  // A fixed 720p quality at 1,200 kb/s leaves 432 kb/s beside 768 kb/s E-AC-3 5.1. At 384 kb/s the
  // single variant gets 816 kb/s and keeps the 720p box.
  @Test
  @DisplayName(
      "Should lower the audio and keep the fixed quality's box when the session's audio leaves less"
          + " than the 360p tier's video bitrate")
  void
      shouldLowerTheAudioAndKeepTheFixedQualitysBoxWhenTheSessionsAudioLeavesLessThanThe360pTiersVideoBitrate() {
    var options =
        StreamingOptions.builder().quality(VideoQuality.HIGH_720P).maxBitrate(1_200_000).build();

    var session = createDtsSession(8, options);

    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::codec, AudioDecision::channels, AudioDecision::bitrate)
        .containsExactly("eac3", 6, 384_000L);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(new PictureSize(request.width(), request.height()))
              .isEqualTo(new PictureSize(1280, 720));
          assertThat(request.bitrate()).isEqualTo(816_000L);
        });
  }

  // ADR 0052: an encode in Original plays Auto's ladder, so at 1,400 kb/s it takes the audio step
  // that Auto's ladder takes beside an 8-channel DTS source (ADR 0050).
  @Test
  @DisplayName(
      "Should take Auto's audio step when an encode in Original leaves less than the 360p tier's"
          + " video bitrate beside the session's audio")
  void
      shouldTakeAutosAudioStepWhenAnEncodeInOriginalLeavesLessThanThe360pTiersVideoBitrateBesideTheSessionsAudio() {
    var auto =
        createDtsSession(
            8, StreamingOptions.builder().quality(VideoQuality.AUTO).maxBitrate(1_400_000).build());
    var original =
        createDtsSession(
            8,
            StreamingOptions.builder()
                .quality(VideoQuality.ORIGINAL)
                .maxBitrate(1_400_000)
                .build());

    assertThat(original.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.FULL_TRANSCODE);
    assertThat(original.getTranscodeDecision().audioDecision())
        .isEqualTo(auto.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::bitrate)
        .isNotEqualTo(768_000L);
    assertThat(original.getVariants()).isEqualTo(auto.getVariants());
  }

  // A copied 640 kb/s AC-3 5.1 track leaves 660 kb/s under 1,300 kb/s. The player declares AC-3 but
  // no E-AC-3, so the copy becomes a 448 kb/s AC-3 5.1 encode.
  @Test
  @DisplayName(
      "Should encode a copied audio track at a lower step when its bitrate leaves less than the"
          + " 360p tier's video bitrate")
  void
      shouldEncodeACopiedAudioTrackAtALowerStepWhenItsBitrateLeavesLessThanThe360pTiersVideoBitrate() {
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.AC3).maxChannels(6).build()))
            .build();

    var session =
        createSessionCopyingAudio(
            CopiedAudioSession.builder()
                .track(surroundTrack("ac3").bitrate(OptionalLong.of(640_000L)))
                .declaration(declaration)
                .maxBitrate(1_300_000)
                .build());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.FULL_TRANSCODE);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate)
        .containsExactly(AudioMode.TRANSCODE, "ac3", 6, 448_000L);
  }

  // E-AC-3 5.1 is declared, so the server would encode E-AC-3. AAC 5.1 at 384 kb/s leaves 766
  // under 1,150 kb/s and its 320 kb/s step 830; AC-3 5.1 at 640 kb/s leaves 660 under 1,300 kb/s
  // and its 448 kb/s step 852.
  @ParameterizedTest(name = "{0}")
  @MethodSource("surroundCopiesInACodecTheServerEncodes")
  @DisplayName(
      "Should keep surround in the copied codec at a lower step when the server encodes that codec"
          + " and the copy leaves less than the 360p tier's video bitrate")
  void
      shouldKeepSurroundInTheCopiedCodecAtALowerStepWhenTheServerEncodesThatCodecAndTheCopyLeavesLessThanThe360pTiersVideoBitrate(
          CopiedSurroundStep expected) {
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                Stream.of(AudioCodec.AAC, expected.codec(), AudioCodec.EAC3)
                    .distinct()
                    .map(declared -> audioEntryBuilder(declared).maxChannels(6).build())
                    .toList())
            .build();

    var session =
        createSessionCopyingAudio(
            CopiedAudioSession.builder()
                .track(
                    surroundTrack(expected.codec().probedName())
                        .bitrate(OptionalLong.of(expected.copiedBitrate())))
                .declaration(declaration)
                .maxBitrate(expected.maxBitrate())
                .build());

    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate)
        .containsExactly(
            AudioMode.TRANSCODE, expected.codec().probedName(), 6, expected.stepBitrate());
    assertThat(session.getVariants()).extracting(QualityVariant::label).containsExactly("360p");
  }

  private static Stream<CopiedSurroundStep> surroundCopiesInACodecTheServerEncodes() {
    return Stream.of(
        CopiedSurroundStep.builder()
            .codec(AudioCodec.AAC)
            .copiedBitrate(384_000L)
            .maxBitrate(1_150_000)
            .stepBitrate(320_000L)
            .build(),
        CopiedSurroundStep.builder()
            .codec(AudioCodec.AC3)
            .copiedBitrate(640_000L)
            .maxBitrate(1_300_000)
            .stepBitrate(448_000L)
            .build());
  }

  @Builder
  private record CopiedSurroundStep(
      AudioCodec codec, long copiedBitrate, int maxBitrate, long stepBitrate) {}

  // A copied AAC 7.1 track at 512 kb/s leaves 638 kb/s under 1,150 kb/s and its 448 kb/s step
  // leaves 702. Beside E-AC-3 5.1, the 384 kb/s E-AC-3 step leaves 766. AAC 5.1 at 320 kb/s leaves
  // 830 and comes before stereo; under 1,184 kb/s the E-AC-3 step already leaves 800.
  @ParameterizedTest(name = "{0}")
  @MethodSource("declarationsAndMaximumsForACopiedAac71Track")
  @DisplayName(
      "Should step a copied AAC 7.1 track through AAC 5.1 after E-AC-3 5.1 and before stereo when"
          + " the copy leaves less than the 360p tier's video bitrate")
  void
      shouldStepACopiedAac71TrackThroughAac51AfterEac351AndBeforeStereoWhenTheCopyLeavesLessThanThe360pTiersVideoBitrate(
          Aac71Step expected) {
    var entries = new ArrayList<>(List.of(aacEntryBuilder().maxChannels(8).build()));
    if (expected.declaresEac3()) {
      entries.add(audioEntryBuilder(AudioCodec.EAC3).maxChannels(6).build());
    }

    var session =
        createSessionCopyingAudio(
            CopiedAudioSession.builder()
                .track(
                    ProbeFixture.audioStreamBuilder("aac")
                        .index(1)
                        .channels(OptionalInt.of(8))
                        .bitrate(OptionalLong.of(512_000L)))
                .declaration(defaultDeclarationBuilder().audio(entries).build())
                .maxBitrate(expected.maxBitrate())
                .build());

    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate)
        .containsExactly(AudioMode.TRANSCODE, expected.codec(), 6, expected.bitrate());
    assertThat(session.getVariants()).extracting(QualityVariant::label).containsExactly("360p");
  }

  private static Stream<Aac71Step> declarationsAndMaximumsForACopiedAac71Track() {
    var aac51 = Aac71Step.builder().codec("aac").bitrate(320_000L).maxBitrate(1_150_000);
    return Stream.of(
        aac51.declaresEac3(false).build(),
        aac51.declaresEac3(true).build(),
        Aac71Step.builder()
            .declaresEac3(true)
            .maxBitrate(1_184_000)
            .codec("eac3")
            .bitrate(384_000L)
            .build());
  }

  @Builder
  private record Aac71Step(boolean declaresEac3, int maxBitrate, String codec, long bitrate) {}

  // AAC 4.0 at 384 kb/s leaves 716 under 1,100 kb/s, its 256 step 844; AAC 3.0 at 320 leaves 730
  // under 1,050, its 192 step 858, each step keeping the exact layout before stereo (ADR 0050). AAC
  // carries quad only as channel configuration 0, so quad steps to 128 kb/s stereo, leaving 972.
  @ParameterizedTest(name = "{0}")
  @MethodSource("copiedAacTracksOfThreeAndFourChannels")
  @DisplayName(
      "Should keep a copied 3- or 4-channel AAC track's layout at its own lower step when AAC"
          + " carries the layout and the copy leaves less than the 360p tier's video bitrate")
  void
      shouldKeepACopied3Or4ChannelAacTracksLayoutAtItsOwnLowerStepWhenAacCarriesTheLayoutAndTheCopyLeavesLessThanThe360pTiersVideoBitrate(
          CopiedAacStep expected) {
    var session =
        createSessionCopyingAudio(
            CopiedAudioSession.builder()
                .track(
                    ProbeFixture.audioStreamBuilder("aac")
                        .index(1)
                        .channels(OptionalInt.of(expected.stepLayout().getChannels()))
                        .bitrate(OptionalLong.of(expected.copiedBitrate()))
                        .audioProperties(
                            Optional.of(
                                AudioStreamProperties.builder()
                                    .channelLayout(Optional.of(expected.trackLayout()))
                                    .build())))
                .declaration(
                    defaultDeclarationBuilder()
                        .audio(List.of(aacEntryBuilder().maxChannels(6).build()))
                        .build())
                .maxBitrate(expected.maxBitrate())
                .build());

    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate,
            AudioDecision::channelLayout)
        .containsExactly(
            AudioMode.TRANSCODE,
            "aac",
            expected.stepLayout().getChannels(),
            expected.stepBitrate(),
            Optional.of(expected.stepLayout()));
    assertThat(session.getVariants()).extracting(QualityVariant::label).containsExactly("360p");
  }

  private static Stream<CopiedAacStep> copiedAacTracksOfThreeAndFourChannels() {
    return Stream.of(
        CopiedAacStep.builder()
            .trackLayout("4.0")
            .copiedBitrate(384_000L)
            .maxBitrate(1_100_000)
            .stepLayout(ChannelLayout.FOUR_POINT_ZERO)
            .stepBitrate(256_000L)
            .build(),
        CopiedAacStep.builder()
            .trackLayout("3.0")
            .copiedBitrate(320_000L)
            .maxBitrate(1_050_000)
            .stepLayout(ChannelLayout.THREE_POINT_ZERO)
            .stepBitrate(192_000L)
            .build(),
        CopiedAacStep.builder()
            .trackLayout("quad")
            .copiedBitrate(384_000L)
            .maxBitrate(1_100_000)
            .stepLayout(ChannelLayout.STEREO)
            .stepBitrate(128_000L)
            .build());
  }

  @Builder
  private record CopiedAacStep(
      String trackLayout,
      long copiedBitrate,
      int maxBitrate,
      ChannelLayout stepLayout,
      long stepBitrate) {}

  // The server does not encode FLAC, so a copied FLAC 5.1 track steps through the server's AC-3 5.1
  // encode only: 448 and 384 kb/s. Under 1,440 kb/s, 448 kb/s leaves 992 for the video. The AC-3
  // encode's own 640 kb/s is not a step.
  @Test
  @DisplayName(
      "Should step a copied track through the server's encode only when the server does not encode"
          + " the copied codec")
  void shouldStepACopiedTrackThroughTheServersEncodeOnlyWhenTheServerDoesNotEncodeTheCopiedCodec() {
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.FLAC).maxChannels(6).build(),
                    audioEntryBuilder(AudioCodec.AC3).maxChannels(6).build()))
            .build();

    var session =
        createSessionCopyingAudio(
            CopiedAudioSession.builder()
                .track(surroundTrack("flac").bitrate(OptionalLong.of(2_500_000L)))
                .declaration(declaration)
                .maxBitrate(1_440_000)
                .build());

    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate)
        .containsExactly(AudioMode.TRANSCODE, "ac3", 6, 448_000L);
  }

  // A copied 128 kb/s mono AC-3 track leaves 772 kb/s under 900 kb/s. A mono track's only lower
  // step is AAC mono at 96 kb/s, which leaves 804.
  @Test
  @DisplayName(
      "Should step a copied mono track to AAC mono at 96 kb/s when the copy leaves less than the"
          + " 360p tier's video bitrate")
  void
      shouldStepACopiedMonoTrackToAacMonoAt96KbpsWhenTheCopyLeavesLessThanThe360pTiersVideoBitrate() {
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.AC3).maxChannels(6).build()))
            .build();

    var session =
        createSessionCopyingAudio(
            CopiedAudioSession.builder()
                .track(
                    ProbeFixture.audioStreamBuilder("ac3")
                        .index(1)
                        .channels(OptionalInt.of(1))
                        .bitrate(OptionalLong.of(128_000L)))
                .declaration(declaration)
                .maxBitrate(900_000)
                .build());

    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(
            AudioDecision::mode,
            AudioDecision::codec,
            AudioDecision::channels,
            AudioDecision::bitrate)
        .containsExactly(AudioMode.TRANSCODE, "aac", 1, 96_000L);
    assertThat(session.getVariants()).extracting(QualityVariant::label).containsExactly("360p");
  }

  // A 5.1 track at an index after the video stream, whose codec and bitrate each test sets.
  private static StreamInfo.StreamInfoBuilder surroundTrack(String codec) {
    return ProbeFixture.audioStreamBuilder(codec).index(1).channels(OptionalInt.of(6));
  }

  // An HEVC source, which the default declaration cannot copy, beside one audio track, in Auto.
  private StreamSession createSessionCopyingAudio(CopiedAudioSession copied) {
    var probe = defaultProbeBuilder().videoCodec("hevc").build();
    var streams = List.of(ProbeFixture.videoStreamBuilder(probe).build(), copied.track().build());
    probeResults.setDefaultOutcome(
        ProbeFixture.completeProbe(
            defaultProbeBuilder().videoCodec("hevc").streams(streams).build()));
    var options =
        StreamingOptions.builder()
            .quality(VideoQuality.AUTO)
            .maxBitrate(copied.maxBitrate())
            .build();
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .options(options)
                .capabilityDeclaration(copied.declaration())
                .build()));
  }

  @Builder
  private record CopiedAudioSession(
      StreamInfo.StreamInfoBuilder track,
      ClientCapabilityDeclaration declaration,
      int maxBitrate) {}

  // Each encoded variant's BANDWIDTH, keyed by the label that names its media playlist.
  private static Map<String, Long> peakBandwidthsByVariant(String playlist) {
    return Pattern.compile("#EXT-X-STREAM-INF:BANDWIDTH=(\\d+),.*\n([^/\n]+)/stream\\.m3u8")
        .matcher(playlist)
        .results()
        .collect(
            Collectors.toMap(match -> match.group(2), match -> Long.parseLong(match.group(1))));
  }

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createDtsSession(int sourceChannels, StreamingOptions options) {
    return rig.createDtsSession(defaultProbeBuilder().videoCodec("hevc"), sourceChannels, options);
  }
}
