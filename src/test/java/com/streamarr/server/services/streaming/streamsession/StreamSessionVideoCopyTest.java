package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.landscapeHdDeclaration;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.pqDeclaration;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.profile81Declaration;
import static com.streamarr.server.fixtures.ProbeFixture.hdr10HevcProbe;
import static com.streamarr.server.fixtures.ProbeFixture.probeVersion5At24;
import static com.streamarr.server.fixtures.ProbeFixture.profile81HevcProbe;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommand;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultOptions;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.streamsession.StreamSessionServiceRig.streamingProperties;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.ChosenVideoStream;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.ContainerCropping;
import com.streamarr.server.domain.streaming.Deinterlace;
import com.streamarr.server.domain.streaming.DeinterlaceOutput;
import com.streamarr.server.domain.streaming.DolbyVisionOutput;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.FieldOrder;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.FrameRateRule;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.PictureSize;
import com.streamarr.server.domain.streaming.PlannedVideoOutput;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatChange;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionSnapshot;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionCommand;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Stream Session Video Copy Tests")
class StreamSessionVideoCopyTest {

  private final StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private final StreamSessionService service = rig.service();

  @Test
  @DisplayName("Should copy video when a connected worker has no verified video encoder")
  void shouldCopyVideoWhenAConnectedWorkerHasNoVerifiedVideoEncoder() {
    transcodeExecutor.setHealthy(true);
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of());
    transcodeExecutor.setAvailableSlots(1);
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    var session = accepted(service.createSession(command));

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(service.getAllSessions()).containsExactly(session);
  }

  @ParameterizedTest
  @CsvSource({"aac, REMUX", "flac, AUDIO_TRANSCODE"})
  @DisplayName(
      "Should copy the video with no encoded variants when the probe has no frame rate and the"
          + " codec is supported")
  void shouldCopyTheVideoWithNoEncodedVariantsWhenTheProbeHasNoFrameRateAndTheCodecIsSupported(
      String audioCodec, TranscodeMode copyMode) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().audioCodec(audioCodec).framerate(OptionalDouble.empty()).build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(copyMode);
    assertThat(session.getVariants()).isEmpty();
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(TranscodeRequest::outputFrameRate)
        .isEqualTo(Optional.empty());
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "HIGH_720P", "ORIGINAL"})
  @DisplayName(
      "Should encode and deinterlace an interlaced H.264 source when the client plays H.264 in any quality")
  void shouldEncodeAndDeinterlaceAnInterlacedH264SourceWhenTheClientPlaysH264InAnyQuality(
      VideoQuality quality) {
    probeResults.setDefaultOutcome(outcomeWithFieldOrder(FieldOrder.TT));

    var session = accepted(service.createSession(interlacedSourceCommand(quality)));
    var started = transcodeExecutor.getStartedRequests().getFirst();

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(started.transcodeDecision().deinterlace())
        .contains(new Deinterlace(FieldOrder.TT, DeinterlaceOutput.ONE_FRAME_PER_FIELD));
    assertThat(started.transcodeDecision().outputFrameRate()).contains(new Fraction(60_000, 1_001));
    assertThat(session.getVariants())
        .extracting(QualityVariant::frameRate)
        .containsOnly(new Fraction(60_000, 1_001));
    assertThat(started.outputFrameRate()).contains(new Fraction(60_000, 1_001));
  }

  // Deinterlaced one frame per field, as item 1.15 of the HLS Authoring Specification for Apple
  // Devices recommends, a 30i source runs at 60000/1001. A progressive 29.97 source encoded at 720p
  // keeps its stored rate. RFC 8216 section 4.3.4.2 gives FRAME-RATE to three decimals.
  @ParameterizedTest(name = "{0} source in {1} says FRAME-RATE={2}")
  @CsvSource({
    "TT, AUTO, 59.940",
    "TT, HIGH_720P, 59.940",
    "TT, ORIGINAL, 59.940",
    "BB, AUTO, 59.940",
    "BB, HIGH_720P, 59.940",
    "BB, ORIGINAL, 59.940",
    "PROGRESSIVE, HIGH_720P, 29.970"
  })
  @DisplayName(
      "Should give every encoded variant the encode's output frame rate as FRAME-RATE when the"
          + " source is 30i or progressive 29.97")
  void
      shouldGiveEveryEncodedVariantTheEncodesOutputFrameRateAsFrameRateWhenTheSourceIs30iOrProgressive2997(
          FieldOrder fieldOrder, VideoQuality quality, String frameRate) {
    probeResults.setDefaultOutcome(outcomeWithFieldOrder(fieldOrder));

    var session = accepted(service.createSession(interlacedSourceCommand(quality)));
    var playlist =
        new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "t");

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(playlist.lines().filter(line -> line.startsWith("#EXT-X-STREAM-INF:")))
        .hasSize(session.getVariants().size())
        .isNotEmpty()
        .allSatisfy(line ->
            assertThat(line).containsPattern(",FRAME-RATE=" + Pattern.quote(frameRate) + "(,|$)"));
  }

  // ADR 0052: Original encodes a source that it cannot copy, and that encode plays Auto's ladder
  // within the viewer's limits. The probe reported no keyframes, so no copy carries this
  // progressive source. A maximum of 0 is no maximum.
  @ParameterizedTest
  @CsvSource({"0, 0", "2000000, 0", "0, 720"})
  @DisplayName(
      "Should offer Auto's ladder within the viewer's limits when Original encodes a progressive"
          + " source")
  void shouldOfferAutosLadderWithinTheViewersLimitsWhenOriginalEncodesAProgressiveSource(
      int maxBitrate, int maxHeight) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().keyframes(new KeyframeKnowledge.NotReported()).build());
    var autoOptions =
        StreamingOptions.builder()
            .quality(VideoQuality.AUTO)
            .maxBitrate(maxBitrate)
            .maxHeight(maxHeight)
            .build();
    var originalOptions =
        StreamingOptions.builder()
            .quality(VideoQuality.ORIGINAL)
            .maxBitrate(maxBitrate)
            .maxHeight(maxHeight)
            .build();

    var auto = createSession(seedMediaFile().getId(), UUID.randomUUID(), autoOptions);
    var original = createSession(seedMediaFile().getId(), UUID.randomUUID(), originalOptions);

    assertThat(original.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(auto.getVariants()).hasSizeGreaterThan(1);
    assertThat(original.getVariants()).isEqualTo(auto.getVariants());
    assertThat(original.getTranscodeDecision().audioDecision())
        .isEqualTo(auto.getTranscodeDecision().audioDecision());
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "ORIGINAL"})
  @DisplayName(
      "Should report missing capacity instead of no eligible format when Auto or Original must"
          + " encode an interlaced source and every encoder is busy")
  void
      shouldReportMissingCapacityInsteadOfNoEligibleFormatWhenAutoOrOriginalMustEncodeAnInterlacedSourceAndEveryEncoderIsBusy(
          VideoQuality quality) {
    probeResults.setDefaultOutcome(outcomeWithFieldOrder(FieldOrder.TT));
    transcodeExecutor.setEncodeSlots(Map.of("h264", 0));

    var outcome = service.createSession(interlacedSourceCommand(quality));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  // At 25 frames per second a 10 fps entry would need a third of the rate, 8.33, which is below
  // the lowest rate an encode runs at. Deinterlaced one frame per field, the source runs at 50, and
  // a fifth of that is 10 (ADR 0049).
  @Test
  @DisplayName(
      "Should encode an interlaced source at a divided field rate when the capability entry caps the"
          + " frame rate below the stored rate")
  void
      shouldEncodeAnInterlacedSourceAtADividedFieldRateWhenTheCapabilityEntryCapsTheFrameRateBelowTheStoredRate() {
    probeResults.setDefaultOutcome(
        outcomeWithFrameRateRule(
            VideoPlaybackFactsFixture.interlacedRateRule(new Fraction(25, 1), FieldOrder.TT)));
    var declaration =
        defaultDeclarationBuilder().video(List.of(h264EntryBuilder().maxFrameRate(10).build()));

    var session = accepted(service.createSession(createCommandDeclaring(declaration.build())));

    assertThat(session.getVariants())
        .isNotEmpty()
        .extracting(variant -> variant.frameRate().toDouble())
        .containsOnly(10.0);
  }

  // AV1 is encoded in hardware, which the codec preference puts first on a tie, but its entry caps
  // the deinterlaced 59.94 at 29.97 while H.264 keeps it (ADR 0049).
  @Test
  @DisplayName(
      "Should encode an interlaced source in the codec whose entry keeps the field rate when another"
          + " entry caps it")
  void shouldEncodeAnInterlacedSourceInTheCodecWhoseEntryKeepsTheFieldRateWhenAnotherEntryCapsIt() {
    probeResults.setDefaultOutcome(outcomeWithFieldOrder(FieldOrder.TT));
    transcodeExecutor.setHardwareEncodableVideoCodecFamilies(Set.of("av1"));
    var declaration =
        defaultDeclarationBuilder()
            .video(List.of(av1EntryBuilder().maxFrameRate(30).build(), h264EntryBuilder().build()));

    var session = accepted(service.createSession(createCommandDeclaring(declaration.build())));

    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
    assertThat(session.getVariants())
        .isNotEmpty()
        .extracting(QualityVariant::frameRate)
        .containsOnly(new Fraction(60_000, 1_001));
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"ORIGINAL", "AUTO"})
  @DisplayName(
      "Should copy an H.264 source whose stored field order is unspecified when the client plays H.264")
  void shouldCopyAnH264SourceWhoseStoredFieldOrderIsUnspecifiedWhenTheClientPlaysH264(
      VideoQuality quality) {
    var rule = VideoPlaybackFactsFixture.declaredRateRule(new Fraction(30_000, 1_001));
    probeResults.setDefaultOutcome(outcomeWithFrameRateRule(rule));

    var session = accepted(service.createSession(interlacedSourceCommand(quality)));

    assertThat(rule.inputs().fieldOrder()).isEmpty();
    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(transcodeExecutor.getStartedRequests().getFirst().transcodeDecision().deinterlace())
        .isEmpty();
  }

  @Test
  @DisplayName("Should encode the video when only two capability entries together accept the copy")
  void shouldEncodeTheVideoWhenOnlyTwoCapabilityEntriesTogetherAcceptTheCopy() {
    probeResults.setDefaultProbe(probeVersion5UhdAt60().build());

    var session = createSession(seedMediaFile().getId(), uhdAt30AndHdAt60Declaration());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
  }

  @Test
  @DisplayName(
      "Should start Original with an encode in Auto when only two capability entries together"
          + " accept the copy")
  void shouldStartOriginalWithAnEncodeInAutoWhenOnlyTwoCapabilityEntriesTogetherAcceptTheCopy() {
    probeResults.setDefaultProbe(probeVersion5UhdAt60().build());

    var snapshot =
        accepted(
            logicalPlayback()
                .start(
                    logicalStart()
                        .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
                        .capabilityDeclaration(uhdAt30AndHdAt60Declaration())
                        .build()));

    assertThatOriginalStartedWithAnEncodeInAuto(snapshot);
  }

  // Auto and a fixed quality start playback that may copy or encode the video.
  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "UHD_4K"})
  @DisplayName(
      "Should encode the video in Auto or a fixed quality when only two capability entries"
          + " together accept the copy")
  void shouldEncodeTheVideoInAutoOrAFixedQualityWhenOnlyTwoCapabilityEntriesTogetherAcceptTheCopy(
      VideoQuality quality) {
    probeResults.setDefaultProbe(probeVersion5UhdAt60().build());

    var attempt = startPlayback(quality, uhdAt30AndHdAt60Declaration());

    assertThat(attempt)
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getTranscodeDecision().transcodeMode())
                    .isEqualTo(TranscodeMode.VIDEO_TRANSCODE));
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "UHD_4K", "ORIGINAL"})
  @DisplayName(
      "Should copy the video in Auto, a fixed quality or Original when one capability entry accepts"
          + " the copy")
  void shouldCopyTheVideoInAutoAFixedQualityOrOriginalWhenOneCapabilityEntryAcceptsTheCopy(
      VideoQuality quality) {
    probeResults.setDefaultProbe(probeVersion5UhdAt60().build());
    var declaration =
        defaultDeclarationBuilder()
            .video(List.of(h264EntryBuilder().maxWidth(3840).maxHeight(2160).build()))
            .build();

    var attempt = startPlayback(quality, declaration);

    assertThat(attempt)
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getTranscodeDecision().transcodeMode())
                    .isEqualTo(TranscodeMode.REMUX));
  }

  // A phone records portrait video as a portrait picture, so a landscape maximum bounds it turned.
  @Test
  @DisplayName(
      "Should copy a portrait source when its picture fits the capability entry's maximum turned on"
          + " its side")
  void shouldCopyAPortraitSourceWhenItsPictureFitsTheCapabilityEntrysMaximumTurnedOnItsSide() {
    probeResults.setDefaultProbe(probeVersion5At24(new PictureSize(1080, 1920)).build());

    var session = createSession(seedMediaFile().getId(), landscapeHdDeclaration());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
  }

  @Test
  @DisplayName(
      "Should encode a portrait source when its longer side exceeds the capability entry's larger"
          + " maximum")
  void shouldEncodeAPortraitSourceWhenItsLongerSideExceedsTheCapabilityEntrysLargerMaximum() {
    probeResults.setDefaultProbe(probeVersion5At24(new PictureSize(1080, 2400)).build());

    var session = createSession(seedMediaFile().getId(), landscapeHdDeclaration());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
  }

  // Decoder limits bound decoded frames, so the container's cropping does not shrink the picture
  // that a capability entry's maximum bounds.
  @Test
  @DisplayName(
      "Should encode the video when its decoded picture exceeds the capability entry's maximum and"
          + " the container crops it to fit")
  void
      shouldEncodeTheVideoWhenItsDecodedPictureExceedsTheCapabilityEntrysMaximumAndTheContainerCropsItToFit() {
    var croppedTo1920x1080 = ContainerCropping.builder().top(0).bottom(8).left(0).right(0).build();
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .width(1920)
            .height(1088)
            .videoPlaybackFacts(
                Optional.of(
                    VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                        .streamIndex(0)
                        .frameRateRule(
                            VideoPlaybackFactsFixture.declaredRateRule(new Fraction(24, 1)))
                        .containerCropping(Optional.of(croppedTo1920x1080))
                        .videoProperties(
                            Optional.of(
                                VideoPlaybackFactsFixture.h264HighPropertiesBuilder().build()))
                        .build()))
            .build());

    var session = createSession(seedMediaFile().getId(), landscapeHdDeclaration());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
  }

  // ADR 0013's third amendment and ADR 0036: an HDR10 copy reaches a client that declares PQ, and
  // its job carries the probed static values for the worker to write into hvcC.
  @Test
  @DisplayName(
      "Should copy a PQ source with its static HDR values and announce PQ when the client declares"
          + " PQ and a connected worker lists the planned output")
  void
      shouldCopyAPqSourceWithItsStaticHdrValuesAndAnnouncePqWhenTheClientDeclaresPqAndAConnectedWorkerListsThePlannedOutput() {
    probeResults.setDefaultProbe(hdr10HevcProbe());
    transcodeExecutor.setVideoCopySupportByWorker(
        List.of(
            WorkerVideoCopySupport.builder()
                .plannedOutput(true)
                .bitstreamRewrites(Set.of())
                .build()));

    var session =
        accepted(createSessionDeclaring(pqDeclaration(), StreamingOptions.builder().build()));

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(request -> request.transcodeDecision().plannedVideoOutput())
        .isInstanceOfSatisfying(
            PlannedVideoOutput.StreamCopy.class,
            copy -> {
              assertThat(copy.dynamicRange().compatibleBase()).isEqualTo(CompatibleBase.PQ);
              assertThat(copy.masteringDisplay())
                  .contains(VideoPlaybackFactsFixture.MASTERING_DISPLAY);
              assertThat(copy.contentLightLevel())
                  .contains(VideoPlaybackFactsFixture.CONTENT_LIGHT_LEVEL);
            });
    assertThat(
            new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
                .generateMultivariantPlaylist(session, "t"))
        .contains(",VIDEO-RANGE=PQ");
  }

  @Test
  @DisplayName(
      "Should encode a PQ source when the client declares PQ and no connected worker lists the"
          + " planned output")
  void shouldEncodeAPqSourceWhenTheClientDeclaresPqAndNoConnectedWorkerListsThePlannedOutput() {
    probeResults.setDefaultProbe(hdr10HevcProbe());

    var session =
        accepted(createSessionDeclaring(pqDeclaration(), StreamingOptions.builder().build()));

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(
            new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
                .generateMultivariantPlaylist(session, "t"))
        .doesNotContain("VIDEO-RANGE");
  }

  // ADR 0036: the job of a copy for a client that declares PQ without HDR10+ lists the strip.
  @Test
  @DisplayName(
      "Should start a copy that strips HDR10+ when the client declares PQ without HDR10+ and a"
          + " connected worker strips it")
  void
      shouldStartACopyThatStripsHdr10PlusWhenTheClientDeclaresPqWithoutHdr10PlusAndAConnectedWorkerStripsIt() {
    probeResults.setDefaultProbe(hdr10HevcProbe(Presence.PRESENT));
    transcodeExecutor.setVideoCopySupportByWorker(
        List.of(
            WorkerVideoCopySupport.builder()
                .plannedOutput(true)
                .bitstreamRewrites(Set.of(BitstreamRewrite.STRIP_HDR10_PLUS))
                .build()));

    accepted(createSessionDeclaring(pqDeclaration(), StreamingOptions.builder().build()));

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(request -> request.transcodeDecision().plannedVideoOutput())
        .isInstanceOfSatisfying(
            PlannedVideoOutput.StreamCopy.class,
            copy -> {
              assertThat(copy.bitstreamRewrites())
                  .containsExactly(BitstreamRewrite.STRIP_HDR10_PLUS);
              assertThat(copy.dynamicRange().hdr10Plus()).isEqualTo(Presence.ABSENT);
            });
  }

  // ADR 0013: a client that declares profile 8.1 at the copy's level gets the copy that keeps Dolby
  // Vision, its job carries the record that the playlist describes, and the playlist announces the
  // Dolby Vision beside the base's CODECS.
  @Test
  @DisplayName(
      "Should copy a profile 8.1 source with its Dolby Vision and announce it when the client"
          + " declares profile 8.1")
  void shouldCopyAProfile81SourceWithItsDolbyVisionAndAnnounceItWhenTheClientDeclaresProfile81() {
    probeResults.setDefaultProbe(profile81HevcProbe());
    transcodeExecutor.setVideoCopySupportByWorker(
        List.of(
            WorkerVideoCopySupport.builder()
                .plannedOutput(true)
                .bitstreamRewrites(Set.of(BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD))
                .build()));

    var session =
        accepted(
            createSessionDeclaring(profile81Declaration(), StreamingOptions.builder().build()));

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(request -> request.transcodeDecision().plannedVideoOutput())
        .isInstanceOfSatisfying(
            PlannedVideoOutput.StreamCopy.class,
            copy -> {
              assertThat(copy.bitstreamRewrites())
                  .containsExactly(BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD);
              assertThat(copy.dolbyVisionOutput())
                  .contains(new DolbyVisionOutput(DolbyVisionProfile.PROFILE_8_1, 6));
            });
    assertThat(
            new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
                .generateMultivariantPlaylist(session, "t"))
        .contains("CODECS=\"hvc1.2.4.L150.90,")
        .contains(",VIDEO-RANGE=PQ")
        .contains(",SUPPLEMENTAL-CODECS=\"dvh1.08.06/db1p\"");
  }

  // An 8-bit SDR H.264 High profile source at 3840×2160 and 60 fps that probe version 5 described.
  private static MediaProbe.MediaProbeBuilder probeVersion5UhdAt60() {
    return defaultProbeBuilder()
        .width(3840)
        .height(2160)
        .framerate(OptionalDouble.of(60))
        .videoPlaybackFacts(
            Optional.of(
                VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                    .streamIndex(0)
                    .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(new Fraction(60, 1)))
                    .videoProperties(
                        Optional.of(
                            VideoPlaybackFactsFixture.h264HighPropertiesBuilder()
                                .codecLevel(OptionalInt.of(52))
                                .build()))
                    .build()));
  }

  // A player that plays H.264 at 3840×2160 up to 30 fps and at 1920×1080 up to 60 fps.
  private static ClientCapabilityDeclaration uhdAt30AndHdAt60Declaration() {
    return defaultDeclarationBuilder()
        .video(
            List.of(
                h264EntryBuilder().maxWidth(3840).maxHeight(2160).maxFrameRate(30).build(),
                h264EntryBuilder().maxWidth(1920).maxHeight(1080).maxFrameRate(60).build()))
        .build();
  }

  // ADR 0052: Original encodes a source that no capability entry copies, on Auto's ladder, and the
  // playback session plays it in Auto.
  @Test
  @DisplayName(
      "Should start Original with an encode on Auto's ladder when the source cannot be copied")
  void shouldStartOriginalWithAnEncodeOnAutosLadderWhenTheSourceCannotBeCopied() {
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());

    var snapshot =
        accepted(
            logicalPlayback()
                .start(
                    logicalStart()
                        .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
                        .build()));

    assertThatOriginalStartedWithAnEncodeInAuto(snapshot);
    assertThat(snapshot.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> assertThat(ready.session().getVariants()).hasSizeGreaterThan(1));
  }

  private void assertThatOriginalStartedWithAnEncodeInAuto(PlaybackSessionSnapshot snapshot) {
    assertThat(snapshot.requestedChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(snapshot.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(snapshot.formatChange()).contains(PlaybackFormatChange.STARTED_WITH_ENCODE);
    assertThat(snapshot.formatAttemptCount()).isEqualTo(1);
    assertThat(snapshot.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> {
              assertThat(ready.session().getTranscodeDecision().transcodeMode().copiesVideo())
                  .isFalse();
              assertThat(service.getAllSessions()).containsExactly(ready.session());
            });
  }

  // A 29.97 fps H.264 outcome that meets the copy rule apart from its field order.
  private static ProbeOutcome.Success outcomeWithFieldOrder(FieldOrder fieldOrder) {
    return outcomeWithFrameRateRule(
        VideoPlaybackFactsFixture.interlacedRateRule(new Fraction(30_000, 1_001), fieldOrder));
  }

  private static ProbeOutcome.Success outcomeWithFrameRateRule(FrameRateRule rule) {
    return ProbeFixture.completeProbeBuilder(
            defaultProbeBuilder().framerate(OptionalDouble.of(29.97)).build())
        .chosenVideoStream(Optional.of(new ChosenVideoStream(0, rule)))
        .build();
  }

  private CreateStreamSessionCommand interlacedSourceCommand(VideoQuality quality) {
    return createStreamSessionCommand(
        seedMediaFile().getId(),
        UUID.randomUUID(),
        StreamingOptions.builder().quality(quality).build());
  }

  @Test
  @DisplayName("Should transcode video when video codec is incompatible")
  void shouldTranscodeVideoWhenVideoCodecIsIncompatible() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofMinutes(90))
            .videoCodec("hevc")
            .bitrate(8_000_000L)
            .build());

    var file = seedMediaFile();
    var options = StreamingOptions.builder().build();

    var session = createSession(file.getId(), UUID.randomUUID(), options);

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("h264");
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

  private Outcome<StreamSession, CreateStreamSessionRejection> createSessionDeclaring(
      ClientCapabilityDeclaration declaration, StreamingOptions options) {
    return rig.createSessionDeclaring(declaration, options);
  }

  private CreateStreamSessionCommand createCommandDeclaring(
      ClientCapabilityDeclaration declaration) {
    return rig.createCommandDeclaring(declaration);
  }

  private PlaybackSessionService logicalPlayback() {
    return rig.logicalPlayback();
  }

  private StartPlaybackSessionCommand.StartPlaybackSessionCommandBuilder logicalStart() {
    return rig.logicalStart();
  }

  private PlaybackFormatAttempt startPlayback(
      VideoQuality quality, ClientCapabilityDeclaration declaration) {
    return rig.startPlayback(quality, declaration);
  }
}
