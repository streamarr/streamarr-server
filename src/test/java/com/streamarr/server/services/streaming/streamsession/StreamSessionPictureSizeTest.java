package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.domain.streaming.ProbedCodecFamily.HEVC;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.declarationBuilderFor;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.landscapeHdDeclaration;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommand;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultOptions;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.streamsession.StreamSessionServiceRig.streamingProperties;
import static com.streamarr.server.support.HlsPlaylistLines.streamUrlQuery;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.ChromaSubsampling;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.ContainerCropping;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.PictureSize;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoCodecProfile;
import com.streamarr.server.domain.streaming.VideoCodecProfileCapability;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Stream Session Picture Size Tests")
class StreamSessionPictureSizeTest {

  private final StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private final StreamSessionService service = rig.service();

  @ParameterizedTest(name = "{0} in {1}")
  @MethodSource("picturesWithoutArea")
  @DisplayName("Should reject session creation when the displayed picture has no area")
  void shouldRejectSessionCreationWhenTheDisplayedPictureHasNoArea(
      PictureSize picture, VideoQuality quality) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .videoCodec("hevc")
            .width(picture.width())
            .height(picture.height())
            .build());
    var options = StreamingOptions.builder().quality(quality).build();
    var command = createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(service.createSession(command))
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.InvalidPictureSize()));
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  private static Stream<Arguments> picturesWithoutArea() {
    var pictures =
        List.of(new PictureSize(0, 0), new PictureSize(0, 1080), new PictureSize(1920, 0));
    return Stream.of(VideoQuality.AUTO, VideoQuality.HIGH_720P)
        .flatMap(quality -> pictures.stream().map(picture -> Arguments.of(picture, quality)));
  }

  @ParameterizedTest
  @CsvSource({"CHROMA_444, 1916", "CHROMA_422, 1914"})
  @DisplayName(
      "Should plan even output dimensions when a fixed quality encodes an odd cropped picture")
  void shouldPlanEvenOutputDimensionsWhenAFixedQualityEncodesAnOddCroppedPicture(
      ChromaSubsampling subsampling, int expectedWidth) {
    probeResults.setDefaultProbe(oddCroppedProbe(subsampling).build());
    var options = StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P).build();

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), options);
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "test-token");

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.height()).isEqualTo(1076);
          assertThat(request.width()).isEqualTo(expectedWidth);
        });
    assertThat(playlist).contains(",RESOLUTION=" + expectedWidth + "x1076,");
    assertThat(session.getMediaProbe().displayedSize().height()).isEqualTo(1077);
  }

  @ParameterizedTest
  @CsvSource({"CHROMA_444, 316", "CHROMA_422, 314"})
  @DisplayName(
      "Should plan even output dimensions when Auto encodes a source smaller than the 360p tier's"
          + " box")
  void shouldPlanEvenOutputDimensionsWhenAutoEncodesASourceSmallerThanThe360pTiersBox(
      ChromaSubsampling subsampling, int expectedWidth) {
    probeResults.setDefaultProbe(oddCroppedProbe(subsampling).width(320).height(240).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "test-token");

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.height()).isEqualTo(236);
          assertThat(request.width()).isEqualTo(expectedWidth);
        });
    assertThat(playlist).contains(",RESOLUTION=" + expectedWidth + "x236,");
    assertThat(session.getMediaProbe().displayedSize().height()).isEqualTo(237);
  }

  @ParameterizedTest
  @CsvSource({"AUTO", "HIGH_720P"})
  @DisplayName("Should reject an encode when the displayed height cannot contain a chroma sample")
  void shouldRejectAnEncodeWhenTheDisplayedHeightCannotContainAChromaSample(VideoQuality quality) {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").height(1).build());
    var options = StreamingOptions.builder().quality(quality).build();
    var command = createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(service.createSession(command))
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.InvalidPictureSize()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    assertThat(service.getActiveSessionCount()).isZero();
  }

  @ParameterizedTest
  @CsvSource({"AUTO, 3", "HIGH_720P, 3"})
  @DisplayName("Should reject an encode when every planned output width rounds to zero")
  void shouldRejectAnEncodeWhenEveryPlannedOutputWidthRoundsToZero(
      VideoQuality quality, int height) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(1).height(height).build());
    var options = StreamingOptions.builder().quality(quality).build();
    var command = createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(service.createSession(command))
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.InvalidPictureSize()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    assertThat(service.getActiveSessionCount()).isZero();
  }

  @Test
  @DisplayName(
      "Should encode the next codec family when the preferred family's entries shrink the source"
          + " below the smallest picture")
  void
      shouldEncodeTheNextCodecFamilyWhenThePreferredFamilysEntriesShrinkTheSourceBelowTheSmallestPicture() {
    transcodeExecutor.setHardwareEncodableVideoCodecFamilies(Set.of("av1"));
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(4096).height(2).build());
    var declaration =
        defaultDeclarationBuilder()
            .video(
                List.of(
                    av1EntryBuilder().maxWidth(1280).maxHeight(720).build(),
                    h264EntryBuilder().maxWidth(4096).build()))
            .build();

    var outcome = service.createSession(createCommandDeclaring(declaration));

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.transcodeDecision().videoCodecFamily()).isEqualTo("h264");
          assertThat(request.width()).isEqualTo(4096);
          assertThat(request.height()).isEqualTo(2);
        });
  }

  @Test
  @DisplayName(
      "Should reject the session as having no eligible format when every entry shrinks the source"
          + " below the smallest picture")
  void
      shouldRejectTheSessionAsHavingNoEligibleFormatWhenEveryEntryShrinksTheSourceBelowTheSmallestPicture() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(4096).height(2).build());
    var declaration =
        defaultDeclarationBuilder()
            .video(List.of(h264EntryBuilder().maxWidth(1280).maxHeight(720).build()))
            .build();

    var outcome = service.createSession(createCommandDeclaring(declaration));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    assertThat(service.getActiveSessionCount()).isZero();
  }

  @ParameterizedTest
  @MethodSource("viewerMaximumsThatLeaveNoPicture")
  @DisplayName(
      "Should reject an encode as an invalid picture size when the viewer's maximums leave no"
          + " picture")
  void shouldRejectAnEncodeAsAnInvalidPictureSizeWhenTheViewersMaximumsLeaveNoPicture(
      StreamingOptions options) {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    var command = createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(service.createSession(command))
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.InvalidPictureSize()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    assertThat(service.getActiveSessionCount()).isZero();
  }

  @Test
  @DisplayName("Should encode at the viewer's maximum height when it is below every Auto tier")
  void shouldEncodeAtTheViewersMaximumHeightWhenItIsBelowEveryAutoTier() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    var options = StreamingOptions.builder().quality(VideoQuality.AUTO).maxHeight(300).build();

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(session.getVariants())
        .extracting(QualityVariant::width, QualityVariant::height, QualityVariant::label)
        .containsExactly(tuple(534, 300, "300p"));
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.width()).isEqualTo(534);
          assertThat(request.height()).isEqualTo(300);
        });
  }

  @Test
  @DisplayName(
      "Should offer only the tiers the worker encodes when a narrow picture rounds the smaller"
          + " tiers to zero width")
  void shouldOfferOnlyTheTiersTheWorkerEncodesWhenANarrowPictureRoundsTheSmallerTiersToZeroWidth() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(1).height(1080).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getVariants())
        .extracting(QualityVariant::width, QualityVariant::height)
        .containsExactly(tuple(2, 1080));
  }

  @Test
  @DisplayName("Should encode a narrow picture when its planned output has positive dimensions")
  void shouldEncodeANarrowPictureWhenItsPlannedOutputHasPositiveDimensions() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(1).height(1080).build());
    var options = StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build();

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), options);
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "test-token");

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.width()).isEqualTo(2);
          assertThat(request.height()).isEqualTo(1080);
        });
    assertThat(playlist).contains(",RESOLUTION=2x1080,");
  }

  @Test
  @DisplayName("Should preserve odd displayed dimensions when the source video is copied")
  void shouldPreserveOddDisplayedDimensionsWhenTheSourceVideoIsCopied() {
    probeResults.setDefaultProbe(oddCroppedProbe(ChromaSubsampling.CHROMA_444).build());
    var session = createSession(seedMediaFile().getId(), declarationBuilderFor(HEVC).build());
    var playlist =
        new HlsPlaylistService(StreamingProperties.builder().build(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "test-token");

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.width()).isEqualTo(1917);
          assertThat(request.height()).isEqualTo(1077);
        });
    assertThat(playlist).contains(",RESOLUTION=1917x1077,");
  }

  @Test
  @DisplayName("Should advertise the copied frame rate when the source video is copied")
  void shouldAdvertiseTheCopiedFrameRateWhenTheSourceVideoIsCopied() {
    probeResults.setDefaultProbe(probeAt(VideoPlaybackFactsFixture.FILM_RATE).build());
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    var session = accepted(service.createSession(command));
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(playlist.lines().filter(line -> line.startsWith("#EXT-X-STREAM-INF:")))
        .first()
        .asString()
        .contains("RESOLUTION=1920x1080")
        .contains(",FRAME-RATE=23.976");
  }

  private static MediaProbe.MediaProbeBuilder oddCroppedProbe(ChromaSubsampling subsampling) {
    return defaultProbeBuilder()
        .videoCodec("hevc")
        .width(1920)
        .height(1080)
        .videoPlaybackFacts(
            Optional.of(
                VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                    .streamIndex(0)
                    .chromaSubsampling(Optional.of(subsampling))
                    .codecString(Optional.of("hvc1.1.6.L120.B0"))
                    .containerCropping(
                        Optional.of(
                            ContainerCropping.builder().top(1).bottom(2).left(1).right(2).build()))
                    .build()));
  }

  @Test
  @DisplayName(
      "Should encode a portrait source at its full size when the capability entry's maximum fits"
          + " it turned on its side")
  void
      shouldEncodeAPortraitSourceAtItsFullSizeWhenTheCapabilityEntrysMaximumFitsItTurnedOnItsSide() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(1080).height(1920).build());

    accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .options(StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P).build())
                .capabilityDeclaration(landscapeHdDeclaration())
                .build()));

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.width()).isEqualTo(1080);
          assertThat(request.height()).isEqualTo(1920);
        });
  }

  @Test
  @DisplayName(
      "Should cap Auto's variants at the largest size the only entry accepts when the source is"
          + " larger")
  void shouldCapAutosVariantsAtTheLargestSizeTheOnlyEntryAcceptsWhenTheSourceIsLarger() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());

    var session = createSession(seedMediaFile().getId(), hdAt30Declaration());

    assertThat(session.getVariants())
        .extracting(
            QualityVariant::label,
            QualityVariant::width,
            QualityVariant::height,
            QualityVariant::videoBitrate)
        .containsExactlyInAnyOrder(
            tuple("720p", 1280, 720, 3_000_000L),
            tuple("480p", 854, 480, 1_500_000L),
            tuple("360p", 640, 360, 800_000L));
  }

  @Test
  @DisplayName(
      "Should encode a fixed quality at the largest size the only entry accepts when the source is"
          + " larger")
  void shouldEncodeAFixedQualityAtTheLargestSizeTheOnlyEntryAcceptsWhenTheSourceIsLarger() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    var command =
        createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
            .options(StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P).build())
            .capabilityDeclaration(hdAt30Declaration())
            .build();

    var session = accepted(service.createSession(command));
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.width()).isEqualTo(1280);
          assertThat(request.height()).isEqualTo(720);
        });
    assertThat(playlist).contains(",RESOLUTION=1280x720,");
  }

  @Test
  @DisplayName(
      "Should encode a 60 fps source at 30 fps in the job and the playlist when the only entry"
          + " allows 30 fps")
  void shouldEncodeA60FpsSourceAt30FpsInTheJobAndThePlaylistWhenTheOnlyEntryAllows30Fps() {
    probeResults.setDefaultProbe(probeAt(new Fraction(60, 1)).videoCodec("hevc").build());

    var session = createSession(seedMediaFile().getId(), hdAt30Declaration());
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getVariants())
        .extracting(QualityVariant::frameRate)
        .containsOnly(new Fraction(30, 1));
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.outputFrameRate()).contains(new Fraction(30, 1));
          assertThat(request.videoEncodeDecision().orElseThrow().level()).isLessThanOrEqualTo(31);
        });
    assertThat(playlist.lines().filter(line -> line.startsWith("#EXT-X-STREAM-INF:")))
        .isNotEmpty()
        .allSatisfy(line -> assertThat(line).contains(",FRAME-RATE=30.000"));
  }

  @Test
  @DisplayName(
      "Should reject the stream session when only dividing the frame rate below 10 fps fits the"
          + " entry")
  void shouldRejectTheStreamSessionWhenOnlyDividingTheFrameRateBelow10FpsFitsTheEntry() {
    probeResults.setDefaultProbe(probeAt(new Fraction(60, 1)).videoCodec("hevc").build());
    var declaration =
        defaultDeclarationBuilder().video(List.of(h264EntryBuilder().maxFrameRate(0.1).build()));

    var result = service.createSession(createCommandDeclaring(declaration.build()));

    assertThat(result)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should encode each Auto variant in the entry that keeps its frame rate when two entries"
          + " trade size for frame rate")
  void
      shouldEncodeEachAutoVariantInTheEntryThatKeepsItsFrameRateWhenTwoEntriesTradeSizeForFrameRate() {
    probeResults.setDefaultProbe(probeAt(new Fraction(60, 1)).videoCodec("hevc").build());
    var declaration =
        defaultDeclarationBuilder()
            .video(
                List.of(
                    h264EntryBuilder().maxWidth(1920).maxHeight(1080).maxFrameRate(30).build(),
                    h264EntryBuilder().maxWidth(1280).maxHeight(720).maxFrameRate(60).build()))
            .build();

    var session = createSession(seedMediaFile().getId(), declaration);

    assertThat(session.getVariants())
        .extracting(QualityVariant::label, QualityVariant::frameRate)
        .containsExactlyInAnyOrder(
            tuple("720p", new Fraction(60, 1)),
            tuple("480p", new Fraction(60, 1)),
            tuple("360p", new Fraction(60, 1)));
  }

  @Test
  @DisplayName(
      "Should encode a fixed quality at the smaller picture that keeps the frame rate when two"
          + " entries trade size for frame rate")
  void
      shouldEncodeAFixedQualityAtTheSmallerPictureThatKeepsTheFrameRateWhenTwoEntriesTradeSizeForFrameRate() {
    probeResults.setDefaultProbe(
        probeAt(new Fraction(60, 1)).videoCodec("hevc").width(3840).height(2160).build());
    var declaration =
        defaultDeclarationBuilder()
            .video(
                List.of(
                    h264EntryBuilder().maxWidth(3840).maxHeight(2160).maxFrameRate(30).build(),
                    h264EntryBuilder().maxWidth(1920).maxHeight(1080).maxFrameRate(60).build()))
            .build();
    var command =
        createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
            .options(StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P).build())
            .capabilityDeclaration(declaration)
            .build();

    var session = accepted(service.createSession(command));
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.width()).isEqualTo(1920);
          assertThat(request.height()).isEqualTo(1080);
          assertThat(request.outputFrameRate()).contains(new Fraction(60, 1));
        });
    assertThat(playlist).contains(",RESOLUTION=1920x1080,").contains(",FRAME-RATE=60.000");
  }

  @Test
  @DisplayName(
      "Should keep the source's frame rate when the entry that allows it accepts the largest"
          + " picture after the encoder rounds its width")
  void
      shouldKeepTheSourcesFrameRateWhenTheEntryThatAllowsItAcceptsTheLargestPictureAfterRounding() {
    probeResults.setDefaultProbe(
        probeAt(new Fraction(30, 1)).videoCodec("hevc").width(1080).height(1920).build());
    var declaration =
        defaultDeclarationBuilder()
            .video(
                List.of(
                    h264EntryBuilder().maxWidth(1000).maxHeight(1920).maxFrameRate(30).build(),
                    h264EntryBuilder().maxWidth(1002).maxHeight(1778).maxFrameRate(15).build()))
            .build();

    var attempt = startPlayback(VideoQuality.FULL_HD_1080P, declaration);

    assertThat(attempt)
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getVariants())
                    .extracting(
                        QualityVariant::width, QualityVariant::height, QualityVariant::frameRate)
                    .containsExactly(tuple(1000, 1778, new Fraction(30, 1))));
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> assertThat(request.outputFrameRate()).contains(new Fraction(30, 1)));
  }

  @Test
  @DisplayName(
      "Should encode H.264 at the source's frame rate when the client's AV1 entry allows only half"
          + " of it")
  void shouldEncodeH264AtTheSourcesFrameRateWhenTheClientsAv1EntryAllowsOnlyHalfOfIt() {
    probeResults.setDefaultProbe(probeAt(new Fraction(60, 1)).videoCodec("hevc").build());
    var declaration =
        defaultDeclarationBuilder()
            .video(
                List.of(
                    av1EntryBuilder().maxFrameRate(30).build(),
                    h264EntryBuilder().maxWidth(1920).maxHeight(1080).maxFrameRate(60).build()))
            .build();

    var session = createSession(seedMediaFile().getId(), declaration);

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
    assertThat(transcodeExecutor.getStartedRequests())
        .isNotEmpty()
        .allSatisfy(request -> assertThat(request.outputFrameRate()).contains(new Fraction(60, 1)));
  }

  // A player that plays H.264 High up to level 3.1 at 1280×720 and 30 fps.
  private static ClientCapabilityDeclaration hdAt30Declaration() {
    return defaultDeclarationBuilder()
        .video(
            List.of(
                h264EntryBuilder()
                    .maxWidth(1280)
                    .maxHeight(720)
                    .maxFrameRate(30)
                    .codecProfiles(
                        List.of(
                            VideoCodecProfileCapability.builder()
                                .profile(VideoCodecProfile.H264_HIGH)
                                .maxLevel(31)
                                .build()))
                    .build()))
        .build();
  }

  // The default 1920×1080 source whose frame-rate rule chose this output frame rate.
  private static MediaProbe.MediaProbeBuilder probeAt(Fraction rate) {
    return defaultProbeBuilder()
        .framerate(OptionalDouble.of(rate.toDouble()))
        .videoPlaybackFacts(
            Optional.of(
                VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                    .streamIndex(0)
                    .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(rate))
                    .build()));
  }

  @Test
  @DisplayName(
      "Should advertise the rotated size and its level when a session encodes an upright phone"
          + " recording")
  void shouldAdvertiseTheRotatedSizeAndItsLevelWhenASessionEncodesAnUprightPhoneRecording() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .videoCodec("hevc")
            .framerate(OptionalDouble.of(60))
            .videoPlaybackFacts(
                Optional.of(
                    VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                        .streamIndex(0)
                        .codecString(Optional.of("hvc1.1.6.L120.90"))
                        .rotationDegrees(OptionalInt.of(-90))
                        .build()))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t")
            .lines()
            .toList();

    // The 1080p tier's box turns with the picture. The 360p tier's 360x640 at 60 fps needs 55,200
    // macroblocks per second: H.264 level 3.1.
    assertThat(
            playlist.get(playlist.indexOf("1080p/stream.m3u8?" + streamUrlQuery(session, "t")) - 1))
        .contains("RESOLUTION=1080x1920,")
        .contains("CODECS=\"avc1.64002A,")
        .contains("FRAME-RATE=60.000");
    assertThat(
            playlist.get(playlist.indexOf("360p/stream.m3u8?" + streamUrlQuery(session, "t")) - 1))
        .contains("RESOLUTION=360x640,")
        .contains("CODECS=\"avc1.64001F,");
  }

  @Test
  @DisplayName(
      "Should offer the 1080p tier at the source's size when a wide film is shorter than 1080"
          + " lines")
  void shouldOfferThe1080pTierAtTheSourcesSizeWhenAWideFilmIsShorterThan1080Lines() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(1920).height(800).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getVariants())
        .extracting(QualityVariant::label, QualityVariant::width, QualityVariant::height)
        .contains(tuple("1080p", 1920, 800));
  }

  @Test
  @DisplayName(
      "Should label a variant by its shorter side when a capability entry shrinks it short of its"
          + " tier's box")
  void shouldLabelAVariantByItsShorterSideWhenACapabilityEntryShrinksItShortOfItsTiersBox() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    var declaration =
        defaultDeclarationBuilder()
            .video(List.of(h264EntryBuilder().maxWidth(1600).maxHeight(900).build()))
            .build();

    var session = accepted(service.createSession(createCommandDeclaring(declaration)));
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getVariants())
        .extracting(QualityVariant::label, QualityVariant::width, QualityVariant::height)
        .containsExactlyInAnyOrder(
            tuple("900p", 1600, 900),
            tuple("720p", 1280, 720),
            tuple("480p", 854, 480),
            tuple("360p", 640, 360));
    assertThat(playlist).contains("900p/stream.m3u8?").doesNotContain("1080p/");
  }

  @Test
  @DisplayName(
      "Should label the only variant by its shorter side when the source is smaller than the 360p"
          + " box")
  void shouldLabelTheOnlyVariantByItsShorterSideWhenTheSourceIsSmallerThanThe360pBox() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(320).height(180).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getVariants())
        .extracting(QualityVariant::label, QualityVariant::width, QualityVariant::height)
        .containsExactly(tuple("180p", 320, 180));
  }

  // A 1.85:1 source in a 2048×1080 entry: the 1440p tier shrinks to 1998×1080, whose shorter side
  // names the 1080p tier's label.
  @Test
  @DisplayName(
      "Should drop a variant labelled by its shorter side when another variant's tier has the same"
          + " label")
  void shouldDropAVariantLabelledByItsShorterSideWhenAnotherVariantsTierHasTheSameLabel() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(3996).height(2160).build());
    var declaration =
        defaultDeclarationBuilder()
            .video(List.of(h264EntryBuilder().maxWidth(2048).maxHeight(1080).build()))
            .build();

    var session = accepted(service.createSession(createCommandDeclaring(declaration)));

    assertThat(session.getVariants())
        .extracting(QualityVariant::label, QualityVariant::width, QualityVariant::height)
        .containsExactlyInAnyOrder(
            tuple("1080p", 1920, 1038),
            tuple("720p", 1280, 692),
            tuple("480p", 854, 462),
            tuple("360p", 640, 346));
  }

  @Test
  @DisplayName(
      "Should offer the 2160p and 1440p tiers when the source and the capability entry allow 4K")
  void shouldOfferThe2160pAnd1440pTiersWhenTheSourceAndTheCapabilityEntryAllow4K() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().videoCodec("hevc").width(3840).height(2160).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getVariants())
        .extracting(QualityVariant::label, QualityVariant::width, QualityVariant::height)
        .containsExactlyInAnyOrder(
            tuple("2160p", 3840, 2160),
            tuple("1440p", 2560, 1440),
            tuple("1080p", 1920, 1080),
            tuple("720p", 1280, 720),
            tuple("480p", 854, 480),
            tuple("360p", 640, 360));
  }

  @Test
  @DisplayName("Should use single variant when explicit quality is specified")
  void shouldUseSingleVariantWhenExplicitQualityIsSpecified() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .framerate(OptionalDouble.of(23.976))
            .videoCodec("hevc")
            .bitrate(8_000_000L)
            .build());

    var file = seedMediaFile();
    var options = StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build();

    var session = createSession(file.getId(), UUID.randomUUID(), options);

    assertThat(session.getVariants())
        .extracting(QualityVariant::width, QualityVariant::height, QualityVariant::label)
        .containsExactly(tuple(1280, 720, StreamSession.defaultVariant()));
    assertThat(session.getHandle()).isPresent();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("fixedQualitiesAndTheirEncodedPictures")
  @DisplayName(
      "Should encode a fixed quality within its picture box when the source is larger, never"
          + " enlarging it")
  void shouldEncodeAFixedQualityWithinItsPictureBoxWhenTheSourceIsLargerNeverEnlargingIt(
      FixedQualityPicture fixedQuality) {
    var source = fixedQuality.source();
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .videoCodec("hevc")
            .width(source.width())
            .height(source.height())
            .build());
    var options = StreamingOptions.builder().quality(fixedQuality.quality()).build();

    createSession(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request ->
            assertThat(new PictureSize(request.width(), request.height()))
                .isEqualTo(fixedQuality.picture()));
  }

  private static Stream<FixedQualityPicture> fixedQualitiesAndTheirEncodedPictures() {
    var uhd = new PictureSize(3840, 2160);
    var fullHd = new PictureSize(1920, 1080);
    return Stream.of(
        FixedQualityPicture.builder()
            .source(uhd)
            .quality(VideoQuality.FULL_HD_1080P)
            .picture(fullHd)
            .build(),
        FixedQualityPicture.builder().source(uhd).quality(VideoQuality.UHD_4K).picture(uhd).build(),
        FixedQualityPicture.builder()
            .source(fullHd)
            .quality(VideoQuality.UHD_4K)
            .picture(fullHd)
            .build(),
        FixedQualityPicture.builder()
            .source(uhd)
            .quality(VideoQuality.LOW_360P)
            .picture(new PictureSize(640, 360))
            .build());
  }

  @Builder
  private record FixedQualityPicture(
      PictureSize source, VideoQuality quality, PictureSize picture) {}

  @Test
  @DisplayName(
      "Should encode a fixed quality within the viewer's maximum height when the source is taller")
  void shouldEncodeAFixedQualityWithinTheViewersMaximumHeightWhenTheSourceIsTaller() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    var options =
        StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P).maxHeight(300).build();

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), options);
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.width()).isEqualTo(534);
          assertThat(request.height()).isEqualTo(300);
        });
    assertThat(playlist).contains(",RESOLUTION=534x300,");
  }

  private static Stream<StreamingOptions> viewerMaximumsThatLeaveNoPicture() {
    return StreamSessionFixture.viewerMaximumsThatLeaveNoPicture();
  }

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return rig.createSession(mediaFileId, profileId, options);
  }

  private StreamSession createSession(UUID mediaFileId, ClientCapabilityDeclaration declaration) {
    return rig.createSession(mediaFileId, declaration);
  }

  private CreateStreamSessionCommand createCommandDeclaring(
      ClientCapabilityDeclaration declaration) {
    return rig.createCommandDeclaring(declaration);
  }

  private PlaybackFormatAttempt startPlayback(
      VideoQuality quality, ClientCapabilityDeclaration declaration) {
    return rig.startPlayback(quality, declaration);
  }
}
