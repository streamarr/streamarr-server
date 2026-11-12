package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.EVERY_ENCODE_FEATURE;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.clientThatPlaysEveryRange;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.dolbyVisionSource;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.encoder;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.sessionOf;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.x265;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StreamingRigFixture.StreamingRig;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import java.util.List;
import java.util.OptionalInt;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A television stays in HDR as long as the copy plays, and an encoded lower variant's failure says
 * nothing about the copy. A stream session that lists the copy alone, in the same range, replaces
 * the stream session without spending a format attempt (ADR 0086).
 */
@Tag("UnitTest")
@DisplayName("Copy Alone After A Lower Variant Fails Tests")
class CopyAloneAfterALowerVariantFailsTest {

  private final LowerVariantPlayback server = new LowerVariantPlayback();
  private final FakeTranscodeExecutor workers = server.getWorkers();
  private final StreamingRig rig = server.getRig();
  private final PlaybackSessionService playback = server.getPlayback();
  private final StartPlaybackSessionCommand command = server.startAuto(clientThatPlaysEveryRange());

  // The player loads the copy alone as it loads any replacement.
  @Test
  @DisplayName(
      "Should replace the stream session with the HDR copy alone when the player reports a format"
          + " failure on a lower variant")
  void shouldReplaceTheStreamSessionWithTheHdrCopyAloneWhenThePlayerFailsOnALowerVariant() {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    var replaced = sessionOf(copy);
    var registration = replaced.getRegistration();
    rig.lifecycle().prepareRequestedVariant(registration, "720p", "720p/segment0.m4s");

    var afterTheFailure = server.rejectCurrentFormatAttempt(copy, command);

    assertThatTheCopyAloneReplaced(afterTheFailure, replaced);
    assertThatTheReplacedStreamSessionEnded(registration);
  }

  // The replaced stream session ends with every job attempt in it. The initialization request
  // starts 480p beside the 720p that the player plays.
  @Test
  @DisplayName(
      "Should stop every running lower variant when the player's format failure on a lower variant"
          + " replaces the stream session")
  void shouldStopEveryRunningLowerVariantWhenThePlayersFailureOnALowerVariantReplacesTheSession() {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    var registration = sessionOf(copy).getRegistration();
    rig.lifecycle().prepareRequestedVariant(registration, "720p", "720p/segment0.m4s");
    rig.lifecycle().prepareRequestedVariant(registration, "480p", "480p/init.mp4");
    var runningBeforeTheFailure = server.runningVariants(registration);

    server.rejectCurrentFormatAttempt(copy, command);

    assertThat(runningBeforeTheFailure).contains("720p", "480p");
    assertThat(server.runningVariants(registration)).isEmpty();
  }

  // ADR 0052: the copy's own failure still moves Auto to an HDR encode in a new stream session, and
  // only that encode's failure gives HDR up.
  @Test
  @DisplayName(
      "Should start an HDR encode in a new stream session when the player reports a format failure"
          + " on the copy itself beside lower variants")
  void shouldStartAnHdrEncodeInANewStreamSessionWhenThePlayerFailsOnTheCopyItself() {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    var registration = sessionOf(copy).getRegistration();
    rig.lifecycle()
        .prepareRequestedVariant(registration, StreamSession.defaultVariant(), "segment0.m4s");

    var afterTheCopy = server.rejectCurrentFormatAttempt(copy, command);

    assertThatAnHdrEncodeSpentTheSecondFormatAttempt(afterTheCopy);
  }

  // The copy alone fails as any copy does, so its failure takes ADR 0052's recovery: an HDR encode
  // first, in a format attempt that counts.
  @Test
  @DisplayName(
      "Should recover as a failed copy does when the player reports a format failure on the copy"
          + " alone that replaced the stream session")
  void shouldRecoverAsAFailedCopyDoesWhenThePlayerFailsOnTheCopyAloneThatReplacedTheSession() {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    rig.lifecycle()
        .prepareRequestedVariant(sessionOf(copy).getRegistration(), "720p", "720p/segment0.m4s");
    var copyAlone = server.rejectCurrentFormatAttempt(copy, command);
    rig.lifecycle()
        .prepareRequestedVariant(
            sessionOf(copyAlone).getRegistration(), StreamSession.defaultVariant(), "segment0.m4s");

    var afterTheCopy = server.rejectCurrentFormatAttempt(copyAlone, command);

    assertThatAnHdrEncodeSpentTheSecondFormatAttempt(afterTheCopy);
  }

