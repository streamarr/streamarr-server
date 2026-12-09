package com.streamarr.server.services.streaming;

import static com.streamarr.server.services.streaming.AudioSessionRig.STEREO;
import static com.streamarr.server.services.streaming.AudioSessionRig.declaring;
import static com.streamarr.server.services.streaming.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.AudioSessionRig.sessionWith;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.BurnedInSubtitle;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.ImageSubtitleFormat;
import com.streamarr.server.domain.streaming.PlannedVideoOutput;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.services.streaming.AudioSessionRig.SessionRequest;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

// ADR 0097: no client declares a subtitle layer yet, so a selected image subtitle track is burned
// into the video of every stream session. The file's video is H.264 that the client could copy.
@Tag("UnitTest")
@DisplayName("Image Subtitle Burn-In Tests")
class ImageSubtitleBurnInTest {

  private static final Set<VideoEncodeFeature> EVERY_BURN_IN_FORMAT =
      Set.of(
          VideoEncodeFeature.BURN_IN_PGS,
          VideoEncodeFeature.BURN_IN_VOBSUB,
          VideoEncodeFeature.BURN_IN_DVB);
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
    var session = rig.createSession(fileWith(subtitleTrack(codec)).subtitleTrackPosition(first()));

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
  @ValueSource(strings = {"subrip", "ass", "mov_text"})
  @DisplayName("Should copy the video and burn in nothing when the viewer selects a text track")
  void shouldCopyTheVideoAndBurnInNothingWhenTheViewerSelectsATextTrack(String codec) {
    var session = rig.createSession(fileWith(subtitleTrack(codec)).subtitleTrackPosition(first()));

    var decision = session.getTranscodeDecision();
    assertThat(decision.plannedVideoOutput()).isInstanceOf(PlannedVideoOutput.StreamCopy.class);
    assertThat(decision.burnedInSubtitle()).isEmpty();
  }

  // Two image tracks in one language remain separate choices, so a position names the track.
  @Test
  @DisplayName(
      "Should burn in the track at the selected position among the file's subtitle tracks when the"
          + " file holds text and image tracks in one language")
  void shouldBurnInTheTrackAtTheSelectedPositionAmongTheFilesSubtitleTracks() {
    var session =
        rig.createSession(
            fileWith(
                    subtitleTrack("subrip"),
                    subtitleTrack("hdmv_pgs_subtitle"),
                    subtitleTrack("dvd_subtitle"))
                .subtitleTrackPosition(OptionalInt.of(2)));

    assertThat(session.getTranscodeDecision().burnedInSubtitle())
        .contains(new BurnedInSubtitle(4, ImageSubtitleFormat.VOBSUB));
  }

  @Test
  @DisplayName(
      "Should send every variant's job an encode with the same burned-in track when the session's"
          + " ladder holds several variants")
  void shouldSendEveryVariantsJobAnEncodeWithTheSameBurnedInTrack() {
    var session =
        rig.createSession(
            fileWith(subtitleTrack("hdmv_pgs_subtitle")).subtitleTrackPosition(first()));
    var variants = session.getVariants().stream().map(QualityVariant::label).toList();

    variants.stream().skip(1).forEach(variant -> rig.requestVariant(session, variant));

    var burnedIn = Optional.of(new BurnedInSubtitle(2, ImageSubtitleFormat.PGS));
    assertThat(variants).hasSizeGreaterThan(1);
    assertThat(rig.transcodeExecutor().getStartedRequests())
        .extracting(TranscodeRequest::variantLabel)
        .containsExactlyElementsOf(variants);
    assertThat(rig.transcodeExecutor().getStartedRequests())
        .extracting(TranscodeRequest::transcodeDecision)
        .allSatisfy(
            decision -> {
              assertThat(decision.plannedVideoOutput())
                  .isInstanceOf(PlannedVideoOutput.Encode.class);
              assertThat(decision.burnedInSubtitle()).isEqualTo(burnedIn);
            });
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
                fileWith(subtitleTrack("dvd_subtitle")).subtitleTrackPosition(first())));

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
                fileWith(subtitleTrack("hdmv_pgs_subtitle")).subtitleTrackPosition(first())));

    assertThat(refusal)
        .isInstanceOf(CreateStreamSessionRejection.TranscodeCapacityUnavailable.class);
    assertThat(workers.getStartedRequests()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start the burn-in on the worker that lists the track's format when another worker"
          + " with a free slot lists none")
  void shouldStartTheBurnInOnTheWorkerThatListsTheTracksFormat() {
    var workers = rig.transcodeExecutor();
    var burningIn = new ExecutionTargetId("burning-in");
    workers.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, burningIn));
    workers.setTargetEncoders(ExecutionTargetId.LOCAL, List.of(libx264(Set.of())));
    workers.setTargetEncoders(burningIn, List.of(libx264(EVERY_BURN_IN_FORMAT)));

    var session =
        rig.createSession(
            fileWith(subtitleTrack("hdmv_pgs_subtitle")).subtitleTrackPosition(first()));

    assertThat(session.getTranscodeDecision().burnedInSubtitle()).isPresent();
    assertThat(
            workers.runningExecutionTarget(
                session.getSessionId(), session.getVariants().getFirst().label()))
        .contains(burningIn);
  }

  private static OptionalInt first() {
    return OptionalInt.of(0);
  }

  // English stereo AAC at index 1, then each subtitle track from index 2.
  private static SessionRequest.SessionRequestBuilder fileWith(
      StreamInfo.StreamInfoBuilder... subtitleTracks) {
    var tracks =
        Stream.concat(Stream.of(english("aac", STEREO).isDefault(true)), Stream.of(subtitleTracks))
            .toList();
    return sessionWith(tracks).declaration(declaring());
  }

  private static StreamInfo.StreamInfoBuilder subtitleTrack(String codec) {
    return StreamInfo.builder()
        .codecType("subtitle")
        .codec(Optional.of(codec))
        .language(Optional.of("eng"));
  }

  private static WorkerVerifiedEncoder libx264(Set<VideoEncodeFeature> features) {
    return WorkerVerifiedEncoder.builder()
        .backend(
            EncoderBackend.builder()
                .codecFamily("h264")
                .encoder("libx264")
                .kind(EncoderBackend.Kind.SOFTWARE)
                .build())
        .keyframeVerified(true)
        .encodeFeatures(features)
        .build();
  }
}
