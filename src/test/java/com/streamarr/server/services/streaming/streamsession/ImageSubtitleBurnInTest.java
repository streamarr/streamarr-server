package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SEVEN_ONE;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SURROUND;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.declaring;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.sessionWith;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.upTo;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.EVERY_BURN_IN_FORMAT;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.declaringALayerThatDraws;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.directPlayDeclarationBuilder;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.directPlayableFileWith;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.fileWith;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.libx264;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.nvenc;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.softwareEncoder;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.subtitleTrack;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.BurnedInSubtitle;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.ImageSubtitleFormat;
import com.streamarr.server.domain.streaming.PlannedVideoOutput;
import com.streamarr.server.domain.streaming.ProbedCodecFamily;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.SubtitleLayerFormat;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.VideoCodecProfile;
import com.streamarr.server.domain.streaming.VideoCodecTier;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoStreamProperties;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.WorkerVerifiedCodecFamilies;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import com.streamarr.server.services.streaming.decision.VideoFormatConstraint;
import com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SessionRequest;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

// ADR 0097: a selected image subtitle track is burned into the video unless the client's subtitle
// layer draws its format. The file's video is H.264 that the client could copy.
@Tag("UnitTest")
@DisplayName("Image Subtitle Burn-In Tests")
class ImageSubtitleBurnInTest {

  private static final ExecutionTargetId BUSY_WORKER = new ExecutionTargetId("busy");

  private final AudioSessionRig rig = new AudioSessionRig();

  @BeforeEach
  void setUp() {
    rig.transcodeExecutor()
        .setTargetEncoders(ExecutionTargetId.LOCAL, List.of(libx264(EVERY_BURN_IN_FORMAT)));
  }

  @ParameterizedTest(name = "{1}")
  @CsvSource({"hdmv_pgs_subtitle, PGS", "dvd_subtitle, VOBSUB", "dvb_subtitle, DVB"})
  @DisplayName(
      "Should plan an encode with the selected image track burned in when the client could play a"
          + " stream copy of the video")
  void shouldPlanAnEncodeWithTheSelectedImageTrackBurnedInWhenTheClientCouldPlayAStreamCopy(
      String codec, ImageSubtitleFormat format) {
    var session = rig.createSession(fileWith(subtitleTrack(codec)).subtitleTrackChoice(first()));

    var decision = session.getTranscodeDecision();
    assertThat(decision.plannedVideoOutput()).isInstanceOf(PlannedVideoOutput.Encode.class);
    assertThat(decision.burnedInSubtitle()).contains(new BurnedInSubtitle(2, format));
    assertThat(decision.reasons()).containsExactly(DecisionReason.IMAGE_SUBTITLE_BURNED_IN);
  }

  @Test
  @DisplayName("Should copy the video of the same file when the viewer selects no subtitle")
  void shouldCopyTheVideoOfTheSameFileWhenTheViewerSelectsNoSubtitle() {
    var session = rig.createSession(fileWith(subtitleTrack("hdmv_pgs_subtitle")));

    var decision = session.getTranscodeDecision();
    assertThat(decision.plannedVideoOutput()).isInstanceOf(PlannedVideoOutput.StreamCopy.class);
    assertThat(decision.burnedInSubtitle()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"subrip", "ass", "ssa", "webvtt", "mov_text"})
  @DisplayName("Should copy the video and burn in nothing when the viewer selects a text track")
  void shouldCopyTheVideoAndBurnInNothingWhenTheViewerSelectsATextTrack(String codec) {
    var session = rig.createSession(fileWith(subtitleTrack(codec)).subtitleTrackChoice(first()));

    var decision = session.getTranscodeDecision();
    assertThat(decision.plannedVideoOutput()).isInstanceOf(PlannedVideoOutput.StreamCopy.class);
    assertThat(decision.burnedInSubtitle()).isEmpty();
  }