  // A lower variant's job can fail while the player still plays that variant's segments, so the
  // player's report can follow the replacement. It names the replaced stream session, which no
  // longer plays, so it changes nothing.
  @Test
  @DisplayName(
      "Should keep the copy alone when the player reports a format failure on the stream session"
          + " that a lower variant's job failure replaced")
  void shouldKeepTheCopyAloneWhenThePlayerFailsOnTheStreamSessionThatALowerVariantReplaced() {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    var replaced = sessionOf(copy);
    var registration = replaced.getRegistration();
    rig.lifecycle().prepareRequestedVariant(registration, "720p", "720p/segment0.m4s");
    workers.failTerminally(registration, "720p", TranscodeFailure.OUTPUT_MISMATCH);
    playback.onTerminalTranscodeFailure(
        terminalFailure(registration, "720p", TranscodeFailure.OUTPUT_MISMATCH));

    var afterTheReport = server.rejectCurrentFormatAttempt(copy, command);

    assertThatTheCopyAloneReplaced(afterTheReport, replaced);
  }

  // ADR 0052: after the client fails a Dolby Vision copy, only the copy with Dolby Vision stripped
  // may follow, and it lists 10-bit PQ lower variants. When one of them fails, the copy alone that
  // replaces it strips Dolby Vision too, instead of offering the copy that failed again.
  @Test
  @DisplayName(
      "Should strip Dolby Vision from the copy alone when a lower variant fails beside the copy"
          + " that followed a failed Dolby Vision copy")
  void shouldStripDolbyVisionFromTheCopyAloneWhenALowerVariantFailsAfterADolbyVisionCopyFailed() {
    workers.setTargetEncoders(
        ExecutionTargetId.LOCAL, List.of(x265(EVERY_ENCODE_FEATURE), encoder("h264", "libx264")));
    server.getProbes().setDefaultProbe(dolbyVisionSource(DolbyVisionProfile.PROFILE_8_1));
    var dolbyVisionCopy = accepted(playback.start(command));
    var stripped = server.rejectCurrentFormatAttempt(dolbyVisionCopy, command);
    var replaced = sessionOf(stripped);
    rig.lifecycle()
        .prepareRequestedVariant(replaced.getRegistration(), "720p", "720p/segment0.m4s");

    var afterTheLowerVariant = server.rejectCurrentFormatAttempt(stripped, command);

    assertThat(replaced.getTranscodeDecision().videoBitstreamRewrites())
        .contains(BitstreamRewrite.STRIP_DOLBY_VISION);
    assertThat(replaced.getVariants())
        .extracting(QualityVariant::label)
        .containsExactly("720p", "480p", "360p");
    var copyAlone = sessionOf(afterTheLowerVariant);
    assertThat(copyAlone.getRegistration()).isNotEqualTo(replaced.getRegistration());
    assertThat(copyAlone.getTranscodeDecision().plannedVideoOutput())
        .isEqualTo(replaced.getTranscodeDecision().plannedVideoOutput());
    assertThat(copyAlone.getVariants()).isEmpty();
    assertThat(afterTheLowerVariant.formatAttemptCount()).isEqualTo(2);
  }

  // The worker contract says that every job attempt with the same decision repeats these failures.
  // The copy runs another decision, so it plays on in the stream session that replaces this one.
  @ParameterizedTest
  @EnumSource(
      value = TranscodeFailure.class,
      names = {"OUTPUT_MISMATCH", "INVALID_SPECIFICATION", "SEGMENT_CAP_EXCEEDED"})
  @DisplayName(
      "Should replace the stream session with the HDR copy alone when a lower variant's job"
          + " attempts fail for good")
  void shouldReplaceTheStreamSessionWithTheHdrCopyAloneWhenALowerVariantsJobAttemptsFailForGood(
      TranscodeFailure failure) {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    var replaced = sessionOf(copy);
    var registration = replaced.getRegistration();
    rig.lifecycle().prepareRequestedVariant(registration, "720p", "720p/segment0.m4s");

    workers.failTerminally(registration, "720p", failure);
    playback.onTerminalTranscodeFailure(terminalFailure(registration, "720p", failure));

    var afterTheFailure = server.snapshotOf(copy, command);
    assertThatTheCopyAloneReplaced(afterTheFailure, replaced);
    assertThatTheReplacedStreamSessionEnded(registration);
    assertThat(server.runningVariants(sessionOf(afterTheFailure).getRegistration()))
        .containsExactly(StreamSession.defaultVariant());
  }

