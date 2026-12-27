package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.EVERY_ENCODE_FEATURE;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.clientThatPlaysEveryRange;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.encoder;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.h264Nvenc;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.hevc;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.sessionOf;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.terminalFailure;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.x265;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A lower variant fails beside an Auto copy that does not fit the upload budget. The stream session
 * that replaces it plays another encode, or the copy alone when no other can start (ADR 0086).
 */
@Tag("UnitTest")
@DisplayName("Failed Lower Variant Over The Upload Budget Tests")
class FailedLowerVariantOverTheUploadBudgetTest {

  private final LowerVariantPlayback server = new LowerVariantPlayback();
  private final PlaybackSessionService playback = server.getPlayback();
  private final StartPlaybackSessionCommand command = server.startAuto(clientThatPlaysEveryRange());

  @BeforeEach
  void leaveNoRoomForACopy() {
    server.startAPlaybackThatLeavesNoRoomForTheNextCopy();
  }

  /** How a lower variant fails for good. */
  enum LowerVariantFailure {
    THE_PLAYER_CANNOT_DECODE_IT,
    THE_WORKERS_OUTPUT_DOES_NOT_MATCH,
    THE_WORKERS_SEGMENT_IS_OVER_THE_CAP,
    THE_HARDWARE_ENCODER_FAILS
  }

