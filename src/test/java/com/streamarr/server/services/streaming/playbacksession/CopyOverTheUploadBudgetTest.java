package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.EVERY_ENCODE_FEATURE;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.clientThatPlaysEveryRange;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.dolbyVisionSource;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.encoder;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.hevc;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.sessionOf;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.x265;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import java.util.List;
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
  }
}