  // Two lower variants can fail close together, and a worker's report can arrive after the
  // replacement. It names the replaced stream session, so nothing more changes.
  @Test
  @DisplayName(
      "Should replace the stream session once when a second lower variant's job attempts fail for"
          + " good after the first replaced it")
  void shouldReplaceTheStreamSessionOnceWhenASecondLowerVariantFailsAfterTheFirstReplacedIt() {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    var replaced = sessionOf(copy);
    var registration = replaced.getRegistration();

    playback.onTerminalTranscodeFailure(
        terminalFailure(registration, "720p", TranscodeFailure.OUTPUT_MISMATCH));
    var copyAloneId = server.snapshotOf(copy, command).currentFormatAttempt().streamSessionId();
    playback.onTerminalTranscodeFailure(
        terminalFailure(registration, "480p", TranscodeFailure.OUTPUT_MISMATCH));

    var afterTheSecond = server.snapshotOf(copy, command);
    assertThat(afterTheSecond.currentFormatAttempt().streamSessionId()).isEqualTo(copyAloneId);
    assertThat(afterTheSecond.decisions()).hasSize(2);
    assertThatTheCopyAloneReplaced(afterTheSecond, replaced);
  }

  // ADR 0044 continues a failed hardware encode in software in a new format attempt that encodes
  // every variant, which would end the copy. After a lower variant's, the copy plays on alone.
  @Test
  @DisplayName(
      "Should replace the stream session with the HDR copy alone when the hardware encoder of the"
          + " requested lower variant fails")
  void shouldReplaceTheStreamSessionWithTheHdrCopyAloneWhenALowerVariantsHardwareEncoderFails() {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    var replaced = sessionOf(copy);
    var registration = replaced.getRegistration();
    rig.lifecycle().prepareRequestedVariant(registration, "720p", "720p/segment0.m4s");

    workers.failHardwareEncoder(registration, "720p");
    playback.onRequestedVariantHardwareEncoderFailed(
        RequestedVariantHardwareEncoderFailedEvent.builder()
            .registration(registration)
            .variantLabel("720p")
            .build());

    assertThatTheCopyAloneReplaced(server.snapshotOf(copy, command), replaced);
    assertThatTheReplacedStreamSessionEnded(registration);
  }

  // The request that meets the failed hardware encoder replaces the stream session on its way out
  // and ends as unrecoverable, as a request that meets ADR 0044's software continuation does. The
  // player then finds the replacement in the playback status.
  @Test
  @DisplayName(
      "Should replace the stream session with the HDR copy alone when a request meets a lower"
          + " variant's failed hardware encoder")
  void shouldReplaceTheStreamSessionWhenARequestMeetsALowerVariantsFailedHardwareEncoder() {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    var replaced = sessionOf(copy);
    var registration = replaced.getRegistration();
    rig.lifecycle().prepareRequestedVariant(registration, "720p", "720p/segment0.m4s");
    workers.failHardwareEncoder(registration, "720p");

    var lowerVariantSegment = rig.coordinator().deliver(registration, "720p", "720p/segment0.m4s");

    assertThat(lowerVariantSegment).isEqualTo(new SegmentDelivery.Unrecoverable());
    assertThatTheCopyAloneReplaced(server.snapshotOf(copy, command), replaced);
  }

  // A lower variant fails for good when its job attempts fail on every worker that can run it. The
  // request that finds its recovery exhausted replaces the stream session on its way out.
  @Test
  @DisplayName(
      "Should replace the stream session with the HDR copy alone when a lower variant's job attempt"
          + " fails on every worker that can run it")
  void shouldReplaceTheStreamSessionWhenALowerVariantsJobAttemptFailsOnEveryWorker() {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    var replaced = sessionOf(copy);
    var registration = replaced.getRegistration();
    rig.lifecycle().prepareRequestedVariant(registration, "720p", "720p/segment0.m4s");
    workers.markDead(registration.streamSessionId(), "720p");
    workers.refuseTarget(ExecutionTargetId.LOCAL);

    var lowerVariantSegment = rig.coordinator().deliver(registration, "720p", "720p/segment0.m4s");

    assertThat(lowerVariantSegment).isEqualTo(new SegmentDelivery.Unrecoverable());
    assertThatTheCopyAloneReplaced(server.snapshotOf(copy, command), replaced);
  }

  // The upload budget leaves the copy out of the playlist that the player read, so it plays the
  // lower variants alone. The budget sizes the stream session of the copy alone again. The copy is
  // its lowest variant, so it stays.
  @Test
  @DisplayName(
      "Should create the copy alone through the upload budget when a lower variant fails while the"
          + " budget leaves the copy out")
  void shouldCreateTheCopyAloneThroughTheUploadBudgetWhenALowerVariantFailsWhileItLeavesItOut() {
    startAPlaybackThatLeavesNoRoomForTheNextCopy();
    var second = accepted(playback.start(command));
    var registration = sessionOf(second).getRegistration();
    var servedFirst = server.listedPlaylists(second);
    rig.lifecycle().prepareRequestedVariant(registration, "720p", "720p/segment0.m4s");

    workers.failTerminally(registration, "720p", TranscodeFailure.SEGMENT_CAP_EXCEEDED);
    playback.onTerminalTranscodeFailure(
        terminalFailure(registration, "720p", TranscodeFailure.SEGMENT_CAP_EXCEEDED));

    var after = server.snapshotOf(second, command);
    var copyAlone = sessionOf(after).getRegistration();
    assertThat(servedFirst)
        .containsExactly("720p/stream.m3u8", "480p/stream.m3u8", "360p/stream.m3u8");
    assertThat(copyAlone).isNotEqualTo(registration);
    assertThat(after.formatAttemptCount()).isEqualTo(1);
    assertThat(server.listedPlaylists(after)).containsExactly("stream.m3u8");
    assertThat(workers.isRunning(copyAlone, StreamSession.defaultVariant())).isTrue();
  }