  // The worker's software H.264 encoder stays out as well: no software encoder continues a lower
  // variant (ADR 0086).
  @ParameterizedTest
  @EnumSource(LowerVariantFailure.class)
  @DisplayName(
      "Should encode in another codec family when a lower variant fails and the copy alone exceeds"
          + " the upload budget")
  void shouldEncodeInAnotherCodecFamilyWhenALowerVariantFailsAndTheCopyAloneExceedsTheBudget(
      LowerVariantFailure failure) {
    server.letTheWorkerEncodeOnlyWith(h264Nvenc(), encoder("av1", "libsvtav1"));
    letTheWorkerAlsoEncodeH264InSoftware();
    var copy = startACopyBesideLowerVariantsIn("h264");

    var after = failThe720pLowerVariantOf(copy, failure);

    var replacement = sessionOf(after);
    assertThat(replacement.getRegistration()).isNotEqualTo(sessionOf(copy).getRegistration());
    assertThat(replacement.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(replacement.getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");
    assertThat(after.decisions().getLast().reasons())
        .containsExactly(
            DecisionReason.LOWER_VARIANT_FAILED, DecisionReason.BITRATE_ABOVE_UPLOAD_BUDGET);
    assertThat(after.formatAttemptCount()).isEqualTo(1);
  }

  @ParameterizedTest
  @EnumSource(LowerVariantFailure.class)
  @DisplayName(
      "Should play the copy alone over the upload budget when a lower variant fails and the worker"
          + " encodes no other codec family")
  void shouldPlayTheCopyAloneOverTheBudgetWhenTheWorkerEncodesNoOtherCodecFamily(
      LowerVariantFailure failure) {
    server.letTheWorkerEncodeOnlyWith(h264Nvenc());
    letTheWorkerAlsoEncodeH264InSoftware();
    var copy = startACopyBesideLowerVariantsIn("h264");

    var after = failThe720pLowerVariantOf(copy, failure);

    var copyAlone = sessionOf(after);
    assertThat(copyAlone.getRegistration()).isNotEqualTo(sessionOf(copy).getRegistration());
    assertThat(copyAlone.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(server.listedPlaylists(after)).containsExactly("stream.m3u8");
    assertThat(server.runningVariants(copyAlone.getRegistration()))
        .containsExactly(StreamSession.defaultVariant());
    assertThat(after.decisions().getLast().reasons())
        .containsExactly(DecisionReason.LOWER_VARIANT_FAILED);
    assertThat(after.formatAttemptCount()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should play the copy alone over the upload budget when a lower variant fails and the encode"
          + " that replaced the copy fails too")
  void shouldPlayTheCopyAloneWhenALowerVariantAndThenTheEncodeThatReplacedTheCopyFail() {
    server.letTheWorkerEncodeOnlyWith(encoder("h264", "libx264"), encoder("av1", "libsvtav1"));
    var copy = startACopyBesideLowerVariantsIn("h264");
    var encode = failThe720pLowerVariantOf(copy, LowerVariantFailure.THE_PLAYER_CANNOT_DECODE_IT);
    assertThat(sessionOf(encode).getTranscodeDecision().videoCodecFamily()).isEqualTo("av1");

    var recovered = server.rejectCurrentFormatAttempt(encode, command);

    assertThat(server.listedPlaylists(recovered)).containsExactly("stream.m3u8");
    assertThat(server.runningVariants(sessionOf(recovered).getRegistration()))
        .containsExactly(StreamSession.defaultVariant());
  }

  // The playback session learns nothing from the lower variant's failure.
  @Test
  @DisplayName(
      "Should encode the failed lower variant's codec family again when the copy alone fails too")
  void shouldEncodeTheFailedLowerVariantsCodecFamilyAgainWhenTheCopyAloneFailsToo() {
    server.letTheWorkerEncodeOnlyWith(encoder("h264", "libx264"));
    var copy = startACopyBesideLowerVariantsIn("h264");
    var copyAlone =
        failThe720pLowerVariantOf(copy, LowerVariantFailure.THE_PLAYER_CANNOT_DECODE_IT);

    var after = server.rejectCurrentFormatAttempt(copyAlone, command);

    var encode = sessionOf(after).getTranscodeDecision();
    assertThat(encode.transcodeMode().copiesVideo()).isFalse();
    assertThat(encode.videoCodecFamily()).isEqualTo("h264");
    assertThat(after.formatAttemptCount()).isEqualTo(2);
  }

  // The failure keeps PQ out in every codec family, so only an SDR encode can replace the HDR copy.
  @Test
  @DisplayName(
      "Should name HDR_NOT_KEPT and the upload budget as its cause when a PQ lower variant fails and"
          + " an SDR encode replaces the HDR copy")
  void shouldNameHdrNotKeptAndItsCauseWhenAPqLowerVariantFailsAndSdrReplacesTheHdrCopy() {
    server.letTheWorkerEncodeOnlyWith(x265(EVERY_ENCODE_FEATURE), encoder("h264", "libx264"));
    server.getProbes().setDefaultProbe(hevc(CompatibleBase.PQ));
    var copy = startACopyBesideLowerVariantsIn("hevc");
    assertThat(sessionOf(copy).getVideoRange()).isEqualTo(VideoRange.PQ);

    var after = failThe720pLowerVariantOf(copy, LowerVariantFailure.THE_PLAYER_CANNOT_DECODE_IT);

    assertThat(sessionOf(after).getVideoRange()).isEqualTo(VideoRange.SDR);
    assertThat(after.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(after.formatChangeCause()).contains(new UploadBudgetCause(11));
    assertThat(after.formatAttemptCount()).isEqualTo(1);
  }

  private void letTheWorkerAlsoEncodeH264InSoftware() {
    server
        .getWorkers()
        .setTargetSoftwareEncoders(ExecutionTargetId.LOCAL, List.of(encoder("h264", "libx264")));
  }

  private PlaybackSessionSnapshot startACopyBesideLowerVariantsIn(String codecFamily) {
    var copy = accepted(playback.start(command));
    var session = sessionOf(copy);
    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(session.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("720p", "480p", "360p");
    assertThat(
            session.getTranscodeDecision().lowerVariantDecision().orElseThrow().videoCodecFamily())
        .isEqualTo(codecFamily);
    return copy;
  }

  // The player plays 720p until it fails for good.
  private PlaybackSessionSnapshot failThe720pLowerVariantOf(
      PlaybackSessionSnapshot copy, LowerVariantFailure failure) {
    var registration = sessionOf(copy).getRegistration();
    server.getRig().lifecycle().prepareRequestedVariant(registration, "720p", "720p/segment0.m4s");
    return switch (failure) {
      case THE_PLAYER_CANNOT_DECODE_IT -> server.rejectCurrentFormatAttempt(copy, command);
      case THE_WORKERS_OUTPUT_DOES_NOT_MATCH ->
          failTerminally(copy, TranscodeFailure.OUTPUT_MISMATCH);
      case THE_WORKERS_SEGMENT_IS_OVER_THE_CAP ->
          failTerminally(copy, TranscodeFailure.SEGMENT_CAP_EXCEEDED);
      case THE_HARDWARE_ENCODER_FAILS -> failTheHardwareEncoder(copy);
    };
  }

  private PlaybackSessionSnapshot failTerminally(
      PlaybackSessionSnapshot copy, TranscodeFailure failure) {
    var registration = sessionOf(copy).getRegistration();
    server.getWorkers().failTerminally(registration, "720p", failure);
    playback.onTerminalTranscodeFailure(terminalFailure(registration, "720p", failure));
    return server.snapshotOf(copy, command);
  }

  private PlaybackSessionSnapshot failTheHardwareEncoder(PlaybackSessionSnapshot copy) {
    var registration = sessionOf(copy).getRegistration();
    server.getWorkers().failHardwareEncoder(registration, "720p");
    playback.onRequestedVariantHardwareEncoderFailed(
        RequestedVariantHardwareEncoderFailedEvent.builder()
            .registration(registration)
            .variantLabel("720p")
            .build());
    return server.snapshotOf(copy, command);
  }
}