  // Direct play sends the file as it is, so it cannot show a subtitle that only an encode draws.
  @Test
  @DisplayName(
      "Should play over HLS with the selected image track burned in when the client could"
          + " direct-play the file")
  void shouldPlayOverHlsWithTheSelectedImageTrackBurnedInWhenTheClientCouldDirectPlayTheFile() {
    var session =
        rig.createSession(
            directPlayableFileWith(subtitleTrack("hdmv_pgs_subtitle"))
                .subtitleTrackChoice(first()));

    var decision = session.getTranscodeDecision();
    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(decision.plannedVideoOutput()).isInstanceOf(PlannedVideoOutput.Encode.class);
    assertThat(decision.burnedInSubtitle())
        .contains(new BurnedInSubtitle(2, ImageSubtitleFormat.PGS));
    assertThat(decision.reasons()).containsExactly(DecisionReason.IMAGE_SUBTITLE_BURNED_IN);
  }

  @Test
  @DisplayName("Should direct-play the same file when the viewer selects no subtitle")
  void shouldDirectPlayTheSameFileWhenTheViewerSelectsNoSubtitle() {
    var session = rig.createSession(directPlayableFileWith(subtitleTrack("hdmv_pgs_subtitle")));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
  }

  // ADR 0097: a client whose subtitle layer draws PGS shows a selected PGS track itself, and ADR
  // 0045 counts that track as covered.
  @Test
  @DisplayName(
      "Should copy the video with nothing burned in when the subtitle layer draws the selected PGS"
          + " track")
  void shouldCopyTheVideoWithNothingBurnedInWhenTheSubtitleLayerDrawsTheSelectedPgsTrack() {
    var session =
        rig.createSession(
            fileWith(subtitleTrack("hdmv_pgs_subtitle"))
                .subtitleTrackChoice(first())
                .declaration(declaringALayerThatDraws(SubtitleLayerFormat.PGS)));

    var decision = session.getTranscodeDecision();
    assertThat(decision.plannedVideoOutput()).isInstanceOf(PlannedVideoOutput.StreamCopy.class);
    assertThat(decision.burnedInSubtitle()).isEmpty();
    assertThat(decision.reasons()).doesNotContain(DecisionReason.IMAGE_SUBTITLE_BURNED_IN);
  }

  @Test
  @DisplayName("Should direct-play the file when the subtitle layer draws the selected PGS track")
  void shouldDirectPlayTheFileWhenTheSubtitleLayerDrawsTheSelectedPgsTrack() {
    var session =
        rig.createSession(
            directPlayableFileWith(subtitleTrack("hdmv_pgs_subtitle"))
                .subtitleTrackChoice(first())
                .declaration(
                    directPlayDeclarationBuilder()
                        .subtitleLayerFormats(List.of(SubtitleLayerFormat.PGS))
                        .build()));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
  }

  @Test
  @DisplayName(
      "Should encode without a burn-in when no worker burns in PGS and the subtitle layer draws"
          + " the selected PGS track")
  void shouldEncodeWithoutABurnInWhenNoWorkerBurnsInPgsAndTheSubtitleLayerDrawsTheSelectedTrack() {
    rig.transcodeExecutor().setTargetEncoders(ExecutionTargetId.LOCAL, List.of(libx264(Set.of())));

    var session =
        rig.createSession(
            fileWith(subtitleTrack("hdmv_pgs_subtitle"))
                .subtitleTrackChoice(first())
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                .declaration(declaringALayerThatDraws(SubtitleLayerFormat.PGS)));

    var decision = session.getTranscodeDecision();
    assertThat(decision.plannedVideoOutput()).isInstanceOf(PlannedVideoOutput.Encode.class);
    assertThat(decision.burnedInSubtitle()).isEmpty();
  }

