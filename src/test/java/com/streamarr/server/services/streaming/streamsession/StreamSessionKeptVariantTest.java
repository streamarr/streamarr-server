package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultOptions;
import static com.streamarr.server.services.streaming.streamsession.StreamSessionServiceRig.encodedSourceProbe;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.CompletedJobAttempt;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.PausingMutexFactory;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Stream Session Kept Variant Tests")
class StreamSessionKeptVariantTest {

  private MutexFactory<StreamSessionRegistration> sessionMutex = new MutexFactory<>();
  private StreamSessionServiceRig rig =
      StreamSessionServiceRig.builder().sessionMutex(sessionMutex).build();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private final FakeSegmentStore segmentStore = rig.segmentStore();
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry = rig.runtimeRegistry();
  private StreamSessionService service = rig.service();
  private SegmentDeliveryCoordinator coordinator = rig.coordinator();
  private ProducerLifecycleService producerLifecycle = rig.producerLifecycle();
  private ServerUploadBudget uploadBudget = rig.uploadBudget();

  @Test
  @DisplayName(
      "Should keep the playlist whole when the job attempt of a variant that the budget keeps ended"
          + " and no worker has a free job slot for one")
  void shouldKeepThePlaylistWholeWhenNoWorkerHasAFreeJobSlotForTheKeptVariants() {
    // The budget would keep 480p, which the playlist lists first, and 360p. The job attempt for
    // 480p ended, and three other encodes took the workers' 3 job slots.
    transcodeExecutor.limitJobSlots(3);
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var session = createEncodeSession();
    transcodeExecutor.markDead(session.getStreamSessionId(), "480p");
    for (var encode = 0; encode < 3; encode++) {
      accepted(service.createSession(localNetworkEncode()));
    }

    setInternetUploadMegabitsPerSecond(10);

    assertThat(transcodeExecutor.availableSlots()).isZero();
    assertThat(listedVariants(session))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");
    assertThat(withheldVariants()).isZero();
  }

