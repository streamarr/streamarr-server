package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1AndH264Declaration;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.streamsession.StreamSessionServiceRig.streamingProperties;
import static com.streamarr.server.support.HlsPlaylistLines.averageBandwidths;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.PictureSize;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Stream Session Video Bitrate Tests")
class StreamSessionVideoBitrateTest {

  private final StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();

  @ParameterizedTest(name = "{0}")
  @MethodSource("budgetsForASourceWithoutABitrate")
  @DisplayName(
      "Should dispatch a positive bitrate and advertise it in the playlist when the probe names no"
          + " source bitrate")
  void shouldDispatchAPositiveBitrateAndAdvertiseItInThePlaylistWhenTheProbeNamesNoSourceBitrate(
      UnknownSourceBitrate budget) {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").bitrate(0).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), budget.options());
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    var audioBitrate = session.getTranscodeDecision().audioDecision().bitrate();
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> assertThat(request.bitrate()).isEqualTo(budget.videoBitrate()));
    assertThat(playlist)
        .contains(",AVERAGE-BANDWIDTH=" + (budget.videoBitrate() + audioBitrate) + ",");
  }

  // ADR 0050: without a source bitrate, a single variant takes the nominal bitrate of the tier that
  // holds its picture within the maximum bitrate less 128 kb/s of audio. When no audio step leaves
  // the 360p tier's bitrate, the audio takes 96 kb/s and the video the rest, but at least 145 kb/s.
  private static Stream<UnknownSourceBitrate> budgetsForASourceWithoutABitrate() {
    return Stream.of(
        unknownSourceBitrate(fixed1080p().build(), 5_000_000L),
        unknownSourceBitrate(fixed1080p().maxBitrate(20_000_000).build(), 5_000_000L),
        unknownSourceBitrate(fixed1080p().maxBitrate(2_000_000).build(), 1_872_000L),
        unknownSourceBitrate(fixed1080p().maxBitrate(700_000).build(), 604_000L),
        unknownSourceBitrate(fixed1080p().maxBitrate(100_000).build(), 145_000L),
        unknownSourceBitrate(autoAt300Lines().build(), 800_000L),
        unknownSourceBitrate(autoAt300Lines().maxBitrate(1_000_000).build(), 800_000L),
        unknownSourceBitrate(autoAt300Lines().maxBitrate(20_000_000).build(), 800_000L));
  }

  private static StreamingOptions.StreamingOptionsBuilder fixed1080p() {
    return StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P);
  }

  private static StreamingOptions.StreamingOptionsBuilder autoAt300Lines() {
    return StreamingOptions.builder().quality(VideoQuality.AUTO).maxHeight(300);
  }

  private static UnknownSourceBitrate unknownSourceBitrate(
      StreamingOptions options, long videoBitrate) {
    return UnknownSourceBitrate.builder().options(options).videoBitrate(videoBitrate).build();
  }

  @Builder
  private record UnknownSourceBitrate(StreamingOptions options, long videoBitrate) {}

  @ParameterizedTest(name = "{0}")
  @MethodSource("fixedQualitiesAndTheirTiersBitrate")
  @DisplayName(
      "Should encode a fixed quality at the nominal bitrate of the tier that holds the encoded"
          + " picture, capped by the source's known bitrate, when the viewer sets no maximum"
          + " bitrate")
  void
      shouldEncodeAFixedQualityAtTheNominalBitrateOfTheTierThatHoldsTheEncodedPictureCappedByTheSourcesKnownBitrateWhenTheViewerSetsNoMaximumBitrate(
          FixedQualitySource fixedQuality) {
    var source = fixedQuality.source();
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .videoCodec("hevc")
            .width(source.width())
            .height(source.height())
            .bitrate(fixedQuality.sourceBitrate())
            .build());
    var options = StreamingOptions.builder().quality(fixedQuality.quality()).build();

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> assertThat(request.bitrate()).isEqualTo(fixedQuality.videoBitrate()));
  }

  // The 2160p tier's H.264 nominal bitrate is 20 Mb/s, and the 1080p tier's is 5 Mb/s.
  private static Stream<FixedQualitySource> fixedQualitiesAndTheirTiersBitrate() {
    var uhd = new PictureSize(3840, 2160);
    return Stream.of(
        fixedQualitySource().quality(VideoQuality.LOW_360P).videoBitrate(800_000L).build(),
        fixedQualitySource().quality(VideoQuality.HIGH_720P).videoBitrate(3_000_000L).build(),
        fixedQualitySource()
            .quality(VideoQuality.FULL_HD_1080P)
            .sourceBitrate(2_000_000L)
            .videoBitrate(2_000_000L)
            .build(),
        fixedQualitySource().quality(VideoQuality.UHD_4K).videoBitrate(5_000_000L).build(),
        fixedQualitySource()
            .quality(VideoQuality.UHD_4K)
            .sourceBitrate(0L)
            .videoBitrate(5_000_000L)
            .build(),
        fixedQualitySource()
            .quality(VideoQuality.UHD_4K)
            .source(uhd)
            .sourceBitrate(40_000_000L)
            .videoBitrate(20_000_000L)
            .build(),
        fixedQualitySource()
            .quality(VideoQuality.UHD_4K)
            .source(uhd)
            .videoBitrate(8_000_000L)
            .build());
  }

  // An 8 Mb/s 1920×1080 source.
  private static FixedQualitySource.FixedQualitySourceBuilder fixedQualitySource() {
    return FixedQualitySource.builder()
        .source(new PictureSize(1920, 1080))
        .sourceBitrate(8_000_000L);
  }

  @Builder
  private record FixedQualitySource(
      VideoQuality quality, PictureSize source, long sourceBitrate, long videoBitrate) {}

  // ADR 0050: a variant costs its video bitrate plus the stream session's audio bitrate, here a
  // 128 kb/s stereo AAC encode.
  @ParameterizedTest(name = "{0}")
  @MethodSource("budgetsThatHoldThe360pTiersBitrateBesideTheAudio")
  @DisplayName(
      "Should encode the single variant within the maximum bitrate less the audio when that leaves"
          + " at least the 360p tier's bitrate")
  void
      shouldEncodeTheSingleVariantWithinTheMaximumBitrateLessTheAudioWhenThatLeavesAtLeastThe360pTiersBitrate(
          SingleVariantOutcome expected) {
    assertSingleVariantAndItsBandwidth(expected);
  }

  private static Stream<SingleVariantOutcome> budgetsThatHoldThe360pTiersBitrateBesideTheAudio() {
    return Stream.of(
        SingleVariantOutcome.builder()
            .options(fixed1080p().maxBitrate(2_000_000).build())
            .picture(new PictureSize(1920, 1080))
            .videoBitrate(1_872_000L)
            .audioBitrate(128_000L)
            .build(),
        SingleVariantOutcome.builder()
            .options(fixed1080p().maxBitrate(1_000_000).build())
            .picture(new PictureSize(1920, 1080))
            .videoBitrate(872_000L)
            .audioBitrate(128_000L)
            .build(),
        SingleVariantOutcome.builder()
            .options(
                StreamingOptions.builder()
                    .quality(VideoQuality.AUTO)
                    .maxWidth(500)
                    .maxBitrate(1_000_000)
                    .build())
            .picture(new PictureSize(498, 280))
            .videoBitrate(872_000L)
            .audioBitrate(128_000L)
            .build());
  }

  // Under 896 kb/s, 800 kb/s of video plus 96 kb/s of AAC, no audio step leaves the 360p tier's
  // bitrate. The audio takes 96 kb/s and the video the rest, but at least 145 kb/s, because an
  // encoder reads a zero bitrate as no limit (ADR 0050).
  @ParameterizedTest(name = "{0}")
  @MethodSource("budgetsBelowThe360pTiersBitrateBesideTheAudio")
  @DisplayName(
      "Should encode the single variant in the 360p box beside the lowest audio step when no audio"
          + " step leaves the 360p tier's bitrate")
  void
      shouldEncodeTheSingleVariantInThe360pBoxBesideTheLowestAudioStepWhenNoAudioStepLeavesThe360pTiersBitrate(
          SingleVariantOutcome expected) {
    assertSingleVariantAndItsBandwidth(expected);
  }

  private static Stream<SingleVariantOutcome> budgetsBelowThe360pTiersBitrateBesideTheAudio() {
    var box360p = new PictureSize(640, 360);
    return Stream.of(
        SingleVariantOutcome.builder()
            .options(fixed1080p().maxBitrate(700_000).build())
            .picture(box360p)
            .videoBitrate(604_000L)
            .audioBitrate(96_000L)
            .build(),
        SingleVariantOutcome.builder()
            .options(fixed1080p().maxBitrate(100_000).build())
            .picture(box360p)
            .videoBitrate(145_000L)
            .audioBitrate(96_000L)
            .build(),
        SingleVariantOutcome.builder()
            .options(
                StreamingOptions.builder().quality(VideoQuality.AUTO).maxBitrate(500_000).build())
            .picture(box360p)
            .videoBitrate(404_000L)
            .audioBitrate(96_000L)
            .build());
  }

  // The 8 Mb/s source's job attempt and its BANDWIDTH and AVERAGE-BANDWIDTH, which add the audio
  // and allow a fifth above the average.
  private void assertSingleVariantAndItsBandwidth(SingleVariantOutcome expected) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").bitrate(8_000_000L).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), expected.options());
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().audioDecision().bitrate())
        .isEqualTo(expected.audioBitrate());
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(new PictureSize(request.width(), request.height()))
              .isEqualTo(expected.picture());
          assertThat(request.bitrate()).isEqualTo(expected.videoBitrate());
        });
    var averageBandwidth = expected.videoBitrate() + expected.audioBitrate();
    assertThat(playlist)
        .contains(
            "BANDWIDTH="
                + (averageBandwidth + averageBandwidth / 5)
                + ",AVERAGE-BANDWIDTH="
                + averageBandwidth
                + ",");
  }

  @Builder
  private record SingleVariantOutcome(
      StreamingOptions options, PictureSize picture, long videoBitrate, long audioBitrate) {}

  // ADR 0050: a source whose own bitrate is below the 145 kb/s floor still caps the video. Under
  // 200 kb/s the audio takes 96 kb/s and the floor would ask for 145 kb/s, but the 100 kb/s source
  // holds less.
  @Test
  @DisplayName(
      "Should encode the single variant at the source's bitrate when the source's bitrate is below"
          + " the 145 kb/s floor")
  void
      shouldEncodeTheSingleVariantAtTheSourcesBitrateWhenTheSourcesBitrateIsBelowThe145KbpsFloor() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").bitrate(100_000L).build());
    var options = StreamingOptions.builder().quality(VideoQuality.AUTO).maxBitrate(200_000).build();

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), options);
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().audioDecision().bitrate()).isEqualTo(96_000L);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(new PictureSize(request.width(), request.height()))
              .isEqualTo(new PictureSize(640, 360));
          assertThat(request.bitrate()).isEqualTo(100_000L);
        });
    assertThat(averageBandwidths(playlist)).containsExactly(196_000L);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("codecFamiliesAndTheirLargestTiersBitrates")
  @DisplayName(
      "Should give the 2160p and 1440p tiers a codec family's nominal bitrates when the encode uses"
          + " that family")
  void shouldGiveThe2160pAnd1440pTiersACodecFamilysNominalBitratesWhenTheEncodeUsesThatFamily(
      FamilyBitrates family) {
    transcodeExecutor.setEncodeSlots(Map.of(family.codecFamily(), 3));
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .videoCodec("hevc")
            .width(3840)
            .height(2160)
            .bitrate(40_000_000L)
            .build());

    var session = createSession(seedMediaFile().getId(), av1AndH264Declaration());

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo(family.codecFamily());
    assertThat(session.getVariants())
        .extracting(QualityVariant::label, QualityVariant::videoBitrate)
        .containsExactlyInAnyOrder(
            tuple("2160p", family.bitrate2160p()),
            tuple("1440p", family.bitrate1440p()),
            tuple("1080p", 5_000_000L),
            tuple("720p", 3_000_000L),
            tuple("480p", 1_500_000L),
            tuple("360p", 800_000L));
  }

  // The AV1 rates follow the HEVC ladder of Apple's HLS Authoring Specification, and H.264 needs
  // more for the same picture (ADR 0050). Smaller tiers keep one rate for both families.
  private static Stream<FamilyBitrates> codecFamiliesAndTheirLargestTiersBitrates() {
    return Stream.of(
        FamilyBitrates.builder()
            .codecFamily("av1")
            .bitrate2160p(11_600_000L)
            .bitrate1440p(8_100_000L)
            .build(),
        FamilyBitrates.builder()
            .codecFamily("h264")
            .bitrate2160p(20_000_000L)
            .bitrate1440p(12_000_000L)
            .build());
  }

  @Builder
  private record FamilyBitrates(String codecFamily, long bitrate2160p, long bitrate1440p) {}

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return rig.createSession(mediaFileId, profileId, options);
  }

  private StreamSession createSession(UUID mediaFileId, ClientCapabilityDeclaration declaration) {
    return rig.createSession(mediaFileId, declaration);
  }
}
