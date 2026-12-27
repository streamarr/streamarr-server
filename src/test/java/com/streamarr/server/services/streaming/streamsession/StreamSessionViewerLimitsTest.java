package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.domain.streaming.ProbedCodecFamily.AV1;
import static com.streamarr.server.domain.streaming.ProbedCodecFamily.H264;
import static com.streamarr.server.domain.streaming.ProbedCodecFamily.HEVC;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.declarationBuilderFor;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.hevcMain10OnlyDeclarationBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.landscapeHdDeclaration;
import static com.streamarr.server.fixtures.ProbeFixture.probeVersion5At24;
import static com.streamarr.server.fixtures.ProbeFixture.wideUhdHevcProbe;
import static com.streamarr.server.fixtures.StreamSessionFixture.autoOptions;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommand;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.PictureSize;
import com.streamarr.server.domain.streaming.ProbedCodecFamily;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionCommand;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Stream Session Viewer Limits Tests")
class StreamSessionViewerLimitsTest {

  private static final ExecutionTargetId AV1_WORKER = new ExecutionTargetId("av1-worker");
  private static final StreamingOptions OVER_THE_MAXIMUM_BITRATE =
      StreamingOptions.builder().quality(VideoQuality.AUTO).maxBitrate(14_333_000).build();

  private final StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private final StreamSessionService service = rig.service();

