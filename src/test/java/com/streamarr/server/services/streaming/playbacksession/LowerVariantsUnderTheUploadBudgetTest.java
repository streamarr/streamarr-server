package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.clientThatPlaysEveryRange;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.encoder;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.sessionOf;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.terminalFailure;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Queue;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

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

  // The worker still copies video, and a copy needs no encoder.
  @Test
  @DisplayName(
      "Should start the copy and keep the playlist whole when the worker stops offering its encoder"
          + " after the upload budget chose a lower variant")
  void shouldStartTheCopyAndKeepThePlaylistWholeWhenTheWorkerStopsOfferingItsEncoder() {
    server.startAPlaybackThatLeavesNoRoomForTheNextCopy();
    server
        .getStreamSessions()
        .afterNextLookUp(() -> workers.setEncodableVideoCodecFamilies(Set.of()));

    var second = accepted(playback.start(server.startAuto(clientThatPlaysEveryRange())));

    assertThat(server.runningVariants(sessionOf(second).getRegistration()))
        .containsExactly(StreamSession.defaultVariant());
    assertThat(server.listedPlaylists(second))
        .containsExactly("stream.m3u8", "720p/stream.m3u8", "480p/stream.m3u8", "360p/stream.m3u8");
  }

  // The server starts the lower variant while it creates the stream session, so a worker can report
  // that variant's failure before the format attempt is ready. The worker encodes H.264 alone, so
  // no other encode can replace the copy.
  @ParameterizedTest
  @EnumSource(
      value = TranscodeFailure.class,
      names = {"OUTPUT_MISMATCH", "INVALID_SPECIFICATION", "SEGMENT_CAP_EXCEEDED"})
  @DisplayName(
      "Should replace the stream session with its copy alone when the lower variant that the upload"
          + " budget starts fails before the format attempt is ready")
  void shouldPlayTheCopyAloneWhenTheBudgetsLowerVariantFailsBeforeTheFormatAttemptIsReady(
      TranscodeFailure failure) {
    var formatAttempts = new ArrayDeque<Runnable>();
    var queueing = new LowerVariantPlayback(formatAttempts::add);
    queueing.startAPlaybackThatLeavesNoRoomForTheNextCopy();
    queueing.letTheWorkerEncodeOnlyWith(encoder("h264", "libx264"));
    var failed = new ArrayList<StreamSessionRegistration>();
    queueing
        .getWorkers()
        .afterEachStart(request -> {
          if (request.variantLabel().equals("720p")) {
            var registration = request.registration();
            failed.add(registration);
            queueing.getWorkers().failTerminally(registration, "720p", failure);
            queueing
                .getPlayback()
                .onTerminalTranscodeFailure(terminalFailure(registration, "720p", failure));
          }
        });
    var command = queueing.startAuto(clientThatPlaysEveryRange());

    var starting = accepted(queueing.getPlayback().start(command));
    runEach(formatAttempts);

    var after = queueing.snapshotOf(starting, command);
    var copyAlone = sessionOf(after);
    assertThat(failed).singleElement().isNotEqualTo(copyAlone.getRegistration());
    assertThat(queueing.runningVariants(failed.getFirst())).isEmpty();
    assertThat(copyAlone.getVariants()).isEmpty();
    assertThat(queueing.listedPlaylists(after)).containsExactly("stream.m3u8");
    assertThat(queueing.runningVariants(copyAlone.getRegistration()))
        .containsExactly(StreamSession.defaultVariant());
    assertThat(after.formatAttemptCount()).isEqualTo(1);
    assertThat(after.decisions().getLast().reasons())
        .first()
        .isEqualTo(DecisionReason.LOWER_VARIANT_FAILED);
  }

  private static void runEach(Queue<Runnable> work) {
    while (!work.isEmpty()) {
      work.remove().run();
    }
  }
}
