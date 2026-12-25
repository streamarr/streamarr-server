package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.EVERY_ENCODE_FEATURE;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.clientThatPlaysEveryRange;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.encoder;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.hevc;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.sessionOf;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.terminalFailure;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.withAnImageTrack;
import static com.streamarr.server.services.streaming.playbacksession.LowerVariantPlayback.x265;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StreamingRigFixture.StreamingRig;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.events.CopiedStreamsWithoutSamplesEvent;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A worker without room, or without a connection, has not failed a lower variant (ADR 0089). Its
 * segment requests answer 503 until a worker can take it, and the copy plays on beside it. Only a
 * failure on every connected worker that can run it gives the copy alone (ADR 0086).
 */
@Tag("UnitTest")
@DisplayName("Lower Variant Without A Worker Tests")
class LowerVariantWithoutAWorkerTest {

  private static final String SEGMENT = "720p/segment0.m4s";
  private static final SegmentDelivery UNAVAILABLE = new SegmentDelivery.Unrecoverable();
  private static final ExecutionTargetId SECOND_WORKER = new ExecutionTargetId("second-worker");
  // A worker that connects again is a new execution target.
  private static final ExecutionTargetId CONNECTED_AGAIN = new ExecutionTargetId("connected-again");
  private static final List<WorkerVerifiedEncoder> ENCODERS =
      List.of(x265(EVERY_ENCODE_FEATURE), encoder("h264", "libx264"));

  private final LowerVariantPlayback server = new LowerVariantPlayback();
  private final FakeTranscodeExecutor workers = server.getWorkers();
  private final StreamingRig rig = server.getRig();
  private final StartPlaybackSessionCommand command = server.startAuto(clientThatPlaysEveryRange());

  @BeforeEach
  void setUp() {
    Stream.of(SECOND_WORKER, CONNECTED_AGAIN)
        .forEach(worker -> workers.setTargetEncoders(worker, ENCODERS));
  }

  private enum FullWorker {
    RUNS_ITS_MAXIMUM_NUMBER_OF_ENCODES,
    HAS_NO_FREE_JOB_SLOT;

    void takeRoomOn(FakeTranscodeExecutor workers, ExecutionTargetId worker) {
      limit(workers, worker, 0);
    }

    void makeRoomOn(FakeTranscodeExecutor workers, ExecutionTargetId worker) {
      limit(workers, worker, 1);
    }

    private void limit(FakeTranscodeExecutor workers, ExecutionTargetId worker, int encodes) {
      switch (this) {
        case RUNS_ITS_MAXIMUM_NUMBER_OF_ENCODES -> workers.limitEncodes(worker, encodes);
        case HAS_NO_FREE_JOB_SLOT -> workers.limitJobSlots(worker, encodes);
      }
    }
  }

  @ParameterizedTest
  @EnumSource
  @DisplayName(
      "Should keep the copy and start the lower variant once a worker has room when the only worker"
          + " is full at each request")
  void shouldKeepTheCopyAndStartTheLowerVariantOnceAWorkerHasRoomWhenTheOnlyWorkerIsFull(
      FullWorker full) {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    full.takeRoomOn(workers, ExecutionTargetId.LOCAL);

    var refused = requestThreeTimes(registrationOf(copy));

    assertThat(refused).containsOnly(UNAVAILABLE);
    assertThatNothingReplaced(copy);
    full.makeRoomOn(workers, ExecutionTargetId.LOCAL);
    assertThatTheNextRequestStartsTheLowerVariantOn(ExecutionTargetId.LOCAL, copy);
  }

  @ParameterizedTest
  @EnumSource
  @DisplayName(
      "Should keep the copy when a lower variant's job attempt dies and its worker has no room for"
          + " another one")
  void shouldKeepTheCopyWhenALowerVariantsJobAttemptDiesAndItsWorkerHasNoRoomForAnother(
      FullWorker full) {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    startTheLowerVariantOf(copy);
    workers.markDead(registrationOf(copy).streamSessionId(), "720p");
    full.takeRoomOn(workers, ExecutionTargetId.LOCAL);

    var refused = requestThreeTimes(registrationOf(copy));

    assertThat(refused).containsOnly(UNAVAILABLE);
    assertThatNothingReplaced(copy);
    full.makeRoomOn(workers, ExecutionTargetId.LOCAL);
    assertThatTheNextRequestStartsTheLowerVariantOn(ExecutionTargetId.LOCAL, copy);
  }

