package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.EVERY_ENCODE_FEATURE;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.clientThatPlaysEveryRange;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.dolbyVisionSource;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.encoder;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.hevc;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.sessionOf;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.withAnImageTrack;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.x265;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import java.util.List;
import java.util.OptionalInt;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * An Auto copy that lists no lower variants and does not fit the upload budget, so an encode plays
 * in its place when one can start (ADR 0104).
 */
@Tag("UnitTest")
@DisplayName("Copy Over The Upload Budget Tests")
class CopyOverTheUploadBudgetTest {

  private final LowerVariantPlayback server = new LowerVariantPlayback();
  private final FakeTranscodeExecutor workers = server.getWorkers();
  private final PlaybackSessionService playback = server.getPlayback();
  private final StartPlaybackSessionCommand command = server.startAuto(clientThatPlaysEveryRange());

  @BeforeEach
  void leaveNoRoomForACopy() {
    server.startAPlaybackThatLeavesNoRoomForTheNextCopy();
  }

  // The worker writes no PQ, so an HDR10 copy lists no lower variants, and the encode gives HDR up.
  @Test
  @DisplayName(
      "Should name HDR_NOT_KEPT in the first format attempt when an SDR encode plays in place of an"
          + " HDR copy over the upload budget")
  void shouldNameHdrNotKeptWhenAnSdrEncodePlaysInPlaceOfAnHdrCopyOverTheBudget() {
    server.getProbes().setDefaultProbe(hevc(CompatibleBase.PQ));

    var started = accepted(playback.start(command));

    assertThat(sessionOf(started).getVideoRange()).isEqualTo(VideoRange.SDR);
    assertThat(started.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(started.formatChangeCause()).contains(new UploadBudgetCause(11));
    assertThat(started.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(started.formatAttemptCount()).isEqualTo(1);
    assertThat(started.decisions())
        .singleElement()
        .satisfies(decision ->
            assertThat(decision.reasons())
                .containsExactly(DecisionReason.BITRATE_ABOVE_UPLOAD_BUDGET));
  }

  @Test
  @DisplayName(
      "Should name no format change when an HDR encode plays in place of an HDR copy over the upload"
          + " budget")
  void shouldNameNoFormatChangeWhenAnHdrEncodePlaysInPlaceOfAnHdrCopyOverTheBudget() {
    workers.setTargetEncoders(
        ExecutionTargetId.LOCAL, List.of(x265(EVERY_ENCODE_FEATURE), encoder("h264", "libx264")));
    server.getProbes().setDefaultProbe(dolbyVisionSource(DolbyVisionProfile.PROFILE_8_1));

    var started = accepted(playback.start(command));

    var session = sessionOf(started);
    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(session.getVideoRange()).isEqualTo(VideoRange.PQ);
    assertThat(started.formatChange()).isEmpty();
    assertThat(started.formatChangeCause()).isEmpty();
  }

  // The worker encodes AV1 alone, so an H.264 copy lists no lower variants.
  @Test
  @DisplayName(
      "Should name no format change when an encode plays in place of an SDR copy over the upload"
          + " budget")
  void shouldNameNoFormatChangeWhenAnEncodePlaysInPlaceOfAnSdrCopyOverTheBudget() {
    server.letTheWorkerEncodeOnlyWith(encoder("av1", "libsvtav1"));

    var started = accepted(playback.start(command));

    var decision = sessionOf(started).getTranscodeDecision();
    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.reasons()).containsExactly(DecisionReason.BITRATE_ABOVE_UPLOAD_BUDGET);
    assertThat(started.formatChange()).isEmpty();
    assertThat(started.formatChangeCause()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep the cause of HDR_NOT_KEPT when a ServerAdmin changes the upload speed and"
          + " another format attempt follows")
  void shouldKeepTheCauseOfHdrNotKeptWhenTheUploadSpeedChangesAndAnotherFormatAttemptFollows() {
    server.letTheWorkerEncodeOnlyWith(encoder("h264", "libx264"), encoder("av1", "libsvtav1"));
    server.getProbes().setDefaultProbe(hevc(CompatibleBase.PQ));
    var started = accepted(playback.start(command));

    server.setInternetUploadMegabitsPerSecond(500);
    var afterTheChange = server.snapshotOf(started, command);
    var recovered = server.rejectCurrentFormatAttempt(started, command);

    assertThat(afterTheChange.formatChangeCause()).contains(new UploadBudgetCause(11));
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(recovered.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(recovered.formatChangeCause()).contains(new UploadBudgetCause(11));
  }

  // The server chooses the encode's encoder after it found the copy over the budget.
  @Test
  @DisplayName(
      "Should name the upload speed that ruled the copy out when a ServerAdmin changes it before"
          + " the encode starts")
  void shouldNameTheUploadSpeedThatRuledTheCopyOutWhenItChangesBeforeTheEncodeStarts() {
    server.getProbes().setDefaultProbe(hevc(CompatibleBase.PQ));
    workers.runAfterNextDecisionEncoderRead(() -> server.setInternetUploadMegabitsPerSecond(12));

    var started = accepted(playback.start(command));

    assertThat(server.getSettings().uploadBudget().internetUploadMegabitsPerSecond()).contains(12);
    assertThat(started.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(started.formatChangeCause()).contains(new UploadBudgetCause(11));
  }

  // The copy fitted when it started, so its failure gave HDR up, although no copy fits now.
  @Test
  @DisplayName(
      "Should name no cause when an SDR encode follows a failed HDR copy that fitted the upload"
          + " budget")
  void shouldNameNoCauseWhenAnSdrEncodeFollowsAFailedHdrCopyThatFittedTheBudget() {
    server.setInternetUploadMegabitsPerSecond(500);
    server.getProbes().setDefaultProbe(hevc(CompatibleBase.PQ));
    var copy = accepted(playback.start(command));
    assertThat(sessionOf(copy).getVideoRange()).isEqualTo(VideoRange.PQ);
    server.setInternetUploadMegabitsPerSecond(11);

    var encode = server.rejectCurrentFormatAttempt(copy, command);

    assertThat(sessionOf(encode).getVideoRange()).isEqualTo(VideoRange.SDR);
    assertThat(encode.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(encode.formatChangeCause()).isEmpty();
  }

  // Turning the image subtitle off starts a copy, and the worker writes no PQ at that moment.
  @Test
  @DisplayName(
      "Should take back HDR_NOT_KEPT and its cause when a subtitle switch's SDR encode fails before"
          + " its first media segment")
  void shouldTakeBackHdrNotKeptAndItsCauseWhenASwitchsSdrEncodeFailsBeforeItsFirstSegment() {
    var h264 = encoder("h264", "libx264");
    server.letTheWorkerEncodeOnlyWith(x265(EVERY_ENCODE_FEATURE), h264);
    server.getProbes().setDefaultProbe(withAnImageTrack(hevc(CompatibleBase.PQ)));
    var copy = accepted(playback.start(command));
    var burnedIn = server.switchSubtitle(copy, command, OptionalInt.of(0));
    server.letTheWorkerEncodeOnlyWith(h264);
    var switched = server.switchSubtitle(burnedIn, command, OptionalInt.empty());
    var sdr = server.snapshotOf(switched, command);
    server.letTheWorkerEncodeOnlyWith(x265(EVERY_ENCODE_FEATURE), h264);

    var returned = server.rejectCurrentFormatAttempt(sdr, command);

    assertThat(sdr.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(sdr.formatChangeCause()).contains(new UploadBudgetCause(11));
    assertThat(returned.trackSwitchFailure()).contains(SwitchedTrack.SUBTITLE);
    assertThat(sessionOf(returned).getVideoRange()).isEqualTo(VideoRange.PQ);
    assertThat(returned.formatChange()).isEmpty();
    assertThat(returned.formatChangeCause()).isEmpty();
  }

  // The burned-in image subtitle needs an encode whatever the budget is. The worker still writes no
  // PQ when the earlier track returns, and the player's report excludes H.264.
  @Test
  @DisplayName(
      "Should name no upload budget for HDR_NOT_KEPT when a subtitle switch's SDR encode fails and"
          + " the earlier track returns in SDR without the budget")
  void shouldNameNoBudgetForHdrNotKeptWhenTheTrackBeforeAFailedSwitchReturnsInSdrWithoutIt() {
    var h264 = encoder("h264", "libx264");
    server.letTheWorkerEncodeOnlyWith(x265(EVERY_ENCODE_FEATURE), h264);
    server.getProbes().setDefaultProbe(withAnImageTrack(hevc(CompatibleBase.PQ)));
    var copy = accepted(playback.start(command));
    var burnedIn = server.switchSubtitle(copy, command, OptionalInt.of(0));
    server.letTheWorkerEncodeOnlyWith(x265(Set.of(VideoEncodeFeature.BURN_IN_PGS)), h264);
    var switched = server.switchSubtitle(burnedIn, command, OptionalInt.empty());
    var sdr = server.snapshotOf(switched, command);

    var returned = server.rejectCurrentFormatAttempt(sdr, command);

    assertThat(sdr.formatChangeCause()).contains(new UploadBudgetCause(11));
    assertThat(returned.trackSwitchFailure()).contains(SwitchedTrack.SUBTITLE);
    assertThat(sessionOf(returned).getVideoRange()).isEqualTo(VideoRange.SDR);
    assertThat(returned.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(returned.formatChangeCause()).isEmpty();
  }
}
