package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.ProbeFixture.directPlayableProbeWithAudioIn;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.EVERY_ENCODE_FEATURE;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.av1Nvenc;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.clientThatPlaysEveryRange;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.dolbyVisionSource;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.encoder;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.h264Nvenc;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.hevc;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.hevcNvenc;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.sessionOf;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.terminalFailure;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.withAnImageTrack;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.x265;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.CompletedJobAttempt;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.events.CopiedStreamsWithoutSamplesEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantWithoutAWorkerEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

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
  private final Queue<Runnable> laterFormatAttempts = new ArrayDeque<>();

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

  // Copied audio without samples starts another format attempt, whose copy is over the new budget
  // too.
  @Test
  @DisplayName(
      "Should keep the cause of HDR_NOT_KEPT when a ServerAdmin changes the upload speed and another"
          + " format attempt plays SDR")
  void shouldKeepTheCauseOfHdrNotKeptWhenTheUploadSpeedChangesAndAnotherFormatAttemptPlaysSdr() {
    server.getProbes().setDefaultProbe(hevc(CompatibleBase.PQ));
    var started = accepted(playback.start(command));

    server.setInternetUploadMegabitsPerSecond(12);
    var afterTheChange = server.snapshotOf(started, command);
    playback.onCopiedStreamsWithoutSamples(copiedAudioWithoutSamplesIn(started));

    var again = server.snapshotOf(started, command);
    assertThat(afterTheChange.formatChangeCause()).contains(new UploadBudgetCause(11));
    assertThat(sessionOf(again).getUploadBudgetCause()).contains(new UploadBudgetCause(12));
    assertThat(sessionOf(again).getVideoRange()).isEqualTo(VideoRange.SDR);
    assertThat(again.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(again.formatChangeCause()).contains(new UploadBudgetCause(11));
  }

  // The viewer sees SDR until the copy starts, so the playback session names it until then.
  @Test
  @DisplayName(
      "Should take back HDR_NOT_KEPT and its cause once the HDR copy plays again when the SDR encode"
          + " that replaced it fails")
  void shouldTakeBackHdrNotKeptAndItsCauseWhenTheSdrEncodeFailsAndTheHdrCopyPlaysAgain() {
    var queueing = new LowerVariantPlayback(laterFormatAttempts::add);
    queueing.startAPlaybackThatLeavesNoRoomForTheNextCopy();
    queueing.getProbes().setDefaultProbe(hevc(CompatibleBase.PQ));
    var viewer = queueing.startAuto(clientThatPlaysEveryRange());
    var encode = accepted(queueing.getPlayback().start(viewer));

    var beforeTheCopyStarts = queueing.rejectCurrentFormatAttempt(encode, viewer);
    runEachLaterFormatAttempt();

    var copy = queueing.snapshotOf(encode, viewer);
    assertThat(beforeTheCopyStarts.currentFormatAttempt())
        .isInstanceOf(PlaybackFormatAttempt.Pending.class);
    assertThat(beforeTheCopyStarts.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(beforeTheCopyStarts.formatChangeCause()).contains(new UploadBudgetCause(11));
    assertACopyPlays(copy);
    assertThat(sessionOf(copy).getVideoRange()).isEqualTo(VideoRange.PQ);
    assertThat(copy.formatChange()).isEmpty();
    assertThat(copy.formatChangeCause()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should name HDR_NOT_KEPT again without a cause when the HDR copy that plays again fails and"
          + " SDR follows")
  void shouldNameHdrNotKeptAgainWithoutACauseWhenTheHdrCopyThatPlaysAgainFails() {
    server.letTheWorkerEncodeOnlyWith(encoder("h264", "libx264"), encoder("av1", "libsvtav1"));
    server.getProbes().setDefaultProbe(hevc(CompatibleBase.PQ));
    var encode = accepted(playback.start(command));
    var copy = server.rejectCurrentFormatAttempt(encode, command);
    assertACopyPlays(copy);

    var sdr = server.rejectCurrentFormatAttempt(copy, command);

    assertThat(encode.formatChangeCause()).contains(new UploadBudgetCause(11));
    assertThat(sessionOf(sdr).getVideoRange()).isEqualTo(VideoRange.SDR);
    assertThat(sdr.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(sdr.formatChangeCause()).isEmpty();
  }

  // The worker that connects lets the HDR copy list PQ lower variants. The copy alone is over the
  // changed budget too.
  @Test
  @DisplayName(
      "Should keep the first cause of HDR_NOT_KEPT when a lower variant of the HDR copy fails before"
          + " its adoption and SDR plays on")
  void shouldKeepTheFirstCauseOfHdrNotKeptWhenALowerVariantOfTheHdrCopyFailsBeforeItsAdoption() {
    server.getProbes().setDefaultProbe(hevc(CompatibleBase.PQ));
    var encode = accepted(playback.start(command));
    server.letTheWorkerEncodeOnlyWith(hevcNvenc(), encoder("h264", "libx264"));
    server.setInternetUploadMegabitsPerSecond(12);
    failEachPqEncodeAsItStarts(server);

    playback.onCopiedStreamsWithoutSamples(copiedAudioWithoutSamplesIn(encode));

    var sdr = server.snapshotOf(encode, command);
    assertThat(sdr.decisions())
        .extracting(decision -> decision.video().output().videoRange())
        .containsExactly(VideoRange.SDR, VideoRange.PQ, VideoRange.SDR);
    assertThat(sessionOf(sdr).getUploadBudgetCause()).contains(new UploadBudgetCause(12));
    assertThat(sdr.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(sdr.formatChangeCause()).contains(new UploadBudgetCause(11));
  }

  @Test
  @DisplayName(
      "Should take back HDR_NOT_KEPT and its cause only once the copy alone plays when a lower"
          + " variant of the HDR copy fails before its adoption")
  void shouldTakeBackHdrNotKeptOnlyOnceTheCopyAlonePlaysWhenALowerVariantFailsBeforeAdoption() {
    var queueing = new LowerVariantPlayback(laterFormatAttempts::add);
    queueing.startAPlaybackThatLeavesNoRoomForTheNextCopy();
    queueing.getProbes().setDefaultProbe(hevc(CompatibleBase.PQ));
    var viewer = queueing.startAuto(clientThatPlaysEveryRange());
    var encode = accepted(queueing.getPlayback().start(viewer));
    queueing.letTheWorkerEncodeOnlyWith(hevcNvenc(), encoder("h264", "libx264"));
    failEachPqEncodeAsItStarts(queueing);
    queueing.getPlayback().onCopiedStreamsWithoutSamples(copiedAudioWithoutSamplesIn(encode));

    laterFormatAttempts.remove().run();
    var beforeTheCopyAlone = queueing.snapshotOf(encode, viewer);
    queueing.setInternetUploadMegabitsPerSecond(500);
    runEachLaterFormatAttempt();

    var copyAlone = queueing.snapshotOf(encode, viewer);
    assertThat(beforeTheCopyAlone.currentFormatAttempt())
        .isInstanceOf(PlaybackFormatAttempt.Pending.class);
    assertThat(beforeTheCopyAlone.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(beforeTheCopyAlone.formatChangeCause()).contains(new UploadBudgetCause(11));
    assertACopyPlays(copyAlone);
    assertThat(sessionOf(copyAlone).getVideoRange()).isEqualTo(VideoRange.PQ);
    assertThat(copyAlone.formatChange()).isEmpty();
    assertThat(copyAlone.formatChangeCause()).isEmpty();
  }

  // No software encoder continues the PQ encode, so the burned-in subtitle plays in SDR again.
  @Test
  @DisplayName(
      "Should keep HDR_NOT_KEPT and its cause when the hardware encoder of an HDR encode fails"
          + " before its adoption and SDR plays on")
  void shouldKeepHdrNotKeptAndItsCauseWhenTheHardwareEncoderOfHdrFailsBeforeItsAdoption() {
    var burnedIn = burnASubtitleInOverTheBudget();
    server.letTheWorkerEncodeOnlyWith(
        hevcNvenc(), encoder("h264", "libx264", Set.of(VideoEncodeFeature.BURN_IN_PGS)));
    failEachPqEncodeAsItStarts(server);

    playback.onCopiedStreamsWithoutSamples(copiedAudioWithoutSamplesIn(burnedIn));

    var sdr = server.snapshotOf(burnedIn, command);
    assertThat(sdr.decisions())
        .extracting(decision -> decision.video().output().videoRange())
        .containsExactly(VideoRange.SDR, VideoRange.SDR, VideoRange.PQ, VideoRange.SDR);
    assertThat(sessionOf(sdr).getUploadBudgetCause()).isEmpty();
    assertThat(sdr.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(sdr.formatChangeCause()).contains(new UploadBudgetCause(11));
  }

  // The HDR copy starts where the media ends, so no job attempt of it runs (ADR 0064).
  @Test
  @DisplayName(
      "Should keep HDR_NOT_KEPT and its cause when the viewer turns a burned-in subtitle off at the"
          + " media end and on again earlier")
  void shouldKeepHdrNotKeptAndItsCauseWhenASubtitleIsTurnedOffAtTheMediaEndAndOnAgainEarlier() {
    var burnedIn = burnASubtitleInOverTheBudget();

    var atTheEnd =
        accepted(
            playback.switchSubtitleTrack(
                SwitchPlaybackSubtitleTrackCommand.builder()
                    .playbackSessionId(burnedIn.playbackSessionId())
                    .streamSessionId(burnedIn.currentFormatAttempt().streamSessionId())
                    .identity(command.identity())
                    .position(sessionOf(burnedIn).getMediaEnd())
                    .subtitleTrackPosition(OptionalInt.empty())
                    .build()));
    var burnedInEarlier = server.switchSubtitle(atTheEnd, command, OptionalInt.of(0));

    assertThat(sessionOf(atTheEnd).getVideoRange()).isEqualTo(VideoRange.PQ);
    assertThat(sessionOf(atTheEnd).startsAtOrPastMediaEnd()).isTrue();
    assertThat(atTheEnd.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(atTheEnd.formatChangeCause()).contains(new UploadBudgetCause(11));
    assertThat(sessionOf(burnedInEarlier).getVideoRange()).isEqualTo(VideoRange.SDR);
    assertThat(burnedInEarlier.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(burnedInEarlier.formatChangeCause()).contains(new UploadBudgetCause(11));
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

  @Test
  @DisplayName(
      "Should play the copy over the upload budget when the player rejects the encode that replaced"
          + " it, although another encode could start")
  void shouldPlayTheCopyWhenThePlayerRejectsTheEncodeThatReplacedIt() {
    server.letTheWorkerEncodeOnlyWith(encoder("av1", "libsvtav1"), encoder("hevc", "libx265"));
    var encode = accepted(playback.start(command));
    assertThat(codecFamilyOf(encode)).isEqualTo("av1");

    var recovered = server.rejectCurrentFormatAttempt(encode, command);

    assertACopyPlays(recovered);
    assertThat(recovered.formatAttemptCount()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should play the copy over the upload budget when the encode that replaced it failed on every"
          + " worker")
  void shouldPlayTheCopyWhenTheEncodeThatReplacedItFailedOnEveryWorker() {
    var encode = startAnEncodeInPlaceOfACopy();
    var registration = sessionOf(encode).getRegistration();
    var variant = server.runningVariants(registration).getFirst();
    server.loseEachJobAttemptOf(variant);
    workers.markDead(registration.streamSessionId(), variant);

    server.getRig().coordinator().deliver(registration, variant, variant + "/segment0.m4s");

    assertACopyPlays(server.snapshotOf(encode, command));
  }

  // The job attempt stored a video segment, but not the audio segment beside it.
  @Test
  @DisplayName(
      "Should play the copy over the upload budget when an audio segment of the encode that"
          + " replaced it is missing and no worker runs that encode")
  void shouldPlayTheCopyWhenAnAudioSegmentIsMissingAndNoWorkerRunsTheEncode() {
    workers.setDeliversAudioRenditions(true);
    server.getProbes().setDefaultProbe(directPlayableProbeWithAudioIn("eng", "fre"));
    var encode = startAnEncodeInPlaceOfACopy();
    var registration = sessionOf(encode).getRegistration();
    var variant = server.runningVariants(registration).getFirst();
    server.getSegments().addSegment(registration, variant + "/segment0.m4s", new byte[] {1});
    var lostOn = server.loseEachJobAttemptOf(variant);
    workers.markDead(registration.streamSessionId(), variant);

    server.getRig().coordinator().deliverAudioRendition(registration, 1, "segment0.m4s");

    assertThat(lostOn).isNotEmpty();
    assertACopyPlays(server.snapshotOf(encode, command));
  }

  // A player requests no second video segment before it has the first audio segment.
  @Test
  @DisplayName(
      "Should play the copy over the upload budget when the player requests only the encode's audio"
          + " and the worker is full")
  void shouldPlayTheCopyWhenThePlayerRequestsOnlyTheEncodesAudioAndTheWorkerIsFull() {
    var encode = startAnEncodeThatIsLostBeforeItsFirstAudioSegment();
    workers.limitJobSlots(ExecutionTargetId.LOCAL, 0);

    var refused = requestTheFirstAudioSegmentOf(encode);

    assertThat(refused).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertACopyPlays(server.snapshotOf(encode, command));
  }

  // Only a video request stops another viewer's left variant (ADR 0043, ADR 0089).
  @Test
  @DisplayName(
      "Should keep the encode that replaced a copy for its next video request when an audio request"
          + " finds another viewer's left variant on the full worker")
  void shouldKeepTheEncodeForItsNextVideoRequestWhenItsAudioFindsAnotherViewersLeftVariant() {
    var other = startAnotherCopyBesideLowerVariants();
    var registrations = new ArrayList<StreamSessionRegistration>();
    var video = new AtomicReference<SegmentDelivery>();
    var othersVariants = new ArrayList<String>();

    server.switchFrom480pTo360p(
        other,
        () -> {
          var encode = startAnEncodeThatIsLostBeforeItsFirstAudioSegment();
          registrations.add(sessionOf(encode).getRegistration());
          workers.limitJobSlots(ExecutionTargetId.LOCAL, 2);
          requestTheFirstAudioSegmentOf(encode);
          registrations.add(sessionOf(server.snapshotOf(encode, command)).getRegistration());
          storeTheSecondVideoSegmentOfEachStart();
          video.set(requestTheSecondVideoSegmentOf(encode));
          othersVariants.addAll(server.runningVariants(other));
        });

    assertThat(registrations).hasSize(2);
    assertThat(registrations.getLast()).isEqualTo(registrations.getFirst());
    assertThat(video.get()).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(othersVariants).containsExactly("360p");
  }

  // The worker has ended the left variant, and the server has not removed it yet.
  @Test
  @DisplayName(
      "Should keep the encode that replaced a copy when its audio is requested while another"
          + " viewer's left variant stops")
  void shouldKeepTheEncodeWhenItsAudioIsRequestedWhileAnotherViewersLeftVariantStops() {
    var other = startAnotherCopyBesideLowerVariants();
    var othersVariants = new ArrayList<String>();
    var registrations = new ArrayList<StreamSessionRegistration>();

    server.switchFrom480pTo360p(
        other,
        () -> {
          var encode = startAnEncodeThatIsLostBeforeItsFirstAudioSegment();
          registrations.add(sessionOf(encode).getRegistration());
          workers.limitJobSlots(ExecutionTargetId.LOCAL, 1);
          workers.markDead(other.streamSessionId(), "480p");
          othersVariants.addAll(server.runningVariants(other));
          requestTheFirstAudioSegmentOf(encode);
          registrations.add(sessionOf(server.snapshotOf(encode, command)).getRegistration());
        });

    assertThat(othersVariants).containsExactly("360p");
    assertThat(registrations).hasSize(2);
    assertThat(registrations.getLast()).isEqualTo(registrations.getFirst());
  }

  // The other viewer's left variant is a copy, which holds no job slot (ADR 0050).
  @Test
  @DisplayName(
      "Should play the copy over the upload budget when an audio request finds the worker full and"
          + " another viewer left a copy")
  void shouldPlayTheCopyWhenAnAudioRequestFindsTheWorkerFullAndAnotherViewerLeftACopy() {
    var other = startAnotherCopyBesideLowerVariants();
    var copy = StreamSession.defaultVariant();
    var rig = server.getRig();
    server.getSegments().addSegment(other, "segment0.m4s", new byte[] {1});
    rig.coordinator().deliver(other, copy, "segment0.m4s");
    rig.lifecycle().prepareRequestedVariant(other, "720p", "720p/segment1.m4s");
    var encode = startAnEncodeThatIsLostBeforeItsFirstAudioSegment();
    workers.limitJobSlots(ExecutionTargetId.LOCAL, 1);

    requestTheFirstAudioSegmentOf(encode);

    assertThat(server.runningVariants(other)).containsExactly(copy, "720p");
    assertACopyPlays(server.snapshotOf(encode, command));
  }

  // The server stops a left variant only while the variant that replaces it runs (ADR 0089).
  @Test
  @DisplayName(
      "Should play the copy over the upload budget when an audio request finds the worker full and"
          + " another viewer's switch lost its new variant")
  void shouldPlayTheCopyWhenAnAudioRequestFindsTheWorkerFullAndAnotherViewersSwitchFailed() {
    var other = startAnotherCopyBesideLowerVariants();
    var othersVariants = new ArrayList<String>();
    var playing = new AtomicReference<PlaybackSessionSnapshot>();

    server.switchFrom480pTo360p(
        other,
        () -> {
          var encode = startAnEncodeThatIsLostBeforeItsFirstAudioSegment();
          workers.limitJobSlots(ExecutionTargetId.LOCAL, 1);
          workers.markDead(other.streamSessionId(), "360p");
          othersVariants.addAll(server.runningVariants(other));
          requestTheFirstAudioSegmentOf(encode);
          playing.set(server.snapshotOf(encode, command));
        });

    assertThat(othersVariants).containsExactly("480p");
    assertACopyPlays(playing.get());
  }

  // Only the second worker offers the encode's encoder, and the left variant runs on the first.
  @Test
  @DisplayName(
      "Should play the copy over the upload budget when an audio request finds its worker full and"
          + " another viewer's left variant runs on a worker that cannot run the encode")
  void shouldPlayTheCopyWhenAnotherViewersLeftVariantRunsOnAWorkerThatCannotRunTheEncode() {
    var second = new ExecutionTargetId("second-worker");
    var other = startAnotherCopyBesideLowerVariants();
    var othersVariants = new ArrayList<String>();
    var playing = new AtomicReference<PlaybackSessionSnapshot>();

    server.switchFrom480pTo360p(
        other,
        () -> {
          var encode = startAnEncodeThatIsLostBeforeItsFirstAudioSegment();
          workers.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, second));
          workers.setTargetEncoders(ExecutionTargetId.LOCAL, List.of());
          workers.setTargetEncoders(second, List.of(encoder("av1", "libsvtav1")));
          workers.limitJobSlots(second, 0);
          othersVariants.addAll(server.runningVariants(other));
          requestTheFirstAudioSegmentOf(encode);
          playing.set(server.snapshotOf(encode, command));
        });

    assertThat(othersVariants).containsExactly("480p", "360p");
    assertACopyPlays(playing.get());
  }

  // The stream session's own left variant ended too, so stopping it makes no room.
  @Test
  @DisplayName(
      "Should play the copy over the upload budget when an audio request finds the worker full after"
          + " both variants of the encode's own switch were lost")
  void shouldPlayTheCopyWhenAnAudioRequestFindsNoRoomAfterBothVariantsOfItsSwitchWereLost() {
    workers.setDeliversAudioRenditions(true);
    server.getProbes().setDefaultProbe(directPlayableProbeWithAudioIn("eng", "fre"));
    var encode = startAnEncodeInPlaceOfACopy();
    var registration = sessionOf(encode).getRegistration();
    var rig = server.getRig();
    rig.lifecycle().prepareRequestedVariant(registration, "480p", "480p/segment0.m4s");
    server.getSegments().addSegment(registration, "480p/segment0.m4s", new byte[] {1});
    rig.coordinator().deliver(registration, "480p", "480p/segment0.m4s");
    rig.lifecycle().prepareRequestedVariant(registration, "360p", "360p/segment1.m4s");
    var duringTheSwitch = server.runningVariants(registration);
    workers.limitJobSlots(ExecutionTargetId.LOCAL, 0);
    duringTheSwitch.forEach(variant -> workers.markDead(registration.streamSessionId(), variant));

    requestTheFirstAudioSegmentOf(encode);

    assertThat(duringTheSwitch).containsExactly("480p", "360p");
    assertACopyPlays(server.snapshotOf(encode, command));
  }

  // The player switched to a variant that no worker started. Its video request then finds no room.
  @Test
  @DisplayName(
      "Should leave the encode that replaced a copy to the video request when an audio request finds"
          + " the requested variant not started")
  void shouldLeaveTheEncodeToTheVideoRequestWhenAnAudioRequestFindsTheVariantNotStarted() {
    var encode = startAnEncodeThatIsLostBeforeItsFirstAudioSegment();
    var registration = sessionOf(encode).getRegistration();
    workers.limitJobSlots(ExecutionTargetId.LOCAL, 0);
    var rig = server.getRig();
    rig.lifecycle().prepareRequestedVariant(registration, "360p", "360p/segment1.m4s");

    requestTheFirstAudioSegmentOf(encode);
    var afterTheAudioRequest = server.snapshotOf(encode, command);
    rig.coordinator().deliver(registration, "360p", "360p/segment1.m4s");

    assertThat(sessionOf(afterTheAudioRequest).getRegistration()).isEqualTo(registration);
    assertACopyPlays(server.snapshotOf(encode, command));
  }

  // The request opens its segment before the replacement job attempt, after that one failed, and
  // once more for its answer.
  @Test
  @DisplayName(
      "Should keep the encode that replaced a copy when its audio segment is stored just after the"
          + " encode failed on every worker")
  void shouldKeepTheEncodeWhenItsAudioSegmentIsStoredJustAfterEveryWorkerFailed() {
    workers.setDeliversAudioRenditions(true);
    server.getProbes().setDefaultProbe(directPlayableProbeWithAudioIn("eng", "fre"));
    var encode = startAnEncodeInPlaceOfACopy();
    var registration = sessionOf(encode).getRegistration();
    var variant = server.runningVariants(registration).getFirst();
    var lostOn = server.loseEachJobAttemptOf(variant);
    workers.markDead(registration.streamSessionId(), variant);
    var segments = server.getSegments();
    Runnable storeTheSegment =
        () -> segments.addSegment(registration, "audio/1/segment0.m4s", new byte[] {1});
    segments.afterNextMiss(
        () -> segments.afterNextMiss(() -> segments.beforeNextOpen(storeTheSegment)));

    var delivery =
        server.getRig().coordinator().deliverAudioRendition(registration, 1, "segment0.m4s");

    assertThat(lostOn).isNotEmpty();
    assertThat(sessionOf(encode).getVariantHandle(variant).orElseThrow().status())
        .isEqualTo(TranscodeStatus.FAILED);
    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(sessionOf(server.snapshotOf(encode, command)).getRegistration())
        .isEqualTo(registration);
  }

  // The encode copies the audio, so the report names no failure of the copied video.
  @Test
  @DisplayName(
      "Should encode in place of the copy again when the encode's copied audio delivers no sample")
  void shouldEncodeInPlaceOfTheCopyAgainWhenTheEncodesCopiedAudioDeliversNoSample() {
    var encode = startAnEncodeInPlaceOfACopy();

    playback.onCopiedStreamsWithoutSamples(copiedAudioWithoutSamplesIn(encode));

    var again = server.snapshotOf(encode, command);
    assertThat(sessionOf(again).getRegistration())
        .isNotEqualTo(sessionOf(encode).getRegistration());
    assertThat(sessionOf(again).getUploadBudgetCause()).isPresent();
  }

  // The player's request reads the failure before the worker's report arrives.
  @Test
  @DisplayName(
      "Should encode in place of the copy again when a segment request ends before the encode's audio"
          + " without samples is reported")
  void shouldEncodeInPlaceOfTheCopyAgainWhenASegmentRequestEndsBeforeTheAudioIsReported() {
    var encode = startAnEncodeInPlaceOfACopy();
    var registration = sessionOf(encode).getRegistration();
    var variant = server.runningVariants(registration).getFirst();
    workers.failTerminally(registration, variant, TranscodeFailure.COPIED_STREAMS_WITHOUT_SAMPLES);

    var refused =
        server.getRig().coordinator().deliver(registration, variant, variant + "/segment0.m4s");
    playback.onCopiedStreamsWithoutSamples(copiedAudioWithoutSamplesIn(encode));

    assertThat(refused).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    var again = server.snapshotOf(encode, command);
    assertThat(sessionOf(again).getRegistration()).isNotEqualTo(registration);
    assertThat(sessionOf(again).getUploadBudgetCause()).isPresent();
  }

  // This server instance counts only its own job attempts, so it sees a free job slot.
  @Test
  @DisplayName(
      "Should play the copy over the upload budget when another server instance's encodes fill the"
          + " worker")
  void shouldPlayTheCopyWhenAnotherInstancesEncodesFillTheWorker() {
    workers.limitEncodes(ExecutionTargetId.LOCAL, 0);
    var encode = startAnEncodeInPlaceOfACopy();
    var registration = sessionOf(encode).getRegistration();
    var variant = startedVariantOf(encode);

    server.getRig().coordinator().deliver(registration, variant, variant + "/init.mp4");

    assertACopyPlays(server.snapshotOf(encode, command));
  }

  @Test
  @DisplayName(
      "Should play the copy over the upload budget when a paused player returns on another variant"
          + " and no job slot is free for it")
  void shouldPlayTheCopyWhenAPausedPlayerReturnsOnAnotherVariantWithoutAFreeSlot() {
    var encode = startAnEncodeInPlaceOfACopy();
    var registration = sessionOf(encode).getRegistration();
    var played = server.runningVariants(registration).getFirst();
    server.getSegments().addSegment(registration, played + "/segment0.m4s", new byte[] {1});
    var coordinator = server.getRig().coordinator();
    coordinator.deliver(registration, played, played + "/segment0.m4s");
    var lifecycle = server.getRig().lifecycle();
    assertThat(lifecycle.suspendIfLastAccessedBefore(registration, Instant.MAX)).isTrue();
    workers.limitJobSlots(0);

    coordinator.deliver(registration, "360p", "360p/segment5.m4s");

    assertACopyPlays(server.snapshotOf(encode, command));
  }

  @ParameterizedTest
  @EnumSource
  @DisplayName(
      "Should keep the running encode that replaced a copy when no worker runs another variant that"
          + " the player prepares before its first media segment")
  void shouldKeepTheRunningEncodeWhenNoWorkerRunsAnotherVariantThatThePlayerPrepares(
      MissingWorker missing) {
    var encode = startAnEncodeInPlaceOfACopy();
    var registration = sessionOf(encode).getRegistration();
    var running = server.runningVariants(registration);
    missing.leaveNoWorkerFor360p(server);

    server.getRig().coordinator().deliver(registration, "360p", "360p/init.mp4");

    assertThat(running).hasSize(1).doesNotContain("360p");
    assertThat(sessionOf(server.snapshotOf(encode, command)).getRegistration())
        .isEqualTo(registration);
    assertThat(server.runningVariants(registration)).isEqualTo(running);
  }

  private enum MissingWorker {
    REFUSES_THE_START {
      @Override
      void leaveNoWorkerFor360p(LowerVariantPlayback server) {
        server.getWorkers().failUntargetedStarts();
      }
    },
    IS_FULL_OF_ANOTHER_INSTANCES_ENCODES {
      @Override
      void leaveNoWorkerFor360p(LowerVariantPlayback server) {
        server.getWorkers().limitEncodes(ExecutionTargetId.LOCAL, 1);
      }
    },
    FAILS_EACH_JOB_ATTEMPT {
      @Override
      void leaveNoWorkerFor360p(LowerVariantPlayback server) {
        server.loseEachJobAttemptOf("360p");
      }
    };

    abstract void leaveNoWorkerFor360p(LowerVariantPlayback server);
  }

  @Test
  @DisplayName(
      "Should keep the encode that replaced a copy when no job slot is free for another variant and"
          + " its first variant has stored the same initialization segment")
  void shouldKeepTheEncodeWhenNoSlotIsFreeForAnotherVariantAndItsFirstOneHasStoredTheSameInit() {
    var encode = startAnEncodeInPlaceOfACopy();
    var registration = sessionOf(encode).getRegistration();
    var finished = server.runningVariants(registration).getFirst();
    server.getSegments().addSegment(registration, finished + "/init.mp4", new byte[] {1});
    completeTheRunningVariantOf(encode);
    workers.limitJobSlots(0);

    server.getRig().coordinator().deliver(registration, "360p", "360p/init.mp4");

    assertThat(server.runningVariants(registration)).isEmpty();
    assertThat(sessionOf(server.snapshotOf(encode, command)).getRegistration())
        .isEqualTo(registration);
  }

  // The finished job attempt started past this segment, so it never stored it.
  @Test
  @DisplayName(
      "Should play the copy over the upload budget when the player seeks to before the start of the"
          + " finished encode that replaced it and no job slot is free")
  void shouldPlayTheCopyWhenThePlayerSeeksToBeforeTheFinishedEncodeAndNoSlotIsFree() {
    var burnedIn = burnASubtitleInOverTheBudget();
    var encode = server.switchSubtitle(burnedIn, command, OptionalInt.empty());
    assertThat(sessionOf(encode).getUploadBudgetCause()).isPresent();
    var registration = sessionOf(encode).getRegistration();
    var variant = server.runningVariants(registration).getFirst();
    var handle = sessionOf(encode).getVariantHandle(variant).orElseThrow();
    assertThat(handle.startSequenceNumber()).isPositive();
    completeTheRunningVariantOf(encode);
    workers.limitJobSlots(0);

    server.getRig().coordinator().deliver(registration, variant, variant + "/segment0.m4s");

    assertACopyPlays(server.snapshotOf(encode, command));
  }

  // The request opens its segment before the replacement job attempt, after that one failed, and
  // once more for its answer.
  @Test
  @DisplayName(
      "Should deliver the segment and keep the encode that replaced a copy when the segment is"
          + " stored just after its variant failed on every worker")
  void shouldDeliverTheSegmentAndKeepTheEncodeWhenItIsStoredJustAfterEveryWorkerFailed() {
    var encode = startAnEncodeInPlaceOfACopy();
    var registration = sessionOf(encode).getRegistration();
    var variant = server.runningVariants(registration).getFirst();
    var segment = variant + "/segment0.m4s";
    server.loseEachJobAttemptOf(variant);
    workers.markDead(registration.streamSessionId(), variant);
    var segments = server.getSegments();
    Runnable storeTheSegment = () -> segments.addSegment(registration, segment, new byte[] {1});
    segments.afterNextMiss(
        () -> segments.afterNextMiss(() -> segments.beforeNextOpen(storeTheSegment)));

    var delivery = server.getRig().coordinator().deliver(registration, variant, segment);

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(sessionOf(encode).getVariantHandle(variant).orElseThrow().status())
        .isEqualTo(TranscodeStatus.FAILED);
    assertThat(sessionOf(server.snapshotOf(encode, command)).getRegistration())
        .isEqualTo(registration);
  }

  // The player can switch back, because its earlier variant still runs.
  @Test
  @DisplayName(
      "Should keep the encode that replaced a copy when the variant that the player switches to"
          + " fails on every worker and the earlier variant still runs")
  void shouldKeepTheEncodeWhenASwitchFailsOnEveryWorkerAndTheEarlierVariantStillRuns() {
    var encode = startAnEncodeInPlaceOfACopy();
    var registration = sessionOf(encode).getRegistration();
    var played = server.runningVariants(registration).getFirst();
    server.getSegments().addSegment(registration, played + "/segment0.m4s", new byte[] {1});
    var coordinator = server.getRig().coordinator();
    coordinator.deliver(registration, played, played + "/segment0.m4s");
    var lostOn = server.loseEachJobAttemptOf("360p");

    coordinator.deliver(registration, "360p", "360p/segment1.m4s");

    assertThat(lostOn).isNotEmpty();
    assertThat(sessionOf(server.snapshotOf(encode, command)).getRegistration())
        .isEqualTo(registration);
    assertThat(server.runningVariants(registration)).containsExactly(played);
  }

  // The switch gave up the finished variant's job attempt, and its segments stay stored.
  @Test
  @DisplayName(
      "Should keep the encode that replaced a copy when the variant that the player switches to"
          + " fails on every worker and the finished one has stored the same segment")
  void shouldKeepTheEncodeWhenASwitchFailsAndTheFinishedVariantHasStoredTheSameSegment() {
    var encode = startAnEncodeInPlaceOfACopy();
    var registration = sessionOf(encode).getRegistration();
    var finished = server.runningVariants(registration).getFirst();
    var segments = server.getSegments();
    segments.addSegment(registration, finished + "/segment0.m4s", new byte[] {1});
    segments.addSegment(registration, finished + "/segment1.m4s", new byte[] {1});
    var coordinator = server.getRig().coordinator();
    coordinator.deliver(registration, finished, finished + "/segment0.m4s");
    completeTheRunningVariantOf(encode);
    var lostOn = server.loseEachJobAttemptOf("360p");

    coordinator.deliver(registration, "360p", "360p/segment1.m4s");

    assertThat(lostOn).isNotEmpty();
    assertThat(server.runningVariants(registration)).isEmpty();
    assertThat(sessionOf(server.snapshotOf(encode, command)).getRegistration())
        .isEqualTo(registration);
  }

  // A worker can still run the requested variant again, so the encode can go on.
  @Test
  @DisplayName(
      "Should keep the encode that replaced a copy when a variant that the player left fails on"
          + " every worker while the requested variant waits for recovery")
  void shouldKeepTheEncodeWhenALeftVariantFailsWhileTheRequestedOneWaitsForRecovery() {
    var encode = startAnEncodeInPlaceOfACopy();
    var registration = sessionOf(encode).getRegistration();
    var left = server.runningVariants(registration).getFirst();
    server.getRig().lifecycle().prepareRequestedVariant(registration, "360p", "360p/segment0.m4s");
    workers.markDead(registration.streamSessionId(), "360p");
    var lostOn = server.loseEachJobAttemptOf(left);

    server.getRig().coordinator().deliver(registration, left, left + "/init.mp4");

    assertThat(lostOn).isNotEmpty();
    assertThat(server.runningVariants(registration)).isEmpty();
    assertThat(sessionOf(server.snapshotOf(encode, command)).getRegistration())
        .isEqualTo(registration);
  }

  // Without a worker, the copy could not start either.
  @Test
  @DisplayName("Should keep the encode that replaced a copy when no worker is connected")
  void shouldKeepTheEncodeThatReplacedACopyWhenNoWorkerIsConnected() {
    var encode = startAnEncodeInPlaceOfACopy();
    var registration = sessionOf(encode).getRegistration();
    var variant = server.runningVariants(registration).getFirst();
    workers.markDead(registration.streamSessionId(), variant);
    workers.setExecutionTargets(List.of());
    workers.setVerifiedVideoCodecFamiliesByWorker(List.of());

    server.getRig().coordinator().deliver(registration, variant, variant + "/segment0.m4s");

    assertThat(sessionOf(server.snapshotOf(encode, command)).getRegistration())
        .isEqualTo(registration);
  }

  @Test
  @DisplayName(
      "Should play the copy over the upload budget when the worker's output does not match the"
          + " encode that replaced it")
  void shouldPlayTheCopyWhenTheOutputDoesNotMatchTheEncodeThatReplacedIt() {
    var encode = startAnEncodeInPlaceOfACopy();
    var registration = sessionOf(encode).getRegistration();
    var variant = server.runningVariants(registration).getFirst();

    playback.onTerminalTranscodeFailure(
        terminalFailure(registration, variant, TranscodeFailure.OUTPUT_MISMATCH));

    assertACopyPlays(server.snapshotOf(encode, command));
  }

  @Test
  @DisplayName(
      "Should play the copy over the upload budget when the hardware encoder of the encode that"
          + " replaced it fails and no software encoder can continue")
  void shouldPlayTheCopyWhenNoSoftwareEncoderContinuesTheEncodeThatReplacedIt() {
    server.letTheWorkerEncodeOnlyWith(av1Nvenc());
    var encode = accepted(playback.start(command));

    failTheHardwareEncoderOf(encode);

    assertACopyPlays(server.snapshotOf(encode, command));
  }

  @Test
  @DisplayName(
      "Should keep the new track and play its copy when no software encoder continues the encode"
          + " that a subtitle switch started in place of that copy")
  void shouldKeepTheNewTrackAndPlayItsCopyWhenNoSoftwareEncoderContinuesTheSwitchsEncode() {
    server.letTheWorkerEncodeOnlyWith(h264Nvenc());
    server.getProbes().setDefaultProbe(withAnImageTrack(hevc(CompatibleBase.PQ)));
    var encode = accepted(playback.start(command));
    var burnedIn = server.switchSubtitle(encode, command, OptionalInt.of(0));
    var switched = server.switchSubtitle(burnedIn, command, OptionalInt.empty());
    assertThat(sessionOf(switched).getUploadBudgetCause()).isPresent();

    failTheHardwareEncoderOf(switched);

    var after = server.snapshotOf(switched, command);
    assertACopyPlays(after);
    assertThat(after.trackSwitchFailure()).isEmpty();
  }

  // Only the AV1 encoders burn a subtitle in, and only the H.265 encoder writes PQ.
  @Test
  @DisplayName(
      "Should encode in the copy's HDR in another codec family when a subtitle that a software"
          + " continuation burned in is turned off")
  void shouldEncodeInTheCopysHdrWhenASubtitleThatASoftwareContinuationBurnedInIsTurnedOff() {
    var burnsIn = Set.of(VideoEncodeFeature.BURN_IN_PGS);
    var writesPq = EnumSet.complementOf(EnumSet.of(VideoEncodeFeature.BURN_IN_PGS));
    server.letTheWorkerEncodeOnlyWith(av1Nvenc(burnsIn), x265(writesPq));
    workers.setTargetSoftwareEncoders(
        ExecutionTargetId.LOCAL, List.of(encoder("av1", "libsvtav1", burnsIn)));
    server
        .getProbes()
        .setDefaultProbe(withAnImageTrack(dolbyVisionSource(DolbyVisionProfile.PROFILE_8_1)));
    var encode = accepted(playback.start(command));
    var burnedIn = server.switchSubtitle(encode, command, OptionalInt.of(0));
    failTheHardwareEncoderOf(burnedIn);
    var continued = server.snapshotOf(burnedIn, command);
    assertThat(codecFamilyOf(continued)).isEqualTo("av1");
    assertThat(sessionOf(continued).getTranscodeDecision().softwareEncoder()).isTrue();

    var switched = server.switchSubtitle(continued, command, OptionalInt.empty());

    assertThat(codecFamilyOf(switched)).isEqualTo("hevc");
    assertThat(sessionOf(switched).getVideoRange()).isEqualTo(VideoRange.PQ);
  }

  @Test
  @DisplayName(
      "Should play the copy over the upload budget when the player rejects the software"
          + " continuation of the encode that replaced it")
  void shouldPlayTheCopyWhenThePlayerRejectsTheSoftwareContinuationOfTheEncode() {
    server.letTheWorkerEncodeOnlyWith(av1Nvenc());
    workers.setTargetSoftwareEncoders(
        ExecutionTargetId.LOCAL, List.of(encoder("av1", "libsvtav1")));
    var encode = accepted(playback.start(command));
    failTheHardwareEncoderOf(encode);
    var continued = server.snapshotOf(encode, command);
    assertThat(codecFamilyOf(continued)).isEqualTo("av1");
    assertThat(sessionOf(continued).getTranscodeDecision().softwareEncoder()).isTrue();

    var recovered = server.rejectCurrentFormatAttempt(continued, command);

    assertACopyPlays(recovered);
  }

  // Without a software encoder, the hardware encoder's failure says nothing about the codec family.
  @Test
  @DisplayName(
      "Should burn a subtitle in with the codec family of the encode that replaced a copy when a"
          + " software encoder connects after the hardware encoder failed")
  void shouldBurnASubtitleInWithTheSameCodecFamilyWhenASoftwareEncoderConnectsLater() {
    server.letTheWorkerEncodeOnlyWith(h264Nvenc());
    server.getProbes().setDefaultProbe(withAnImageTrack(hevc(CompatibleBase.PQ)));
    var encode = accepted(playback.start(command));
    assertThat(codecFamilyOf(encode)).isEqualTo("h264");
    failTheHardwareEncoderOf(encode);
    var copy = server.snapshotOf(encode, command);
    assertACopyPlays(copy);
    workers.setTargetSoftwareEncoders(
        ExecutionTargetId.LOCAL,
        List.of(encoder("h264", "libx264", Set.of(VideoEncodeFeature.BURN_IN_PGS))));

    var burnedIn = server.switchSubtitle(copy, command, OptionalInt.of(0));

    assertThat(codecFamilyOf(burnedIn)).isEqualTo("h264");
  }

  // The playback session does not hold the software continuation yet when the worker reports it.
  @Test
  @DisplayName(
      "Should play the copy over the upload budget when the software continuation of the encode that"
          + " replaced it fails before the playback session adopts it")
  void shouldPlayTheCopyWhenTheSoftwareContinuationFailsBeforeItsAdoption() {
    var queueing = serverThatContinuesAv1InSoftware();
    var viewer = queueing.startAuto(clientThatPlaysEveryRange());
    var encode = accepted(queueing.getPlayback().start(viewer));
    var reported = new ArrayList<StreamSessionRegistration>();
    queueing
        .getWorkers()
        .afterEachStart(started -> {
          if (started.transcodeDecision().softwareEncoder()) {
            reported.add(started.registration());
            queueing
                .getPlayback()
                .onTerminalTranscodeFailure(
                    terminalFailure(
                        started.registration(),
                        started.variantLabel(),
                        TranscodeFailure.OUTPUT_MISMATCH));
          }
        });

    failTheHardwareEncoderOf(queueing, encode);
    runEachLaterFormatAttempt();

    assertThat(reported).hasSize(1);
    assertACopyPlays(queueing.snapshotOf(encode, viewer));
  }

  @Test
  @DisplayName(
      "Should play the copy over the upload budget when the worker also reports the software"
          + " continuation that the player rejected")
  void shouldPlayTheCopyWhenTheWorkerAlsoReportsTheSoftwareContinuationThatThePlayerRejected() {
    var queueing = serverThatContinuesAv1InSoftware();
    var viewer = queueing.startAuto(clientThatPlaysEveryRange());
    var encode = accepted(queueing.getPlayback().start(viewer));
    failTheHardwareEncoderOf(queueing, encode);
    runEachLaterFormatAttempt();
    var continued = queueing.snapshotOf(encode, viewer);
    var registration = sessionOf(continued).getRegistration();
    var variant = queueing.runningVariants(registration).getFirst();
    var beforeTheCopyStarts = queueing.rejectCurrentFormatAttempt(continued, viewer);
    assertThat(beforeTheCopyStarts.currentFormatAttempt())
        .isInstanceOf(PlaybackFormatAttempt.Pending.class);

    queueing
        .getPlayback()
        .onTerminalTranscodeFailure(
            terminalFailure(registration, variant, TranscodeFailure.OUTPUT_MISMATCH));
    runEachLaterFormatAttempt();

    assertACopyPlays(queueing.snapshotOf(encode, viewer));
  }

  // The switch's next segment request reports the missing worker again.
  @Test
  @DisplayName(
      "Should complete a track switch when no worker runs the encode that it starts beside what"
          + " plays")
  void shouldCompleteATrackSwitchWhenNoWorkerRunsTheEncodeThatItStartsBesideWhatPlays() {
    var playing = playACopyThatNoLongerFitsTheBudget();
    var reported = new ArrayList<StreamSessionRegistration>();
    workers.afterEachStart(started -> {
      reported.add(started.registration());
      playback.onRequestedVariantWithoutAWorker(
          RequestedVariantWithoutAWorkerEvent.builder()
              .registration(started.registration())
              .variantLabel(started.variantLabel())
              .build());
    });

    var switched = accepted(playback.switchAudioTrack(toTheFrenchTrackOf(playing)));

    assertThat(sessionOf(switched).getUploadBudgetCause()).contains(new UploadBudgetCause(11));
    assertThat(reported).containsExactly(sessionOf(switched).getRegistration());
    assertThat(switched.trackSwitchFailure()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should play the copy of the new track over the upload budget after the encode that replaced"
          + " a copy failed")
  void shouldPlayTheCopyOfTheNewTrackAfterTheEncodeThatReplacedACopyFailed() {
    var burnsIn = Set.of(VideoEncodeFeature.BURN_IN_PGS);
    server.letTheWorkerEncodeOnlyWith(
        encoder("av1", "libsvtav1", burnsIn), encoder("h264", "libx264", burnsIn));
    server.getProbes().setDefaultProbe(withAnImageTrack(hevc(CompatibleBase.PQ)));
    var encode = accepted(playback.start(command));
    var copy = server.rejectCurrentFormatAttempt(encode, command);
    var burnedIn = server.switchSubtitle(copy, command, OptionalInt.of(0));
    assertThat(sessionOf(burnedIn).getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();

    var switched = server.switchSubtitle(burnedIn, command, OptionalInt.empty());

    assertACopyPlays(server.snapshotOf(switched, command));
  }

  // The burned-in subtitle replaces the encode, whose failure arrives just before its end.
  @ParameterizedTest
  @EnumSource
  @DisplayName(
      "Should play the copy over the upload budget after a track switch when the encode that"
          + " replaced a copy failed as the switch replaced it")
  void shouldPlayTheCopyAfterASwitchWhenTheEncodeThatReplacedACopyFailedLate(LateFailure failure) {
    var burnsIn = Set.of(VideoEncodeFeature.BURN_IN_PGS);
    server.letTheWorkerEncodeOnlyWith(
        encoder("av1", "libsvtav1", burnsIn), encoder("h264", "libx264", burnsIn));
    server.getProbes().setDefaultProbe(withAnImageTrack(hevc(CompatibleBase.PQ)));
    var encode = accepted(playback.start(command));
    assertThat(codecFamilyOf(encode)).isEqualTo("h264");
    var registration = sessionOf(encode).getRegistration();
    server.getStreamSessions().beforeNextRemoval(() -> failure.arrive(playback, registration));
    var burnedIn = server.switchSubtitle(encode, command, OptionalInt.of(0));

    var switched = server.switchSubtitle(burnedIn, command, OptionalInt.empty());

    assertACopyPlays(server.snapshotOf(switched, command));
  }

  private enum LateFailure {
    THE_OUTPUT_DOES_NOT_MATCH {
      @Override
      void arrive(PlaybackSessionService playback, StreamSessionRegistration registration) {
        playback.onTerminalTranscodeFailure(
            terminalFailure(registration, "480p", TranscodeFailure.OUTPUT_MISMATCH));
      }
    },
    NO_WORKER_RUNS_IT {
      @Override
      void arrive(PlaybackSessionService playback, StreamSessionRegistration registration) {
        playback.onRequestedVariantWithoutAWorker(
            RequestedVariantWithoutAWorkerEvent.builder()
                .registration(registration)
                .variantLabel("480p")
                .build());
      }
    };

    abstract void arrive(PlaybackSessionService playback, StreamSessionRegistration registration);
  }

  @Test
  @DisplayName(
      "Should encode in place of the copy again after a track switch when the earlier encode's"
          + " copied audio without samples is reported late")
  void shouldEncodeInPlaceOfTheCopyAgainWhenTheEarlierEncodesAudioWithoutSamplesIsReportedLate() {
    var burnsIn = Set.of(VideoEncodeFeature.BURN_IN_PGS);
    server.letTheWorkerEncodeOnlyWith(encoder("h264", "libx264", burnsIn));
    server.getProbes().setDefaultProbe(withAnImageTrack(hevc(CompatibleBase.PQ)));
    var encode = accepted(playback.start(command));
    assertThat(sessionOf(encode).getUploadBudgetCause()).isPresent();
    assertThat(audioModeOf(encode)).isEqualTo(AudioMode.COPY);
    var burnedIn = server.switchSubtitle(encode, command, OptionalInt.of(0));
    playback.onCopiedStreamsWithoutSamples(copiedAudioWithoutSamplesIn(encode));

    var switched = server.switchSubtitle(burnedIn, command, OptionalInt.empty());

    assertThat(audioModeOf(switched)).isEqualTo(AudioMode.TRANSCODE);
    assertThat(sessionOf(switched).getUploadBudgetCause()).isPresent();
  }

  @Test
  @DisplayName(
      "Should play the copy over the upload budget when the viewer repeats a track switch whose"
          + " encode in place of that copy failed")
  void shouldPlayTheCopyWhenTheViewerRepeatsATrackSwitchWhoseEncodeInPlaceOfItFailed() {
    var burnedIn = burnASubtitleInOverTheBudget();
    var switched = server.switchSubtitle(burnedIn, command, OptionalInt.empty());
    assertThat(sessionOf(switched).getUploadBudgetCause()).isPresent();
    playback.onTerminalTranscodeFailure(outputMismatchOf(sessionOf(switched).getRegistration()));
    var returned = server.snapshotOf(switched, command);
    assertThat(returned.trackSwitchFailure()).contains(SwitchedTrack.SUBTITLE);

    var repeated = server.switchSubtitle(returned, command, OptionalInt.empty());

    assertACopyPlays(server.snapshotOf(repeated, command));
  }

  @Test
  @DisplayName(
      "Should encode in place of the copy over the upload budget again when a track switch's encode"
          + " that replaced no copy failed")
  void shouldEncodeInPlaceOfTheCopyAgainWhenATrackSwitchsEncodeThatReplacedNoCopyFailed() {
    var burnedIn = burnASubtitleInOverTheBudget();

    playback.onTerminalTranscodeFailure(outputMismatchOf(sessionOf(burnedIn).getRegistration()));

    var returned = server.snapshotOf(burnedIn, command);
    assertThat(returned.trackSwitchFailure()).contains(SwitchedTrack.SUBTITLE);
    assertThat(sessionOf(returned).getUploadBudgetCause()).isPresent();
  }

  // The second switch replaces the first one's encode before its first media segment.
  @Test
  @DisplayName(
      "Should play the copy over the upload budget when a track switch's encode in place of a copy"
          + " fails as the next switch replaces it")
  void shouldPlayTheCopyWhenATrackSwitchsEncodeInPlaceOfACopyFailsAsTheNextSwitchReplacesIt() {
    var burnedIn = burnASubtitleInOverTheBudget();
    var switched = server.switchSubtitle(burnedIn, command, OptionalInt.empty());
    assertThat(sessionOf(switched).getUploadBudgetCause()).isPresent();
    var registration = sessionOf(switched).getRegistration();
    server
        .getStreamSessions()
        .beforeNextRemoval(
            () -> playback.onTerminalTranscodeFailure(outputMismatchOf(registration)));
    var burnedInAgain = server.switchSubtitle(switched, command, OptionalInt.of(0));

    var switchedAgain = server.switchSubtitle(burnedInAgain, command, OptionalInt.empty());

    assertACopyPlays(server.snapshotOf(switchedAgain, command));
  }

  @Test
  @DisplayName(
      "Should play the copy of the new track over the upload budget when the viewer repeats a"
          + " switch whose encode failed beside what plays")
  void shouldPlayTheCopyWhenTheViewerRepeatsASwitchWhoseEncodeFailedBesideWhatPlays() {
    var playing = playACopyThatNoLongerFitsTheBudget();
    var causes = new ArrayList<Optional<UploadBudgetCause>>();
    workers.afterEachStart(started -> {
      if (causes.isEmpty()) {
        var registration = started.registration();
        causes.add(
            server
                .getStreamSessions()
                .find(registration)
                .flatMap(StreamSession::getUploadBudgetCause));
        playback.onTerminalTranscodeFailure(outputMismatchOf(registration));
      }
    });
    assertThat(playback.switchAudioTrack(toTheFrenchTrackOf(playing)))
        .isInstanceOf(Outcome.Rejected.class);

    var switched = accepted(playback.switchAudioTrack(toTheFrenchTrackOf(playing)));

    assertThat(causes).containsExactly(Optional.of(new UploadBudgetCause(11)));
    assertThat(sessionOf(switched).getRegistration())
        .isNotEqualTo(sessionOf(playing).getRegistration());
    assertACopyPlays(switched);
  }

  @Test
  @DisplayName(
      "Should keep the new track and play its copy when no worker runs the encode that a subtitle"
          + " switch started in place of that copy")
  void shouldKeepTheNewTrackWhenNoWorkerRunsTheEncodeThatASwitchStartedInPlaceOfItsCopy() {
    server.letTheWorkerEncodeOnlyWith(
        encoder("h264", "libx264", Set.of(VideoEncodeFeature.BURN_IN_PGS)));
    server.getProbes().setDefaultProbe(withAnImageTrack(hevc(CompatibleBase.PQ)));
    var encode = accepted(playback.start(command));
    var burnedIn = server.switchSubtitle(encode, command, OptionalInt.of(0));
    var switched = server.switchSubtitle(burnedIn, command, OptionalInt.empty());
    assertThat(codecFamilyOf(switched)).isEqualTo("h264");
    var registration = sessionOf(switched).getRegistration();
    var variant = server.runningVariants(registration).getFirst();
    server.loseEachJobAttemptOf(variant);
    workers.markDead(registration.streamSessionId(), variant);

    server.getRig().coordinator().deliver(registration, variant, variant + "/segment0.m4s");

    var after = server.snapshotOf(switched, command);
    assertACopyPlays(after);
    assertThat(after.trackSwitchFailure()).isEmpty();
  }

  @Test
  @DisplayName("Should end playback when the copy fails after the encode that replaced it failed")
  void shouldEndPlaybackWhenTheCopyFailsAfterTheEncodeThatReplacedItFailed() {
    var encode = startAnEncodeInPlaceOfACopy();
    var copy = server.rejectCurrentFormatAttempt(encode, command);
    assertACopyPlays(copy);

    var ended = server.rejectCurrentFormatAttempt(copy, command);

    assertThat(ended.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Failed.class);
  }

  // The lowest variant averages 0.9 Mb/s, and the first playback already takes the streams' share.
  @Test
  @DisplayName(
      "Should play the copy over the upload budget when even the lowest variant of an encode would"
          + " use more upload than the copy")
  void shouldPlayTheCopyWhenEvenTheLowestVariantWouldUseMoreUpload() {
    server.setInternetUploadMegabitsPerSecond(5);
    server.getProbes().setDefaultProbe(defaultProbeBuilder().bitrate(700_000).build());

    var started = accepted(playback.start(command));

    assertACopyPlays(started);
    assertThat(started.decisions())
        .singleElement()
        .satisfies(decision -> assertThat(decision.reasons()).isEmpty());
  }

  // The encode's stream URL names each variant, so a file with many audio tracks can pass the
  // limit.
  @Test
  @DisplayName(
      "Should play the copy over the upload budget when only the encode's stream URL is too long")
  void shouldPlayTheCopyWhenOnlyTheEncodesStreamUrlIsTooLong() {
    server.letTheWorkerEncodeOnlyWith(encoder("av1", "libsvtav1"));
    server.setStreamUrlLimit(session -> session.getVariants().isEmpty());

    var started = accepted(playback.start(command));

    assertACopyPlays(started);
    assertThat(server.runningVariants(sessionOf(started).getRegistration()))
        .containsExactly(StreamSession.defaultVariant());
  }

  // The registration of the copy looks its stream session up first, after the server chose the
  // copy.
  @Test
  @DisplayName(
      "Should encode in place of the copy when a suitable encoder connects after the server chose"
          + " the copy")
  void shouldEncodeInPlaceOfTheCopyWhenAnEncoderConnectsAfterTheServerChoseTheCopy() {
    server.letTheWorkerEncodeOnlyWith();
    server
        .getStreamSessions()
        .afterNextLookUp(() -> server.letTheWorkerEncodeOnlyWith(encoder("av1", "libsvtav1")));

    var started = accepted(playback.start(command));

    assertThat(codecFamilyOf(started)).isEqualTo("av1");
  }

  // The worker encodes AV1 alone, so an H.264 copy lists no lower variants.
  private PlaybackSessionSnapshot startAnEncodeInPlaceOfACopy() {
    server.letTheWorkerEncodeOnlyWith(encoder("av1", "libsvtav1"));
    var encode = accepted(playback.start(command));
    assertThat(codecFamilyOf(encode)).isEqualTo("av1");
    return encode;
  }

  // The job attempt stored a video segment, but not the audio segment beside it.
  private PlaybackSessionSnapshot startAnEncodeThatIsLostBeforeItsFirstAudioSegment() {
    workers.setDeliversAudioRenditions(true);
    server.getProbes().setDefaultProbe(directPlayableProbeWithAudioIn("eng", "fre"));
    var encode = startAnEncodeInPlaceOfACopy();
    var registration = sessionOf(encode).getRegistration();
    var variant = startedVariantOf(encode);
    server.getSegments().addSegment(registration, variant + "/segment0.m4s", new byte[] {1});
    workers.markDead(registration.streamSessionId(), variant);
    return encode;
  }

  private SegmentDelivery requestTheFirstAudioSegmentOf(PlaybackSessionSnapshot encode) {
    return server
        .getRig()
        .coordinator()
        .deliverAudioRendition(sessionOf(encode).getRegistration(), 1, "segment0.m4s");
  }

  private SegmentDelivery requestTheSecondVideoSegmentOf(PlaybackSessionSnapshot encode) {
    var variant = startedVariantOf(encode);
    return server
        .getRig()
        .coordinator()
        .deliver(sessionOf(encode).getRegistration(), variant, variant + "/segment1.m4s");
  }

  private void storeTheSecondVideoSegmentOfEachStart() {
    workers.afterEachStart(started -> {
      var variant = started.variantLabel();
      server
          .getSegments()
          .addSegment(started.registration(), variant + "/segment1.m4s", new byte[] {1});
      workers.heldSegmentRequests().wakeVariant(started.registration(), variant);
    });
  }

  // This copy starts while the upload budget still leaves it room.
  private StreamSessionRegistration startAnotherCopyBesideLowerVariants() {
    server.setInternetUploadMegabitsPerSecond(500);
    var other = accepted(playback.start(server.startAuto(clientThatPlaysEveryRange())));
    server.setInternetUploadMegabitsPerSecond(11);
    return sessionOf(other).getRegistration();
  }

  private void completeTheRunningVariantOf(PlaybackSessionSnapshot encode) {
    var session = sessionOf(encode);
    var registration = session.getRegistration();
    var variant = server.runningVariants(registration).getFirst();
    var jobAttemptId = session.getVariantHandles().get(variant).attemptId();
    workers.markDead(registration.streamSessionId(), variant);
    server
        .getRig()
        .lifecycle()
        .settleCompletedJobAttempt(
            CompletedJobAttempt.builder()
                .registration(registration)
                .jobAttemptId(jobAttemptId)
                .variantLabel(variant)
                .sourceEndedEarly(Optional.empty())
                .build());
  }

  // The burned-in subtitle needs an encode whatever the budget is.
  private PlaybackSessionSnapshot burnASubtitleInOverTheBudget() {
    server.letTheWorkerEncodeOnlyWith(
        encoder("h264", "libx264", Set.of(VideoEncodeFeature.BURN_IN_PGS)));
    server.getProbes().setDefaultProbe(withAnImageTrack(hevc(CompatibleBase.PQ)));
    var encode = accepted(playback.start(command));
    var burnedIn = server.switchSubtitle(encode, command, OptionalInt.of(0));
    assertThat(sessionOf(burnedIn).getUploadBudgetCause()).isEmpty();
    return burnedIn;
  }

  private static AudioMode audioModeOf(PlaybackSessionSnapshot playing) {
    return sessionOf(playing).getTranscodeDecision().audioDecision().mode();
  }

  private static CopiedStreamsWithoutSamplesEvent copiedAudioWithoutSamplesIn(
      PlaybackSessionSnapshot encode) {
    return CopiedStreamsWithoutSamplesEvent.builder()
        .registration(sessionOf(encode).getRegistration())
        .jobAttemptId(UUID.randomUUID())
        .variantLabel("480p")
        .streamIndexes(Set.of(1))
        .namesCopiedVideoOrMultiplexedTrack(true)
        .build();
  }

  private static TerminalTranscodeFailureEvent outputMismatchOf(
      StreamSessionRegistration registration) {
    return terminalFailure(registration, "480p", TranscodeFailure.OUTPUT_MISMATCH);
  }

  // Only a new stream session plays an audio track that ends after the video, so a switch to the
  // French track starts one beside this copy.
  private PlaybackSessionSnapshot playACopyThatNoLongerFitsTheBudget() {
    server.setInternetUploadMegabitsPerSecond(500);
    server.letTheWorkerEncodeOnlyWith(encoder("av1", "libsvtav1"));
    workers.setDeliversAudioRenditions(true);
    server.getProbes().setDefaultProbe(withAFrenchTrackThatOutlastsTheVideo());
    var playing = accepted(playback.start(command));
    assertACopyPlays(playing);
    server.setInternetUploadMegabitsPerSecond(11);
    return playing;
  }

  private SwitchPlaybackAudioTrackCommand toTheFrenchTrackOf(PlaybackSessionSnapshot playing) {
    return SwitchPlaybackAudioTrackCommand.builder()
        .playbackSessionId(playing.playbackSessionId())
        .streamSessionId(playing.currentFormatAttempt().streamSessionId())
        .identity(command.identity())
        .selection(new SwitchPlaybackAudioTrackCommand.AtPosition(1))
        .position(Duration.ofSeconds(90))
        .build();
  }

  private static MediaProbe withAFrenchTrackThatOutlastsTheVideo() {
    var source = directPlayableProbeWithAudioIn("eng", "fre");
    var streams = source.streams();
    var end = source.duration();
    return source.toBuilder()
        .streams(
            List.of(
                streams.get(0).toBuilder().endTime(Optional.of(end)).build(),
                streams.get(1).toBuilder().endTime(Optional.of(end)).build(),
                streams.get(2).toBuilder().endTime(Optional.of(end.plusMinutes(1))).build()))
        .build();
  }

  // Each later format attempt waits for runEachLaterFormatAttempt.
  private LowerVariantPlayback serverThatContinuesAv1InSoftware() {
    var queueing = new LowerVariantPlayback(laterFormatAttempts::add);
    queueing.startAPlaybackThatLeavesNoRoomForTheNextCopy();
    queueing.letTheWorkerEncodeOnlyWith(av1Nvenc());
    queueing
        .getWorkers()
        .setTargetSoftwareEncoders(ExecutionTargetId.LOCAL, List.of(encoder("av1", "libsvtav1")));
    return queueing;
  }

  private void runEachLaterFormatAttempt() {
    while (!laterFormatAttempts.isEmpty()) {
      laterFormatAttempts.remove().run();
    }
  }

  private void failTheHardwareEncoderOf(PlaybackSessionSnapshot encode) {
    failTheHardwareEncoderOf(server, encode);
  }

  private static void failTheHardwareEncoderOf(
      LowerVariantPlayback server, PlaybackSessionSnapshot encode) {
    var registration = sessionOf(encode).getRegistration();
    var variant = server.runningVariants(registration).getFirst();
    server.getWorkers().failHardwareEncoder(registration, variant);
    server.getRig().coordinator().deliver(registration, variant, variant + "/segment0.m4s");
  }

  // The worker reports each failure before the playback session adopts the stream session.
  private static void failEachPqEncodeAsItStarts(LowerVariantPlayback server) {
    server
        .getWorkers()
        .afterEachStart(started -> {
          var decision = started.transcodeDecision();
          if (!decision.transcodeMode().copiesVideo() && decision.videoRange() == VideoRange.PQ) {
            server
                .getPlayback()
                .onRequestedVariantHardwareEncoderFailed(
                    new RequestedVariantHardwareEncoderFailedEvent(
                        started.registration(), started.variantLabel()));
          }
        });
  }

  private static String startedVariantOf(PlaybackSessionSnapshot encode) {
    return sessionOf(encode).getVariantHandles().keySet().iterator().next();
  }

  private static void assertACopyPlays(PlaybackSessionSnapshot playing) {
    assertThat(sessionOf(playing).getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
  }

  private static String codecFamilyOf(PlaybackSessionSnapshot playing) {
    var decision = sessionOf(playing).getTranscodeDecision();
    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    return decision.videoCodecFamily();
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

  // The budget has room for the copy again by the time that the earlier track returns.
  @Test
  @DisplayName(
      "Should take back HDR_NOT_KEPT and its cause when a subtitle switch from an SDR encode fails"
          + " and the earlier track returns in the HDR copy")
  void shouldTakeBackHdrNotKeptAndItsCauseWhenTheTrackBeforeAFailedSwitchReturnsInTheHdrCopy() {
    var burnedIn = burnASubtitleInOverTheBudget();
    server.setInternetUploadMegabitsPerSecond(500);

    var returned = server.rejectCurrentFormatAttempt(burnedIn, command);

    assertThat(burnedIn.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(burnedIn.formatChangeCause()).contains(new UploadBudgetCause(11));
    assertThat(returned.trackSwitchFailure()).contains(SwitchedTrack.SUBTITLE);
    assertACopyPlays(returned);
    assertThat(sessionOf(returned).getVideoRange()).isEqualTo(VideoRange.PQ);
    assertThat(returned.formatChange()).isEmpty();
    assertThat(returned.formatChangeCause()).isEmpty();
  }
}