  // ADR 0050: outside Original, the server copies the video only when the source fits every one
  // of the viewer's limits.
  @Test
  @DisplayName(
      "Should encode the fixed quality's picture box when a copyable source is larger than the box")
  void shouldEncodeTheFixedQualitysPictureBoxWhenACopyableSourceIsLargerThanTheBox() {
    var options = StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build();

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.width()).isEqualTo(1280);
          assertThat(request.height()).isEqualTo(720);
        });
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("copyableSourcesOverOneViewerLimit")
  @DisplayName(
      "Should encode the video in Auto when a copyable source exceeds one of the viewer's limits")
  void shouldEncodeTheVideoInAutoWhenACopyableSourceExceedsOneOfTheViewersLimits(
      SourceAndLimits sourceAndLimits) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().bitrate(sourceAndLimits.sourceBitrate()).build());

    var session =
        createSession(seedMediaFile().getId(), UUID.randomUUID(), sourceAndLimits.options());

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactlyInAnyOrder("720p", "480p", "360p");
  }

  // The 1920×1080 H.264 source fits the default declaration, so only a viewer's limit refuses the
  // copy. Each limit also leaves out the 1080p tier. A source whose bitrate is unknown passes the
  // maximum bitrate, but its picture must still fit the maximum width (ADR 0050).
  private static Stream<SourceAndLimits> copyableSourcesOverOneViewerLimit() {
    return Stream.of(
        SourceAndLimits.builder()
            .options(autoOptions().maxWidth(1919).build())
            .sourceBitrate(5_000_000L)
            .build(),
        SourceAndLimits.builder()
            .options(autoOptions().maxHeight(1079).build())
            .sourceBitrate(5_000_000L)
            .build(),
        SourceAndLimits.builder()
            .options(autoOptions().maxBitrate(4_000_000).build())
            .sourceBitrate(40_000_000L)
            .build(),
        SourceAndLimits.builder()
            .options(autoOptions().maxWidth(1919).maxBitrate(4_000_000).build())
            .sourceBitrate(0L)
            .build());
  }

  @Builder
  private record SourceAndLimits(StreamingOptions options, long sourceBitrate) {}

  @ParameterizedTest(name = "{0}")
  @MethodSource("sourcesWithinEveryViewerLimit")
  @DisplayName("Should copy the video when the source fits every one of the viewer's limits")
  void shouldCopyTheVideoWhenTheSourceFitsEveryOneOfTheViewersLimits(
      SourceAndLimits sourceAndLimits) {
    assertCopiesTheVideo(sourceAndLimits);
  }

  private static Stream<SourceAndLimits> sourcesWithinEveryViewerLimit() {
    return Stream.of(
        SourceAndLimits.builder()
            .options(autoOptions().maxWidth(1920).maxHeight(1080).maxBitrate(5_000_000).build())
            .sourceBitrate(5_000_000L)
            .build(),
        SourceAndLimits.builder()
            .options(StreamingOptions.builder().quality(VideoQuality.FULL_HD_1080P).build())
            .sourceBitrate(5_000_000L)
            .build());
  }

  // A probe that names no container bitrate reports 0 (ADR 0050).
  @Test
  @DisplayName(
      "Should copy the video when the viewer sets a maximum bitrate and the source's bitrate is"
          + " unknown")
  void shouldCopyTheVideoWhenTheViewerSetsAMaximumBitrateAndTheSourcesBitrateIsUnknown() {
    assertCopiesTheVideo(
        SourceAndLimits.builder()
            .options(autoOptions().maxBitrate(4_000_000).build())
            .sourceBitrate(0L)
            .build());
  }

  private void assertCopiesTheVideo(SourceAndLimits sourceAndLimits) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder().bitrate(sourceAndLimits.sourceBitrate()).build());

    var session =
        createSession(seedMediaFile().getId(), UUID.randomUUID(), sourceAndLimits.options());

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = VideoQuality.class,
      names = {"FULL_HD_1080P", "UHD_4K"})
  @DisplayName(
      "Should copy a portrait source when it fits the fixed quality's box turned to its"
          + " orientation")
  void shouldCopyAPortraitSourceWhenItFitsTheFixedQualitysBoxTurnedToItsOrientation(
      VideoQuality quality) {
    assertThat(portraitSessionCopiesVideo(StreamingOptions.builder().quality(quality).build()))
        .isTrue();
  }

  @Test
  @DisplayName(
      "Should encode a portrait source when it is larger than the fixed quality's box in either"
          + " orientation")
  void shouldEncodeAPortraitSourceWhenItIsLargerThanTheFixedQualitysBoxInEitherOrientation() {
    var options = StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build();

    assertThat(portraitSessionCopiesVideo(options)).isFalse();
  }

  // ADR 0050: a client's maximum width and height describe a window or a screen, which has an
  // orientation, so they are not turned with the picture.
  @Test
  @DisplayName(
      "Should copy a portrait source when it fits the viewer's maximum width and height as the"
          + " client gives them")
  void shouldCopyAPortraitSourceWhenItFitsTheViewersMaximumWidthAndHeightAsTheClientGivesThem() {
    var options = autoOptions().maxWidth(1080).maxHeight(1920).build();

    assertThat(portraitSessionCopiesVideo(options)).isTrue();
  }

  @Test
  @DisplayName(
      "Should encode a portrait source when it fits the viewer's maximum width and height only"
          + " turned on their side")
  void shouldEncodeAPortraitSourceWhenItFitsTheViewersMaximumWidthAndHeightOnlyTurnedOnTheirSide() {
    var options = autoOptions().maxWidth(1920).maxHeight(1080).build();

    assertThat(portraitSessionCopiesVideo(options)).isFalse();
  }

  // Whether a session copies a 1080×1920 H.264 source for a player whose entry plays it.
  private boolean portraitSessionCopiesVideo(StreamingOptions options) {
    probeResults.setDefaultProbe(probeVersion5At24(new PictureSize(1080, 1920)).build());

    var session =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                    .options(options)
                    .capabilityDeclaration(landscapeHdDeclaration())
                    .build()));

    return session.getTranscodeDecision().transcodeMode().copiesVideo();
  }

  @Test
  @DisplayName(
      "Should copy the video in Original when the source exceeds every one of the viewer's limits")
  void shouldCopyTheVideoInOriginalWhenTheSourceExceedsEveryOneOfTheViewersLimits() {
    probeResults.setDefaultProbe(defaultProbeBuilder().bitrate(40_000_000L).build());
    var options =
        StreamingOptions.builder()
            .quality(VideoQuality.ORIGINAL)
            .maxWidth(640)
            .maxHeight(360)
            .maxBitrate(4_000_000)
            .build();

    var attempt = accepted(logicalPlayback().start(logicalStart().options(options).build()));

    assertThat(attempt.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getTranscodeDecision().transcodeMode().copiesVideo())
                    .isTrue());
  }

  @ParameterizedTest
  @MethodSource("viewerLimitsThatRefuseTheDefaultSourcesCopy")
  @DisplayName(
      "Should copy a source that has no usable frame rate when the viewer's limits refuse its copy")
  void shouldCopyASourceThatHasNoUsableFrameRateWhenTheViewersLimitsRefuseItsCopy(
      StreamingOptions options) {
    probeResults.setDefaultProbe(defaultProbeBuilder().framerate(OptionalDouble.empty()).build());

    var outcome =
        service.createSession(
            createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), options));

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(accepted(outcome).getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
  }

  // The fixed quality's box, the maximum height and the maximum bitrate each refuse the copy of
  // the 1920×1080 source at 5 Mb/s.
  private static Stream<StreamingOptions> viewerLimitsThatRefuseTheDefaultSourcesCopy() {
    return Stream.of(
        StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build(),
        autoOptions().maxHeight(720).build(),
        autoOptions().maxBitrate(1_000_000).build());
  }

  @Test
  @DisplayName(
      "Should report transient capacity when the viewer's limits refuse a copy and every video"
          + " encoder is busy")
  void shouldReportTransientCapacityWhenTheViewersLimitsRefuseACopyAndEveryVideoEncoderIsBusy() {
    transcodeExecutor.setEncodeSlots(Map.of("h264", 0));
    var options = StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build();
    var command = createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), options);

    assertThat(service.createSession(command))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_encoder_with_free_slot")).isOne();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  // The 49 Mb/s copy exceeds the maximum bitrate beside every audio step, and its 3840x1920
  // picture exceeds the 720p tier and each maximum. The declaration takes the HEVC copy but lists
  // only HEVC Main 10, which no encode forces, so the server has nothing to encode to.
  @ParameterizedTest(name = "{0}")
  @MethodSource("viewerLimitsThatTheWideUhdCopyExceeds")
  @DisplayName(
      "Should copy the video over the viewer's limits when the capability declaration accepts no"
          + " encode of the source")
  void shouldCopyTheVideoOverTheViewersLimitsWhenTheCapabilityDeclarationAcceptsNoEncodeOfTheSource(
      StreamingOptions options) {
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());

    var session =
        accepted(createSessionDeclaring(hevcMain10OnlyDeclarationBuilder().build(), options));

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getTranscodeDecision().audioDecision())
        .extracting(AudioDecision::mode, AudioDecision::codec, AudioDecision::bitrate)
        .containsExactly(AudioMode.COPY, "aac", 128_000L);
    assertThat(session.getVariants()).isEmpty();
  }

  private static Stream<StreamingOptions> viewerLimitsThatTheWideUhdCopyExceeds() {
    return Stream.of(
        OVER_THE_MAXIMUM_BITRATE,
        StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build(),
        StreamingOptions.builder().quality(VideoQuality.AUTO).maxWidth(1920).build(),
        StreamingOptions.builder().quality(VideoQuality.AUTO).maxHeight(1080).build());
  }

  @ParameterizedTest
  @CsvSource({"H264, h264", "AV1, av1"})
  @DisplayName(
      "Should encode the video when the source exceeds the viewer's limits and the capability"
          + " declaration accepts an encode of it beside the copy")
  void shouldEncodeTheVideoWhenTheSourceExceedsTheViewersLimitsAndTheDeclarationAcceptsAnEncode(
      ProbedCodecFamily encodedFamily, String expectedFamily) {
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());

    var session =
        accepted(
            createSessionDeclaring(
                declarationBuilderFor(HEVC, encodedFamily).build(), OVER_THE_MAXIMUM_BITRATE));

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo(expectedFamily);
  }

  // Without a connected worker no verified encoder is registered either.
  @Test
  @DisplayName(
      "Should report transient capacity instead of copying over the viewer's limits when no worker"
          + " is connected")
  void shouldReportTransientCapacityInsteadOfCopyingOverTheViewersLimitsWhenNoWorkerIsConnected() {
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());
    transcodeExecutor.setHealthy(false);
    transcodeExecutor.setEncodeSlots(Map.of());

    assertThat(
            createSessionDeclaring(
                declarationBuilderFor(HEVC, H264).build(), OVER_THE_MAXIMUM_BITRATE))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_connected_worker")).isOne();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  // A worker with an H.264 encoder is connected again right after the server reads the verified
  // encoders, either after none was connected or after a momentary disconnect. The read describes
  // a moment without a connected worker, so it never admits a copy over the viewer's limits.
  @ParameterizedTest(name = "a worker was connected before the read: {0}")
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should report transient capacity instead of copying over the viewer's limits when a worker"
          + " connects right after the server reads the verified encoders")
  void
      shouldReportTransientCapacityInsteadOfCopyingOverTheViewersLimitsWhenAWorkerConnectsRightAfterTheVerifiedEncodersAreRead(
          boolean connectedBeforeTheRead) {
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("h264"));
    transcodeExecutor.setHealthy(connectedBeforeTheRead);
    transcodeExecutor.changeWorkersAroundNextVerifiedFamiliesRead(
        () -> transcodeExecutor.setHealthy(false), () -> transcodeExecutor.setHealthy(true));

    assertThat(
            createSessionDeclaring(
                declarationBuilderFor(HEVC, H264).build(), OVER_THE_MAXIMUM_BITRATE))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_connected_worker")).isOne();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  // A worker with an AV1 encoder connects after the server reads the verified encoders but before
  // it reads the encoders with a free slot. An encoder with a free slot is verified, so the
  // server encodes in AV1 instead of copying over the viewer's limits.
  @Test
  @DisplayName(
      "Should encode the video instead of copying over the viewer's limits when a worker with an"
          + " accepted encoder connects right after the server reads the verified encoders")
  void
      shouldEncodeTheVideoInsteadOfCopyingOverTheViewersLimitsWhenAWorkerWithAnAcceptedEncoderConnectsRightAfterTheVerifiedEncodersAreRead() {
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("h264"));
    transcodeExecutor.changeWorkersAroundNextVerifiedFamiliesRead(
        () -> {}, () -> transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("h264", "av1")));

    var session =
        accepted(
            createSessionDeclaring(
                declarationBuilderFor(HEVC, AV1).build(), OVER_THE_MAXIMUM_BITRATE));

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(session.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
  }

  // The only H.264-encoding worker leaves right after the verified encoders are read, beside one
  // without; that read refused the copy, so the session fails for capacity with a retryable answer,
  // not a refusal blaming the viewer's device.
  @Test
  @DisplayName(
      "Should report transient capacity instead of refusing the video format when the worker with"
          + " the accepted encoder leaves right after the server reads the verified encoders")
  void
      shouldReportTransientCapacityInsteadOfRefusingTheVideoFormatWhenTheWorkerWithTheAcceptedEncoderLeavesRightAfterTheVerifiedEncodersAreRead() {
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("h264"));
    transcodeExecutor.changeWorkersAroundNextVerifiedFamiliesRead(
        () -> {}, () -> transcodeExecutor.setEncodeSlots(Map.of()));

    assertThat(
            createSessionDeclaring(
                declarationBuilderFor(HEVC, H264).build(), OVER_THE_MAXIMUM_BITRATE))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_encoder_with_free_slot")).isOne();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  // A busy worker's verified encoder counts, so the session waits for its slot instead of copying.
  // A free slot on an encoder for a codec that the declaration does not accept changes nothing.
  @ParameterizedTest(name = "{0}")
  @MethodSource("busyEncodersForACodecThatTheDeclarationAccepts")
  @DisplayName(
      "Should report transient capacity instead of copying over the viewer's limits when the"
          + " encoder that the declaration accepts is busy")
  void shouldReportTransientCapacityInsteadOfCopyingOverTheViewersLimitsWhenTheEncoderIsBusy(
      BusyEncoder busy) {
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());
    transcodeExecutor.setEncodeSlots(busy.encodeSlots());

    assertThat(
            createSessionDeclaring(
                declarationBuilderFor(HEVC, busy.acceptedEncode()).build(),
                OVER_THE_MAXIMUM_BITRATE))
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_encoder_with_free_slot")).isOne();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  private static Stream<BusyEncoder> busyEncodersForACodecThatTheDeclarationAccepts() {
    return Stream.of(
        BusyEncoder.builder().acceptedEncode(H264).encodeSlots(Map.of("h264", 0)).build(),
        BusyEncoder.builder().acceptedEncode(AV1).encodeSlots(Map.of("h264", 1, "av1", 0)).build());
  }

  @Builder
  private record BusyEncoder(ProbedCodecFamily acceptedEncode, Map<String, Integer> encodeSlots) {}

  // Every worker image ships an H.264 and an AV1 encoder, so a connected worker without a verified
  // encoder for the codec that the declaration accepts is faulty, and no free slot would let the
  // server encode.
  @ParameterizedTest(name = "{0}")
  @MethodSource("connectedWorkersWithoutAnEncoderForTheAcceptedCodec")
  @DisplayName(
      "Should copy the video over the viewer's limits when no connected worker has a verified"
          + " encoder for a codec that the declaration accepts")
  void
      shouldCopyTheVideoOverTheViewersLimitsWhenNoConnectedWorkerHasAVerifiedEncoderForACodecThatTheDeclarationAccepts(
          UnverifiedEncode unverified) {
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());
    transcodeExecutor.setEncodableVideoCodecFamilies(unverified.verifiedFamilies());

    var session =
        accepted(
            createSessionDeclaring(
                declarationBuilderFor(HEVC, unverified.acceptedEncode()).build(),
                OVER_THE_MAXIMUM_BITRATE));

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getVariants()).isEmpty();
  }

  private static Stream<UnverifiedEncode> connectedWorkersWithoutAnEncoderForTheAcceptedCodec() {
    return Stream.of(
        UnverifiedEncode.builder().acceptedEncode(AV1).verifiedFamilies(Set.of("h264")).build(),
        UnverifiedEncode.builder().acceptedEncode(H264).verifiedFamilies(Set.of("av1")).build(),
        UnverifiedEncode.builder().acceptedEncode(H264).verifiedFamilies(Set.of()).build());
  }

  @Builder
  private record UnverifiedEncode(ProbedCodecFamily acceptedEncode, Set<String> verifiedFamilies) {}

  // An encode-only format attempt follows a copy that the client could not play, so it never falls
  // back to a copy, even over the viewer's limits with nothing to encode to.
  @ParameterizedTest(name = "{0}")
  @MethodSource("declarationsAndWorkersThatLeaveNothingToEncodeTo")
  @DisplayName(
      "Should refuse the video format instead of copying over the viewer's limits when the format"
          + " attempt requires an encode and the server has nothing to encode to")
  void
      shouldRefuseTheVideoFormatInsteadOfCopyingOverTheViewersLimitsWhenTheFormatAttemptRequiresAnEncodeAndTheServerHasNothingToEncodeTo(
          NothingToEncodeTo nothing) {
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());
    transcodeExecutor.setEncodableVideoCodecFamilies(nothing.verifiedFamilies());

    var outcome =
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .options(OVER_THE_MAXIMUM_BITRATE)
                .capabilityDeclaration(
                    declarationBuilderFor(nothing.declaredVideo().toArray(ProbedCodecFamily[]::new))
                        .build())
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                .build());

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.NoEligibleVideoFormat()));
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  private static Stream<NothingToEncodeTo> declarationsAndWorkersThatLeaveNothingToEncodeTo() {
    return Stream.of(
        NothingToEncodeTo.builder()
            .declaredVideo(List.of(HEVC))
            .verifiedFamilies(Set.of("h264", "av1"))
            .build(),
        NothingToEncodeTo.builder()
            .declaredVideo(List.of(HEVC, AV1))
            .verifiedFamilies(Set.of("h264"))
            .build());
  }

  @Builder
  private record NothingToEncodeTo(
      List<ProbedCodecFamily> declaredVideo, Set<String> verifiedFamilies) {}

  // A 1920x1 picture has no encoded size, so the H.264 entry accepts no encode that a worker runs.
  @Test
  @DisplayName(
      "Should copy the video over the viewer's limits when the worker encodes the source's picture"
          + " at no size")
  void shouldCopyTheVideoOverTheViewersLimitsWhenTheWorkerEncodesTheSourcesPictureAtNoSize() {
    probeResults.setDefaultProbe(wideUhdHevcProbe().width(1920).height(1).build());

    var session =
        accepted(
            createSessionDeclaring(
                declarationBuilderFor(HEVC, H264).build(), OVER_THE_MAXIMUM_BITRATE));

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
  }

  // A lack of capacity never turns into a copy over the viewer's limits, and a held codec family
  // that waits for a software encoder lacks capacity (ADR 0100).
  @Test
  @DisplayName(
      "Should refuse for lack of capacity rather than copy over the viewer's limits when the only"
          + " codec family that the client takes in an encode waits for a software encoder")
  void
      shouldRefuseForLackOfCapacityRatherThanCopyOverTheViewersLimitsWhenTheEncodeWaitsForASoftwareEncoder() {
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("av1"));
    transcodeExecutor.setExecutionTargets(List.of(AV1_WORKER));
    transcodeExecutor.setTargetEncoders(AV1_WORKER, List.of());
    probeResults.setDefaultProbe(wideUhdHevcProbe().build());

    var outcome =
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .capabilityDeclaration(declarationBuilderFor(HEVC, AV1).build())
                .options(OVER_THE_MAXIMUM_BITRATE)
                .excludedHardwareEncodeCodecFamilies(Set.of("av1"))
                .build());

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(capacityRefusals("no_software_encoder_after_hardware_failure")).isOne();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
  }

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return rig.createSession(mediaFileId, profileId, options);
  }

  private Outcome<StreamSession, CreateStreamSessionRejection> createSessionDeclaring(
      ClientCapabilityDeclaration declaration, StreamingOptions options) {
    return rig.createSessionDeclaring(declaration, options);
  }

  private PlaybackSessionService logicalPlayback() {
    return rig.logicalPlayback();
  }

  private StartPlaybackSessionCommand.StartPlaybackSessionCommandBuilder logicalStart() {
    return rig.logicalStart();
  }

  private double capacityRefusals(String cause) {
    return rig.capacityRefusals(cause);
  }
}
