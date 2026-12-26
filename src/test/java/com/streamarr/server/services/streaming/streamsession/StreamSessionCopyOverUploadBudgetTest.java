package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.domain.streaming.ProbedCodecFamily.H264;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.declarationBuilderFor;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.hevcEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.pqDeclaration;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.profile81Declaration;
import static com.streamarr.server.fixtures.ProbeFixture.hdr10HevcProbe;
import static com.streamarr.server.fixtures.ProbeFixture.probeWithAudioEnd;
import static com.streamarr.server.fixtures.ProbeFixture.profile81HevcProbe;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultOptions;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libsvtav1;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx264;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx265;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.exceptions.SessionNotFoundException;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.streamsession.HeldSwitches.HeldSwitch;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Stream Session Copy Over Upload Budget Tests")
class StreamSessionCopyOverUploadBudgetTest {

  private StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private FakeRuntimeStreamSessionRegistry runtimeRegistry = rig.runtimeRegistry();
  private StreamSessionService service = rig.service();
  private ServerUploadBudget uploadBudget = rig.uploadBudget();
  private final HeldSwitches heldSwitches = new HeldSwitches();

  @AfterEach
  void finishTheHeldSwitches() {
    heldSwitches.finish();
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "ORIGINAL"})
  @DisplayName("Should still copy the video when the upload budget leaves no room for the copy")
  void shouldStillCopyTheVideoWhenTheUploadBudgetLeavesNoRoomForTheCopy(VideoQuality quality) {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(1);

    var session =
        createSession(
            seedMediaFile().getId(),
            UUID.randomUUID(),
            StreamingOptions.builder().quality(quality).build());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesWithoutLowerVariants")
  @DisplayName(
      "Should copy the video alone when an Auto copy without lower variants fits what the upload"
          + " budget leaves")
  void shouldCopyTheVideoAloneWhenAnAutoCopyWithoutLowerVariantsFitsTheRemainingShare(
      LoneCopy lone) {
    // 80% of 20 Mb/s leaves 11 Mb/s beside the active copy's 5 Mb/s average, room for this copy's
    // 5 Mb/s average.
    playACopyUnderAnUploadBudgetOf(20);

    var session = createLoneCopySession(lone, VideoQuality.AUTO);

    assertThatItCopiesTheVideoAlone(session);
  }

  @Test
  @DisplayName(
      "Should copy the video alone when an Auto copy without lower variants equals what the upload"
          + " budget leaves")
  void shouldCopyTheVideoAloneWhenAnAutoCopyWithoutLowerVariantsEqualsTheRemainingShare() {
    // 80% of 10 Mb/s leaves 3 Mb/s beside the active copy's 5 Mb/s average, exactly this copy's.
    playACopyUnderAnUploadBudgetOf(10);
    var lone =
        new LoneCopy(
            "a 3 Mb/s HDR10 copy",
            hdr10HevcProbe().toBuilder().bitrate(3_000_000).build(),
            pqDeclaration());

    var session = createLoneCopySession(lone, VideoQuality.AUTO);

    assertThatItCopiesTheVideoAlone(session);
  }

  // ADR 0104: the budget never replaces the copy in Original, and a copy in a fixed quality plays
  // over the budget.
  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = VideoQuality.class,
      names = {"ORIGINAL", "FULL_HD_1080P"})
  @DisplayName(
      "Should copy the video over the upload budget when the viewer chose Original or a fixed"
          + " quality")
  void shouldCopyTheVideoOverTheUploadBudgetWhenTheViewerChoseOriginalOrAFixedQuality(
      VideoQuality chosen) {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();

    var session = createLoneCopySession(hdr10Copy(), chosen);

    assertThatItCopiesTheVideoAlone(session);
    assertThat(listedVariants(session)).containsExactly("stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should copy the video alone when the client of an Auto copy without lower variants reached"
          + " the server over the local network")
  void shouldCopyTheVideoAloneWhenAnAutoCopyWithoutLowerVariantsPlaysOnTheLocalNetwork() {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();

    var session =
        accepted(
            service.createSession(
                loneCopyCommand(hdr10Copy()).networkRoute(NetworkRoute.LOCAL_NETWORK).build()));

    assertThatItCopiesTheVideoAlone(session);
  }

  @Test
  @DisplayName(
      "Should copy the video beside its lower variants when the upload budget leaves no room for an"
          + " Auto copy that lists them")
  void shouldCopyTheVideoBesideItsLowerVariantsWhenTheBudgetLeavesNoRoomForTheCopy() {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("720p", "480p", "360p");
  }

  // An encode needs a known output frame rate (#446), so no encode can take this copy's place.
  @Test
  @DisplayName(
      "Should copy the video over the upload budget when the source of an Auto copy without lower"
          + " variants states no frame rate")
  void shouldCopyTheVideoOverTheUploadBudgetWhenTheSourceStatesNoFrameRate() {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();
    probeResults.setDefaultProbe(defaultProbeBuilder().framerate(OptionalDouble.empty()).build());

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThatItCopiesTheVideoAlone(session);
  }

  @Test
  @DisplayName(
      "Should copy the video and start no job attempt when an Auto copy without lower variants over"
          + " the upload budget starts at its media end")
  void shouldCopyTheVideoAndStartNothingWhenACopyOverTheBudgetStartsAtItsMediaEnd() {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();
    var lone = hdr10Copy();

    var session =
        accepted(
            service.createSession(
                loneCopyCommand(lone)
                    .startPosition(Optional.of(lone.source().mediaEnd()))
                    .build()));

    assertThatItCopiesTheVideoAlone(session);
    assertThat(startedVariantsOf(session)).isEmpty();
  }

  // The encode's playlist lists 360p alone, the only variant that fits, and creating the stream
  // session starts it.
  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesWithoutLowerVariants")
  @DisplayName(
      "Should play an encode of Auto's ladder when an Auto copy without lower variants exceeds what"
          + " the upload budget leaves")
  void shouldPlayAnEncodeWhenAnAutoCopyWithoutLowerVariantsExceedsTheRemainingShare(LoneCopy lone) {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();

    var session = createLoneCopySession(lone, VideoQuality.AUTO);

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("480p", "1080p", "720p", "360p");
    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
    assertThat(startedVariantsOf(session)).containsExactly("360p");
    assertThat(service.getAllSessions()).contains(session);
  }

  @Test
  @DisplayName(
      "Should start the encode at the viewer's position when it plays in place of an Auto copy over"
          + " the upload budget")
  void shouldStartTheEncodeAtTheViewersPositionWhenItPlaysInPlaceOfACopyOverTheBudget() {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();

    var session =
        accepted(
            service.createSession(
                loneCopyCommand(hdr10Copy())
                    .startPosition(Optional.of(Duration.ofSeconds(65)))
                    .build()));

    assertThat(transcodeExecutor.getStartedRequests())
        .filteredOn(started -> started.registration().equals(session.getRegistration()))
        .singleElement()
        .satisfies(started -> {
          assertThat(started.variantLabel()).isEqualTo("360p");
          assertThat(started.startSequenceNumber()).isEqualTo(10);
        });
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesWithoutLowerVariants")
  @DisplayName(
      "Should name the upload budget as the decision reason when an encode plays in place of an"
          + " Auto copy over it")
  void shouldNameTheUploadBudgetWhenAnEncodePlaysInPlaceOfACopyOverIt(LoneCopy lone) {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();

    var session = createLoneCopySession(lone, VideoQuality.AUTO);

    assertThat(session.getTranscodeDecision().reasons())
        .containsExactly(DecisionReason.BITRATE_ABOVE_UPLOAD_BUDGET);
  }

  // After a failed Dolby Vision copy, only the copy with Dolby Vision stripped may play. The worker
  // delivers that copy, and not the one that keeps Dolby Vision.
  @Test
  @DisplayName(
      "Should name the upload budget as the only decision reason when an encode plays in place of a"
          + " copy over it that strips Dolby Vision")
  void shouldNameOnlyTheUploadBudgetWhenAnEncodePlaysInPlaceOfACopyThatStripsDolbyVision() {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();
    var command =
        loneCopyCommand(dolbyVisionCopy())
            .videoFormatConstraint(VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE)
            .build();
    transcodeExecutor.setVideoCopySupportByWorker(
        List.of(
            WorkerVideoCopySupport.builder()
                .plannedOutput(true)
                .bitstreamRewrites(Set.of(BitstreamRewrite.STRIP_DOLBY_VISION))
                .build()));

    var session = accepted(service.createSession(command));

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(session.getTranscodeDecision().reasons())
        .containsExactly(DecisionReason.BITRATE_ABOVE_UPLOAD_BUDGET);
  }

  // The encode keeps the copy's PQ. The Dolby Vision copy stays alone beside an H.265 encoder that
  // writes PQ, and the HDR10 H.265 copy beside an AV1 one, whose codec family is not the copy's.
  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesBesideAnHdrEncoder")
  @DisplayName(
      "Should keep the copy's HDR when an encode plays in place of an Auto copy over the upload"
          + " budget and a worker writes an HDR encode that the client plays")
  void shouldKeepTheCopysHdrWhenAWorkerWritesAnHdrEncodeThatTheClientPlays(
      CopyBesideAnHdrEncoder beside) {
    transcodeExecutor.setTargetEncoders(ExecutionTargetId.LOCAL, beside.encoders());
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();

    var session = createLoneCopySession(beside.copy(), VideoQuality.AUTO);

    assertThatItEncodesInPq(session, beside.hdrCodecFamily());
    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  // An SDR encode's 360p averages as much, so giving HDR up would not bring the stream within the
  // share.
  @Test
  @DisplayName(
      "Should keep the copy's HDR at the lowest variant when an encode plays in place of an Auto"
          + " copy over the upload budget and none of its variants fits")
  void shouldKeepTheCopysHdrAtTheLowestVariantWhenNoVariantOfTheEncodeFitsTheShare() {
    // 80% of 7 Mb/s leaves 0.6 Mb/s beside the active copy, less than 360p (0.925 Mb/s average).
    var beside = dolbyVisionCopyBesideAnH265PqEncoder();
    transcodeExecutor.setTargetEncoders(ExecutionTargetId.LOCAL, beside.encoders());
    playACopyUnderAnUploadBudgetOf(7);

    var session = createLoneCopySession(beside.copy(), VideoQuality.AUTO);

    assertThatItEncodesInPq(session, "hevc");
    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should encode 8-bit SDR when an encode plays in place of an HDR10 Auto copy over the upload"
          + " budget and no worker writes PQ")
  void shouldEncodeEightBitSdrWhenAnEncodePlaysInPlaceOfAnHdr10CopyAndNoWorkerWritesPq() {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();

    var session = createLoneCopySession(hdr10Copy(), VideoQuality.AUTO);

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(session.getTranscodeDecision().videoEncodeFormat())
        .isEqualTo(EncodeFormat.SDR_8_BIT);
  }

  // ADR 0104: when no encode can start, the copy plays over the budget. Stopping the left variant
  // would free a job slot for the encode.
  @Test
  @DisplayName(
      "Should copy the video over the upload budget and keep another stream session's left variant"
          + " when no job slot is free for an encode")
  void shouldCopyOverTheBudgetAndKeepALeftVariantWhenNoJobSlotIsFreeForAnEncode() {
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of("h264"));
    transcodeExecutor.setTargetEncoders(ExecutionTargetId.LOCAL, List.of(libx264()));
    var switching = switchTo1080pUnderAnUploadBudgetThatLeavesNoRoomForACopy();
    transcodeExecutor.limitJobSlots(ExecutionTargetId.LOCAL, 2);

    var session = createLoneCopySession(hdr10Copy(), VideoQuality.AUTO);

    assertThatItPlaysTheCopyAlone(session);
    assertThat(switching.runningVariants()).containsExactly("480p", "1080p");
  }

  @Test
  @DisplayName(
      "Should copy the video over the upload budget and keep another stream session's left variant"
          + " when another start takes the last job slot after the server chose the encode")
  void shouldCopyOverTheBudgetAndKeepALeftVariantWhenAnotherStartTakesTheEncodesJobSlot() {
    var switching = switchTo1080pUnderAnUploadBudgetThatLeavesNoRoomForACopy();
    transcodeExecutor.limitJobSlots(3);
    transcodeExecutor.runAfterNextDecisionEncoderRead(() -> transcodeExecutor.limitJobSlots(2));

    var session = createLoneCopySession(hdr10Copy(), VideoQuality.AUTO);

    assertThat(transcodeExecutor.jobSlotRefusals()).isOne();
    assertThatItPlaysTheCopyAlone(session);
    assertThat(switching.runningVariants()).containsExactly("480p", "1080p");
    assertThat(capacityRefusals("no_free_worker_slot")).isZero();
  }

  @Test
  @DisplayName(
      "Should copy the video over the upload budget when the last worker that encodes stops offering"
          + " its encoder after the server chose the encode")
  void shouldCopyOverTheBudgetWhenTheLastEncoderLeavesAfterTheServerChoseTheEncode() {
    transcodeExecutor.setTargetEncoders(ExecutionTargetId.LOCAL, List.of(libx264()));
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();
    transcodeExecutor.runAfterNextDecisionEncoderRead(
        () -> transcodeExecutor.setTargetEncoders(ExecutionTargetId.LOCAL, List.of()));

    var session = createLoneCopySession(hdr10Copy(), VideoQuality.AUTO);

    assertThatItPlaysTheCopyAlone(session);
  }

  // The audio ends at 10 seconds. The copy's segment that holds its last sample ends at 13 seconds,
  // and the encode's at 12.
  @Test
  @DisplayName(
      "Should copy the video over the upload budget when an encode would end before the viewer's"
          + " position")
  void shouldCopyOverTheBudgetWhenAnEncodeWouldEndBeforeTheViewersPosition() {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();
    var audioEndsFirst = probeWithAudioEnd(Optional.of(Duration.ofSeconds(10))).build();
    var source =
        hdr10HevcProbe().toBuilder()
            .duration(audioEndsFirst.duration())
            .keyframes(audioEndsFirst.keyframes())
            .streams(
                List.of(
                    ProbeFixture.videoStreamBuilder(hdr10HevcProbe())
                        .endTime(Optional.of(audioEndsFirst.duration()))
                        .build(),
                    audioEndsFirst.audioStreams().getFirst()))
            .build();

    var session =
        accepted(
            service.createSession(
                loneCopyCommand(new LoneCopy("an HDR10 copy", source, pqDeclaration()))
                    .startPosition(Optional.of(Duration.ofMillis(12_500)))
                    .build()));

    assertThat(session.getMediaEnd()).isEqualTo(Duration.ofSeconds(13));
    assertThatItPlaysTheCopyAlone(session);
  }

  @Test
  @DisplayName(
      "Should start nothing when the stream session ends after the server chose the encode that plays"
          + " in place of its copy")
  void shouldStartNothingWhenTheStreamSessionEndsAfterTheServerChoseTheEncode() {
    playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother();
    var command = loneCopyCommand(hdr10Copy()).build();
    var registration = command.registration();
    transcodeExecutor.runAfterNextDecisionEncoderRead(() -> service.endStreamSession(registration));

    assertThatThrownBy(() -> service.createSession(command))
        .isInstanceOf(SessionNotFoundException.class);

    assertThat(runtimeRegistry.find(registration)).isEmpty();
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::registration)
        .doesNotContain(registration);
  }

  // Each start counts the other's copy, as two overlapping starts of an encode do. Without that,
  // both would play their 5 Mb/s copy to the end under a 6.4 Mb/s share.
  @Test
  @DisplayName(
      "Should play an encode for both viewers when a second Auto copy without lower variants starts"
          + " before the first start reads the upload budget")
  void shouldPlayAnEncodeForBothViewersWhenTheirCopiesStartAtTheSameTime() {
    var second = new AtomicReference<Outcome<StreamSession, CreateStreamSessionRejection>>();
    var secondCommand = loneCopyCommand(hdr10Copy()).build();
    runtimeRegistry =
        registryThatRunsAfterTheNextRegistration(
            () -> second.set(createSessionOnAnotherThread(secondCommand)));
    service = serviceWith(transcodeExecutor, runtimeRegistry);
    setInternetUploadMegabitsPerSecond(8);

    var first = createLoneCopySession(hdr10Copy(), VideoQuality.AUTO);

    assertThat(List.of(first, accepted(second.get())))
        .extracting(session -> session.getTranscodeDecision().transcodeMode().copiesVideo())
        .containsExactly(false, false);
  }

  private void assertThatItEncodesInPq(StreamSession session, String codecFamily) {
    var decision = session.getTranscodeDecision();
    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.videoCodecFamily()).isEqualTo(codecFamily);
    assertThat(decision.videoEncodeFormat()).isEqualTo(EncodeFormat.hdr(VideoRange.PQ));
  }

  private void assertThatItPlaysTheCopyAlone(StreamSession session) {
    assertThatItCopiesTheVideoAlone(session);
    assertThat(listedVariants(session)).containsExactly("stream.m3u8");
    assertThat(startedVariantsOf(session)).containsExactly(StreamSession.defaultVariant());
    assertThat(service.getAllSessions()).contains(session);
  }

  // The other viewer's 1080p counts at 5.125 Mb/s, and its left 480p runs beside it.
  private HeldSwitch switchTo1080pUnderAnUploadBudgetThatLeavesNoRoomForACopy() {
    var switching = switchTo1080p(createEncodeSession());
    setInternetUploadMegabitsPerSecond(8);
    return switching;
  }

  private void assertThatItCopiesTheVideoAlone(StreamSession session) {
    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(session.getVariants()).isEmpty();
  }

  private List<String> startedVariantsOf(StreamSession session) {
    return transcodeExecutor.getStartedRequests().stream()
        .filter(started -> started.registration().equals(session.getRegistration()))
        .map(TranscodeRequest::variantLabel)
        .toList();
  }

  // 80% of 8 Mb/s leaves 1.4 Mb/s beside the active copy's 5 Mb/s average: too little for another
  // 5 Mb/s copy, and enough for an encode's 360p (0.925 Mb/s average).
  private void playACopyUnderAnUploadBudgetThatLeavesNoRoomForAnother() {
    playACopyUnderAnUploadBudgetOf(8);
  }

  private void playACopyUnderAnUploadBudgetOf(int megabitsPerSecond) {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(megabitsPerSecond);
  }

  // Copies of a 5 Mb/s HDR10 source that Auto lists without lower variants: no encoder here writes
  // H.265 in PQ, and no encode writes Dolby Vision (ADR 0013).
  private static Stream<LoneCopy> copiesWithoutLowerVariants() {
    return Stream.of(hdr10Copy(), dolbyVisionCopy());
  }

  private static Stream<CopyBesideAnHdrEncoder> copiesBesideAnHdrEncoder() {
    return Stream.of(
        dolbyVisionCopyBesideAnH265PqEncoder(),
        new CopyBesideAnHdrEncoder(
            new LoneCopy(
                "an HDR10 H.265 copy beside an AV1 encoder that writes PQ",
                hdr10HevcProbe(),
                pqDeclarationWithAv1()),
            List.of(libx264(), writingPq(libsvtav1())),
            "av1"));
  }

  private static CopyBesideAnHdrEncoder dolbyVisionCopyBesideAnH265PqEncoder() {
    return new CopyBesideAnHdrEncoder(
        dolbyVisionCopy(), List.of(libx264(), writingPq(libx265())), "hevc");
  }

  private record CopyBesideAnHdrEncoder(
      LoneCopy copy, List<WorkerVerifiedEncoder> encoders, String hdrCodecFamily) {

    @Override
    public String toString() {
      return copy.toString();
    }
  }

  private static ClientCapabilityDeclaration pqDeclarationWithAv1() {
    var sdrAndPq = List.of(CompatibleBase.SDR, CompatibleBase.PQ);
    return declarationBuilderFor(H264)
        .video(
            List.of(
                h264EntryBuilder().build(),
                hevcEntryBuilder().compatibleBases(sdrAndPq).build(),
                av1EntryBuilder().compatibleBases(sdrAndPq).build()))
        .build();
  }

  private static WorkerVerifiedEncoder writingPq(WorkerVerifiedEncoder encoder) {
    return encoder.withWorkerFeatures(Set.of(VideoEncodeFeature.TEN_BIT, VideoEncodeFeature.PQ));
  }

  private static FakeRuntimeStreamSessionRegistry registryThatRunsAfterTheNextRegistration(
      Runnable action) {
    var afterNextRegistration = new AtomicReference<>(action);
    return new FakeRuntimeStreamSessionRegistry() {
      @Override
      public boolean register(StreamSession session) {
        var registered = super.register(session);
        Optional.ofNullable(afterNextRegistration.getAndSet(null)).ifPresent(Runnable::run);
        return registered;
      }
    };
  }

  private static LoneCopy hdr10Copy() {
    return new LoneCopy("an HDR10 copy", hdr10HevcProbe(), pqDeclaration());
  }

  private static LoneCopy dolbyVisionCopy() {
    return new LoneCopy("a Dolby Vision copy", profile81HevcProbe(), profile81Declaration());
  }

  private record LoneCopy(String name, MediaProbe source, ClientCapabilityDeclaration declaration) {

    @Override
    public String toString() {
      return name;
    }
  }

  private StreamSession createLoneCopySession(LoneCopy lone, VideoQuality quality) {
    return accepted(
        service.createSession(
            loneCopyCommand(lone)
                .options(StreamingOptions.builder().quality(quality).build())
                .build()));
  }

  private CreateStreamSessionCommand.CreateStreamSessionCommandBuilder loneCopyCommand(
      LoneCopy lone) {
    probeResults.setDefaultProbe(lone.source());
    transcodeExecutor.setVideoCopySupportByWorker(
        List.of(
            WorkerVideoCopySupport.builder()
                .plannedOutput(true)
                .bitstreamRewrites(Set.of(BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD))
                .build()));
    return createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
        .capabilityDeclaration(lone.declaration());
  }

  // From then on, the methods that call the rig use the second service.
  private StreamSessionService serviceWith(
      FakeTranscodeExecutor executor, FakeRuntimeStreamSessionRegistry registry) {
    rig = rig.toBuilder().transcodeExecutor(executor).runtimeRegistry(registry).build();
    uploadBudget = rig.uploadBudget();
    return rig.service();
  }

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return rig.createSession(mediaFileId, profileId, options);
  }

  private Outcome<StreamSession, CreateStreamSessionRejection> createSessionOnAnotherThread(
      CreateStreamSessionCommand command) {
    return rig.createSessionOnAnotherThread(command);
  }

  private StreamSession createEncodeSession() {
    return rig.createEncodeSession();
  }

  private HeldSwitch switchTo1080p(StreamSession session) {
    return heldSwitches.switchTo1080p(rig, session);
  }

  private void setInternetUploadMegabitsPerSecond(int megabitsPerSecond) {
    rig.setInternetUploadMegabitsPerSecond(megabitsPerSecond);
  }

  private List<String> listedVariants(StreamSession session) {
    return StreamSessionServiceRig.listedVariants(session, uploadBudget);
  }

  private double capacityRefusals(String cause) {
    return rig.capacityRefusals(cause);
  }
}