  // The copy is first in its playlist and plays, so an initialization request for a variant below
  // it stops no variant of another viewer (ADR 0089).
  @Test
  @DisplayName(
      "Should keep the copy and another viewer's left variant when a viewer whose copy plays asks"
          + " for a lower variant's initialization segment and the only worker is full")
  void shouldKeepTheCopyAndAnotherViewersLeftVariantWhenALowerVariantsInitFindsTheWorkerFull() {
    var other =
        registrationOf(
            server.startAnHdr10CopyBesideLowerVariants(
                server.startAuto(clientThatPlaysEveryRange())));
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    workers.limitEncodes(ExecutionTargetId.LOCAL, 2);
    var refused = new AtomicReference<SegmentDelivery>();
    var othersVariants = new ArrayList<String>();

    switchFrom480pTo360p(
        other,
        () -> {
          refused.set(rig.coordinator().deliver(registrationOf(copy), "720p", "720p/init.mp4"));
          othersVariants.addAll(server.runningVariants(other));
        });

    assertThat(refused.get()).isEqualTo(UNAVAILABLE);
    assertThat(othersVariants).containsExactly("480p", "360p");
    assertThatNothingReplaced(copy);
    assertThatTheNextRequestStartsTheLowerVariantOn(ExecutionTargetId.LOCAL, copy);
  }