  // An H.264 source that Auto copies above 720p, 480p and 360p, and a first playback whose copy
  // leaves room under an 11 Mb/s upload budget for the next playback's lower variants but not for
  // its copy.
  private void startAPlaybackThatLeavesNoRoomForTheNextCopy() {
    workers.setTargetEncoders(ExecutionTargetId.LOCAL, List.of(encoder("h264", "libx264")));
    server
        .getProbes()
        .setDefaultProbe(defaultProbeBuilder().audioChannels(OptionalInt.of(2)).build());
    accepted(playback.start(server.startAuto(clientThatPlaysEveryRange())));
    server.setInternetUploadMegabitsPerSecond(11);
  }

  // The same planned copy plays, in PQ and in the same playback choice, and no format attempt was
  // spent. The decision names the lower variant's failure first, and no job attempt in another
  // range started.
  private void assertThatTheCopyAloneReplaced(
      PlaybackSessionSnapshot snapshot, StreamSession replaced) {
    var copyAlone = sessionOf(snapshot);
    assertThat(copyAlone.getRegistration()).isNotEqualTo(replaced.getRegistration());
    assertThat(copyAlone.getTranscodeDecision().plannedVideoOutput())
        .isEqualTo(replaced.getTranscodeDecision().plannedVideoOutput());
    assertThat(copyAlone.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(copyAlone.getVideoRange()).isEqualTo(VideoRange.PQ);
    assertThat(copyAlone.getVariants()).isEmpty();
    assertThat(server.listedPlaylists(snapshot)).containsExactly("stream.m3u8");
    assertThat(server.streamInfEntries(snapshot))
        .singleElement()
        .asString()
        .contains("CODECS=\"hvc1.")
        .contains(",VIDEO-RANGE=PQ");
    assertThat(snapshot.formatAttemptCount()).isEqualTo(1);
    assertThat(snapshot.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(snapshot.formatChange()).isEmpty();
    assertThat(snapshot.decisions())
        .last()
        .satisfies(decision -> {
          assertThat(decision.formatAttempt()).isEqualTo(2);
          assertThat(decision.streamSessionId()).isEqualTo(copyAlone.getStreamSessionId());
          assertThat(decision.reasons()).first().isEqualTo(DecisionReason.LOWER_VARIANT_FAILED);
        });
    assertThat(workers.getStartedRequests())
        .isNotEmpty()
        .allSatisfy(request ->
            assertThat(request.transcodeDecision().videoRange()).isEqualTo(VideoRange.PQ));
  }

  private static void assertThatAnHdrEncodeSpentTheSecondFormatAttempt(
      PlaybackSessionSnapshot snapshot) {
    assertThat(snapshot.formatAttemptCount()).isEqualTo(2);
    assertThat(snapshot.decisions().getLast().reasons())
        .first()
        .isEqualTo(DecisionReason.COPY_FAILED);
    assertThat(sessionOf(snapshot).getTranscodeDecision())
        .satisfies(decision -> {
          assertThat(decision.transcodeMode().copiesVideo()).isFalse();
          assertThat(decision.videoEncodeFormat()).isEqualTo(EncodeFormat.hdr(VideoRange.PQ));
        });
  }

  // The replaced stream session ends as every replaced stream session does: its job attempts stop,
  // and a request for the copy or a lower variant finds the stream session gone.
  private void assertThatTheReplacedStreamSessionEnded(StreamSessionRegistration replaced) {
    assertThat(server.runningVariants(replaced)).isEmpty();
    assertThat(rig.coordinator().deliver(replaced, StreamSession.defaultVariant(), "segment1.m4s"))
        .isEqualTo(new SegmentDelivery.SessionEnded());
    assertThat(rig.coordinator().deliver(replaced, "720p", "720p/segment1.m4s"))
        .isEqualTo(new SegmentDelivery.SessionEnded());
  }

  private static TerminalTranscodeFailureEvent terminalFailure(
      StreamSessionRegistration registration, String variantLabel, TranscodeFailure failure) {
    return TerminalTranscodeFailureEvent.builder()
        .registration(registration)
        .jobAttemptId(UUID.randomUUID())
        .variantLabel(variantLabel)
        .failure(failure)
        .build();
  }
}