  @Test
  @DisplayName(
      "Should keep the playlist whole when no worker can run the kept variants while a variant over"
          + " the upload budget plays")
  void shouldKeepThePlaylistWholeWhenNoWorkerCanRunTheKeptVariants() {
    // 80% of 10 Mb/s leaves 3 Mb/s beside the active copy, so the budget keeps only 480p and 360p.
    storeFirstSegmentsAsEachLadderVariantStarts();
    var session = playFirstListedEncodeBesideAnActiveCopy();
    assertThat(coordinator.deliver(session.getRegistration(), "720p", "720p/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    transcodeExecutor.setExecutionTargets(List.of());
    transcodeExecutor.setEncodableVideoCodecFamilies(Set.of());
    setInternetUploadMegabitsPerSecond(10);

    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "720p")).isTrue();
    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "480p")).isFalse();

    assertThat(listedVariants(session))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");
    assertThat(withheldVariants()).isZero();
  }

  @Test
  @DisplayName(
      "Should list every variant and start none when the stream session starts past the media end"
          + " and the budget would leave the first-listed variant out")
  void shouldListEveryVariantAndStartNoneWhenTheStreamSessionStartsPastTheMediaEnd() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    probeResults.setDefaultProbe(encodedSourceProbe());
    var pastTheEnd =
        createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
            .startPosition(Optional.of(Duration.ofDays(1)))
            .build();
    var session = accepted(service.createSession(pastTheEnd));

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");

    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "360p")).isFalse();
  }

  @Test
  @DisplayName(
      "Should list every variant and start none when the stream session ends while the server"
          + " builds a playlist that would leave the first-listed variant out")
  void shouldListEveryVariantAndStartNoneWhenTheStreamSessionEndsDuringItsPlaylist() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    service.endStreamSession(session.getRegistration());

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");

    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "360p")).isFalse();
  }

  @Test
  @DisplayName(
      "Should list the first-listed variant when the top kept variant has a job attempt that does"
          + " not run as the playlist is served")
  void shouldListTheFirstListedVariantWhenTheTopKeptVariantHasAJobAttemptThatDoesNotRun() {
    // The job attempt that creation started ends, and recovery replaces it, not a start. So the
    // playlist served again lists every variant.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    assertThat(listedVariants(session)).first().isEqualTo("360p/stream.m3u8");

    transcodeExecutor.markDead(session.getStreamSessionId(), "360p");

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should still leave out the variants over the upload budget when the top kept variant's job"
          + " attempt has stored its last segment")
  void shouldStillLeaveOutTheVariantsOverTheBudgetWhenTheTopKeptVariantsJobAttemptCompleted() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
    var started = transcodeExecutor.getStartedRequests().getLast();

    transcodeExecutor.markDead(session.getStreamSessionId(), "360p");
    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "360p")).isFalse();
    producerLifecycle.settleCompletedJobAttempt(completionOf360p(session, started.attemptId()));

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
    assertThat(transcodeExecutor.getStartedRequests().getLast()).isEqualTo(started);
  }

  @Test
  @DisplayName(
      "Should still leave out the variants over the upload budget when every job slot is taken after"
          + " the kept variant's job attempt has stored its last segment")
  void shouldStillLeaveOutTheVariantsOverTheBudgetWhenEverySlotIsTakenAfterTheKeptOneCompleted() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    var started = transcodeExecutor.getStartedRequests().getLast();
    transcodeExecutor.markDead(session.getStreamSessionId(), "360p");
    producerLifecycle.settleCompletedJobAttempt(completionOf360p(session, started.attemptId()));

    transcodeExecutor.limitJobSlots(0);

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  // The finished job attempt never stored the segment that the player now requests.
  @Test
  @DisplayName(
      "Should list every variant when the kept variant has completed and then failed for want of a"
          + " job slot")
  void shouldListEveryVariantWhenTheKeptVariantHasCompletedAndThenFailedForWantOfAJobSlot() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    var started = transcodeExecutor.getStartedRequests().getLast();
    transcodeExecutor.markDead(session.getStreamSessionId(), "360p");
    producerLifecycle.settleCompletedJobAttempt(completionOf360p(session, started.attemptId()));
    transcodeExecutor.limitJobSlots(0);
    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");

    coordinator.deliver(session.getRegistration(), "360p", "360p/segment0.m4s");

    assertThat(session.getVariantHandle("360p").orElseThrow().status())
        .isEqualTo(TranscodeStatus.FAILED);
    assertThat(listedVariants(session))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");
  }

  // The worker's report about the job attempt before a seek arrives after the newer one's.
  @Test
  @DisplayName(
      "Should still leave out the variants over the upload budget when an earlier job attempt of"
          + " the completed variant reports its end late")
  void shouldStillLeaveOutTheVariantsOverTheBudgetWhenAnEarlierJobAttemptReportsItsEndLate() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createEncodeSession();
    var started = transcodeExecutor.getStartedRequests().getLast();
    transcodeExecutor.markDead(session.getStreamSessionId(), "360p");
    producerLifecycle.settleCompletedJobAttempt(completionOf360p(session, started.attemptId()));

    producerLifecycle.settleCompletedJobAttempt(completionOf360p(session, UUID.randomUUID()));

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  private static CompletedJobAttempt completionOf360p(StreamSession session, UUID jobAttemptId) {
    return CompletedJobAttempt.builder()
        .registration(session.getRegistration())
        .jobAttemptId(jobAttemptId)
        .variantLabel("360p")
        .sourceEndedEarly(Optional.empty())
        .build();
  }

  // ADR 0104: a suspended stream session does not count, so the budget leaves its playlist whole.
  @Test
  @DisplayName(
      "Should list every variant and start none when the stream session is suspended and its"
          + " first-listed variant does not fit the upload budget")
  void shouldListEveryVariantAndStartNoneWhenASuspendedSessionsFirstListedVariantDoesNotFit() {
    // The budget leaves room for 360p alone, which has had no job attempt.
    var session = playFirstListedEncodeBesideAnActiveCopy();
    producerLifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);
    setInternetUploadMegabitsPerSecond(8);

    assertThat(listedVariants(session))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");

    assertThat(session.isSuspended()).isTrue();
    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "360p")).isFalse();
  }

  @Test
  @DisplayName(
      "Should list every variant and start none when the stream session was suspended after one of"
          + " its variants failed")
  void shouldListEveryVariantAndStartNoneWhenTheSessionWasSuspendedAfterAVariantFailed() {
    // The budget leaves room for 360p alone, which has had no job attempt.
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    var failing = producerLifecycle.prepareRequestedVariant(registration, "720p", "720p/init.mp4");
    transcodeExecutor.markDead(session.getStreamSessionId(), "720p");
    transcodeExecutor.refuseTarget(ExecutionTargetId.LOCAL);
    producerLifecycle.recoverResolved(failing);
    assertThat(session.getVariantHandle("720p").orElseThrow().status())
        .isEqualTo(TranscodeStatus.FAILED);
    producerLifecycle.suspendIfLastAccessedBefore(registration, Instant.MAX);
    setInternetUploadMegabitsPerSecond(8);

    assertThat(listedVariants(session))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");

    assertThat(transcodeExecutor.isRunning(registration, "360p")).isFalse();
  }

  @Test
  @DisplayName(
      "Should list every variant when the stream session is suspended and only variants above its"
          + " first-listed variant do not fit the upload budget")
  void shouldListEveryVariantWhenOnlyVariantsAboveASuspendedSessionsFirstListedOneDoNotFit() {
    // The budget leaves room for the first-listed 480p, and not for 720p or 1080p.
    var session = playFirstListedEncodeBesideAnActiveCopy();
    producerLifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);
    setInternetUploadMegabitsPerSecond(10);

    assertThat(listedVariants(session))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");

    assertThat(withheldVariants()).isZero();
  }

  @Test
  @DisplayName(
      "Should list every variant and start none when a suspension comes after the upload budget"
          + " left variants out and before the top kept variant starts")
  void shouldListEveryVariantAndStartNoneWhenASuspensionComesBeforeTheTopKeptVariantStarts() {
    // Serving the playlist first takes the session mutex to start 360p.
    var mutex = new PausingMutexFactory();
    sessionMutex = mutex;
    service = serviceWith(transcodeExecutor, runtimeRegistry);
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    setInternetUploadMegabitsPerSecond(8);
    mutex.beforeThisThreadsNextLock(
        () -> producerLifecycle.suspendIfLastAccessedBefore(registration, Instant.MAX));

    assertThat(listedVariants(session))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");

    assertThat(session.isSuspended()).isTrue();
    assertThat(transcodeExecutor.isRunning(registration, "360p")).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"480p/init.mp4", "480p/segment1.m4s"})
  @DisplayName(
      "Should start the top kept variant again when the player resumes only the played variant"
          + " after a suspension")
  void shouldStartTheTopKeptVariantAgainWhenThePlayerResumesOnlyThePlayedVariant(String resuming) {
    // The budget leaves room for 360p alone. The suspension ends the job attempts of the played
    // 480p and of the 360p that the playlist started, and the player's request resumes only 480p.
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    setInternetUploadMegabitsPerSecond(8);
    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
    producerLifecycle.suspendIfLastAccessedBefore(registration, Instant.MAX);
    storeFirstSegmentsAsEachLadderVariantStarts();
    assertThat(coordinator.deliver(registration, "480p", resuming))
        .isInstanceOf(SegmentDelivery.Ready.class);

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");

    assertThat(transcodeExecutor.isRunning(registration, "360p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should start no variant when it serves a playlist that the upload budget leaves whole")
  void shouldStartNoVariantWhenItServesAPlaylistThatTheUploadBudgetLeavesWhole() {
    // 80% of 20 Mb/s leaves room for every variant, so the playlist lists every variant and only
    // 480p, started with the stream session, runs.
    setInternetUploadMegabitsPerSecond(20);
    var session = createEncodeSession();

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::variantLabel)
        .containsExactly("480p");
  }

  @Test
  @DisplayName(
      "Should list the first-listed variant when the top kept variant cannot start as the playlist"
          + " is served")
  void shouldListTheFirstListedVariantWhenTheTopKeptVariantCannotStartAsThePlaylistIsServed() {
    // The encode starts its first-listed 480p while the budget is off. The budget would then leave
    // out 480p, but no worker takes the 360p job.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var session = createEncodeSession();
    setInternetUploadMegabitsPerSecond(8);
    transcodeExecutor.failUntargetedStarts();

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
    assertThat(withheldVariants()).isZero();
  }

  @Test
  @DisplayName(
      "Should list the first-listed variant when the only variant that the upload budget keeps"
          + " failed on its hardware encoder")
  void shouldListTheFirstListedVariantWhenTheOnlyKeptVariantFailedOnItsHardwareEncoder() {
    // 80% of 8 Mb/s leaves 1.4 Mb/s beside the active copy, which keeps only 360p, whose hardware
    // encoder failed in this stream session.
    var session = playFirstListedEncodeAfterTheLowestVariantsHardwareEncoderFailed();

    setInternetUploadMegabitsPerSecond(8);

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
    assertThat(withheldVariants()).isZero();
  }

  @Test
  @DisplayName(
      "Should not start a variant again when its hardware encoder failed and the upload budget keeps"
          + " only that variant in a served playlist")
  void shouldNotStartAVariantAgainWhenItsHardwareEncoderFailedAndTheBudgetKeepsOnlyIt() {
    // 80% of 8 Mb/s leaves 1.4 Mb/s beside the active copy, which keeps only 360p.
    var session = playFirstListedEncodeAfterTheLowestVariantsHardwareEncoderFailed();
    setInternetUploadMegabitsPerSecond(8);

    listedVariants(session);

    assertThat(transcodeExecutor.getStartedRequests())
        .filteredOn(started -> started.registration().equals(session.getRegistration()))
        .extracting(TranscodeRequest::variantLabel)
        .containsExactly("480p", "360p");
  }

  @Test
  @DisplayName(
      "Should keep the running variant in the playlist when every variant that the upload budget"
          + " keeps failed on its hardware encoder")
  void shouldKeepTheRunningVariantInThePlaylistWhenEveryKeptVariantFailedOnItsHardwareEncoder() {
    // The player switches to 720p. The hardware encoders of the left 480p and of 360p, which an
    // initialization request started, fail before 720p's first segment stops both. 80% of 10 Mb/s
    // then leaves 3 Mb/s beside the active copy, which keeps only 480p and 360p.
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    producerLifecycle.prepareRequestedVariant(registration, "720p", "720p/segment1.m4s");
    producerLifecycle.prepareRequestedVariant(registration, "360p", "360p/init.mp4");
    transcodeExecutor.failHardwareEncoder(registration, "480p");
    transcodeExecutor.failHardwareEncoder(registration, "360p");
    segmentStore.addSegment(registration, "720p/segment1.m4s", new byte[] {1});
    assertThat(coordinator.deliver(registration, "720p", "720p/segment1.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(session.getVariantHandles()).containsOnlyKeys("720p");

    setInternetUploadMegabitsPerSecond(10);

    assertThat(listedVariants(session))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");
    assertThat(withheldVariants()).isZero();
  }

  // The player plays the encode's first-listed 480p beside a copy that counts at 5 Mb/s. Its
  // initialization request started 360p, whose hardware encoder failed, and its next request of
  // 480p stopped 360p.
  private StreamSession playFirstListedEncodeAfterTheLowestVariantsHardwareEncoderFailed() {
    var session = playFirstListedEncodeBesideAnActiveCopy();
    var registration = session.getRegistration();
    producerLifecycle.prepareRequestedVariant(registration, "360p", "360p/init.mp4");
    transcodeExecutor.failHardwareEncoder(registration, "360p");
    segmentStore.addSegment(registration, "480p/segment1.m4s", new byte[] {1});
    assertThat(coordinator.deliver(registration, "480p", "480p/segment1.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(session.getVariantHandle("360p")).isEmpty();
    return session;
  }

  @Test
  @DisplayName(
      "Should leave the copy out of a served playlist when the top variant that the upload budget"
          + " keeps failed on its hardware encoder and a lower kept variant can start")
  void shouldLeaveTheCopyOutWhenTheTopKeptVariantFailedOnItsHardwareEncoderAndALowerOneCanStart() {
    var session = playALowerVariantAfterTheTopKeptVariantsHardwareEncoderFailed();

    assertThat(listedVariants(session)).isNotEmpty().doesNotContain("stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should start the next variant that the upload budget keeps for a served playlist when the"
          + " top kept variant failed on its hardware encoder")
  void shouldStartTheNextKeptVariantForAServedPlaylistWhenTheTopKeptVariantFailedOnItsEncoder() {
    var session = playALowerVariantAfterTheTopKeptVariantsHardwareEncoderFailed();

    listedVariants(session);

    assertThat(transcodeExecutor.getStartedRequests())
        .filteredOn(started -> started.registration().equals(session.getRegistration()))
        .extracting(TranscodeRequest::variantLabel)
        .containsExactly("720p", "480p");
  }

  // 80% of 11 Mb/s leaves 3.8 Mb/s beside the active copy. So the budget leaves this 5 Mb/s copy
  // out, and creation starts 720p (3.125 Mb/s). Its hardware encoder fails, and the player's
  // request of a stored 480p segment stops it.
  private StreamSession playALowerVariantAfterTheTopKeptVariantsHardwareEncoderFailed() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(11);
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var registration = session.getRegistration();
    transcodeExecutor.failHardwareEncoder(registration, "720p");
    segmentStore.addSegment(registration, "480p/segment0.m4s", new byte[] {1});
    assertThat(coordinator.deliver(registration, "480p", "480p/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(session.getVariantHandles()).isEmpty();
    return session;
  }

  // From then on, the methods that call the rig use the second service.
  private StreamSessionService serviceWith(
      FakeTranscodeExecutor executor, FakeRuntimeStreamSessionRegistry registry) {
    rig =
        rig.toBuilder()
            .transcodeExecutor(executor)
            .runtimeRegistry(registry)
            .sessionMutex(sessionMutex)
            .build();
    coordinator = rig.coordinator();
    producerLifecycle = rig.producerLifecycle();
    uploadBudget = rig.uploadBudget();
    return rig.service();
  }

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return rig.createSession(mediaFileId, profileId, options);
  }

  private CreateStreamSessionCommand localNetworkEncode() {
    return rig.localNetworkEncode();
  }

  private StreamSession createEncodeSession() {
    return rig.createEncodeSession();
  }

  private StreamSession playFirstListedEncodeBesideAnActiveCopy() {
    return rig.playFirstListedEncodeBesideAnActiveCopy();
  }

  private void storeFirstSegmentsAsEachLadderVariantStarts() {
    rig.storeFirstSegmentsAsEachLadderVariantStarts();
  }

  private void setInternetUploadMegabitsPerSecond(int megabitsPerSecond) {
    rig.setInternetUploadMegabitsPerSecond(megabitsPerSecond);
  }

  private List<String> listedVariants(StreamSession session) {
    return StreamSessionServiceRig.listedVariants(session, uploadBudget);
  }

  private double withheldVariants() {
    return rig.withheldVariants();
  }
}