  // The copy alone would play above the budget that the ServerAdmin set.
  @ParameterizedTest
  @EnumSource
  @DisplayName(
      "Should not bring back the copy that the upload budget leaves out when the lower variant's"
          + " worker is full")
  void shouldNotBringBackTheCopyThatTheUploadBudgetLeavesOutWhenTheLowerVariantsWorkerIsFull(
      FullWorker full) {
    server.startAPlaybackThatLeavesNoRoomForTheNextCopy();
    var second = accepted(server.getPlayback().start(command));
    var registration = registrationOf(second);
    var servedFirst = server.listedPlaylists(second);
    workers.markDead(registration.streamSessionId(), "720p");
    full.takeRoomOn(workers, ExecutionTargetId.LOCAL);

    var refused = requestThreeTimes(registration);

    assertThat(refused).containsOnly(UNAVAILABLE);
    assertThatNothingReplaced(second);
    assertThat(server.runningVariants(registration)).isEmpty();
    full.makeRoomOn(workers, ExecutionTargetId.LOCAL);
    assertThatTheNextRequestStartsTheLowerVariantOn(ExecutionTargetId.LOCAL, second);
    assertThat(server.listedPlaylists(second))
        .isEqualTo(servedFirst)
        .containsExactly("720p/stream.m3u8", "480p/stream.m3u8", "360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should keep the copy and start the lower variant again once a worker connects when the only"
          + " worker disconnected")
  void shouldKeepTheCopyAndStartTheLowerVariantAgainOnceAWorkerConnectsWhenTheOnlyOneLeft() {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    startTheLowerVariantOf(copy);
    disconnectEveryWorker(copy);

    var refused = requestThreeTimes(registrationOf(copy));

    assertThat(refused).containsOnly(UNAVAILABLE);
    assertThatNothingReplaced(copy);
    workers.setExecutionTargets(List.of(CONNECTED_AGAIN));
    assertThatTheNextRequestStartsTheLowerVariantOn(CONNECTED_AGAIN, copy);
  }

  // The start cannot be sent to a worker whose connection broke before the server noticed.
  @Test
  @DisplayName(
      "Should keep the copy when a replacement job attempt cannot be sent to the only worker")
  void shouldKeepTheCopyWhenAReplacementJobAttemptCannotBeSentToTheOnlyWorker() {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    startTheLowerVariantOf(copy);
    workers.markDead(registrationOf(copy).streamSessionId(), "720p");
    workers.failNextSend(ExecutionTargetId.LOCAL);

    var refused = requestThreeTimes(registrationOf(copy));

    assertThat(refused).containsOnly(UNAVAILABLE);
    assertThatNothingReplaced(copy);
    workers.setExecutionTargets(List.of(CONNECTED_AGAIN));
    assertThatTheNextRequestStartsTheLowerVariantOn(CONNECTED_AGAIN, copy);
  }

  // The worker reports its encoders without the lower variant's just before the start reaches it.
  @Test
  @DisplayName(
      "Should keep the copy and start the lower variant on the same worker when that worker offers"
          + " its withdrawn encoder again")
  void shouldKeepTheCopyAndStartTheLowerVariantWhenTheWorkerOffersItsWithdrawnEncoderAgain() {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    startTheLowerVariantOf(copy);
    workers.markDead(registrationOf(copy).streamSessionId(), "720p");
    workers.beforeNextTargetedStart(
        () -> workers.setTargetEncoders(ExecutionTargetId.LOCAL, List.of()));

    var refused = requestThreeTimes(registrationOf(copy));

    assertThat(refused).containsOnly(UNAVAILABLE);
    assertThatNothingReplaced(copy);
    workers.setTargetEncoders(ExecutionTargetId.LOCAL, ENCODERS);
    assertThatTheNextRequestStartsTheLowerVariantOn(ExecutionTargetId.LOCAL, copy);
  }

  // The first worker lost its job attempt. The second one refuses the start, so it ran none.
  @Test
  @DisplayName(
      "Should keep the copy when one worker failed the lower variant and the other one refuses to"
          + " start it")
  void shouldKeepTheCopyWhenOneWorkerFailedTheLowerVariantAndTheOtherRefusesToStartIt() {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    var full = FullWorker.HAS_NO_FREE_JOB_SLOT;
    var lostOn = failOnTheFirstWorkerWhileTheSecondIsFull(copy, full);
    full.makeRoomOn(workers, SECOND_WORKER);
    workers.refuseTarget(SECOND_WORKER);

    var refused = requestThreeTimes(registrationOf(copy));

    assertThat(refused).containsOnly(UNAVAILABLE);
    assertThat(lostOn).containsExactly(ExecutionTargetId.LOCAL);
    assertThatNothingReplaced(copy);
    workers.setExecutionTargets(List.of(CONNECTED_AGAIN));
    assertThatTheNextRequestStartsTheLowerVariantOn(CONNECTED_AGAIN, copy);
  }

  // The second worker comes first in failover order. The first worker's job attempt then stores a
  // segment, and that progress gives every worker another try (ADR 0019).
  @Test
  @DisplayName(
      "Should play the copy alone when every worker fails the lower variant after an earlier"
          + " refusal")
  void shouldPlayTheCopyAloneWhenEveryWorkerFailsTheLowerVariantAfterAnEarlierRefusal() {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    startTheLowerVariantOf(copy);
    workers.setExecutionTargets(List.of(SECOND_WORKER, ExecutionTargetId.LOCAL));
    workers.refuseTarget(SECOND_WORKER);
    workers.markDead(registrationOf(copy).streamSessionId(), "720p");
    assertThatTheNextRequestStartsTheLowerVariantOn(ExecutionTargetId.LOCAL, copy);
    workers.acceptTarget(SECOND_WORKER);
    var lostOn = server.loseEachJobAttemptOf("720p");
    workers.markDead(registrationOf(copy).streamSessionId(), "720p");

    var refused = rig.coordinator().deliver(registrationOf(copy), "720p", "720p/segment1.m4s");

    assertThat(refused).isEqualTo(UNAVAILABLE);
    assertThat(lostOn).containsExactly(SECOND_WORKER, ExecutionTargetId.LOCAL);
    assertThatTheCopyAloneReplaced(copy);
  }

  @ParameterizedTest
  @EnumSource
  @DisplayName(
      "Should keep the copy when one worker failed the lower variant and the other one is full")
  void shouldKeepTheCopyWhenOneWorkerFailedTheLowerVariantAndTheOtherOneIsFull(FullWorker full) {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    failOnTheFirstWorkerWhileTheSecondIsFull(copy, full);

    var refused = requestThreeTimes(registrationOf(copy));

    assertThat(refused).containsOnly(UNAVAILABLE);
    assertThatNothingReplaced(copy);
    full.makeRoomOn(workers, SECOND_WORKER);
    assertThatTheNextRequestStartsTheLowerVariantOn(SECOND_WORKER, copy);
  }

  @Test
  @DisplayName(
      "Should keep the copy when the worker that failed the lower variant disconnected and no other"
          + " one is connected")
  void shouldKeepTheCopyWhenTheWorkerThatFailedTheLowerVariantDisconnectedAndNoOtherIs() {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    failOnTheFirstWorkerWhileTheSecondIsFull(copy, FullWorker.HAS_NO_FREE_JOB_SLOT);
    workers.setExecutionTargets(List.of());

    var refused = requestThreeTimes(registrationOf(copy));

    assertThat(refused).containsOnly(UNAVAILABLE);
    assertThatNothingReplaced(copy);
    workers.setExecutionTargets(List.of(CONNECTED_AGAIN));
    assertThatTheNextRequestStartsTheLowerVariantOn(CONNECTED_AGAIN, copy);
  }

  @ParameterizedTest
  @EnumSource
  @DisplayName(
      "Should keep the copy when every worker that failed the lower variant left and a new one is"
          + " full")
  void shouldKeepTheCopyWhenEveryWorkerThatFailedTheLowerVariantLeftAndANewOneIsFull(
      FullWorker full) {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    failOnTheFirstWorkerWhileTheSecondIsFull(copy, full);
    workers.setExecutionTargets(List.of(CONNECTED_AGAIN));
    full.takeRoomOn(workers, CONNECTED_AGAIN);

    var refused = requestThreeTimes(registrationOf(copy));

    assertThat(refused).containsOnly(UNAVAILABLE);
    assertThatNothingReplaced(copy);
    full.makeRoomOn(workers, CONNECTED_AGAIN);
    assertThatTheNextRequestStartsTheLowerVariantOn(CONNECTED_AGAIN, copy);
  }

  @ParameterizedTest
  @EnumSource
  @DisplayName(
      "Should play the copy alone when the full worker gets room and fails the lower variant that"
          + " the other worker failed before")
  void shouldPlayTheCopyAloneWhenTheFullWorkerGetsRoomAndFailsTheLowerVariantToo(FullWorker full) {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    var lostOn = failOnTheFirstWorkerWhileTheSecondIsFull(copy, full);
    full.makeRoomOn(workers, SECOND_WORKER);

    var refused = request(registrationOf(copy));

    assertThat(refused).isEqualTo(UNAVAILABLE);
    assertThat(lostOn).containsExactly(ExecutionTargetId.LOCAL, SECOND_WORKER);
    assertThatTheCopyAloneReplaced(copy);
  }

  @ParameterizedTest
  @EnumSource
  @DisplayName(
      "Should play the copy alone when the full worker leaves and the only connected worker failed"
          + " the lower variant before")
  void shouldPlayTheCopyAloneWhenTheFullWorkerLeavesAndTheOnlyConnectedOneFailedTheVariant(
      FullWorker full) {
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    failOnTheFirstWorkerWhileTheSecondIsFull(copy, full);
    workers.setExecutionTargets(List.of(ExecutionTargetId.LOCAL));

    var refused = request(registrationOf(copy));

    assertThat(refused).isEqualTo(UNAVAILABLE);
    assertThatTheCopyAloneReplaced(copy);
  }

  // The copy takes no job slot, so the only one is the lower variant's (ADR 0050).
  @Test
  @DisplayName(
      "Should burn a subtitle in when the lower variant that the viewer plays takes the only job"
          + " slot")
  void shouldBurnASubtitleInWhenTheLowerVariantThatTheViewerPlaysTakesTheOnlyJobSlot() {
    workers.setTargetEncoders(
        ExecutionTargetId.LOCAL,
        List.of(x265(EVERY_ENCODE_FEATURE), encoder("h264", "libx264", EVERY_ENCODE_FEATURE)));
    workers.limitJobSlots(ExecutionTargetId.LOCAL, 1);
    server.getProbes().setDefaultProbe(withAnImageTrack(hevc(CompatibleBase.PQ)));
    var copy = accepted(server.getPlayback().start(command));
    startTheLowerVariantOf(copy);

    var burnedIn = server.switchSubtitle(copy, command, OptionalInt.of(0));

    var encode = sessionOf(burnedIn);
    assertThat(encode.getBurnedInSubtitleTrackPosition()).hasValue(0);
    assertThat(server.runningVariants(encode.getRegistration())).hasSize(1);
    assertThat(server.runningVariants(registrationOf(copy))).isEmpty();
  }

  // The switch ends the lower variant first, and no encoder burns the subtitle in.
  @Test
  @DisplayName(
      "Should play the copy beside its lower variants again when no worker can burn in the subtitle"
          + " that the viewer turned on while a lower variant ran")
  void shouldPlayTheCopyBesideItsLowerVariantsAgainWhenNoWorkerCanBurnTheSubtitleIn() {
    server.getProbes().setDefaultProbe(withAnImageTrack(hevc(CompatibleBase.PQ)));
    workers.setTargetEncoders(
        ExecutionTargetId.LOCAL,
        List.of(
            encoder(
                "hevc",
                "libx265",
                EnumSet.complementOf(EnumSet.of(VideoEncodeFeature.BURN_IN_PGS)))));
    var copy = accepted(server.getPlayback().start(command));
    var listedBefore = server.listedPlaylists(copy);
    startTheLowerVariantOf(copy);

    var refused = server.trySwitchingSubtitle(copy, command, OptionalInt.of(0));

    assertThat(refused).isInstanceOf(Outcome.Rejected.class);
    var now = server.snapshotOf(copy, command);
    assertThat(server.listedPlaylists(now)).isEqualTo(listedBefore);
    assertThat(server.runningVariants(registrationOf(now)))
        .containsExactly(StreamSession.defaultVariant());
  }

  // A segment request can read the worker's failure before the server reads the worker's report.
  @Test
  @DisplayName(
      "Should list the lower variants again when a segment request for one ends before the report"
          + " that its copied audio delivers no sample")
  void shouldListTheLowerVariantsAgainWhenASegmentRequestEndsBeforeTheAudioIsReported() {
    workers.setDeliversAudioRenditions(true);
    var copy = server.startAnHdr10CopyBesideLowerVariants(command);
    var listedBefore = server.listedPlaylists(copy);
    startTheLowerVariantOf(copy);
    workers.failTerminally(
        registrationOf(copy), "720p", TranscodeFailure.COPIED_STREAMS_WITHOUT_SAMPLES);

    var refused = request(registrationOf(copy));
    server
        .getPlayback()
        .onCopiedStreamsWithoutSamples(
            CopiedStreamsWithoutSamplesEvent.builder()
                .registration(registrationOf(copy))
                .jobAttemptId(UUID.randomUUID())
                .variantLabel("720p")
                .streamIndexes(Set.of(1))
                .build());

    assertThat(refused).isEqualTo(UNAVAILABLE);
    var now = server.snapshotOf(copy, command);
    assertThat(sessionOf(now).getRegistration()).isNotEqualTo(registrationOf(copy));
    assertThat(server.listedPlaylists(now)).isEqualTo(listedBefore);
  }

  @Test
  @DisplayName(
      "Should play the copy beside its lower variants again when the encode of a switch away from a"
          + " lower variant fails before its first media segment")
  void shouldPlayTheCopyBesideItsLowerVariantsAgainWhenTheSwitchsEncodeFailsAsItStarts() {
    workers.setTargetEncoders(
        ExecutionTargetId.LOCAL,
        List.of(x265(EVERY_ENCODE_FEATURE), encoder("h264", "libx264", EVERY_ENCODE_FEATURE)));
    server.getProbes().setDefaultProbe(withAnImageTrack(hevc(CompatibleBase.PQ)));
    var copy = accepted(server.getPlayback().start(command));
    var listedBefore = server.listedPlaylists(copy);
    startTheLowerVariantOf(copy);
    var burnedIn = server.switchSubtitle(copy, command, OptionalInt.of(0));

    server
        .getPlayback()
        .onTerminalTranscodeFailure(
            terminalFailure(registrationOf(burnedIn), "480p", TranscodeFailure.OUTPUT_MISMATCH));

    var now = server.snapshotOf(copy, command);
    assertThat(sessionOf(now).getRegistration()).isNotEqualTo(registrationOf(burnedIn));
    assertThat(now.trackSwitchFailure()).contains(SwitchedTrack.SUBTITLE);
    assertThat(server.listedPlaylists(now)).isEqualTo(listedBefore);
  }

  // The first worker loses the lower variant's job attempt and the replacement attempt too. The
  // list names the worker of each job attempt that is lost from then on.
  private List<ExecutionTargetId> failOnTheFirstWorkerWhileTheSecondIsFull(
      PlaybackSessionSnapshot copy, FullWorker full) {
    startTheLowerVariantOf(copy);
    workers.setExecutionTargets(List.of(ExecutionTargetId.LOCAL, SECOND_WORKER));
    full.takeRoomOn(workers, SECOND_WORKER);
    var lostOn = server.loseEachJobAttemptOf("720p");
    workers.markDead(registrationOf(copy).streamSessionId(), "720p");
    assertThat(request(registrationOf(copy))).isEqualTo(UNAVAILABLE);
    assertThat(lostOn).containsExactly(ExecutionTargetId.LOCAL);
    return lostOn;
  }

  private void startTheLowerVariantOf(PlaybackSessionSnapshot copy) {
    rig.lifecycle().prepareRequestedVariant(registrationOf(copy), "720p", SEGMENT);
    assertThat(workers.isRunning(registrationOf(copy), "720p")).isTrue();
  }

  // While the request for 360p finds no segment, the stream session keeps 480p as its left variant.
  private void switchFrom480pTo360p(StreamSessionRegistration viewer, Runnable whileBothRun) {
    var segments = server.getSegments();
    rig.lifecycle().prepareRequestedVariant(viewer, "480p", "480p/segment0.m4s");
    segments.addSegment(viewer, "480p/segment0.m4s", new byte[] {1});
    assertThatASegmentIsIn(rig.coordinator().deliver(viewer, "480p", "480p/segment0.m4s"));
    segments.afterNextMiss(() -> {
      whileBothRun.run();
      segments.addSegment(viewer, "360p/segment1.m4s", new byte[] {1});
    });
    assertThatASegmentIsIn(rig.coordinator().deliver(viewer, "360p", "360p/segment1.m4s"));
  }

  private static void assertThatASegmentIsIn(SegmentDelivery delivery) {
    assertThat(delivery)
        .isInstanceOfSatisfying(
            SegmentDelivery.Ready.class,
            ready -> {
              try (var segment = ready.segment()) {
                assertThat(segment.length()).isPositive();
              }
            });
  }

  private void disconnectEveryWorker(PlaybackSessionSnapshot copy) {
    server
        .runningVariants(registrationOf(copy))
        .forEach(label -> workers.markDead(registrationOf(copy).streamSessionId(), label));
    workers.setExecutionTargets(List.of());
  }

  private List<SegmentDelivery> requestThreeTimes(StreamSessionRegistration registration) {
    return Stream.generate(() -> request(registration)).limit(3).toList();
  }

  private SegmentDelivery request(StreamSessionRegistration registration) {
    return rig.coordinator().deliver(registration, "720p", SEGMENT);
  }

  private void assertThatNothingReplaced(PlaybackSessionSnapshot before) {
    var now = server.snapshotOf(before, command);
    assertThat(sessionOf(now).getRegistration()).isEqualTo(registrationOf(before));
    assertThat(now.decisions()).isEqualTo(before.decisions());
    assertThat(now.formatAttemptCount()).isEqualTo(before.formatAttemptCount());
  }

  // The worker stores the segment as soon as it starts, so the request that started it gets it.
  private void assertThatTheNextRequestStartsTheLowerVariantOn(
      ExecutionTargetId worker, PlaybackSessionSnapshot playing) {
    var registration = registrationOf(playing);
    workers.afterEachStart(started -> {
      server.getSegments().addSegment(started.registration(), SEGMENT, new byte[] {1});
      workers.heldSegmentRequests().wakeVariant(started.registration(), started.variantLabel());
    });

    var delivered = request(registration);

    assertThatASegmentIsIn(delivered);
    assertThat(workers.runningExecutionTarget(registration, "720p")).contains(worker);
    assertThatNothingReplaced(playing);
  }

  private void assertThatTheCopyAloneReplaced(PlaybackSessionSnapshot before) {
    var now = server.snapshotOf(before, command);
    var copyAlone = sessionOf(now);
    assertThat(copyAlone.getRegistration()).isNotEqualTo(registrationOf(before));
    assertThat(copyAlone.getVariants()).isEmpty();
    assertThat(server.runningVariants(copyAlone.getRegistration()))
        .containsExactly(StreamSession.defaultVariant());
    assertThat(now.formatAttemptCount()).isEqualTo(1);
    assertThat(now.decisions().getLast().reasons())
        .first()
        .isEqualTo(DecisionReason.LOWER_VARIANT_FAILED);
  }

  private static StreamSessionRegistration registrationOf(PlaybackSessionSnapshot snapshot) {
    return sessionOf(snapshot).getRegistration();
  }
}