  // No document of a VobSub or DVB track exists, so no subtitle layer draws one.
  @ParameterizedTest(name = "{1}")
  @CsvSource({"dvd_subtitle, VOBSUB", "dvb_subtitle, DVB"})
  @DisplayName(
      "Should burn in the selected VobSub or DVB track when the subtitle layer lists every format")
  void shouldBurnInTheSelectedVobSubOrDvbTrackWhenTheSubtitleLayerListsEveryFormat(
      String codec, ImageSubtitleFormat format) {
    var session =
        rig.createSession(
            fileWith(subtitleTrack(codec))
                .subtitleTrackChoice(first())
                .declaration(declaringALayerThatDraws(SubtitleLayerFormat.values())));

    assertThat(session.getTranscodeDecision().burnedInSubtitle())
        .contains(new BurnedInSubtitle(2, format));
  }

  @Test
  @DisplayName(
      "Should burn in the selected PGS track when the subtitle layer draws only text formats")
  void shouldBurnInTheSelectedPgsTrackWhenTheSubtitleLayerDrawsOnlyTextFormats() {
    var session =
        rig.createSession(
            fileWith(subtitleTrack("hdmv_pgs_subtitle"))
                .subtitleTrackChoice(first())
                .declaration(
                    declaringALayerThatDraws(SubtitleLayerFormat.SUBRIP, SubtitleLayerFormat.ASS)));

    assertThat(session.getTranscodeDecision().burnedInSubtitle())
        .contains(new BurnedInSubtitle(2, ImageSubtitleFormat.PGS));
  }

  // Two image tracks in one language remain separate choices, so a position names the track.
  @Test
  @DisplayName(
      "Should burn in the track at the selected position when the file holds text and image tracks")
  void shouldBurnInTheTrackAtTheSelectedPositionWhenTheFileHoldsTextAndImageTracks() {
    var session =
        rig.createSession(
            fileWith(
                    subtitleTrack("subrip"),
                    subtitleTrack("hdmv_pgs_subtitle"),
                    subtitleTrack("dvd_subtitle"))
                .subtitleTrackChoice(new SubtitleTrackChoice.AtPosition(2)));

    assertThat(session.getTranscodeDecision().burnedInSubtitle())
        .contains(new BurnedInSubtitle(4, ImageSubtitleFormat.VOBSUB));
  }

  @Test
  @DisplayName(
      "Should send every variant's job the same burned-in track when the ladder holds several"
          + " variants")
  void shouldSendEveryVariantsJobTheSameBurnedInTrackWhenTheLadderHoldsSeveralVariants() {
    var session =
        rig.createSession(
            fileWith(subtitleTrack("hdmv_pgs_subtitle")).subtitleTrackChoice(first()));
    var variants = session.getVariants().stream().map(QualityVariant::label).toList();

    variants.stream().skip(1).forEach(variant -> rig.requestVariant(session, variant));

    var burnedIn = Optional.of(new BurnedInSubtitle(2, ImageSubtitleFormat.PGS));
    assertThat(variants).hasSizeGreaterThan(1);
    assertThat(rig.transcodeExecutor().getStartedRequests())
        .extracting(TranscodeRequest::variantLabel)
        .containsExactlyElementsOf(variants);
    assertThat(rig.transcodeExecutor().getStartedRequests())
        .extracting(TranscodeRequest::transcodeDecision)
        .allSatisfy(decision -> {
          assertThat(decision.plannedVideoOutput()).isInstanceOf(PlannedVideoOutput.Encode.class);
          assertThat(decision.burnedInSubtitle()).isEqualTo(burnedIn);
        });
  }

