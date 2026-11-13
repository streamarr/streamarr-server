package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.clientThatPlaysEveryRange;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.sessionOf;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** An Auto copy that the upload budget leaves out while its lower variants stay (ADR 0104). */
@Tag("UnitTest")
@DisplayName("Lower Variants Under The Upload Budget Tests")
class LowerVariantsUnderTheUploadBudgetTest {

  private final LowerVariantPlayback server = new LowerVariantPlayback();
  private final FakeTranscodeExecutor workers = server.getWorkers();
  private final PlaybackSessionService playback = server.getPlayback();

  // The budget never refuses playback. Another start can take the worker's last job slot after the
  // budget chose the lower variant to start. The copy takes no job slot.
  @Test
  @DisplayName(
      "Should start the copy and keep the playlist whole when another start takes the worker's last"
          + " job slot after the upload budget chose a lower variant")
  void shouldStartTheCopyAndKeepThePlaylistWholeWhenAnotherStartTakesTheWorkersLastJobSlot() {
    server.startAPlaybackThatLeavesNoRoomForTheNextCopy();
    workers.limitJobSlots(ExecutionTargetId.LOCAL, 1);
    server
        .getStreamSessions()
        .afterNextLookUp(() -> workers.limitJobSlots(ExecutionTargetId.LOCAL, 0));

    var second = accepted(playback.start(server.startAuto(clientThatPlaysEveryRange())));

    assertThat(workers.jobSlotRefusals()).isOne();
    assertThat(server.runningVariants(sessionOf(second).getRegistration()))
        .containsExactly(StreamSession.defaultVariant());
    assertThat(server.listedPlaylists(second))
        .containsExactly("stream.m3u8", "720p/stream.m3u8", "480p/stream.m3u8", "360p/stream.m3u8");
  }
}