  // The session ranks the default language's audio tracks before it decides, and keeps the
  // viewer's subtitle selection through the ranking.
  @Test
  @DisplayName(
      "Should burn in the selected track when the session ranks two audio tracks of the default"
          + " language")
  void shouldBurnInTheSelectedTrackWhenTheSessionRanksTwoAudioTracksOfTheDefaultLanguage() {
    var session =
        rig.createSession(
            sessionWith(
                    english("truehd", SEVEN_ONE).isDefault(true),
                    english("ac3", SURROUND),
                    subtitleTrack("hdmv_pgs_subtitle"))
                .declaration(declaring(upTo(AudioCodec.AC3, 6)))
                .subtitleTrackChoice(first()));

    var decision = session.getTranscodeDecision();
    assertThat(session.getMediaProbe().audioStreams().getFirst().codec()).contains("ac3");
    assertThat(decision.plannedVideoOutput()).isInstanceOf(PlannedVideoOutput.Encode.class);
    assertThat(decision.burnedInSubtitle())
        .contains(new BurnedInSubtitle(3, ImageSubtitleFormat.PGS));
  }

  // A software encode after a hardware encoder failure reads the workers' software encoders, so
  // the software encoder is the one that must list the format.
  @Test
  @DisplayName(
      "Should burn the track into a software-only encode when the worker's software encoder lists"
          + " the format")
  void shouldBurnTheTrackIntoASoftwareOnlyEncodeWhenTheWorkersSoftwareEncoderListsTheFormat() {
    var workers = rig.transcodeExecutor();
    workers.setTargetEncoders(ExecutionTargetId.LOCAL, List.of(nvenc(Set.of())));
    workers.setTargetSoftwareEncoders(
        ExecutionTargetId.LOCAL, List.of(libx264(EVERY_BURN_IN_FORMAT)));

    var session = rig.createSession(softwareOnlyEncodeOf(subtitleTrack("hdmv_pgs_subtitle")));

    var decision = session.getTranscodeDecision();
    assertThat(decision.softwareEncoder()).isTrue();
    assertThat(decision.burnedInSubtitle())
        .contains(new BurnedInSubtitle(2, ImageSubtitleFormat.PGS));
  }

  @Test
  @DisplayName(
      "Should refuse a software-only session when only the worker's hardware encoder lists the"
          + " selected track's format")
  void shouldRefuseASoftwareOnlySessionWhenOnlyTheWorkersHardwareEncoderListsTheFormat() {
    var workers = rig.transcodeExecutor();
    workers.setTargetEncoders(ExecutionTargetId.LOCAL, List.of(nvenc(EVERY_BURN_IN_FORMAT)));
    workers.setTargetSoftwareEncoders(ExecutionTargetId.LOCAL, List.of(libx264(Set.of())));

    var refusal =
        rejectionOf(rig.requestSession(softwareOnlyEncodeOf(subtitleTrack("hdmv_pgs_subtitle"))));

    assertThat(refusal).isInstanceOf(CreateStreamSessionRejection.NoEligibleVideoFormat.class);
    assertThat(workers.getStartedRequests()).isEmpty();
  }

  // A worker that lists another format would encode the video without the selected track.
  @Test
  @DisplayName(
      "Should refuse the session for lack of a video format when no connected worker burns in the"
          + " selected track's format")
  void shouldRefuseTheSessionWhenNoConnectedWorkerBurnsInTheSelectedTracksFormat() {
    rig.transcodeExecutor()
        .setTargetEncoders(
            ExecutionTargetId.LOCAL, List.of(libx264(Set.of(VideoEncodeFeature.BURN_IN_PGS))));

    var refusal =
        rejectionOf(
            rig.requestSession(
                fileWith(subtitleTrack("dvd_subtitle")).subtitleTrackChoice(first())));

    assertThat(refusal).isInstanceOf(CreateStreamSessionRejection.NoEligibleVideoFormat.class);
    assertThat(rig.transcodeExecutor().getStartedRequests()).isEmpty();
  }

  // The only worker that burns in the format has no free slot. The idle worker would encode the
  // video without the track, and a copy would show no subtitle, so the session waits for capacity.
  @Test
  @DisplayName(
      "Should refuse the session for lack of capacity when the only worker that burns in the"
          + " selected track's format is busy")
  void shouldRefuseTheSessionForLackOfCapacityWhenTheOnlyWorkerThatBurnsInTheFormatIsBusy() {
    var workers = rig.transcodeExecutor();
    workers.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, BUSY_WORKER));
    workers.setTargetEncoders(ExecutionTargetId.LOCAL, List.of(libx264(Set.of())));
    workers.setTargetEncoders(BUSY_WORKER, List.of(libx264(EVERY_BURN_IN_FORMAT)));
    workers.limitJobSlots(BUSY_WORKER, 0);

    var refusal =
        rejectionOf(
            rig.requestSession(
                fileWith(subtitleTrack("hdmv_pgs_subtitle")).subtitleTrackChoice(first())));

    assertThat(refusal)
        .isInstanceOf(CreateStreamSessionRejection.TranscodeCapacityUnavailable.class);
    assertThat(workers.getStartedRequests()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start the burn-in on the worker that lists the format when another free worker lists"
          + " none")
  void shouldStartTheBurnInOnTheWorkerThatListsTheFormatWhenAnotherFreeWorkerListsNone() {
    var workers = rig.transcodeExecutor();
    var burningIn = new ExecutionTargetId("burning-in");
    workers.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, burningIn));
    workers.setTargetEncoders(ExecutionTargetId.LOCAL, List.of(libx264(Set.of())));
    workers.setTargetEncoders(burningIn, List.of(libx264(EVERY_BURN_IN_FORMAT)));

    var session =
        rig.createSession(
            fileWith(subtitleTrack("hdmv_pgs_subtitle")).subtitleTrackChoice(first()));

    assertThat(session.getTranscodeDecision().burnedInSubtitle()).isPresent();
    assertThat(
            workers.runningExecutionTarget(
                session.getSessionId(), session.getVariants().getFirst().label()))
        .contains(burningIn);
  }

  // A 10-bit encode that burns in a subtitle needs one encoder that writes 10 bits on a worker that
  // burns in the format. Two workers that each offer one of the two cannot run it.
  @Test
  @DisplayName(
      "Should burn the track into a 10-bit encode when the worker that burns in the format writes"
          + " 10 bits")
  void shouldBurnTheTrackIntoA10BitEncodeWhenTheWorkerThatBurnsInTheFormatWrites10Bits() {
    var workers = rig.transcodeExecutor();
    encodeAv1On(workers);
    workers.setTargetEncoders(
        ExecutionTargetId.LOCAL,
        List.of(svtAv1(Set.of(VideoEncodeFeature.TEN_BIT, VideoEncodeFeature.BURN_IN_PGS))));

    var session =
        rig.createSession(
            tenBitFileWith(subtitleTrack("hdmv_pgs_subtitle")).subtitleTrackChoice(first()));

    assertThat(plannedEncode(session).bitDepth()).isEqualTo(10);
    assertThat(session.getTranscodeDecision().burnedInSubtitle()).isPresent();
  }

  @Test
  @DisplayName(
      "Should burn the track into an 8-bit encode when one worker writes 10 bits and another burns"
          + " in the format")
  void shouldBurnTheTrackIntoAn8BitEncodeWhenOneWorkerWrites10BitsAndAnotherBurnsInTheFormat() {
    var workers = rig.transcodeExecutor();
    var burningIn = tenBitWorkerBesideAWorkerBurningIn(workers);

    var session =
        rig.createSession(
            tenBitFileWith(subtitleTrack("hdmv_pgs_subtitle")).subtitleTrackChoice(first()));

    assertThat(plannedEncode(session).bitDepth()).isEqualTo(8);
    assertThat(session.getTranscodeDecision().burnedInSubtitle()).isPresent();
    assertThat(
            workers.runningExecutionTarget(
                session.getSessionId(), session.getVariants().getFirst().label()))
        .contains(burningIn);
  }

  @Test
  @DisplayName("Should encode the same file in 10 bits when the viewer selects no subtitle")
  void shouldEncodeTheSameFileIn10BitsWhenTheViewerSelectsNoSubtitle() {
    tenBitWorkerBesideAWorkerBurningIn(rig.transcodeExecutor());

    var session = rig.createSession(tenBitFileWith(subtitleTrack("hdmv_pgs_subtitle")));

    assertThat(plannedEncode(session).bitDepth()).isEqualTo(10);
    assertThat(session.getTranscodeDecision().burnedInSubtitle()).isEmpty();
  }

  private static ExecutionTargetId tenBitWorkerBesideAWorkerBurningIn(
      FakeTranscodeExecutor workers) {
    var burningIn = new ExecutionTargetId("burning-in");
    encodeAv1On(workers);
    workers.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, burningIn));
    workers.setTargetEncoders(
        ExecutionTargetId.LOCAL, List.of(svtAv1(Set.of(VideoEncodeFeature.TEN_BIT))));
    workers.setTargetEncoders(burningIn, List.of(svtAv1(Set.of(VideoEncodeFeature.BURN_IN_PGS))));
    return burningIn;
  }

  private static void encodeAv1On(FakeTranscodeExecutor workers) {
    workers.setEncodableVideoCodecFamilies(Set.of("av1"));
    workers.setVerifiedVideoCodecFamiliesByWorker(
        List.of(
            WorkerVerifiedCodecFamilies.builder()
                .workerId(UUID.randomUUID())
                .codecFamilies(Set.of("av1"))
                .build()));
  }

  private static PlannedVideoOutput.Encode plannedEncode(StreamSession session) {
    var planned = session.getTranscodeDecision().plannedVideoOutput();
    assertThat(planned).isInstanceOf(PlannedVideoOutput.Encode.class);
    return (PlannedVideoOutput.Encode) planned;
  }

  private static SubtitleTrackChoice first() {
    return new SubtitleTrackChoice.AtPosition(0);
  }

  // The same tracks beside 10-bit SDR HEVC video, for a client that plays 10-bit AV1 and no HEVC,
  // so the video is encoded to AV1.
  private static SessionRequest.SessionRequestBuilder tenBitFileWith(
      StreamInfo.StreamInfoBuilder... subtitleTracks) {
    var facts =
        VideoPlaybackFactsFixture.sdrH264FactsBuilder()
            .streamIndex(0)
            .codecFamily(Optional.of(ProbedCodecFamily.HEVC))
            .bitDepth(OptionalInt.of(10))
            .codecString(Optional.of("hvc1.2.4.L150.90"))
            .videoProperties(
                Optional.of(
                    VideoStreamProperties.builder()
                        .codecProfile(Optional.of(VideoCodecProfile.HEVC_MAIN_10))
                        .codecLevel(OptionalInt.of(40))
                        .codecTier(Optional.of(VideoCodecTier.MAIN))
                        .firstFramesRead(true)
                        .build()))
            .build();
    return fileWith(subtitleTracks)
        .probe(defaultProbeBuilder().videoCodec("hevc").videoPlaybackFacts(Optional.of(facts)))
        .declaration(
            defaultDeclarationBuilder()
                .video(List.of(av1EntryBuilder().maxBitDepth(10).build()))
                .build());
  }

  // The request that continues an H.264 encode in software, with the first subtitle track selected.
  private static SessionRequest.SessionRequestBuilder softwareOnlyEncodeOf(
      StreamInfo.StreamInfoBuilder subtitleTrack) {
    return fileWith(subtitleTrack)
        .subtitleTrackChoice(first())
        .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
        .softwareContinuation(
            Optional.of(new SoftwareContinuation("h264", EncodeFormat.SDR_8_BIT)));
  }

  private static WorkerVerifiedEncoder svtAv1(Set<VideoEncodeFeature> features) {
    return softwareEncoder(
        EncoderBackend.builder().codecFamily("av1").encoder("libsvtav1"), features);
  }
}
