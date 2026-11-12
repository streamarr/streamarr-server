package com.streamarr.server.services.streaming.delivery;

import static com.streamarr.server.fixtures.HlsStreamingServiceFixture.hlsStreamingServiceBuilder;
import static com.streamarr.server.fixtures.MediaSegmentUploadFixture.publishedByRunningJobAttempt;
import static com.streamarr.server.fixtures.SegmentRequestFixture.earliestArrivingSegmentRequestBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.sessionWithDurationBuilder;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.h264Nvenc;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.libx264;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.CompletedJobAttempt;
import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.SourceEndedEarly;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.domain.streaming.VariantEncoder;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.StreamingRigFixture.StreamingRig;
import com.streamarr.server.fixtures.UnservedSegmentsFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.streaming.MediaSegmentPublicationListener;
import com.streamarr.server.services.streaming.ProducerLifecycleService;
import com.streamarr.server.services.streaming.RecoveryResult;
import com.streamarr.server.services.streaming.ShortCopyListener;
import com.streamarr.server.services.streaming.StoredSegment;
import com.streamarr.server.services.streaming.TargetedStart;
import com.streamarr.server.services.streaming.VariantRequirements;
import com.streamarr.server.services.streaming.events.JobAttemptCompletedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.playlist.SegmentNames;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Segment Delivery Coordinator Tests")
class SegmentDeliveryCoordinatorTest {

  private static final Duration STALL_THRESHOLD = Duration.ofMillis(200);
  private static final ExecutionTargetId TARGET_A = new ExecutionTargetId("worker-a");
  private static final ExecutionTargetId TARGET_B = new ExecutionTargetId("worker-b");
  private static final ExecutionTargetId TARGET_C = new ExecutionTargetId("worker-c");

  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private FakeTranscodeExecutor transcodeExecutor;
  private FakeSegmentStore segmentStore;
  private FakeRuntimeStreamSessionRegistry runtimeRegistry;
  private StreamingProperties properties;
  private ProducerLifecycleService lifecycle;
  private MediaSegmentPublicationListener publications;
  private MutableClock clock;
  private MutexFactory<UUID> sessionMutex;
  private SegmentDeliveryCoordinator coordinator;

  @BeforeEach
  void setUp() {
    transcodeExecutor = new FakeTranscodeExecutor();
    segmentStore = new FakeSegmentStore();
    runtimeRegistry = new FakeRuntimeStreamSessionRegistry();
    clock = new MutableClock();
    sessionMutex = new MutexFactory<>();
    properties =
        StreamingProperties.builder()
            .maxConcurrentTranscodes(3)
            .targetSegmentDuration(Duration.ofSeconds(6))
            .sessionTimeout(Duration.ofSeconds(60))
            .producerStallThreshold(STALL_THRESHOLD)
            .build();
    var rig = rigWith(transcodeExecutor, segmentStore);
    lifecycle = rig.lifecycle();
    publications = rig.mediaSegmentPublications();
    coordinator = rig.coordinator();
  }

  private StreamingRig rigWith(FakeTranscodeExecutor executor) {
    return rigWith(executor, segmentStore);
  }

  private StreamingRig rigWith(FakeTranscodeExecutor executor, FakeSegmentStore store) {
    return rigBuilder(executor, store).build();
  }

  private StreamingRigFixture.StreamingRigBuilder rigBuilder(
      FakeTranscodeExecutor executor, FakeSegmentStore store) {
    return StreamingRigFixture.streamingRigBuilder()
        .transcodeExecutor(executor)
        .segmentStore(store)
        .properties(properties)
        .runtimeRegistry(runtimeRegistry)
        .clock(clock)
        .sessionMutex(sessionMutex)
        .heldRequests(executor.heldSegmentRequests())
        .eventPublisher(events);
  }

  // Stores the segment, credits a media segment to the job attempt that runs its variant, then
  // wakes the requests held on the variant, as a worker's upload does.
  private void upload(UUID sessionId, String segmentName, byte[] data) {
    segmentStore.addSegment(sessionId, segmentName, data);
    runtimeRegistry
        .findById(sessionId)
        .flatMap(session -> publishedByRunningJobAttempt(session, segmentName, transcodeExecutor))
        .ifPresent(publications::onMediaSegmentPublished);
    heldRequests().wakeVariant(sessionId, variantOf(segmentName));
  }

  private static String variantOf(String segmentName) {
    var slash = segmentName.indexOf('/');
    if (slash < 0) {
      return StreamSession.defaultVariant();
    }

    return segmentName.substring(0, slash);
  }

  // Advances the clock, then wakes the requests held on the default variant so that they look
  // again at the new time, as the end of their wait at the stall deadline does.
  private void advanceClockThenWake(UUID sessionId, Duration duration) {
    clock.advance(duration);
    heldRequests().wakeVariant(sessionId, StreamSession.defaultVariant());
  }

  // Wakes the requests held on the default variant, then waits until one has looked again. A
  // request looks again only after its previous pass has returned.
  private void awaitNextLook(UUID sessionId) {
    awaitNextLook(sessionId, StreamSession.defaultVariant());
  }

  private void awaitNextLook(UUID sessionId, String variantLabel) {
    var looks = transcodeExecutor.livenessChecks();
    heldRequests().wakeVariant(sessionId, variantLabel);
    transcodeExecutor.awaitLivenessCheckCount(looks + 1);
  }

  // Uploads an earlier segment, then waits until the held request has looked at it as progress.
  private void uploadProgress(UUID sessionId, String segmentName) {
    var looks = transcodeExecutor.livenessChecks();
    upload(sessionId, segmentName, new byte[] {1});
    transcodeExecutor.awaitLivenessCheckCount(looks + 1);
  }

  // Destroys the session as the service does. Its removal waits for the session mutex, so a
  // replacement in flight cannot save the destroyed session back into the registry.
  private void destroy(UUID sessionId) {
    hlsStreamingServiceBuilder()
        .meterRegistry(new SimpleMeterRegistry())
        .segmentStore(segmentStore)
        .runtimeRegistry(runtimeRegistry)
        .producerLifecycle(lifecycle)
        .deliveryCoordinator(coordinator)
        .unservedSegments(UnservedSegmentsFixture.unservedSegments())
        .build()
        .destroySession(sessionId);
  }

  // Completes the copy's job attempt after the default probe's streams, which state no end time,
  // so the copy ends normally.
  private void completeShort(StreamSession copy) {
    completeShortCopy(copy);
    assertThat(copy.getNormalEnd()).isPresent();
  }

  // Settles the completion of the copy's job attempt after its stored segments, then ends the job
  // attempt as the worker's completion report does.
  private void completeShortCopy(StreamSession copy) {
    new ShortCopyListener(lifecycle, new CapturingEventPublisher())
        .onJobAttemptCompleted(
            JobAttemptCompletedEvent.builder()
                .streamSessionId(copy.getSessionId())
                .jobAttemptId(copy.getHandle().orElseThrow().attemptId())
                .variantLabel(StreamSession.defaultVariant())
                .build());
    assertThat(copy.getShortCopy()).isPresent();
    transcodeExecutor.markDead(copy.getSessionId());
  }

  // Delivers on its own thread and returns once the request waits without a deadline for a wake,
  // as only a request past a short copy's normal end does: every other held request waits until
  // its stall deadline.
  private BoundedTask<SegmentDelivery> deliveryHeldWithoutDeadline(
      UUID sessionId, String segmentName) {
    var delivery =
        BoundedTask.start(
            () -> coordinator.deliver(sessionId, StreamSession.defaultVariant(), segmentName));
    awaitWaitWithoutDeadline(delivery);
    return delivery;
  }

  private static void awaitWaitWithoutDeadline(BoundedTask<SegmentDelivery> delivery) {
    await()
        .pollInterval(Duration.ofMillis(1))
        .atMost(Duration.ofSeconds(5))
        .until(delivery::isAwaitingALatchWithoutDeadline);
  }

  private HeldSegmentRequests heldRequests() {
    return transcodeExecutor.heldSegmentRequests();
  }

  private StreamSession startedSession() {
    return started(defaultSessionBuilder().build());
  }

  private CompletableFuture<SegmentDelivery> deliverAsync(UUID sessionId, String segmentName) {
    return deliverAsync(sessionId, StreamSession.defaultVariant(), segmentName);
  }

  private CompletableFuture<SegmentDelivery> deliverAsync(
      UUID sessionId, String variantLabel, String segmentName) {
    return CompletableFuture.supplyAsync(
        () -> coordinator.deliver(sessionId, variantLabel, segmentName),
        Thread::startVirtualThread);
  }

  // Delivers on another thread and returns once the request waits for a wake until its stall
  // deadline. The request reads that deadline under the session mutex after its look, so only its
  // wait shows that it has released the mutex for good.
  private CompletableFuture<SegmentDelivery> heldDelivery(UUID sessionId, String segmentName) {
    return heldDelivery(sessionId, StreamSession.defaultVariant(), segmentName);
  }

  private CompletableFuture<SegmentDelivery> heldDelivery(
      UUID sessionId, String variantLabel, String segmentName) {
    var requester = new AtomicReference<Thread>();
    var delivery =
        CompletableFuture.supplyAsync(
            () -> coordinator.deliver(sessionId, variantLabel, segmentName),
            task -> requester.set(Thread.startVirtualThread(task)));
    await()
        .pollInterval(Duration.ofMillis(1))
        .atMost(Duration.ofSeconds(5))
        .until(() -> BoundedTask.isAwaitingALatchWithDeadline(requester.get()));
    return delivery;
  }

  @Test
  @DisplayName(
      "Should serve a segment the moment it exists without waiting for its successor when delivering a segment")
  void shouldServeSegmentTheMomentItExistsWithoutWaitingForItsSuccessorWhenDeliveringSegment() {
    var session = startedSession();
    segmentStore.addSegment(session.getSessionId(), "segment0.m4s", new byte[] {0x47});

    var delivery =
        coordinator.deliver(session.getSessionId(), StreamSession.defaultVariant(), "segment0.m4s");

    assertThat(StoredSegments.bytes(delivery)).containsExactly(0x47);
  }

  @Test
  @DisplayName("Should return session ended when the session does not exist")
  void shouldReturnSessionEndedWhenTheSessionDoesNotExist() {
    var delivery =
        coordinator.deliver(UUID.randomUUID(), StreamSession.defaultVariant(), "segment0.m4s");

    assertThat(delivery).isInstanceOf(SegmentDelivery.SessionEnded.class);
  }

  @Test
  @DisplayName("Should hold no request when a request reaches a destroyed session")
  void shouldHoldNoRequestWhenARequestReachesADestroyedSession() {
    var meterRegistry = new SimpleMeterRegistry();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(runtimeRegistry)
            .clock(clock)
            .heldRequests(new HeldSegmentRequests(meterRegistry))
            .build();
    var session = defaultSessionBuilder().build();
    runtimeRegistry.save(session);
    rig.lifecycle().startFirstListedVariant(session);
    runtimeRegistry.removeById(session.getSessionId());
    rig.coordinator().forgetSession(session.getSessionId());

    var delivery =
        rig.coordinator()
            .deliver(session.getSessionId(), StreamSession.defaultVariant(), "segment1.m4s");

    assertThat(delivery).isInstanceOf(SegmentDelivery.SessionEnded.class);
    assertThat(meterRegistry.get("streamarr.streaming.held_segment_requests").gauge().value())
        .isZero();
  }

  @Test
  @DisplayName("Should return session ended when the variant is unknown on a live session")
  void shouldReturnSessionEndedWhenTheVariantIsUnknownOnALiveSession() {
    var session = startedSession();

    var delivery = coordinator.deliver(session.getSessionId(), "1080p", "1080p/segment0.m4s");

    assertThat(delivery).isInstanceOf(SegmentDelivery.SessionEnded.class);
    assertThat(transcodeExecutor.isRunning(session.getSessionId(), StreamSession.defaultVariant()))
        .isTrue();
  }

  @Test
  @DisplayName(
      "Should return session ended without entering recovery when destruction follows the initial session lookup")
  void shouldReturnSessionEndedWithoutEnteringRecoveryWhenDestructionFollowsInitialSessionLookup()
      throws Exception {
    var destroyRaceRegistry = new DestroyAfterLookupRegistry();
    runtimeRegistry = destroyRaceRegistry;
    var rig = rigWith(transcodeExecutor, segmentStore);
    var session = defaultSessionBuilder().build();
    var sessionId = session.getSessionId();
    runtimeRegistry.save(session);
    rig.lifecycle().startFirstListedVariant(session);
    destroyRaceRegistry.destroyAfterNextLookup(
        () -> {
          runtimeRegistry.removeById(sessionId);
          rig.coordinator().forgetSession(sessionId);
        });

    var outcome = new AtomicReference<SegmentDelivery>();
    var delivery =
        Thread.ofVirtual()
            .name("delivery-destroy-race")
            .start(
                () ->
                    outcome.set(
                        rig.coordinator()
                            .deliver(sessionId, StreamSession.defaultVariant(), "segment0.m4s")));

    try {
      delivery.join(2000);

      assertThat(delivery.isAlive()).isFalse();
      assertThat(outcome.get()).isInstanceOf(SegmentDelivery.SessionEnded.class);
    } finally {
      delivery.interrupt();
      delivery.join(2000);
    }
  }

  @Test
  @DisplayName(
      "Should serve a last-gasp publication that races the exhaustion when delivering a segment")
  void shouldServeALastGaspPublicationThatRacesTheExhaustionWhenDeliveringSegment()
      throws Exception {
    var trapStore = new TrapSegmentStore();
    var rig = rigWith(transcodeExecutor, trapStore);
    var session = defaultSessionBuilder().build();
    var sessionId = session.getSessionId();
    runtimeRegistry.save(session);
    rig.lifecycle().startFirstListedVariant(session);
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B));
    transcodeExecutor.refuseTarget(TARGET_A);
    transcodeExecutor.refuseTarget(TARGET_B);
    transcodeExecutor.markDead(sessionId);

    // Trap the exhauster between markExhausted (variant now FAILED) and its terminal check; a
    // publication landing in that window must be served, never reported unrecoverable.
    var outcome = new AtomicReference<SegmentDelivery>();
    var exhauster =
        new Thread(
            () ->
                outcome.set(
                    rig.coordinator()
                        .deliver(sessionId, StreamSession.defaultVariant(), "segment0.m4s")),
            "last-gasp-exhauster");
    trapStore.armTrap(
        exhauster, () -> session.getHandle().orElseThrow().status() == TranscodeStatus.FAILED);
    exhauster.start();
    assertThat(trapStore.reachedTrap.await(5, TimeUnit.SECONDS)).isTrue();

    trapStore.addSegment(sessionId, "segment0.m4s", new byte[] {0x47});
    trapStore.releaseTrap.countDown();
    exhauster.join(5000);

    assertThat(StoredSegments.bytes(outcome.get())).containsExactly(0x47);
  }

  // ADR 0052: no job attempt can make a segment past a short copy's normal end, and a refusal
  // would race with the client's own end of playback.
  @Test
  @DisplayName(
      "Should hold a request past the normal end without a job attempt until the stream session ends")
  void shouldHoldARequestPastTheNormalEndWithoutAJobAttemptUntilTheStreamSessionEnds()
      throws Exception {
    var copy = startedSession();
    var sessionId = copy.getSessionId();
    upload(sessionId, "segment0.m4s", new byte[] {1});
    upload(sessionId, "segment1.m4s", new byte[] {2});
    completeShort(copy);
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    try (var pastTheEnd = deliveryHeldWithoutDeadline(sessionId, "segment2.m4s")) {
      assertThat(coordinator.deliver(sessionId, StreamSession.defaultVariant(), "segment1.m4s"))
          .extracting(StoredSegments::bytes)
          .isEqualTo(new byte[] {2});
      assertThat(transcodeExecutor.getStartedRequests()).hasSize(startedBefore);
      destroy(sessionId);
      assertThat(pastTheEnd.await(Duration.ofSeconds(2)))
          .isEqualTo(new SegmentDelivery.SessionEnded());
    }
  }

  // ADR 0064: a resume at or past the media end has already ended normally, so no request of its
  // stream session, the initialization segment included, starts a job attempt.
  @ParameterizedTest
  @ValueSource(strings = {"init.mp4", "segment0.m4s"})
  @DisplayName(
      "Should hold a request of a finished resume without a job attempt until the stream session"
          + " ends")
  void shouldHoldARequestOfAFinishedResumeWithoutAJobAttemptUntilTheStreamSessionEnds(
      String segmentName) throws Exception {
    var finished = defaultSessionBuilder().startPosition(Duration.ofDays(1)).build();
    assertThat(finished.getNormalEnd()).isPresent();
    runtimeRegistry.save(finished);
    var sessionId = finished.getSessionId();

    try (var held = deliveryHeldWithoutDeadline(sessionId, segmentName)) {
      assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
      destroy(sessionId);
      assertThat(held.await(Duration.ofSeconds(2))).isEqualTo(new SegmentDelivery.SessionEnded());
    }
  }

  @Test
  @DisplayName(
      "Should answer a request held past the normal end as cancelled when the server shuts down")
  void shouldAnswerARequestHeldPastTheNormalEndAsCancelledWhenTheServerShutsDown()
      throws Exception {
    var copy = startedSession();
    var sessionId = copy.getSessionId();
    upload(sessionId, "segment0.m4s", new byte[] {1});
    upload(sessionId, "segment1.m4s", new byte[] {2});
    completeShort(copy);

    try (var pastTheEnd = deliveryHeldWithoutDeadline(sessionId, "segment2.m4s")) {
      heldRequests().wakeEveryRequestForShutdown();

      assertThat(pastTheEnd.await(Duration.ofSeconds(2)))
          .isEqualTo(new SegmentDelivery.Cancelled());
    }
  }

  @Test
  @DisplayName(
      "Should answer a request for a missing segment as cancelled at once when the server already"
          + " shuts down")
  void shouldAnswerARequestForAMissingSegmentAsCancelledAtOnceWhenTheServerAlreadyShutsDown()
      throws Exception {
    // A stall deadline far past the wait, so only the shutdown ends the request within it.
    properties =
        StreamingProperties.builder()
            .maxConcurrentTranscodes(3)
            .targetSegmentDuration(Duration.ofSeconds(6))
            .sessionTimeout(Duration.ofSeconds(60))
            .producerStallThreshold(Duration.ofMinutes(1))
            .build();
    var rig = rigWith(transcodeExecutor);
    lifecycle = rig.lifecycle();
    coordinator = rig.coordinator();
    var sessionId = startedSession().getSessionId();
    upload(sessionId, "segment0.m4s", new byte[] {1});
    heldRequests().wakeEveryRequestForShutdown();

    try (var missing =
        BoundedTask.start(
            () -> coordinator.deliver(sessionId, StreamSession.defaultVariant(), "segment1.m4s"))) {
      assertThat(missing.await(Duration.ofSeconds(2))).isEqualTo(new SegmentDelivery.Cancelled());
    }

    assertThat(
            StoredSegments.bytes(
                coordinator.deliver(sessionId, StreamSession.defaultVariant(), "segment0.m4s")))
        .containsExactly(1);
  }

  @Test
  @DisplayName(
      "Should keep holding a request that waited for the copy when the copy's completion shows the normal end")
  void shouldKeepHoldingARequestThatWaitedForTheCopyWhenTheCopysCompletionShowsTheNormalEnd()
      throws Exception {
    var copy = startedSession();
    var sessionId = copy.getSessionId();
    upload(sessionId, "segment0.m4s", new byte[] {1});
    var looks = transcodeExecutor.livenessChecks(sessionId, StreamSession.defaultVariant());
    try (var waiting =
        BoundedTask.start(
            () -> coordinator.deliver(sessionId, StreamSession.defaultVariant(), "segment3.m4s"))) {
      transcodeExecutor.awaitLivenessCheckCount(
          sessionId, StreamSession.defaultVariant(), looks + 1);
      var startedBefore = transcodeExecutor.getStartedRequests().size();

      completeShort(copy);

      awaitWaitWithoutDeadline(waiting);
      assertThat(transcodeExecutor.getStartedRequests()).hasSize(startedBefore);
      destroy(sessionId);
      assertThat(waiting.await(Duration.ofSeconds(2)))
          .isEqualTo(new SegmentDelivery.SessionEnded());
    }
  }

  // ADR 0052: the playback session falls back to an encode, and a 503 sends the client to it.
  @Test
  @DisplayName(
      "Should answer unrecoverable without a job attempt for a segment past a copy that a source stream outlasts")
  void shouldAnswerUnrecoverableWithoutAJobAttemptForASegmentPastACopyThatASourceStreamOutlasts() {
    var probe =
        defaultProbeBuilder()
            .streams(
                List.of(
                    ProbeFixture.audioStreamBuilder("aac")
                        .endTime(Optional.of(Duration.ofMinutes(10)))
                        .build()))
            .build();
    var copy = defaultSessionBuilder().mediaProbe(probe).build();
    runtimeRegistry.save(copy);
    lifecycle.startFirstListedVariant(copy);
    upload(copy.getSessionId(), "segment0.m4s", new byte[] {1});
    completeShortCopy(copy);
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var delivery =
        coordinator.deliver(copy.getSessionId(), StreamSession.defaultVariant(), "segment1.m4s");

    assertThat(delivery).isEqualTo(new SegmentDelivery.Unrecoverable());
    assertThat(copy.getNormalEnd()).isEmpty();
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startedBefore);
  }

  @Test
  @DisplayName(
      "Should reject a segment name matching no naming scheme without disturbing the producer when delivering a segment")
  void
      shouldRejectSegmentNameMatchingNoNamingSchemeWithoutDisturbingTheProducerWhenDeliveringSegment()
          throws Exception {
    var session = startedSession();

    var delivery = deliverAsync(session.getSessionId(), "foo.m4s");

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.SessionEnded.class);
    assertThat(transcodeExecutor.isRunning(session.getSessionId(), StreamSession.defaultVariant()))
        .isTrue();
    assertThat(transcodeExecutor.getStoppedVariants()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should reject a media segment past the advertised timeline without disturbing the producer when delivering a segment")
  void
      shouldRejectMediaSegmentPastTheAdvertisedTimelineWithoutDisturbingTheProducerWhenDeliveringSegment()
          throws Exception {
    var sixtySecondSession = sessionWithDurationBuilder(60).build();
    runtimeRegistry.save(sixtySecondSession);
    lifecycle.startFirstListedVariant(sixtySecondSession);
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var delivery = deliverAsync(sixtySecondSession.getSessionId(), "segment10.m4s");

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.SessionEnded.class);
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startedBefore);
    assertThat(transcodeExecutor.getStopped()).isEmpty();
    assertThat(
            transcodeExecutor.isRunning(
                sixtySecondSession.getSessionId(), StreamSession.defaultVariant()))
        .isTrue();
  }

  @Test
  @DisplayName(
      "Should answer a stored media segment past the advertised timeline as not found when delivering a segment")
  void shouldAnswerStoredMediaSegmentPastTheAdvertisedTimelineAsNotFoundWhenDeliveringSegment()
      throws Exception {
    var sixtySecondSession = sessionWithDurationBuilder(60).build();
    runtimeRegistry.save(sixtySecondSession);
    lifecycle.startFirstListedVariant(sixtySecondSession);
    segmentStore.addSegment(sixtySecondSession.getSessionId(), "segment10.m4s", new byte[] {10});

    var delivery = deliverAsync(sixtySecondSession.getSessionId(), "segment10.m4s");

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.SessionEnded.class);
  }

  @Test
  @DisplayName(
      "Should reject a segment index that overflows the naming scheme when delivering a segment")
  void shouldRejectSegmentIndexThatOverflowsTheNamingSchemeWhenDeliveringSegment() {
    var session = startedSession();

    var delivery =
        coordinator.deliver(
            session.getSessionId(),
            StreamSession.defaultVariant(),
            "segment99999999999999999999.m4s");

    assertThat(delivery).isInstanceOf(SegmentDelivery.SessionEnded.class);
  }

  @Test
  @DisplayName(
      "Should keep waiting without replacement while the producer is alive when delivering a segment")
  void shouldKeepWaitingWithoutReplacementWhileTheProducerIsAliveWhenDeliveringSegment()
      throws Exception {
    var session = startedSession();
    var startsBefore = transcodeExecutor.getStartedRequests().size();

    // The request looks at its live producer, finds no segment, and waits for a wake; the frozen
    // clock means no stall is declared.
    var delivery = heldDelivery(session.getSessionId(), "segment1.m4s");
    assertThat(delivery).isNotDone();
    upload(session.getSessionId(), "segment1.m4s", new byte[] {1});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startsBefore);
  }

  @Test
  @DisplayName(
      "Should fail a held request at once when its producer dies and no target can replace it")
  void shouldFailHeldRequestAtOnceWhenItsProducerDiesAndNoTargetCanReplaceIt() throws Exception {
    var session = startedSession();
    var sessionId = session.getSessionId();
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A));
    transcodeExecutor.refuseTarget(TARGET_A);

    // The frozen clock keeps the producer 6.2 s of real time away from its startup stall
    // deadline, so only the death's wake can end the wait inside the 2 s bound below.
    var delivery = heldDelivery(sessionId, "segment1.m4s");
    transcodeExecutor.markDead(sessionId);

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.FAILED);
  }

  @Test
  @DisplayName("Should replace a held request's producer at once when the producer dies")
  void shouldReplaceHeldRequestsProducerAtOnceWhenTheProducerDies() throws Exception {
    var session = startedSession();
    var sessionId = session.getSessionId();
    var startsBefore = transcodeExecutor.getStartedRequests().size();

    var delivery = heldDelivery(sessionId, "segment1.m4s");
    transcodeExecutor.markDead(sessionId);
    // The replacement must start before the 6.2 s startup stall deadline could end the wait.
    transcodeExecutor.awaitStartedRequestCount(startsBefore + 1);
    upload(sessionId, "segment1.m4s", new byte[] {1});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStartedRequests().getLast().startSequenceNumber()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should replace a stalled producer at its stall deadline when nothing wakes the held request")
  void shouldReplaceStalledProducerAtItsStallDeadlineWhenNothingWakesTheHeldRequest()
      throws Exception {
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(runtimeRegistry)
            .heldRequests(heldRequests())
            .build();
    var session = defaultSessionBuilder().build();
    var sessionId = session.getSessionId();
    runtimeRegistry.save(session);
    rig.lifecycle().startFirstListedVariant(session);
    var startsBefore = transcodeExecutor.getStartedRequests().size();
    // A stored segment 0 takes the producer out of startup, so its 200 ms stall deadline runs on
    // the system clock from the request's first look.
    segmentStore.addSegment(sessionId, "segment0.m4s", new byte[] {1});

    var delivery =
        CompletableFuture.supplyAsync(
            () ->
                rig.coordinator()
                    .deliver(sessionId, StreamSession.defaultVariant(), "segment1.m4s"));
    transcodeExecutor.awaitStartedRequestCount(startsBefore + 1);
    upload(sessionId, "segment1.m4s", new byte[] {1});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStoppedVariants())
        .containsExactly(sessionId + "/" + StreamSession.defaultVariant());
  }

  @Test
  @DisplayName(
      "Should replace a dead producer at the requested segment's offset when delivering a segment")
  void shouldReplaceDeadProducerAtTheRequestedSegmentsOffsetWhenDeliveringSegment()
      throws Exception {
    var session = startedSession();
    transcodeExecutor.markDead(session.getSessionId());
    var startsBefore = transcodeExecutor.getStartedRequests().size();

    var delivery = deliverAsync(session.getSessionId(), "segment2.m4s");
    transcodeExecutor.awaitStartedRequestCount(startsBefore + 1);
    upload(session.getSessionId(), "segment2.m4s", new byte[] {2});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    var replacement = transcodeExecutor.getStartedRequests().getLast();
    assertThat(replacement.startSequenceNumber()).isEqualTo(2);
    assertThat(replacement.variantLabel()).isEqualTo(StreamSession.defaultVariant());
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
    assertThat(session.getHandle().orElseThrow().attemptId()).isEqualTo(replacement.attemptId());
  }

  @Test
  @DisplayName("Should replace a dead variant with its own geometry when delivering a segment")
  void shouldReplaceADeadVariantWithItsOwnGeometryWhenDeliveringASegment() throws Exception {
    var session = startedLadderSession();
    transcodeExecutor.markDead(session.getSessionId(), "480p");
    var startsBefore = transcodeExecutor.getStartedRequests().size();

    var delivery = deliverAsync(session.getSessionId(), "480p", "480p/segment0.m4s");
    transcodeExecutor.awaitStartedRequestCount(startsBefore + 1);
    upload(session.getSessionId(), "480p/segment0.m4s", new byte[] {1});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startedSince(startsBefore))
        .singleElement()
        .satisfies(
            replacement -> {
              assertThat(replacement.variantLabel()).isEqualTo("480p");
              assertThat(replacement.width()).isEqualTo(854);
            });
    assertThat(session.getVariantHandle("480p").orElseThrow().status())
        .isEqualTo(TranscodeStatus.ACTIVE);
  }

  @Test
  @DisplayName(
      "Should stop then replace a producer that is alive but stalled when delivering a segment")
  void shouldStopThenReplaceProducerThatIsAliveButStalledWhenDeliveringSegment() throws Exception {
    var session = startedSession();
    var startsBefore = transcodeExecutor.getStartedRequests().size();

    var delivery = heldDelivery(session.getSessionId(), "segment1.m4s");
    // Publishing segment0 takes the run out of startup, so the stall budget that follows is the
    // steady-state threshold measured from a real publication.
    uploadProgress(session.getSessionId(), "segment0.m4s");
    advanceClockThenWake(session.getSessionId(), STALL_THRESHOLD.plusMillis(50));
    transcodeExecutor.awaitStartedRequestCount(startsBefore + 1);
    upload(session.getSessionId(), "segment1.m4s", new byte[] {1});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStoppedVariants())
        .contains(session.getSessionId() + "/" + StreamSession.defaultVariant());
  }

  @Test
  @DisplayName("Should replace a producer at the exact stall threshold when delivering a segment")
  void shouldReplaceAProducerAtTheExactStallThresholdWhenDeliveringSegment() throws Exception {
    var session = startedSession();
    var startsBefore = transcodeExecutor.getStartedRequests().size();

    var delivery = heldDelivery(session.getSessionId(), "segment1.m4s");
    uploadProgress(session.getSessionId(), "segment0.m4s");
    advanceClockThenWake(session.getSessionId(), STALL_THRESHOLD);
    transcodeExecutor.awaitStartedRequestCount(startsBefore + 1);
    upload(session.getSessionId(), "segment1.m4s", new byte[] {1});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStoppedVariants())
        .contains(session.getSessionId() + "/" + StreamSession.defaultVariant());
  }

  @Test
  @DisplayName(
      "Should not replace a cold-starting producer that is still within its startup budget when delivering a segment")
  void shouldNotReplaceColdStartingProducerWithinItsStartupBudgetWhenDeliveringSegment()
      throws Exception {
    var session = startedSession();
    var startsBefore = transcodeExecutor.getStartedRequests().size();

    var delivery = heldDelivery(session.getSessionId(), "segment0.m4s");
    // A run that has published nothing yet has to encode a whole segment before it can; the
    // steady-state threshold alone would kill a healthy encoder and restart it identically.
    var looks = transcodeExecutor.livenessChecks();
    advanceClockThenWake(session.getSessionId(), STALL_THRESHOLD.plusMillis(50));
    transcodeExecutor.awaitLivenessCheckCount(looks + 1);

    assertThat(transcodeExecutor.getStoppedVariants()).isEmpty();
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startsBefore);
    // End the wait deterministically: cancel(true) cannot interrupt the supplier thread, and an
    // abandoned deliver would keep waiting for the rest of the JVM.
    destroy(session.getSessionId());
    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.SessionEnded.class);
  }

  @Test
  @DisplayName(
      "Should observe the run's own output as progress for a request at its start index when delivering a segment")
  void shouldObserveRunsOwnOutputAsProgressForRequestAtItsStartIndexWhenDeliveringSegment()
      throws Exception {
    var session = defaultSessionBuilder().build();
    runtimeRegistry.save(session);
    session.setCurrentSegment(900);
    lifecycle.startFirstListedVariant(session);
    var startsBefore = transcodeExecutor.getStartedRequests().size();

    // init.mp4 resolves to the run's start index, so no earlier segment can ever exist -- the
    // producer's own output is the only progress this request can observe.
    var delivery = heldDelivery(session.getSessionId(), "init.mp4");
    uploadProgress(session.getSessionId(), "segment900.m4s");
    // Past the steady-state threshold but far inside the startup budget. A replacement here can
    // only mean the published sibling was counted, taking the run out of startup.
    advanceClockThenWake(session.getSessionId(), STALL_THRESHOLD.plusMillis(50));

    transcodeExecutor.awaitStartedRequestCount(startsBefore + 1);
    assertThat(transcodeExecutor.getStoppedVariants()).hasSize(1);
    // End the wait deterministically: cancel(true) cannot interrupt the supplier thread, and an
    // abandoned deliver would keep waiting for the rest of the JVM.
    destroy(session.getSessionId());
    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.SessionEnded.class);
  }

  @Test
  @DisplayName("Should reset the stall clock when the producer publishes earlier segments")
  void shouldResetTheStallClockWhenTheProducerPublishesEarlierSegments() throws Exception {
    var session = startedSession();
    var startsBefore = transcodeExecutor.getStartedRequests().size();

    var delivery = heldDelivery(session.getSessionId(), "segment2.m4s");
    // Each earlier segment is published, then the held request looks at it, which advances the
    // frontier and resets the stall clock, before time advances by a sub-threshold gap. The reset
    // keeps those gaps from ever accumulating into a stall, so no replacement happens.
    uploadProgress(session.getSessionId(), "segment0.m4s");
    advanceClockThenWake(session.getSessionId(), STALL_THRESHOLD.minusMillis(50));
    uploadProgress(session.getSessionId(), "segment1.m4s");
    advanceClockThenWake(session.getSessionId(), STALL_THRESHOLD.minusMillis(50));
    upload(session.getSessionId(), "segment2.m4s", new byte[] {2});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startsBefore);
  }

  @Test
  @DisplayName(
      "Should resume a session suspended mid-wait instead of classifying it as dead when delivering a segment")
  void shouldResumeSessionSuspendedMidWaitInsteadOfClassifyingItAsDeadWhenDeliveringSegment()
      throws Exception {
    var session = startedSession();
    var startsBefore = transcodeExecutor.getStartedRequests().size();

    // Let the delivery reach its wait loop, then suspend the session out from under it.
    var delivery = heldDelivery(session.getSessionId(), "segment2.m4s");
    lifecycle.suspend(session.getSessionId());
    transcodeExecutor.awaitStartedRequestCount(startsBefore + 1);
    upload(session.getSessionId(), "segment2.m4s", new byte[] {2});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    // A planned suspension resumes through positioning; nothing is ever marked FAILED.
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
    assertThat(transcodeExecutor.getStartedTargets()).isEmpty();
  }

  @Test
  @DisplayName("Should try each eligible target at most once when replacements keep dying")
  void shouldTryEachEligibleTargetAtMostOnceWhenReplacementsKeepDying() throws Exception {
    var session = startedSession();
    var sessionId = session.getSessionId();
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B));
    transcodeExecutor.markDead(sessionId);

    var delivery = deliverAsync(sessionId, "segment0.m4s");
    // The fake records a start once its job runs, so the replacement that ends next is target A's.
    transcodeExecutor.awaitStartedTargetCount(1);
    // The first replacement dies before publishing anything: recovery continues, A is not
    // retried, and target B is next.
    transcodeExecutor.markDead(sessionId);
    transcodeExecutor.awaitStartedTargetCount(2);
    upload(sessionId, "segment0.m4s", new byte[] {1});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(TARGET_A, TARGET_B);
  }

  @Test
  @DisplayName(
      "Should retry the same target after a replacement publishes progress and dies again when delivering a segment")
  void shouldRetrySameTargetAfterReplacementPublishesProgressAndDiesAgainWhenDeliveringSegment()
      throws Exception {
    var session = startedSession();
    var sessionId = session.getSessionId();
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A));
    transcodeExecutor.markDead(sessionId);

    var firstDelivery = deliverAsync(sessionId, "segment0.m4s");
    transcodeExecutor.awaitStartedTargetCount(1);
    upload(sessionId, "segment0.m4s", new byte[] {1});

    assertThat(firstDelivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);

    transcodeExecutor.markDead(sessionId);
    var secondDelivery = deliverAsync(sessionId, "segment1.m4s");
    transcodeExecutor.awaitStartedTargetCount(2);
    upload(sessionId, "segment1.m4s", new byte[] {2});

    assertThat(secondDelivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(TARGET_A, TARGET_A);
  }

  @Test
  @DisplayName("Should return unrecoverable and mark the variant failed when every target refuses")
  void shouldReturnUnrecoverableAndMarkTheVariantFailedWhenEveryTargetRefuses() {
    var session = startedSession();
    exhaustRecovery(session);
  }

  @Test
  @DisplayName(
      "Should answer subsequent same-window requests with unrecoverable after exhaustion when delivering a segment")
  void
      shouldAnswerSubsequentSameWindowRequestsWithUnrecoverableAfterExhaustionWhenDeliveringSegment() {
    var session = startedSession();
    exhaustRecovery(session);

    var retry =
        coordinator.deliver(session.getSessionId(), StreamSession.defaultVariant(), "segment0.m4s");
    var drifted =
        coordinator.deliver(session.getSessionId(), StreamSession.defaultVariant(), "segment3.m4s");

    assertThat(retry).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(drifted).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.FAILED);
  }

  @Test
  @DisplayName("Should reopen recovery when a never-attempted target becomes eligible")
  void shouldReopenRecoveryWhenNeverAttemptedTargetBecomesEligible() throws Exception {
    var session = startedSession();
    var sessionId = session.getSessionId();
    exhaustRecovery(session);
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B, TARGET_C));

    var delivery = deliverAsync(sessionId, "segment0.m4s");
    transcodeExecutor.awaitStartedTarget(TARGET_C);
    upload(sessionId, "segment0.m4s", new byte[] {1});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
  }

  @Test
  @DisplayName(
      "Should try only the new worker and end unrecoverable when a worker that connects after the others failed fails too")
  void
      shouldTryOnlyTheNewWorkerAndEndUnrecoverableWhenAWorkerThatConnectsAfterTheOthersFailedFailsToo()
          throws Exception {
    var session = startedSession();
    var sessionId = session.getSessionId();
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B));
    transcodeExecutor.markDead(sessionId);
    var exhausted = deliverAsync(sessionId, "segment0.m4s");
    transcodeExecutor.awaitStartedTargetCount(1);
    transcodeExecutor.markDead(sessionId);
    transcodeExecutor.awaitStartedTargetCount(2);
    transcodeExecutor.markDead(sessionId);
    assertThat(exhausted.get(2, TimeUnit.SECONDS))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B, TARGET_C));

    var delivery = deliverAsync(sessionId, "segment0.m4s");
    transcodeExecutor.awaitStartedTargetCount(3);

    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(TARGET_A, TARGET_B, TARGET_C);

    transcodeExecutor.markDead(sessionId);

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(TARGET_A, TARGET_B, TARGET_C);
  }

  // The source ends after segment 40 and segments 40 to 99 are stored, so each replacement for
  // segment 100 restarts at segment 40 and repeats stored segments without making progress.
  @Test
  @DisplayName(
      "Should try only the new worker when a worker connects after replacements that repeated stored segments failed")
  void
      shouldTryOnlyTheNewWorkerWhenAWorkerConnectsAfterReplacementsThatRepeatedStoredSegmentsFailed()
          throws Exception {
    var session = startedSession();
    var sessionId = session.getSessionId();
    lifecycle.settleCompletedJobAttempt(
        CompletedJobAttempt.builder()
            .streamSessionId(sessionId)
            .jobAttemptId(session.getHandle().orElseThrow().attemptId())
            .variantLabel(StreamSession.defaultVariant())
            .sourceEndedEarly(Optional.of(new SourceEndedEarly(40, List.of())))
            .build());
    for (var index = 40; index < 100; index++) {
      segmentStore.addSegment(sessionId, SegmentNames.mediaSegmentName(index), new byte[] {1});
    }

    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B));
    var startsBefore = transcodeExecutor.getStartedRequests().size();
    var exhausted = deliverAsync(sessionId, "segment100.m4s");
    transcodeExecutor.awaitStartedRequestCount(startsBefore + 1);
    transcodeExecutor.markDead(sessionId);
    transcodeExecutor.awaitStartedTargetCount(1);
    transcodeExecutor.markDead(sessionId);
    transcodeExecutor.awaitStartedTargetCount(2);
    transcodeExecutor.markDead(sessionId);
    assertThat(exhausted.get(2, TimeUnit.SECONDS))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B, TARGET_C));

    var delivery = deliverAsync(sessionId, "segment100.m4s");
    transcodeExecutor.awaitStartedTargetCount(3);

    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(TARGET_A, TARGET_B, TARGET_C);
    assertThat(transcodeExecutor.getStartedRequests().getLast().startSequenceNumber())
        .isEqualTo(40);

    transcodeExecutor.markDead(sessionId);

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(TARGET_A, TARGET_B, TARGET_C);
  }

  @Test
  @DisplayName(
      "Should start on a worker that refused while full when a newer worker fails before progress and the full worker frees a job slot")
  void shouldStartOnAWorkerThatRefusedWhileFullWhenANewerWorkerFailsAndTheFullWorkerFreesAJobSlot()
      throws Exception {
    var session = startedLadderSession();
    var sessionId = session.getSessionId();
    transcodeExecutor.setExecutionTargets(List.of(TARGET_B));
    transcodeExecutor.limitJobSlots(TARGET_B, 0);
    transcodeExecutor.markDead(sessionId);
    var refused = deliverAsync(sessionId, "480p", "480p/segment0.m4s");
    assertThat(refused.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    transcodeExecutor.setExecutionTargets(List.of(TARGET_C, TARGET_B));

    var delivery = deliverAsync(sessionId, "480p", "480p/segment0.m4s");
    transcodeExecutor.awaitStartedTarget(TARGET_C);
    transcodeExecutor.limitJobSlots(TARGET_B, 1);
    transcodeExecutor.markDead(sessionId);
    transcodeExecutor.awaitStartedTarget(TARGET_B);
    upload(sessionId, "480p/segment0.m4s", new byte[] {1});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(TARGET_C, TARGET_B);
  }

  @Test
  @DisplayName(
      "Should start a newly connected worker before an older untried worker when the running replacement fails before progress")
  void
      shouldStartANewlyConnectedWorkerBeforeAnOlderUntriedWorkerWhenTheRunningReplacementFailsBeforeProgress()
          throws Exception {
    var sessionId = startedLadderSession().getSessionId();
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B));
    transcodeExecutor.markDead(sessionId);

    var delivery = deliverAsync(sessionId, "480p", "480p/segment0.m4s");
    transcodeExecutor.awaitStartedTarget(TARGET_A);
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B, TARGET_C));
    transcodeExecutor.markDead(sessionId);
    transcodeExecutor.awaitStartedTargetCount(2);
    upload(sessionId, "480p/segment0.m4s", new byte[] {1});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(TARGET_A, TARGET_C);
  }

  @Test
  @DisplayName(
      "Should start a newly connected worker before a worker that refused while full when that worker frees a job slot")
  void shouldStartANewlyConnectedWorkerBeforeAWorkerThatRefusedWhileFullWhenItFreesAJobSlot()
      throws Exception {
    var sessionId = startedLadderSession().getSessionId();
    transcodeExecutor.setExecutionTargets(List.of(TARGET_B));
    transcodeExecutor.limitJobSlots(TARGET_B, 0);
    transcodeExecutor.markDead(sessionId);
    var refused = deliverAsync(sessionId, "480p", "480p/segment0.m4s");
    assertThat(refused.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    transcodeExecutor.limitJobSlots(TARGET_B, 1);
    transcodeExecutor.setExecutionTargets(List.of(TARGET_B, TARGET_C));

    var delivery = deliverAsync(sessionId, "480p", "480p/segment0.m4s");
    transcodeExecutor.awaitStartedTargetCount(1);
    upload(sessionId, "480p/segment0.m4s", new byte[] {1});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(TARGET_C);
  }

  @Test
  @DisplayName(
      "Should end unrecoverable without starting a worker that refused as incompatible when a newer worker fails before progress")
  void shouldEndUnrecoverableWithoutStartingAWorkerThatRefusedAsIncompatibleWhenANewerWorkerFails()
      throws Exception {
    var sessionId = startedLadderSession().getSessionId();
    transcodeExecutor.setExecutionTargets(List.of(TARGET_B));
    transcodeExecutor.refuseTarget(TARGET_B);
    transcodeExecutor.markDead(sessionId);
    assertThat(deliverAsync(sessionId, "480p", "480p/segment0.m4s").get(2, TimeUnit.SECONDS))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    transcodeExecutor.setExecutionTargets(List.of(TARGET_C, TARGET_B));

    var delivery = deliverAsync(sessionId, "480p", "480p/segment0.m4s");
    transcodeExecutor.awaitStartedTarget(TARGET_C);
    transcodeExecutor.acceptTarget(TARGET_B);
    transcodeExecutor.markDead(sessionId);

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(TARGET_C);
  }

  @Test
  @DisplayName(
      "Should treat a relocation-distance request as a planned seek restart after failure when delivering a segment")
  void shouldTreatRelocationDistanceRequestAsPlannedSeekRestartAfterFailureWhenDeliveringSegment()
      throws Exception {
    var session = startedSession();
    var sessionId = session.getSessionId();
    exhaustRecovery(session);
    var targetedStartsBefore = transcodeExecutor.getStartedTargets().size();
    var startsBefore = transcodeExecutor.getStartedRequests().size();

    var delivery = deliverAsync(sessionId, "segment50.m4s");
    transcodeExecutor.awaitStartedRequestCount(startsBefore + 1);
    upload(sessionId, "segment50.m4s", new byte[] {1});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    // The seek revived the variant through positioning — a planned restart, not failed-window
    // recovery.
    assertThat(transcodeExecutor.getStartedTargets()).hasSize(targetedStartsBefore);
    var revival = transcodeExecutor.getStartedRequests().getLast();
    assertThat(revival.startSequenceNumber()).isEqualTo(50);
  }

  @Test
  @DisplayName("Should replace once then exhaust when runs complete without the advertised segment")
  void shouldReplaceOnceThenExhaustWhenRunsCompleteWithoutTheAdvertisedSegment() throws Exception {
    var session = startedSession();
    var sessionId = session.getSessionId();
    transcodeExecutor.markDead(sessionId);
    var startsBefore = transcodeExecutor.getStartedRequests().size();

    var delivery = deliverAsync(sessionId, "segment2.m4s");
    transcodeExecutor.awaitStartedRequestCount(startsBefore + 1);
    // The replacement also completes without producing the advertised segment.
    transcodeExecutor.markDead(sessionId);

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startsBefore + 1);
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.FAILED);
  }

  @Test
  @DisplayName("Should exhaust recovery when an accepted replacement exceeds its startup budget")
  void shouldExhaustRecoveryWhenAnAcceptedReplacementExceedsItsStartupBudget() throws Exception {
    var session = startedSession();
    var sessionId = session.getSessionId();
    transcodeExecutor.markDead(sessionId);
    var startsBefore = transcodeExecutor.getStartedRequests().size();
    var startupBudget =
        properties.producerStallThreshold().plus(properties.targetSegmentDuration());

    var delivery = deliverAsync(sessionId, "segment0.m4s");
    try {
      transcodeExecutor.awaitStartedRequestCount(startsBefore + 1);
      // Recovery starts the replacement's stall clock after its start returns. Moving the clock
      // before the request looks again would start that clock late.
      awaitNextLook(sessionId);
      var looks = transcodeExecutor.livenessChecks();
      advanceClockThenWake(sessionId, startupBudget.minusMillis(1));
      transcodeExecutor.awaitLivenessCheckCount(looks + 1);
      assertThat(delivery).isNotDone();
      assertThat(transcodeExecutor.isRunning(sessionId, StreamSession.defaultVariant())).isTrue();

      advanceClockThenWake(sessionId, Duration.ofMillis(1));

      assertThat(delivery.get(2, TimeUnit.SECONDS))
          .isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(transcodeExecutor.getStartedRequests()).hasSize(startsBefore + 1);
      assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.FAILED);
      assertThat(transcodeExecutor.isRunning(sessionId, StreamSession.defaultVariant())).isFalse();
    } finally {
      destroy(sessionId);
      delivery.get(2, TimeUnit.SECONDS);
    }
  }

  @Test
  @DisplayName(
      "Should keep an encoded job attempt that starts after the first segment until its preroll and first segment are overdue")
  void
      shouldKeepAnEncodedJobAttemptThatStartsAfterTheFirstSegmentUntilItsPrerollAndFirstSegmentAreOverdue()
          throws Exception {
    var session = startedLadderSession();
    var sessionId = session.getSessionId();
    var startsBefore = transcodeExecutor.getStartedRequests().size();
    var startupBudget =
        properties
            .producerStallThreshold()
            .plus(properties.targetSegmentDuration().multipliedBy(2));

    var delivery = heldDelivery(sessionId, "1080p", "1080p/segment20.m4s");
    try {
      // Moving the clock before recovery first looks at the job attempt would start its stall
      // clock late.
      awaitNextLook(sessionId, "1080p");
      clock.advance(startupBudget.minusMillis(1));
      awaitNextLook(sessionId, "1080p");
      // A request looks again only after its previous pass has returned.
      awaitNextLook(sessionId, "1080p");
      assertThat(delivery).isNotDone();
      assertThat(transcodeExecutor.getStartedRequests()).hasSize(startsBefore + 1);

      clock.advance(Duration.ofMillis(1));
      heldRequests().wakeVariant(sessionId, "1080p");
      transcodeExecutor.awaitStartedRequestCount(startsBefore + 2);
      upload(sessionId, "1080p/segment20.m4s", new byte[] {20});

      assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(startedSince(startsBefore))
          .extracting(TranscodeRequest::variantLabel, TranscodeRequest::startSequenceNumber)
          .containsExactly(tuple("1080p", 20), tuple("1080p", 20));
    } finally {
      destroy(sessionId);
      delivery.get(2, TimeUnit.SECONDS);
    }
  }

  @Test
  @DisplayName("Should start exactly one replacement when two waiters observe one death")
  void shouldStartExactlyOneReplacementWhenTwoWaitersObserveOneDeath() throws Exception {
    var session = startedSession();
    var sessionId = session.getSessionId();
    transcodeExecutor.markDead(sessionId);
    var startsBefore = transcodeExecutor.getStartedRequests().size();
    var looksBefore = transcodeExecutor.livenessChecks();

    var first = deliverAsync(sessionId, "segment0.m4s");
    var second = deliverAsync(sessionId, "segment0.m4s");
    transcodeExecutor.awaitStartedRequestCount(startsBefore + 1);
    // Give the losing waiter its own recovery pass before publishing, so "exactly one start" covers
    // its attempt too. The winner looks at the producer twice, finding it dead and confirming
    // before replacing it; the loser looks once and finds the replacement running.
    transcodeExecutor.awaitLivenessCheckCount(looksBefore + 3);
    upload(sessionId, "segment0.m4s", new byte[] {1});

    assertThat(first.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(second.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startsBefore + 1);
  }

  @Test
  @DisplayName("Should end the wait promptly when the session is destroyed")
  void shouldEndTheWaitPromptlyWhenTheSessionIsDestroyed() throws Exception {
    var session = startedSession();

    // Let the delivery reach its wait, then destroy the session; the destruction wakes it.
    var delivery = heldDelivery(session.getSessionId(), "segment1.m4s");
    destroy(session.getSessionId());

    assertThat(delivery.get(1, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.SessionEnded.class);
  }

  @Test
  @DisplayName(
      "Should end a held request when its session is destroyed while recovery replaces the producer")
  void shouldEndHeldRequestWhenItsSessionIsDestroyedWhileRecoveryReplacesTheProducer()
      throws Exception {
    var gatingExecutor = new EvidenceGatingExecutor();
    var sessionMutex = new ContendedSessionMutex();
    transcodeExecutor = gatingExecutor;
    var rig =
        rigBuilder(gatingExecutor, segmentStore).sessionMutex(sessionMutex.mutexFactory()).build();
    lifecycle = rig.lifecycle();
    publications = rig.mediaSegmentPublications();
    coordinator = rig.coordinator();
    var sessionId = startedSession().getSessionId();
    gatingExecutor.markDead(sessionId);
    gatingExecutor.holdTargetedStarts();

    var delivery = deliverAsync(sessionId, "segment0.m4s");
    gatingExecutor.awaitTargetedStartEntered();
    var destroy = CompletableFuture.runAsync(() -> destroy(sessionId), Thread::startVirtualThread);
    try {
      sessionMutex.awaitContention();
    } finally {
      gatingExecutor.releaseTargetedStarts();
    }

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.SessionEnded.class);
    destroy.get(2, TimeUnit.SECONDS);
  }

  @Test
  @DisplayName(
      "Should return cancelled and restore the interrupt without touching the producer when delivering a segment")
  void shouldReturnCancelledAndRestoreTheInterruptWithoutTouchingTheProducerWhenDeliveringSegment()
      throws Exception {
    var session = startedSession();
    var outcome = new AtomicReference<SegmentDelivery>();
    var interruptRestored = new AtomicBoolean();
    var waiter =
        new Thread(
            () -> {
              outcome.set(
                  coordinator.deliver(
                      session.getSessionId(), StreamSession.defaultVariant(), "segment1.m4s"));
              interruptRestored.set(Thread.currentThread().isInterrupted());
            });
    var looks = transcodeExecutor.livenessChecks();
    waiter.start();
    // The waiter is in or near its wait for a wake once it has run a liveness check; interrupting
    // then must surface as Cancelled with the interrupt flag restored.
    transcodeExecutor.awaitLivenessCheckCount(looks + 1);

    waiter.interrupt();
    waiter.join(2000);

    assertThat(outcome.get()).isInstanceOf(SegmentDelivery.Cancelled.class);
    assertThat(interruptRestored).isTrue();
    assertThat(transcodeExecutor.getStopped()).isEmpty();
    assertThat(transcodeExecutor.isRunning(session.getSessionId(), StreamSession.defaultVariant()))
        .isTrue();
  }

  @Test
  @DisplayName(
      "Should map an init segment request to the current run's start sequence number when delivering a segment")
  void shouldMapInitSegmentRequestToTheCurrentRunsStartSequenceNumberWhenDeliveringSegment()
      throws Exception {
    var session = defaultSessionBuilder().build();
    runtimeRegistry.save(session);
    session.setCurrentSegment(2);
    lifecycle.startFirstListedVariant(session);
    transcodeExecutor.markDead(session.getSessionId());
    var startsBefore = transcodeExecutor.getStartedRequests().size();

    var delivery = deliverAsync(session.getSessionId(), "init.mp4");
    transcodeExecutor.awaitStartedRequestCount(startsBefore + 1);
    upload(session.getSessionId(), "init.mp4", new byte[] {1});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    var replacement = transcodeExecutor.getStartedRequests().getLast();
    assertThat(replacement.startSequenceNumber()).isEqualTo(2);
  }

  @Test
  @DisplayName("Should recover through execution targets when a suspended session fails to resume")
  void shouldRecoverThroughExecutionTargetsWhenSuspendedSessionFailsToResume() throws Exception {
    var session = startedSession();
    var sessionId = session.getSessionId();
    lifecycle.suspend(session.getSessionId());
    transcodeExecutor.failUntargetedStarts();

    var delivery = deliverAsync(sessionId, "segment1.m4s");
    transcodeExecutor.awaitStartedTarget(ExecutionTargetId.LOCAL);
    upload(sessionId, "segment1.m4s", new byte[] {1});

    // A failed resume enters recovery instead of escaping as a raw server error.
    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
  }

  @Test
  @DisplayName("Should exhaust to unrecoverable when a failed resume has no willing target")
  void shouldExhaustToUnrecoverableWhenFailedResumeHasNoWillingTarget() {
    var session = startedSession();
    lifecycle.suspend(session.getSessionId());
    transcodeExecutor.failUntargetedStarts();
    transcodeExecutor.refuseTarget(ExecutionTargetId.LOCAL);

    var delivery =
        coordinator.deliver(session.getSessionId(), StreamSession.defaultVariant(), "segment1.m4s");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.FAILED);
  }

  @Test
  @DisplayName(
      "Should keep a seek revival healthy while an exhausting waiter races it when delivering a segment")
  void shouldKeepSeekRevivalHealthyWhileExhaustingWaiterRacesItWhenDeliveringSegment()
      throws Exception {
    var trapStore = new TrapSegmentStore();
    var rig = rigWith(transcodeExecutor, trapStore);
    var session = defaultSessionBuilder().build();
    var sessionId = session.getSessionId();
    runtimeRegistry.save(session);
    rig.lifecycle().startFirstListedVariant(session);

    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B));
    transcodeExecutor.refuseTarget(TARGET_A);
    transcodeExecutor.refuseTarget(TARGET_B);
    transcodeExecutor.markDead(sessionId);

    // The exhauster gets trapped between markExhausted (variant now FAILED) and its return, the
    // window where a racing revival must not be clobbered or wedged.
    var exhausterOutcome = new AtomicReference<SegmentDelivery>();
    var exhauster =
        new Thread(
            () ->
                exhausterOutcome.set(
                    rig.coordinator()
                        .deliver(sessionId, StreamSession.defaultVariant(), "segment0.m4s")),
            "exhauster");
    trapStore.armTrap(
        exhauster, () -> session.getHandle().orElseThrow().status() == TranscodeStatus.FAILED);
    exhauster.start();
    assertThat(trapStore.reachedTrap.await(5, TimeUnit.SECONDS)).isTrue();

    // A planned seek revives the variant with a fresh attempt while the exhauster is trapped.
    var seekerOutcome = new AtomicReference<SegmentDelivery>();
    var seeker =
        new Thread(
            () ->
                seekerOutcome.set(
                    rig.coordinator()
                        .deliver(sessionId, StreamSession.defaultVariant(), "segment50.m4s")),
            "seeker");
    var startsBefore = transcodeExecutor.getStartedRequests().size();
    seeker.start();
    transcodeExecutor.awaitStartedRequestCount(startsBefore + 1);
    // Whatever step the relocated seeker is in, the interrupt ends its wait for a wake.
    seeker.interrupt();
    seeker.join(2000);
    assertThat(seekerOutcome.get()).isInstanceOf(SegmentDelivery.Cancelled.class);

    trapStore.releaseTrap.countDown();
    exhauster.join(2000);
    assertThat(exhausterOutcome.get()).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);

    // The revived attempt dies; targets now accept. The stale exhausted window must not survive:
    // a fresh recovery window opens and replaces the producer instead of spinning forever.
    transcodeExecutor.acceptTarget(TARGET_A);
    transcodeExecutor.acceptTarget(TARGET_B);
    transcodeExecutor.markDead(sessionId);
    var targetedStartsBefore = transcodeExecutor.getStartedTargets().size();

    var recovered =
        CompletableFuture.supplyAsync(
            () ->
                rig.coordinator()
                    .deliver(sessionId, StreamSession.defaultVariant(), "segment50.m4s"));
    transcodeExecutor.awaitStartedTargetCount(targetedStartsBefore + 1);
    trapStore.addSegment(sessionId, "segment50.m4s", new byte[] {1});
    heldRequests().wakeVariant(sessionId, StreamSession.defaultVariant());

    assertThat(recovered.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName("Should not resurrect a destroyed session when a replace races the destroy")
  void shouldNotResurrectDestroyedSessionWhenReplaceRacesTheDestroy() throws Exception {
    var gatingExecutor = new EvidenceGatingExecutor();
    var sessionMutex = new ContendedSessionMutex();
    var rig =
        rigBuilder(gatingExecutor, segmentStore).sessionMutex(sessionMutex.mutexFactory()).build();
    var session = defaultSessionBuilder().build();
    var sessionId = session.getSessionId();
    runtimeRegistry.save(session);
    rig.lifecycle().startFirstListedVariant(session);
    gatingExecutor.markDead(sessionId);
    var streamingService =
        hlsStreamingServiceBuilder()
            .meterRegistry(new SimpleMeterRegistry())
            .transcodeExecutor(gatingExecutor)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(runtimeRegistry)
            .producerLifecycle(rig.lifecycle())
            .deliveryCoordinator(rig.coordinator())
            .unservedSegments(rig.unservedSegments())
            .build();

    gatingExecutor.holdTargetedStarts();
    var replace =
        CompletableFuture.supplyAsync(
            () ->
                rig.lifecycle()
                    .recoverResolved(
                        earliestArrivingSegmentRequestBuilder()
                            .sessionId(sessionId)
                            .segmentName("segment1.m4s")
                            .build())
                    .result());
    gatingExecutor.awaitTargetedStartEntered();

    // The replace's dispatch holds the session mutex, so the destroy waits for it there.
    var destroy =
        CompletableFuture.runAsync(
            () -> streamingService.destroySession(sessionId), Thread::startVirtualThread);
    try {
      sessionMutex.awaitContention();
    } finally {
      gatingExecutor.releaseTargetedStarts();
    }

    replace.get(5, TimeUnit.SECONDS);
    destroy.get(5, TimeUnit.SECONDS);

    assertThat(runtimeRegistry.findById(sessionId)).isEmpty();
    assertThat(gatingExecutor.getStopped()).contains(sessionId);
  }

  private StreamSession startedLadderSession() {
    return started(defaultLadderSessionBuilder().build());
  }

  private StreamSession started(StreamSession session) {
    runtimeRegistry.save(session);
    lifecycle.startFirstListedVariant(session);
    return session;
  }

  private List<String> runningVariants(StreamSession session) {
    return session.getVariants().stream()
        .map(QualityVariant::label)
        .filter(label -> transcodeExecutor.isRunning(session.getSessionId(), label))
        .toList();
  }

  private List<TranscodeRequest> startedSince(int startedBefore) {
    var started = transcodeExecutor.getStartedRequests();
    return started.subList(startedBefore, started.size());
  }

  private void storeInitializationSegments(StreamSession session) {
    for (var variant : session.getVariants()) {
      upload(session.getSessionId(), variant.label() + "/init.mp4", new byte[] {0x66});
    }
  }

  @Test
  @DisplayName(
      "Should start the variant at the requested segment when a media segment of a variant with no job attempt is requested")
  void
      shouldStartTheVariantAtTheRequestedSegmentWhenAMediaSegmentOfAVariantWithNoJobAttemptIsRequested()
          throws Exception {
    var session = startedLadderSession();
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var delivery = deliverAsync(session.getSessionId(), "720p", "720p/segment7.m4s");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);
    upload(session.getSessionId(), "720p/segment7.m4s", new byte[] {7});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(
            request -> {
              assertThat(request.variantLabel()).isEqualTo("720p");
              assertThat(request.startSequenceNumber()).isEqualTo(7);
              assertThat(request.width()).isEqualTo(1280);
            });
    assertThat(runningVariants(session)).containsExactly("720p");
  }

  @Test
  @DisplayName(
      "Should start the variant after the newest requested segment and stop no job attempt when the initialization segment of a variant with no job attempt is requested")
  void
      shouldStartTheVariantAfterTheNewestRequestedSegmentAndStopNoJobAttemptWhenTheInitializationSegmentOfAVariantWithNoJobAttemptIsRequested()
          throws Exception {
    var session = startedLadderSession();
    var sessionId = session.getSessionId();
    var seek = deliverAsync(sessionId, "480p", "480p/segment20.m4s");
    transcodeExecutor.awaitStartedRequestCount(2);
    upload(sessionId, "480p/segment20.m4s", new byte[] {20});
    assertThat(seek.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    storeInitializationSegments(session);

    var delivery = coordinator.deliver(sessionId, "1080p", "1080p/init.mp4");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startedSince(2))
        .singleElement()
        .satisfies(
            request -> {
              assertThat(request.variantLabel()).isEqualTo("1080p");
              assertThat(request.startSequenceNumber()).isEqualTo(21);
            });
    assertThat(runningVariants(session)).containsExactlyInAnyOrder("480p", "1080p");
  }

  @Test
  @DisplayName(
      "Should start a switched variant once when the player requests its initialization segment and then the segment after the last one it received")
  void
      shouldStartASwitchedVariantOnceWhenThePlayerRequestsItsInitializationSegmentAndThenTheSegmentAfterTheLastOneItReceived()
          throws Exception {
    var session = startedLadderSession();
    var sessionId = session.getSessionId();
    for (var index = 0; index < 10; index++) {
      var segmentName = "480p/" + SegmentNames.mediaSegmentName(index);
      upload(sessionId, segmentName, new byte[] {1});
      assertThat(coordinator.deliver(sessionId, "480p", segmentName))
          .isInstanceOf(SegmentDelivery.Ready.class);
    }

    storeInitializationSegments(session);
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    assertThat(coordinator.deliver(sessionId, "1080p", "1080p/init.mp4"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    var delivery = heldDelivery(sessionId, "1080p", "1080p/segment10.m4s");
    upload(sessionId, "1080p/segment10.m4s", new byte[] {10});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(
            request -> {
              assertThat(request.variantLabel()).isEqualTo("1080p");
              assertThat(request.startSequenceNumber()).isEqualTo(10);
            });
  }

  @Test
  @DisplayName(
      "Should start a switched variant once at the held segment when the player leaves a variant before that segment is stored")
  void
      shouldStartASwitchedVariantOnceAtTheHeldSegmentWhenThePlayerLeavesAVariantBeforeThatSegmentIsStored()
          throws Exception {
    var session = startedLadderSession();
    var sessionId = session.getSessionId();
    for (var index = 0; index < 9; index++) {
      upload(sessionId, "480p/" + SegmentNames.mediaSegmentName(index), new byte[] {1});
    }

    var abandoned = heldDelivery(sessionId, "480p", "480p/segment9.m4s");
    storeInitializationSegments(session);
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    assertThat(coordinator.deliver(sessionId, "360p", "360p/init.mp4"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    var delivery = heldDelivery(sessionId, "360p", "360p/segment9.m4s");
    upload(sessionId, "360p/segment9.m4s", new byte[] {9});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(abandoned.get(2, TimeUnit.SECONDS))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(
            request -> {
              assertThat(request.variantLabel()).isEqualTo("360p");
              assertThat(request.startSequenceNumber()).isEqualTo(9);
            });
  }

  @Test
  @DisplayName(
      "Should stop the job attempts of every other video variant when a media segment of one video variant is requested")
  void
      shouldStopTheJobAttemptsOfEveryOtherVideoVariantWhenAMediaSegmentOfOneVideoVariantIsRequested()
          throws Exception {
    var session = startedLadderSession();
    var sessionId = session.getSessionId();
    storeInitializationSegments(session);
    coordinator.deliver(sessionId, "1080p", "1080p/init.mp4");
    coordinator.deliver(sessionId, "720p", "720p/init.mp4");
    assertThat(runningVariants(session)).containsExactlyInAnyOrder("480p", "1080p", "720p");
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var delivery = deliverAsync(sessionId, "360p", "360p/segment0.m4s");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);
    upload(sessionId, "360p/segment0.m4s", new byte[] {1});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(runningVariants(session)).containsExactly("360p");
    assertThat(session.getVariantHandles()).containsOnlyKeys("360p");
  }

  @Test
  @DisplayName(
      "Should stop the other video variants and start nothing when the requested media segment is stored")
  void shouldStopTheOtherVideoVariantsAndStartNothingWhenTheRequestedMediaSegmentIsStored() {
    var session = startedLadderSession();
    upload(session.getSessionId(), "720p/segment3.m4s", new byte[] {3});
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var delivery = coordinator.deliver(session.getSessionId(), "720p", "720p/segment3.m4s");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(runningVariants(session)).isEmpty();
    assertThat(startedSince(startedBefore)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start the requested variant and drop the suspended variant when a suspended stream session receives a media request for another variant")
  void
      shouldStartTheRequestedVariantAndDropTheSuspendedVariantWhenASuspendedStreamSessionReceivesAMediaRequestForAnotherVariant()
          throws Exception {
    var session = startedLadderSession();
    lifecycle.suspend(session.getSessionId());
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var delivery = deliverAsync(session.getSessionId(), "1080p", "1080p/segment4.m4s");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);
    upload(session.getSessionId(), "1080p/segment4.m4s", new byte[] {4});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(
            request -> {
              assertThat(request.variantLabel()).isEqualTo("1080p");
              assertThat(request.startSequenceNumber()).isEqualTo(4);
            });
    assertThat(session.getVariantHandles()).containsOnlyKeys("1080p");
    assertThat(session.isSuspended()).isFalse();
  }

  @Test
  @DisplayName("Should relocate only the requested variant when the player seeks")
  void shouldRelocateOnlyTheRequestedVariantWhenThePlayerSeeks() throws Exception {
    var session = startedLadderSession();
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var delivery = deliverAsync(session.getSessionId(), "480p", "480p/segment100.m4s");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);
    upload(session.getSessionId(), "480p/segment100.m4s", new byte[] {1});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(
            request -> {
              assertThat(request.variantLabel()).isEqualTo("480p");
              assertThat(request.startSequenceNumber()).isEqualTo(100);
            });
    assertThat(runningVariants(session)).containsExactly("480p");
  }

  // The player seeks forward to segment 96, back to segment 10 and forward again to segment 101.
  // The job attempt at segment 10 is 91 media segments behind the last request. Segment 97, one
  // relocation gap before that request, is a segment of the earlier job attempt at segment 96.
  @Test
  @DisplayName(
      "Should relocate the variant to the requested media segment when only an earlier job attempt"
          + " stored the media segment one relocation gap before it")
  void
      shouldRelocateTheVariantToTheRequestedMediaSegmentWhenOnlyAnEarlierJobAttemptStoredTheMediaSegmentOneRelocationGapBeforeIt()
          throws Exception {
    var session = startedSession();
    var sessionId = session.getSessionId();
    var forward = heldDelivery(sessionId, "segment96.m4s");
    for (var index = 96; index <= 100; index++) {
      upload(sessionId, "segment" + index + ".m4s", new byte[] {1});
    }

    assertThat(forward.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    var back = heldDelivery(sessionId, "segment10.m4s");
    upload(sessionId, "segment10.m4s", new byte[] {1});
    assertThat(back.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);

    var forwardAgain = heldDelivery(sessionId, "segment101.m4s");

    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::startSequenceNumber)
        .containsExactly(0, 96, 10, 101);
    upload(sessionId, "segment101.m4s", new byte[] {1});
    assertThat(forwardAgain.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
  }

  // The player seeks to segment 96, back to 90, and plays on: the attempt at 90 has stored 90 to 96
  // when the player, taking 97 to 100 from the store, asks for 101. Segment 97, one relocation gap
  // before that request, is still only the earlier attempt's.
  @Test
  @DisplayName(
      "Should relocate the variant to the requested media segment when playback after a seek back"
          + " passes the media segments that an earlier job attempt stored")
  void
      shouldRelocateTheVariantToTheRequestedMediaSegmentWhenPlaybackAfterASeekBackPassesTheMediaSegmentsThatAnEarlierJobAttemptStored()
          throws Exception {
    var session = startedSession();
    var sessionId = session.getSessionId();
    var forward = heldDelivery(sessionId, "segment96.m4s");
    for (var index = 96; index <= 100; index++) {
      upload(sessionId, "segment" + index + ".m4s", new byte[] {1});
    }

    assertThat(forward.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    var back = heldDelivery(sessionId, "segment90.m4s");
    for (var index = 90; index <= 96; index++) {
      upload(sessionId, "segment" + index + ".m4s", new byte[] {1});
    }

    assertThat(back.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    for (var index = 97; index <= 100; index++) {
      assertThat(
              coordinator.deliver(
                  sessionId, StreamSession.defaultVariant(), "segment" + index + ".m4s"))
          .isInstanceOf(SegmentDelivery.Ready.class);
    }

    var next = heldDelivery(sessionId, "segment101.m4s");

    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::startSequenceNumber)
        .containsExactly(0, 96, 90, 101);
    upload(sessionId, "segment101.m4s", new byte[] {1});
    assertThat(next.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should answer a held request as unrecoverable without restarting its variant when a request for another video variant stops that variant")
  void
      shouldAnswerAHeldRequestAsUnrecoverableWithoutRestartingItsVariantWhenARequestForAnotherVideoVariantStopsThatVariant()
          throws Exception {
    var session = startedLadderSession();
    var sessionId = session.getSessionId();
    var held = heldDelivery(sessionId, "480p", "480p/segment1.m4s");

    var switched = deliverAsync(sessionId, "720p", "720p/segment1.m4s");
    transcodeExecutor.awaitStartedRequestCount(2);

    assertThat(held.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    upload(sessionId, "720p/segment1.m4s", new byte[] {1});
    assertThat(switched.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::variantLabel)
        .containsExactly("480p", "720p");
  }

  @Test
  @DisplayName(
      "Should answer unrecoverable when no worker can start the variant that a media segment request needs")
  void shouldAnswerUnrecoverableWhenNoWorkerCanStartTheVariantThatAMediaSegmentRequestNeeds() {
    var session = startedLadderSession();
    transcodeExecutor.failUntargetedStarts();

    var delivery = coordinator.deliver(session.getSessionId(), "720p", "720p/segment3.m4s");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(session.getVariantHandle("720p")).isEmpty();
  }

  @Test
  @DisplayName(
      "Should answer a held request as unrecoverable and continue in software without replacing"
          + " its variant when the variant's hardware encoder fails")
  void shouldContinueInSoftwareWithoutReplacingTheVariantWhenItsHardwareEncoderFails()
      throws Exception {
    var session = startedLadderSession();
    var sessionId = session.getSessionId();
    var held = heldDelivery(sessionId, "480p", "480p/segment1.m4s");

    transcodeExecutor.failHardwareEncoder(sessionId, "480p");

    assertThat(held.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::variantLabel)
        .containsExactly("480p");
    assertThat(events.getEventsOfType(RequestedVariantHardwareEncoderFailedEvent.class))
        .containsExactly(softwareContinuationOf(sessionId, "480p"));
  }

  @Test
  @DisplayName(
      "Should continue in software without starting the left variant again when the player"
          + " returns to it after its hardware encoder failed")
  void shouldContinueInSoftwareWithoutStartingTheLeftVariantWhenThePlayerReturnsToIt()
      throws Exception {
    var session = startedLadderSession();
    var sessionId = session.getSessionId();
    var switched = deliverAsync(sessionId, "720p", "720p/segment1.m4s");
    transcodeExecutor.awaitStartedRequestCount(2);
    upload(sessionId, "720p/segment1.m4s", new byte[] {1});
    assertThat(switched.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    transcodeExecutor.failHardwareEncoder(sessionId, "480p");

    var returned = deliverAsync(sessionId, "480p", "480p/segment2.m4s");

    assertThat(returned.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::variantLabel)
        .containsExactly("480p", "720p");
    assertThat(events.getEventsOfType(RequestedVariantHardwareEncoderFailedEvent.class))
        .containsExactly(softwareContinuationOf(sessionId, "480p"));
  }

  @Test
  @DisplayName(
      "Should answer a held request as unrecoverable without a software continuation when the"
          + " player has left its variant before the variant's hardware encoder fails")
  void shouldNotContinueInSoftwareWhenThePlayerLeftTheVariantBeforeItsHardwareEncoderFails()
      throws Exception {
    var session = startedLadderSession();
    var sessionId = session.getSessionId();
    var held = heldDelivery(sessionId, "480p", "480p/segment1.m4s");
    lifecycle.prepareRequestedVariant(sessionId, "720p", "720p/segment1.m4s");

    transcodeExecutor.failHardwareEncoder(sessionId, "480p");

    assertThat(held.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(events.getEventsOfType(RequestedVariantHardwareEncoderFailedEvent.class)).isEmpty();
  }

  private static RequestedVariantHardwareEncoderFailedEvent softwareContinuationOf(
      UUID sessionId, String variantLabel) {
    return RequestedVariantHardwareEncoderFailedEvent.builder()
        .streamSessionId(sessionId)
        .variantLabel(variantLabel)
        .build();
  }

  @Test
  @DisplayName(
      "Should stop no job attempt when a media segment of a variant outside the ladder is requested")
  void shouldStopNoJobAttemptWhenAMediaSegmentOfAVariantOutsideTheLadderIsRequested() {
    var session = startedLadderSession();

    var delivery = coordinator.deliver(session.getSessionId(), "2160p", "2160p/segment0.m4s");

    assertThat(delivery).isInstanceOf(SegmentDelivery.SessionEnded.class);
    assertThat(runningVariants(session)).containsExactly("480p");
  }

  @Test
  @DisplayName(
      "Should leave one video variant running when media segment requests for two variants overlap")
  void shouldLeaveOneVideoVariantRunningWhenMediaSegmentRequestsForTwoVariantsOverlap()
      throws Exception {
    var session = defaultLadderSessionBuilder().build();
    var sessionId = session.getSessionId();
    var gate = new SwitchGate(() -> !transcodeExecutor.isRunning(sessionId, "480p"));
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(runtimeRegistry)
            .clock(clock)
            .heldRequests(heldRequests())
            .sessionMutex(gate.mutexFactory())
            .build();
    runtimeRegistry.save(session);
    rig.lifecycle().startFirstListedVariant(session);

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var switchTo720p =
          executor.submit(
              () ->
                  gate.gateCurrentThread(
                      () -> rig.coordinator().deliver(sessionId, "720p", "720p/segment5.m4s")));
      gate.awaitGatedOrStarted(transcodeExecutor, 2);
      var startedBefore = transcodeExecutor.getStartedRequests().size();
      var switchTo1080p =
          executor.submit(
              () -> rig.coordinator().deliver(sessionId, "1080p", "1080p/segment5.m4s"));
      transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);
      upload(sessionId, "1080p/segment5.m4s", new byte[] {5});
      assertThat(switchTo1080p.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);

      gate.releaseAndAwaitHeldStep();
      upload(sessionId, "720p/segment5.m4s", new byte[] {5});
      switchTo720p.get(2, TimeUnit.SECONDS);
    }

    assertThat(runningVariants(session)).hasSize(1);
  }

  // Plays the first-listed variant through the given number of media segments.
  private StreamSession ladderSessionPlayingFirstListedVariant(int deliveredSegments) {
    return playingFirstListedVariant(startedLadderSession(), deliveredSegments);
  }

  private StreamSession playingFirstListedVariant(StreamSession session, int deliveredSegments) {
    for (var index = 0; index < deliveredSegments; index++) {
      var segmentName = "480p/" + SegmentNames.mediaSegmentName(index);
      upload(session.getSessionId(), segmentName, new byte[] {1});
      assertThat(
              StoredSegments.bytes(
                  coordinator.deliver(session.getSessionId(), "480p", segmentName)))
          .containsExactly(1);
    }

    return session;
  }

  @Test
  @DisplayName(
      "Should keep the variant that the player leaves running until the switched variant stores its first media segment when the player switches variants")
  void
      shouldKeepTheVariantThatThePlayerLeavesRunningUntilTheSwitchedVariantStoresItsFirstMediaSegmentWhenThePlayerSwitchesVariants()
          throws Exception {
    var session = ladderSessionPlayingFirstListedVariant(3);
    var sessionId = session.getSessionId();
    storeInitializationSegments(session);
    assertThat(coordinator.deliver(sessionId, "1080p", "1080p/init.mp4"))
        .isInstanceOf(SegmentDelivery.Ready.class);

    var switched = heldDelivery(sessionId, "1080p", "1080p/segment3.m4s");

    assertThat(runningVariants(session)).containsExactlyInAnyOrder("480p", "1080p");
    upload(sessionId, "1080p/segment3.m4s", new byte[] {3});
    assertThat(switched.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(runningVariants(session)).containsExactly("1080p");
    assertThat(session.getVariantHandles()).containsOnlyKeys("1080p");
  }

  @Test
  @DisplayName(
      "Should serve the variant that the player left without restarting it when the player switches back before the switched variant stores a media segment")
  void
      shouldServeTheVariantThatThePlayerLeftWithoutRestartingItWhenThePlayerSwitchesBackBeforeTheSwitchedVariantStoresAMediaSegment()
          throws Exception {
    var session = ladderSessionPlayingFirstListedVariant(3);
    var sessionId = session.getSessionId();
    var startedBefore = transcodeExecutor.getStartedRequests().size();
    var switched = heldDelivery(sessionId, "1080p", "1080p/segment3.m4s");

    var switchedBack = deliverAsync(sessionId, "480p", "480p/segment3.m4s");
    assertThat(switched.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    upload(sessionId, "480p/segment3.m4s", new byte[] {3});

    assertThat(switchedBack.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startedSince(startedBefore))
        .extracting(TranscodeRequest::variantLabel)
        .containsExactly("1080p");
    assertThat(runningVariants(session)).containsExactly("480p");
  }

  @Test
  @DisplayName(
      "Should keep running the variant that the player left when the switched variant's job attempt fails on every target")
  void
      shouldKeepRunningTheVariantThatThePlayerLeftWhenTheSwitchedVariantsJobAttemptFailsOnEveryTarget()
          throws Exception {
    var session = ladderSessionPlayingFirstListedVariant(3);
    var sessionId = session.getSessionId();
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B));
    transcodeExecutor.refuseTarget(TARGET_A);
    transcodeExecutor.refuseTarget(TARGET_B);
    var switched = heldDelivery(sessionId, "1080p", "1080p/segment3.m4s");
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    transcodeExecutor.markDead(sessionId, "1080p");

    assertThat(switched.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(runningVariants(session)).containsExactly("480p");
    var switchedBack = deliverAsync(sessionId, "480p", "480p/segment3.m4s");
    upload(sessionId, "480p/segment3.m4s", new byte[] {3});
    assertThat(switchedBack.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startedSince(startedBefore)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep only the variant that the player last received when the player switches twice before either switched variant stores a media segment")
  void
      shouldKeepOnlyTheVariantThatThePlayerLastReceivedWhenThePlayerSwitchesTwiceBeforeEitherSwitchedVariantStoresAMediaSegment()
          throws Exception {
    var session = ladderSessionPlayingFirstListedVariant(3);
    var sessionId = session.getSessionId();
    var firstSwitch = heldDelivery(sessionId, "720p", "720p/segment3.m4s");
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var secondSwitch = deliverAsync(sessionId, "1080p", "1080p/segment3.m4s");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);

    assertThat(firstSwitch.get(2, TimeUnit.SECONDS))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(runningVariants(session)).containsExactlyInAnyOrder("480p", "1080p");
    upload(sessionId, "1080p/segment3.m4s", new byte[] {3});
    assertThat(secondSwitch.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(runningVariants(session)).containsExactly("1080p");
  }

  @Test
  @DisplayName(
      "Should stop the variant that the player leaves when the switched variant's segment lies past that variant's relocation gap")
  void
      shouldStopTheVariantThatThePlayerLeavesWhenTheSwitchedVariantsSegmentLiesPastThatVariantsRelocationGap()
          throws Exception {
    var session = ladderSessionPlayingFirstListedVariant(3);
    var sessionId = session.getSessionId();
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var seek = deliverAsync(sessionId, "1080p", "1080p/segment100.m4s");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);

    assertThat(runningVariants(session)).containsExactly("1080p");
    upload(sessionId, "1080p/segment100.m4s", new byte[] {1});
    assertThat(seek.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should stop the variant that the player leaves to start the switched variant when the transcode limit leaves no room")
  void
      shouldStopTheVariantThatThePlayerLeavesToStartTheSwitchedVariantWhenTheTranscodeLimitLeavesNoRoom()
          throws Exception {
    properties =
        StreamingProperties.builder()
            .maxConcurrentTranscodes(1)
            .targetSegmentDuration(Duration.ofSeconds(6))
            .sessionTimeout(Duration.ofSeconds(60))
            .producerStallThreshold(STALL_THRESHOLD)
            .build();
    var rig = rigWith(transcodeExecutor);
    lifecycle = rig.lifecycle();
    publications = rig.mediaSegmentPublications();
    coordinator = rig.coordinator();
    var session = ladderSessionPlayingFirstListedVariant(3);
    var sessionId = session.getSessionId();
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var switched = deliverAsync(sessionId, "1080p", "1080p/segment3.m4s");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);

    assertThat(runningVariants(session)).containsExactly("1080p");
    upload(sessionId, "1080p/segment3.m4s", new byte[] {3});
    assertThat(switched.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(
            request -> {
              assertThat(request.variantLabel()).isEqualTo("1080p");
              assertThat(request.startSequenceNumber()).isEqualTo(3);
            });
  }

  // A suspended variant holds no place under the transcode limit, so another stream session takes
  // the only place while the player is away.
  private StreamSession suspendedWhileAnotherStreamSessionTakesTheOnlyPlace() {
    rebuildRig(1, new MutexFactory<>());
    var paused = suspendedLadderSession();
    startedLadderSession();
    assertThat(lifecycle.freeConfiguredTranscodeSlots()).isZero();
    return paused;
  }

  private StreamSession resumedWhileAnotherStreamSessionHoldsTheOnlyPlace() throws Exception {
    var paused = suspendedWhileAnotherStreamSessionTakesTheOnlyPlace();
    var pausedId = paused.getSessionId();
    var startedBefore = transcodeExecutor.getStartedRequests().size();
    var resumed = deliverAsync(pausedId, "480p", "480p/segment0.m4s");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);
    upload(pausedId, "480p/segment0.m4s", new byte[] {0});
    assertThat(resumed.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    return paused;
  }

  @Test
  @DisplayName(
      "Should resume a suspended stream session when another stream session takes the only place under the transcode limit")
  void shouldResumeASuspendedStreamSessionWhenAnotherStreamSessionTakesTheOnlyPlaceUnderTheLimit()
      throws Exception {
    var resumed = resumedWhileAnotherStreamSessionHoldsTheOnlyPlace();

    assertThat(runningVariants(resumed)).containsExactly("480p");
    assertThat(lifecycle.freeConfiguredTranscodeSlots()).isEqualTo(-1);
  }

  @Test
  @DisplayName(
      "Should replace a dead job attempt when another stream session holds the only place under the transcode limit")
  void shouldReplaceADeadJobAttemptWhenAnotherStreamSessionHoldsTheOnlyPlaceUnderTheLimit()
      throws Exception {
    var resumed = resumedWhileAnotherStreamSessionHoldsTheOnlyPlace();
    var resumedId = resumed.getSessionId();
    transcodeExecutor.markDead(resumedId, "480p");
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var replaced = deliverAsync(resumedId, "480p", "480p/segment1.m4s");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);
    upload(resumedId, "480p/segment1.m4s", new byte[] {1});

    assertThat(replaced.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startedSince(startedBefore))
        .singleElement()
        .extracting(TranscodeRequest::variantLabel)
        .isEqualTo("480p");
    assertThat(runningVariants(resumed)).containsExactly("480p");
  }

  @Test
  @DisplayName(
      "Should relocate a job attempt to a sought segment when another stream session holds the only place under the transcode limit")
  void shouldRelocateAJobAttemptToASoughtSegmentWhenAnotherStreamSessionHoldsTheOnlyPlace()
      throws Exception {
    var resumed = resumedWhileAnotherStreamSessionHoldsTheOnlyPlace();
    var resumedId = resumed.getSessionId();
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var sought = deliverAsync(resumedId, "480p", "480p/segment100.m4s");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);
    upload(resumedId, "480p/segment100.m4s", new byte[] {100});

    assertThat(sought.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startedSince(startedBefore))
        .singleElement()
        .extracting(TranscodeRequest::startSequenceNumber)
        .isEqualTo(100);
  }

  @Test
  @DisplayName(
      "Should refuse a quality switch when another stream session holds the only place under the transcode limit")
  void shouldRefuseAQualitySwitchWhenAnotherStreamSessionHoldsTheOnlyPlaceUnderTheLimit()
      throws Exception {
    var paused = suspendedWhileAnotherStreamSessionTakesTheOnlyPlace();
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var switched = deliverAsync(paused.getSessionId(), "1080p", "1080p/segment0.m4s");

    assertThat(switched.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startedBefore);
    assertThat(lifecycle.freeConfiguredTranscodeSlots()).isZero();
  }

  @Test
  @DisplayName(
      "Should resume the played variant and keep it through another refused quality switch when another stream session holds the only place under the transcode limit")
  void
      shouldResumeThePlayedVariantAndKeepItThroughAnotherRefusedSwitchWhenAnotherStreamSessionHoldsTheOnlyPlace()
          throws Exception {
    rebuildRig(1, new MutexFactory<>());
    var paused = ladderSessionPlayingFirstListedVariant(3);
    var pausedId = paused.getSessionId();
    lifecycle.suspend(pausedId);
    var other = startedLadderSession();
    assertThat(lifecycle.freeConfiguredTranscodeSlots()).isZero();
    var startedBefore = transcodeExecutor.getStartedRequests().size();
    var switched = deliverAsync(pausedId, "1080p", "1080p/segment3.m4s");
    assertThat(switched.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);

    var resumed = deliverAsync(pausedId, "480p", "480p/segment3.m4s");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);
    upload(pausedId, "480p/segment3.m4s", new byte[] {3});

    assertThat(resumed.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    var switchedAgain = deliverAsync(pausedId, "1080p", "1080p/segment4.m4s");
    assertThat(switchedAgain.get(2, TimeUnit.SECONDS))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(runningVariants(paused)).containsExactly("480p");
    var next = heldDelivery(pausedId, "480p", "480p/segment4.m4s");
    upload(pausedId, "480p/segment4.m4s", new byte[] {4});

    assertThat(next.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(
            request -> {
              assertThat(request.variantLabel()).isEqualTo("480p");
              assertThat(request.startSequenceNumber()).isEqualTo(3);
            });
    assertThat(runningVariants(other)).containsExactly("480p");
    assertThat(lifecycle.freeConfiguredTranscodeSlots()).isEqualTo(-1);
  }

  @Test
  @DisplayName(
      "Should deliver the played variant after a refused quality switch when another stream session resumes while the switch stops the played variant")
  void
      shouldDeliverThePlayedVariantAfterARefusedSwitchWhenAnotherStreamSessionResumesWhileTheSwitchStopsThePlayedVariant()
          throws Exception {
    var holding = new StopHoldingExecutor();
    transcodeExecutor = holding;
    rebuildRig(1, new MutexFactory<>());
    var paused = suspendedLadderSession();
    var pausedId = paused.getSessionId();
    var playing = ladderSessionPlayingFirstListedVariant(3);
    var playingId = playing.getSessionId();
    var startedBefore = holding.getStartedRequests().size();
    holding.holdStopOf(playingId);

    try (var switched =
        BoundedTask.start(() -> coordinator.deliver(playingId, "1080p", "1080p/segment3.m4s"))) {
      holding.awaitHeldStop();
      var resumed = deliverAsync(pausedId, "480p", "480p/segment0.m4s");
      holding.awaitStartedRequestCount(startedBefore + 1);
      upload(pausedId, "480p/segment0.m4s", new byte[] {0});
      assertThat(resumed.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
      holding.releaseHeldStop();
      assertThat(switched.await(Duration.ofSeconds(2)))
          .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    }

    var fallback = deliverAsync(playingId, "480p", "480p/segment3.m4s");
    holding.awaitStartedRequestCount(startedBefore + 2);
    upload(playingId, "480p/segment3.m4s", new byte[] {3});

    assertThat(fallback.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startedSince(startedBefore))
        .extracting(request -> request.sessionId(), request -> request.startSequenceNumber())
        .containsExactly(tuple(pausedId, 0), tuple(playingId, 3));
    assertThat(runningVariants(playing)).containsExactly("480p");
    assertThat(lifecycle.freeConfiguredTranscodeSlots()).isEqualTo(-1);
  }

  @Test
  @DisplayName(
      "Should deliver the played variant at the seek position after a refused quality switch when the switch lies past the played variant's relocation gap and another stream session holds the only place")
  void
      shouldDeliverThePlayedVariantAtTheSeekPositionAfterARefusedSwitchWhenTheSwitchLiesPastThePlayedVariantsRelocationGap()
          throws Exception {
    rebuildRig(1, new MutexFactory<>());
    var resuming = suspendedLadderSession();
    var resumingId = resuming.getSessionId();
    var other = startedLadderSession();
    var startedBefore = transcodeExecutor.getStartedRequests().size();
    var resumed = deliverAsync(resumingId, "480p", "480p/segment0.m4s");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);
    upload(resumingId, "480p/segment0.m4s", new byte[] {0});
    assertThat(resumed.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);

    var switched = deliverAsync(resumingId, "1080p", "1080p/segment100.m4s");
    assertThat(switched.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    var fallback = deliverAsync(resumingId, "480p", "480p/segment100.m4s");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 2);
    upload(resumingId, "480p/segment100.m4s", new byte[] {1});

    assertThat(fallback.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startedSince(startedBefore))
        .extracting(request -> request.variantLabel(), request -> request.startSequenceNumber())
        .containsExactly(tuple("480p", 0), tuple("480p", 100));
    assertThat(runningVariants(other)).containsExactly("480p");
    assertThat(lifecycle.freeConfiguredTranscodeSlots()).isEqualTo(-1);
  }

  @Test
  @DisplayName(
      "Should deliver the played variant at the seek position after a refused quality switch when another stream session resumes while the switch looks for a worker")
  void
      shouldDeliverThePlayedVariantAtTheSeekPositionAfterARefusedSwitchWhenAnotherStreamSessionResumesWhileTheSwitchLooksForAWorker()
          throws Exception {
    var holding = new SlotLookupHoldingExecutor();
    transcodeExecutor = holding;
    rebuildRig(1, new MutexFactory<>());
    var paused = suspendedLadderSession();
    var pausedId = paused.getSessionId();
    var playing = ladderSessionPlayingFirstListedVariant(3);
    var playingId = playing.getSessionId();
    var startedBefore = holding.getStartedRequests().size();
    holding.holdNextSlotLookup();

    try (var switched =
        BoundedTask.start(() -> coordinator.deliver(playingId, "1080p", "1080p/segment100.m4s"))) {
      holding.awaitHeldSlotLookup();
      assertThat(lifecycle.freeConfiguredTranscodeSlots())
          .as("the switch has stopped 480p and sees a free place")
          .isOne();
      var resumed = deliverAsync(pausedId, "480p", "480p/segment0.m4s");
      holding.awaitStartedRequestCount(startedBefore + 1);
      upload(pausedId, "480p/segment0.m4s", new byte[] {0});
      assertThat(resumed.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
      holding.releaseHeldSlotLookup();
      assertThat(switched.await(Duration.ofSeconds(2)))
          .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    }

    var fallback = deliverAsync(playingId, "480p", "480p/segment100.m4s");
    holding.awaitStartedRequestCount(startedBefore + 2);
    upload(playingId, "480p/segment100.m4s", new byte[] {1});

    assertThat(fallback.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startedSince(startedBefore))
        .extracting(request -> request.sessionId(), request -> request.startSequenceNumber())
        .containsExactly(tuple(pausedId, 0), tuple(playingId, 100));
    assertThat(runningVariants(paused)).containsExactly("480p");
    assertThat(lifecycle.freeConfiguredTranscodeSlots()).isEqualTo(-1);
  }

  @Test
  @DisplayName(
      "Should stop the variant that the player leaves to start the switched variant when the transcode limit leaves no room and the left variant's job attempt ends before the start")
  void
      shouldStopTheVariantThatThePlayerLeavesToStartTheSwitchedVariantWhenTheTranscodeLimitLeavesNoRoomAndTheLeftVariantsJobAttemptEndsBeforeTheStart()
          throws Exception {
    rebuildRig(1, new MutexFactory<>());
    var session = ladderSessionPlayingFirstListedVariant(3);
    var sessionId = session.getSessionId();
    var startedBefore = transcodeExecutor.getStartedRequests().size();
    transcodeExecutor.endAfterNextLivenessCheck(sessionId, "480p");

    var switched = deliverAsync(sessionId, "1080p", "1080p/segment3.m4s");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);
    upload(sessionId, "1080p/segment3.m4s", new byte[] {3});

    assertThat(switched.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(session.getVariantHandles()).containsOnlyKeys("1080p");
  }

  @Test
  @DisplayName(
      "Should keep the variant that the player leaves running when the switched variant fails to start for a reason other than a full slot")
  void
      shouldKeepTheVariantThatThePlayerLeavesRunningWhenTheSwitchedVariantFailsToStartForAReasonOtherThanAFullSlot() {
    var session = ladderSessionPlayingFirstListedVariant(3);
    var sessionId = session.getSessionId();
    transcodeExecutor.failUntargetedStarts();

    var switched = coordinator.deliver(sessionId, "1080p", "1080p/segment3.m4s");

    assertThat(switched).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(session.getVariantHandles()).containsOnlyKeys("480p");
    assertThat(runningVariants(session)).containsExactly("480p");
  }

  @Test
  @DisplayName(
      "Should drop the suspended variant that the player left when a suspended stream session resumes the switched variant")
  void
      shouldDropTheSuspendedVariantThatThePlayerLeftWhenASuspendedStreamSessionResumesTheSwitchedVariant()
          throws Exception {
    var session = ladderSessionPlayingFirstListedVariant(3);
    var sessionId = session.getSessionId();
    lifecycle.prepareRequestedVariant(sessionId, "1080p", "1080p/segment3.m4s");
    lifecycle.suspend(sessionId);
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var resumed = deliverAsync(sessionId, "1080p", "1080p/segment3.m4s");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);
    upload(sessionId, "1080p/segment3.m4s", new byte[] {3});

    assertThat(resumed.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startedSince(startedBefore))
        .extracting(TranscodeRequest::variantLabel)
        .containsExactly("1080p");
    assertThat(session.getVariantHandles()).containsOnlyKeys("1080p");
    assertThat(runningVariants(session)).containsExactly("1080p");
  }

  @Test
  @DisplayName(
      "Should drop the suspended variant that the player left at the next media segment request when an initialization request resumes the switched variant")
  void
      shouldDropTheSuspendedVariantThatThePlayerLeftAtTheNextMediaSegmentRequestWhenAnInitializationRequestResumesTheSwitchedVariant()
          throws Exception {
    var session = ladderSessionPlayingFirstListedVariant(3);
    var sessionId = session.getSessionId();
    lifecycle.prepareRequestedVariant(sessionId, "1080p", "1080p/segment3.m4s");
    lifecycle.suspend(sessionId);
    assertThat(session.getVariantHandles().values())
        .extracting(TranscodeHandle::status)
        .containsOnly(TranscodeStatus.SUSPENDED)
        .hasSize(2);
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var resumed = deliverAsync(sessionId, "1080p", "1080p/init.mp4");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);
    upload(sessionId, "1080p/init.mp4", new byte[] {0x66});
    assertThat(resumed.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(session.getVariantHandles()).containsOnlyKeys("480p", "1080p");

    var next = heldDelivery(sessionId, "1080p", "1080p/segment3.m4s");

    assertThat(session.getVariantHandles()).containsOnlyKeys("1080p");
    upload(sessionId, "1080p/segment3.m4s", new byte[] {3});
    assertThat(next.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startedSince(startedBefore))
        .singleElement()
        .satisfies(
            request -> {
              assertThat(request.variantLabel()).isEqualTo("1080p");
              assertThat(request.startSequenceNumber()).isEqualTo(3);
            });
  }

  @Test
  @DisplayName("Should stop the variant that the player leaves when its job attempt no longer runs")
  void shouldStopTheVariantThatThePlayerLeavesWhenItsJobAttemptNoLongerRuns() throws Exception {
    var session = ladderSessionPlayingFirstListedVariant(3);
    var sessionId = session.getSessionId();
    transcodeExecutor.markDead(sessionId, "480p");

    var switched = heldDelivery(sessionId, "1080p", "1080p/segment3.m4s");

    assertThat(session.getVariantHandles()).containsOnlyKeys("1080p");
    assertThat(lifecycle.freeConfiguredTranscodeSlots()).isEqualTo(2);
    upload(sessionId, "1080p/segment3.m4s", new byte[] {3});
    assertThat(switched.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
  }

  @Test
  @DisplayName(
      "Should keep the variant that the player switched back to running when the switched variant's first media segment is read while the player switches back")
  void
      shouldKeepTheVariantThatThePlayerSwitchedBackToRunningWhenTheSwitchedVariantsFirstMediaSegmentIsReadWhileThePlayerSwitchesBack()
          throws Exception {
    var store = new ReadTrapSegmentStore("1080p/segment3.m4s");
    segmentStore = store;
    var rig = rigWith(transcodeExecutor, store);
    lifecycle = rig.lifecycle();
    publications = rig.mediaSegmentPublications();
    coordinator = rig.coordinator();
    var session = ladderSessionPlayingFirstListedVariant(3);
    var sessionId = session.getSessionId();
    var startedBefore = transcodeExecutor.getStartedRequests().size();
    var switched = heldDelivery(sessionId, "1080p", "1080p/segment3.m4s");
    upload(sessionId, "1080p/segment3.m4s", new byte[] {3});
    store.awaitTrappedRead();

    var switchedBack = heldDelivery(sessionId, "480p", "480p/segment3.m4s");
    store.releaseTrappedRead();

    assertThat(switched.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    upload(sessionId, "480p/segment3.m4s", new byte[] {3});
    assertThat(switchedBack.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(runningVariants(session)).containsExactly("480p");
    assertThat(startedSince(startedBefore))
        .extracting(TranscodeRequest::variantLabel)
        .containsExactly("1080p");
  }

  @Test
  @DisplayName(
      "Should keep the variant that the player switched back to running when an older request's media segment of the newest request's variant is delivered after the player switched back and away again")
  void
      shouldKeepTheVariantThatThePlayerSwitchedBackToRunningWhenAnOlderRequestsMediaSegmentOfTheNewestRequestsVariantIsDeliveredAfterThePlayerSwitchedBackAndAwayAgain()
          throws Exception {
    var gatedSessionId = new AtomicReference<UUID>();
    var gate =
        new SwitchGate(
            () -> segmentStore.segmentExists(gatedSessionId.get(), "1080p/segment3.m4s"));
    var rig = rigBuilder(transcodeExecutor, segmentStore).sessionMutex(gate.mutexFactory()).build();
    lifecycle = rig.lifecycle();
    publications = rig.mediaSegmentPublications();
    coordinator = rig.coordinator();
    var session = ladderSessionPlayingFirstListedVariant(3);
    var sessionId = session.getSessionId();
    gatedSessionId.set(sessionId);

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var looks = transcodeExecutor.livenessChecks(sessionId, "1080p");
      var olderSwitch =
          executor.submit(
              () ->
                  gate.gateCurrentThread(
                      () -> coordinator.deliver(sessionId, "1080p", "1080p/segment3.m4s")));
      transcodeExecutor.awaitLivenessCheckCount(sessionId, "1080p", looks + 1);
      upload(sessionId, "1080p/segment3.m4s", new byte[] {3});
      gate.awaitGatedOrStarted(transcodeExecutor, Integer.MAX_VALUE);

      var switchBack = heldDelivery(sessionId, "480p", "480p/segment3.m4s");
      var switchAwayAgain = heldDelivery(sessionId, "1080p", "1080p/segment4.m4s");
      var next = heldDelivery(sessionId, "1080p", "1080p/segment5.m4s");
      gate.releaseAndAwaitHeldStep();

      assertThat(StoredSegments.bytes(olderSwitch.get(2, TimeUnit.SECONDS))).containsExactly(3);
      assertThat(runningVariants(session)).containsExactlyInAnyOrder("480p", "1080p");
      upload(sessionId, "480p/segment3.m4s", new byte[] {3});
      assertThat(StoredSegments.bytes(switchBack.get(2, TimeUnit.SECONDS))).containsExactly(3);
      assertThat(runningVariants(session)).containsExactlyInAnyOrder("480p", "1080p");
      upload(sessionId, "1080p/segment4.m4s", new byte[] {4});
      assertThat(StoredSegments.bytes(switchAwayAgain.get(2, TimeUnit.SECONDS))).containsExactly(4);
      assertThat(runningVariants(session)).containsExactly("1080p");
      upload(sessionId, "1080p/segment5.m4s", new byte[] {5});
      assertThat(StoredSegments.bytes(next.get(2, TimeUnit.SECONDS))).containsExactly(5);
    }

    assertThat(runningVariants(session)).containsExactly("1080p");
  }

  @Test
  @DisplayName("Should forget the requested variant when a switch completes after destroy")
  void shouldForgetTheRequestedVariantWhenASwitchCompletesAfterDestroy() {
    var sessionId = ladderSessionPlayingFirstListedVariant(3).getSessionId();
    var switched = lifecycle.prepareRequestedVariant(sessionId, "1080p", "1080p/segment3.m4s");
    assertThat(lifecycle.isRequestedVariant(sessionId, "480p")).isFalse();

    destroy(sessionId);
    lifecycle.completeVariantSwitch(switched);

    assertThat(lifecycle.isRequestedVariant(sessionId, "480p")).isTrue();
    assertThat(runtimeRegistry.findById(sessionId)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should stop another stream session's left variant to start a variant on demand when the transcode limit leaves no room")
  void
      shouldStopAnotherStreamSessionsLeftVariantToStartAVariantOnDemandWhenTheTranscodeLimitLeavesNoRoom()
          throws Exception {
    var requesting = suspendedLadderSession();
    var requestingId = requesting.getSessionId();
    var switching = switchingLadderSession();
    var other = startedLadderSession();
    assertThat(lifecycle.freeConfiguredTranscodeSlots()).isZero();

    var delivery = heldDelivery(requestingId, "1080p", "1080p/segment0.m4s");

    assertThat(runningVariants(switching.session())).containsExactly("1080p");
    assertThat(runningVariants(requesting)).containsExactly("1080p");
    assertThat(runningVariants(other)).containsExactly("480p");
    upload(requestingId, "1080p/segment0.m4s", new byte[] {0});
    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    deliverSwitch(switching);
  }

  @Test
  @DisplayName(
      "Should keep another stream session's left variant when an initialization request finds no free slot")
  void shouldKeepAnotherStreamSessionsLeftVariantWhenAnInitializationRequestFindsNoFreeSlot()
      throws Exception {
    var requesting = suspendedLadderSession();
    var switching = switchingLadderSession();
    startedLadderSession();
    assertThat(lifecycle.freeConfiguredTranscodeSlots()).isZero();

    var delivery = deliverAsync(requesting.getSessionId(), "1080p", "1080p/init.mp4");

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(runningVariants(switching.session())).containsExactlyInAnyOrder("480p", "1080p");
    deliverSwitch(switching);
  }

  @Test
  @DisplayName(
      "Should start a variant on demand when a slot frees after its start found no free slot and no left variant to stop")
  void shouldStartAVariantOnDemandWhenASlotFreesAfterItsStartFoundNoFreeSlotAndNoLeftVariantToStop()
      throws Exception {
    var gate = new SwitchGate(() -> transcodeExecutor.jobSlotRefusals() > 0);
    var rig = rigBuilder(transcodeExecutor, segmentStore).sessionMutex(gate.mutexFactory()).build();
    lifecycle = rig.lifecycle();
    publications = rig.mediaSegmentPublications();
    coordinator = rig.coordinator();
    var requesting = suspendedLadderSession();
    var requestingId = requesting.getSessionId();
    startedLadderSession();
    var freeing = startedLadderSession();
    transcodeExecutor.limitJobSlots(2);

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var delivery =
          executor.submit(
              () ->
                  gate.gateCurrentThread(
                      () -> coordinator.deliver(requestingId, "1080p", "1080p/segment0.m4s")));
      gate.awaitGatedOrStarted(transcodeExecutor, Integer.MAX_VALUE);
      transcodeExecutor.markDead(freeing.getSessionId(), "480p");
      gate.releaseAndAwaitHeldStep();

      upload(requestingId, "1080p/segment0.m4s", new byte[] {0});
      assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    }

    assertThat(runningVariants(requesting)).containsExactly("1080p");
  }

  @Test
  @DisplayName(
      "Should stop another stream session's left variant to resume a suspended stream session when no worker job slot is free")
  void
      shouldStopAnotherStreamSessionsLeftVariantToResumeASuspendedStreamSessionWhenNoWorkerJobSlotIsFree()
          throws Exception {
    rebuildRig(10, new MutexFactory<>());
    var resuming = suspendedLadderSession();
    var resumingId = resuming.getSessionId();
    var switching = switchingLadderSession();
    transcodeExecutor.limitJobSlots(2);
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var resumed = deliverAsync(resumingId, "480p", "480p/segment0.m4s");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);

    assertThat(runningVariants(switching.session())).containsExactly("1080p");
    assertThat(runningVariants(resuming)).containsExactly("480p");
    upload(resumingId, "480p/segment0.m4s", new byte[] {0});
    assertThat(resumed.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    deliverSwitch(switching);
  }

  @Test
  @DisplayName(
      "Should stop the stream session's own left variant to replace the switched variant's dead job attempt when no worker job slot is free")
  void
      shouldStopTheStreamSessionsOwnLeftVariantToReplaceTheSwitchedVariantsDeadJobAttemptWhenNoWorkerJobSlotIsFree()
          throws Exception {
    rebuildRig(10, new MutexFactory<>());
    var switching = switchingLadderSession();
    var switchingMutex = sessionMutex.getMutex(switching.sessionId());
    startedLadderSession();
    transcodeExecutor.limitJobSlots(3);

    switchingMutex.lock();
    try {
      transcodeExecutor.markDead(switching.sessionId(), "1080p");
      await().atMost(Duration.ofSeconds(5)).until(switchingMutex::hasQueuedThreads);
      startedLadderSession();
    } finally {
      switchingMutex.unlock();
    }

    transcodeExecutor.awaitStartedTarget(ExecutionTargetId.LOCAL);
    assertThat(runningVariants(switching.session())).containsExactly("1080p");
    deliverSwitch(switching);
  }

  @Test
  @DisplayName(
      "Should stop another stream session's left variant to replace a dead job attempt when no worker job slot is free")
  void shouldStopAnotherStreamSessionsLeftVariantToReplaceADeadJobAttemptWhenNoWorkerJobSlotIsFree()
      throws Exception {
    properties =
        StreamingProperties.builder()
            .maxConcurrentTranscodes(10)
            .targetSegmentDuration(Duration.ofSeconds(6))
            .sessionTimeout(Duration.ofSeconds(60))
            .producerStallThreshold(STALL_THRESHOLD)
            .build();
    var rig = rigWith(transcodeExecutor);
    lifecycle = rig.lifecycle();
    publications = rig.mediaSegmentPublications();
    coordinator = rig.coordinator();
    transcodeExecutor.limitJobSlots(3);
    var switching = ladderSessionPlayingFirstListedVariant(3);
    var switchingId = switching.getSessionId();
    var switched = heldDelivery(switchingId, "1080p", "1080p/segment3.m4s");
    var recovering = startedLadderSession();
    var recoveringId = recovering.getSessionId();
    transcodeExecutor.markDead(recoveringId, "480p");
    var third = startedLadderSession();
    assertThat(transcodeExecutor.availableSlots()).isZero();

    var recovery = deliverAsync(recoveringId, "480p", "480p/segment0.m4s");
    transcodeExecutor.awaitStartedTarget(ExecutionTargetId.LOCAL);

    assertThat(runningVariants(switching)).containsExactly("1080p");
    assertThat(runningVariants(recovering)).containsExactly("480p");
    assertThat(runningVariants(third)).containsExactly("480p");
    upload(recoveringId, "480p/segment0.m4s", new byte[] {0});
    assertThat(recovery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    upload(switchingId, "1080p/segment3.m4s", new byte[] {3});
    assertThat(switched.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
  }

  // Each stream session runs 480p and 1080p on the only worker. Once the failing 1080p dies, the
  // worker is full: recovery stops the failing stream session's own 480p, then its send fails.
  @Test
  @DisplayName(
      "Should keep another stream session's left variant when the replacement's send fails after its own left variant stopped")
  void shouldKeepAnotherStreamSessionsLeftVariantWhenTheReplacementsSendFailsAfterALocalReclaim()
      throws Exception {
    rebuildRig(10, new MutexFactory<>());
    var failing = switchingLadderSession();
    var other = switchingLadderSession();
    transcodeExecutor.limitJobSlots(3);
    transcodeExecutor.failNextSend(ExecutionTargetId.LOCAL);
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    transcodeExecutor.markDead(failing.sessionId(), "1080p");

    assertThat(failing.switched().get(2, TimeUnit.SECONDS))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(startedSince(startedBefore)).isEmpty();
    assertThat(runningVariants(failing.session())).isEmpty();
    assertThat(runningVariants(other.session())).containsExactly("480p", "1080p");
    deliverSwitch(other);
  }

  @Test
  @DisplayName(
      "Should end a recovering request unrecoverable at once when the only worker is full and no left variant can stop")
  void
      shouldEndARecoveringRequestUnrecoverableAtOnceWhenTheOnlyWorkerIsFullAndNoLeftVariantCanStop()
          throws Exception {
    var full = onlyWorkerFullAfterTheRecoveringJobAttemptDied();
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var recovery = deliverAsync(full.recoveringId(), "480p", "480p/segment0.m4s");

    assertThat(recovery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startedBefore);
    assertThat(transcodeExecutor.isRunning(full.otherId(), "480p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should try the only worker again and end a repeated request unrecoverable at once when that worker is still full")
  void shouldTryTheOnlyWorkerAgainAndEndARepeatedRequestUnrecoverableAtOnceWhenItIsStillFull()
      throws Exception {
    var full = onlyWorkerFullAfterTheRecoveringJobAttemptDied();
    assertThat(
            deliverAsync(full.recoveringId(), "480p", "480p/segment0.m4s").get(2, TimeUnit.SECONDS))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    var refusalsBefore = transcodeExecutor.jobSlotRefusals();
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var repeated = deliverAsync(full.recoveringId(), "480p", "480p/segment0.m4s");

    assertThat(repeated.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(transcodeExecutor.jobSlotRefusals()).isGreaterThan(refusalsBefore);
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startedBefore);
    assertThat(transcodeExecutor.isRunning(full.otherId(), "480p")).isTrue();
  }

  @Test
  @DisplayName(
      "Should start the next request on the only worker when that worker frees a job slot after an earlier request ended unrecoverable")
  void shouldStartTheNextRequestOnTheOnlyWorkerWhenThatWorkerFreesAJobSlotAfterARequestEnded()
      throws Exception {
    var full = onlyWorkerFullAfterTheRecoveringJobAttemptDied();
    assertThat(
            deliverAsync(full.recoveringId(), "480p", "480p/segment0.m4s").get(2, TimeUnit.SECONDS))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    transcodeExecutor.markDead(full.otherId(), "480p");
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var next = deliverAsync(full.recoveringId(), "480p", "480p/segment0.m4s");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);
    upload(full.recoveringId(), "480p/segment0.m4s", new byte[] {0});

    assertThat(next.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
  }

  // TARGET_A has free job slots but already failed the recovering variant; TARGET_B is full and
  // runs another stream session's left variant, so only stopping that variant frees a slot there.
  @Test
  @DisplayName(
      "Should stop another stream session's left variant on the full worker when the only other worker with a free job slot already failed")
  void shouldStopALeftVariantOnTheFullWorkerWhenTheOnlyOtherWorkerWithAFreeJobSlotAlreadyFailed()
      throws Exception {
    rebuildRig(10, new MutexFactory<>());
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A));
    var recovering = startedLadderSession();
    var recoveringId = recovering.getSessionId();
    transcodeExecutor.setExecutionTargets(List.of(TARGET_B));
    transcodeExecutor.limitJobSlots(TARGET_B, 2);
    var switching = switchingLadderSession();
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B));
    transcodeExecutor.markDead(recoveringId, "480p");

    var recovery = deliverAsync(recoveringId, "480p", "480p/segment0.m4s");
    transcodeExecutor.awaitStartedTarget(TARGET_A);
    transcodeExecutor.markDead(recoveringId, "480p");
    transcodeExecutor.awaitStartedTarget(TARGET_B);
    upload(recoveringId, "480p/segment0.m4s", new byte[] {0});

    assertThat(recovery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(TARGET_A, TARGET_B);
    assertThat(runningVariants(switching.session())).containsExactly("1080p");
    deliverSwitch(switching);
  }

  // TARGET_A and TARGET_B are both full. Only TARGET_B runs another stream session's left
  // variant: TARGET_A's job slot holds a stream session's requested variant.
  @Test
  @DisplayName(
      "Should stop another stream session's left variant on the second full worker when the first full worker runs no left variant")
  void shouldStopALeftVariantOnTheSecondFullWorkerWhenTheFirstFullWorkerRunsNoLeftVariant()
      throws Exception {
    rebuildRig(10, new MutexFactory<>());
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A));
    var recoveringId = startedLadderSession().getSessionId();
    var playingId = startedLadderSession().getSessionId();
    transcodeExecutor.limitJobSlots(TARGET_A, 1);
    transcodeExecutor.setExecutionTargets(List.of(TARGET_B));
    transcodeExecutor.limitJobSlots(TARGET_B, 2);
    var switching = switchingLadderSession();
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B));
    transcodeExecutor.markDead(recoveringId, "480p");

    var recovery = deliverAsync(recoveringId, "480p", "480p/segment0.m4s");
    transcodeExecutor.awaitStartedTarget(TARGET_B);
    upload(recoveringId, "480p/segment0.m4s", new byte[] {0});

    assertThat(recovery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(TARGET_B);
    assertThat(runningVariants(switching.session())).containsExactly("1080p");
    assertThat(transcodeExecutor.isRunning(playingId, "480p")).isTrue();
    deliverSwitch(switching);
  }

  // TARGET_A is full and runs another stream session's left variant. TARGET_B has a free job slot.
  @Test
  @DisplayName(
      "Should keep another stream session's left variant and start on a worker with a free job slot when the first listed worker is full")
  void shouldKeepALeftVariantAndStartOnAWorkerWithAFreeJobSlotWhenTheFirstListedWorkerIsFull()
      throws Exception {
    rebuildRig(10, new MutexFactory<>());
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A));
    var recoveringId = startedLadderSession().getSessionId();
    var switching = switchingLadderSession();
    transcodeExecutor.limitJobSlots(TARGET_A, 2);
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B));
    transcodeExecutor.markDead(recoveringId, "480p");

    var recovery = deliverAsync(recoveringId, "480p", "480p/segment0.m4s");
    transcodeExecutor.awaitStartedTarget(TARGET_B);
    upload(recoveringId, "480p/segment0.m4s", new byte[] {0});

    assertThat(recovery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(TARGET_B);
    assertThat(runningVariants(switching.session())).containsExactlyInAnyOrder("480p", "1080p");
    deliverSwitch(switching);
  }

  // TARGET_A is full and runs the recovering stream session's left variant. TARGET_B has a free
  // job slot.
  @Test
  @DisplayName(
      "Should keep a stream session's own left variant and start on a worker with a free job slot when the worker that runs the left variant is full")
  void shouldKeepItsOwnLeftVariantAndStartOnAWorkerWithAFreeJobSlotWhenTheWorkerThatRunsItIsFull()
      throws Exception {
    rebuildRig(10, new MutexFactory<>());
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A));
    var switching = switchingLadderSession();
    transcodeExecutor.limitJobSlots(TARGET_A, 1);
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B));

    transcodeExecutor.markDead(switching.sessionId(), "1080p");
    transcodeExecutor.awaitStartedTargetCount(1);

    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(TARGET_B);
    assertThat(runningVariants(switching.session())).containsExactly("480p", "1080p");
    deliverSwitch(switching);
  }

  // TARGET_A is full and runs another stream session's left variant. TARGET_B is full and runs the
  // recovering stream session's left variant, and its send fails once that left variant stops.
  @Test
  @DisplayName(
      "Should stop only a stream session's own left variant in a recovery pass when the replacement's send fails after every worker refused as full")
  void shouldStopOnlyItsOwnLeftVariantWhenTheReplacementsSendFailsAfterEveryWorkerRefusedAsFull()
      throws Exception {
    rebuildRig(10, new MutexFactory<>());
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A));
    var other = switchingLadderSession();
    transcodeExecutor.setExecutionTargets(List.of(TARGET_B));
    var failing = switchingLadderSession();
    transcodeExecutor.limitJobSlots(TARGET_A, 2);
    transcodeExecutor.limitJobSlots(TARGET_B, 1);
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B));
    transcodeExecutor.failNextSend(TARGET_B);
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    transcodeExecutor.markDead(failing.sessionId(), "1080p");

    assertThat(failing.switched().get(2, TimeUnit.SECONDS))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(startedSince(startedBefore)).isEmpty();
    assertThat(runningVariants(failing.session())).isEmpty();
    assertThat(runningVariants(other.session())).containsExactly("480p", "1080p");
    deliverSwitch(other);
  }

  @ParameterizedTest
  @ValueSource(strings = {"480p/segment0.m4s", "480p/init.mp4"})
  @DisplayName(
      "Should start one replacement and serve the second request's retry when the second cannot lock the donor while the first stops its left variant")
  void
      shouldStartOneReplacementAndServeTheSecondRequestsRetryWhenItCannotLockTheDonorDuringTheFirstsStop(
          String overlappingSegment) throws Exception {
    var holding = new StopHoldingExecutor();
    transcodeExecutor = holding;
    rebuildRig(10, new MutexFactory<>());
    var recoveringId = startedLadderSession().getSessionId();
    var switching = switchingLadderSession();
    holding.markDead(recoveringId, "480p");
    holding.limitJobSlots(2);
    var startedBefore = holding.getStartedRequests().size();
    holding.holdStopOf(switching.sessionId());

    try (var reclaiming =
        BoundedTask.start(() -> coordinator.deliver(recoveringId, "480p", "480p/segment0.m4s"))) {
      holding.awaitHeldStop();
      try (var overlapping =
          BoundedTask.start(() -> coordinator.deliver(recoveringId, "480p", overlappingSegment))) {
        assertThat(overlapping.await(Duration.ofSeconds(2)))
            .isInstanceOf(SegmentDelivery.Unrecoverable.class);
      }

      holding.releaseHeldStop();
      holding.awaitStartedRequestCount(startedBefore + 1);
      upload(recoveringId, "480p/init.mp4", new byte[] {1});
      upload(recoveringId, "480p/segment0.m4s", new byte[] {0});
      assertThat(reclaiming.await(Duration.ofSeconds(2))).isInstanceOf(SegmentDelivery.Ready.class);
    }

    assertThat(coordinator.deliver(recoveringId, "480p", overlappingSegment))
        .isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(startedSince(startedBefore)).hasSize(1);
    assertThat(runningVariants(switching.session())).containsExactly("1080p");
    deliverSwitch(switching);
  }

  @Test
  @DisplayName(
      "Should start on a worker that refused while full in the same pass when the worker that started fails before progress and the full worker frees a job slot")
  void shouldStartOnAWorkerThatRefusedWhileFullInTheSamePassWhenTheStartedWorkerFails()
      throws Exception {
    var sessionId = startedLadderSession().getSessionId();
    transcodeExecutor.setExecutionTargets(List.of(TARGET_B, TARGET_C));
    transcodeExecutor.limitJobSlots(TARGET_B, 0);
    transcodeExecutor.markDead(sessionId);

    var delivery = deliverAsync(sessionId, "480p", "480p/segment0.m4s");
    transcodeExecutor.awaitStartedTarget(TARGET_C);
    transcodeExecutor.limitJobSlots(TARGET_B, 1);
    transcodeExecutor.markDead(sessionId);
    transcodeExecutor.awaitStartedTarget(TARGET_B);
    upload(sessionId, "480p/segment0.m4s", new byte[] {1});

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(transcodeExecutor.getStartedTargets()).containsExactly(TARGET_C, TARGET_B);
  }

  private record FullWorker(UUID recoveringId, UUID otherId) {}

  // The only worker has one job slot, held by another stream session's 480p, and the recovering
  // stream session's 480p job attempt has died.
  private FullWorker onlyWorkerFullAfterTheRecoveringJobAttemptDied() {
    rebuildRig(10, new MutexFactory<>());
    var recoveringId = startedLadderSession().getSessionId();
    var otherId = startedLadderSession().getSessionId();
    transcodeExecutor.markDead(recoveringId, "480p");
    transcodeExecutor.limitJobSlots(1);
    return new FullWorker(recoveringId, otherId);
  }

  @Test
  @DisplayName(
      "Should stop another stream session's left copy and start a refused copy when the worker that refused it runs that left copy")
  void
      shouldStopAnotherStreamSessionsLeftCopyAndStartARefusedCopyWhenTheWorkerThatRefusedItRunsThatLeftCopy()
          throws Exception {
    transcodeExecutor.limitCopies(ExecutionTargetId.LOCAL, 2);
    var switching = switchingTo1080p(startedCopyLadderSession());
    var refused = startedRefusedCopy(ExecutionTargetId.LOCAL);
    var refusedId = refused.getSessionId();

    var delivery = deliverAsync(refusedId, "segment0.m4s");
    transcodeExecutor.awaitStartedTarget(ExecutionTargetId.LOCAL);

    assertThat(runningVariants(switching.session())).containsExactly("1080p");
    assertThat(runningCopyTarget(refused)).contains(ExecutionTargetId.LOCAL);
    upload(refusedId, "segment0.m4s", new byte[] {0});
    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    deliverSwitch(switching);
  }

  @Test
  @DisplayName(
      "Should stop another stream session's left copy and start a refused copy when the player first requests the copy's initialization segment")
  void
      shouldStopAnotherStreamSessionsLeftCopyAndStartARefusedCopyWhenThePlayerFirstRequestsTheCopysInitializationSegment()
          throws Exception {
    transcodeExecutor.limitCopies(ExecutionTargetId.LOCAL, 2);
    var switching = switchingTo1080p(startedCopyLadderSession());
    var refused = startedRefusedCopy(ExecutionTargetId.LOCAL);
    var refusedId = refused.getSessionId();

    var delivery = deliverAsync(refusedId, "init.mp4");
    transcodeExecutor.awaitStartedTarget(ExecutionTargetId.LOCAL);

    assertThat(runningVariants(switching.session())).containsExactly("1080p");
    upload(refusedId, "init.mp4", new byte[] {0x66});
    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    deliverSwitch(switching);
  }

  @Test
  @DisplayName(
      "Should stop another stream session's left variant and start an encode that the worker refused at its maximum when the player first requests the encode's initialization segment")
  void
      shouldStopAnotherStreamSessionsLeftVariantAndStartARefusedEncodeWhenThePlayerFirstRequestsTheEncodesInitializationSegment()
          throws Exception {
    transcodeExecutor.limitEncodes(ExecutionTargetId.LOCAL, 2);
    var switching = switchingLadderSession();
    var refused = startedLadderSession();
    var refusedId = refused.getSessionId();
    assertThat(runningVariants(refused)).isEmpty();

    var delivery = deliverAsync(refusedId, "480p", "480p/init.mp4");
    transcodeExecutor.awaitStartedTarget(ExecutionTargetId.LOCAL);

    assertThat(runningVariants(switching.session())).containsExactly("1080p");
    assertThat(runningVariants(refused)).containsExactly("480p");
    upload(refusedId, "480p/init.mp4", new byte[] {0x66});
    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    deliverSwitch(switching);
  }

  // TARGET_A ran the first-listed variant and left. TARGET_B runs another stream session's
  // requested and left variants in its two job slots, so the server refuses the start locally.
  @Test
  @DisplayName(
      "Should keep another stream session's left variant when no worker refused the encode at its maximum and the player first requests the encode's initialization segment")
  void
      shouldKeepAnotherStreamSessionsLeftVariantWhenNoWorkerRefusedTheEncodeAtItsMaximumAndThePlayerFirstRequestsTheEncodesInitializationSegment()
          throws Exception {
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A));
    var recoveringId = startedLadderSession().getSessionId();
    transcodeExecutor.setExecutionTargets(List.of(TARGET_B));
    transcodeExecutor.limitJobSlots(TARGET_B, 2);
    var switching = switchingLadderSession();
    transcodeExecutor.markDead(recoveringId, "480p");

    var delivery = deliverAsync(recoveringId, "480p", "480p/init.mp4");

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(runningVariants(switching.session())).containsExactlyInAnyOrder("480p", "1080p");
    deliverSwitch(switching);
  }

  @Test
  @DisplayName(
      "Should stop another stream session's left copy and start a refused copy on the worker that refused it when recovery has already tried that worker")
  void
      shouldStopAnotherStreamSessionsLeftCopyAndStartARefusedCopyOnTheWorkerThatRefusedItWhenRecoveryHasAlreadyTriedThatWorker()
          throws Exception {
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B));
    transcodeExecutor.limitCopies(TARGET_A, 2);
    var switching = switchingTo1080p(startedCopyLadderSession());
    // The refused copy starts on TARGET_B, which runs no left copy, so recovery tries TARGET_B and
    // then TARGET_A, whose refusal finds the left copy.
    transcodeExecutor.setExecutionTargets(List.of(TARGET_B, TARGET_A));
    transcodeExecutor.limitCopies(TARGET_B, 1);
    startedSession();
    var refused = startedRefusedCopy(TARGET_B);
    var refusedId = refused.getSessionId();

    var delivery = deliverAsync(refusedId, "segment0.m4s");
    transcodeExecutor.awaitStartedTarget(TARGET_A);

    assertThat(runningVariants(switching.session())).containsExactly("1080p");
    assertThat(runningCopyTarget(refused)).contains(TARGET_A);
    upload(refusedId, "segment0.m4s", new byte[] {0});
    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    deliverSwitch(switching);
  }

  @Test
  @DisplayName(
      "Should keep the other stream sessions' copies and fail the request when the worker that refused a copy runs no left copy")
  void
      shouldKeepTheOtherStreamSessionsCopiesAndFailTheRequestWhenTheWorkerThatRefusedACopyRunsNoLeftCopy()
          throws Exception {
    transcodeExecutor.limitCopies(ExecutionTargetId.LOCAL, 1);
    var running = startedSession();
    var refused = startedRefusedCopy(ExecutionTargetId.LOCAL);

    var delivery = deliverAsync(refused.getSessionId(), "segment0.m4s");

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(runningCopyTarget(running)).contains(ExecutionTargetId.LOCAL);
    assertThat(runningCopyTarget(refused)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep another stream session's left encode when the worker that runs it refuses a copy")
  void shouldKeepAnotherStreamSessionsLeftEncodeWhenTheWorkerThatRunsItRefusesACopy()
      throws Exception {
    transcodeExecutor.limitCopies(ExecutionTargetId.LOCAL, 1);
    var switching = switchingLadderSession();
    startedSession();
    var refused = startedRefusedCopy(ExecutionTargetId.LOCAL);

    var delivery = deliverAsync(refused.getSessionId(), "segment0.m4s");

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(runningVariants(switching.session())).containsExactlyInAnyOrder("480p", "1080p");
    deliverSwitch(switching);
  }

  @Test
  @DisplayName(
      "Should keep another stream session's left copy on another worker and start a refused copy there when the worker that refused it runs no left copy")
  void
      shouldKeepAnotherStreamSessionsLeftCopyOnAnotherWorkerAndStartARefusedCopyThereWhenTheWorkerThatRefusedItRunsNoLeftCopy()
          throws Exception {
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B));
    var switching = switchingTo1080p(startedCopyLadderSession());
    assertThat(transcodeExecutor.runningExecutionTarget(switching.sessionId(), "480p"))
        .contains(TARGET_A);
    transcodeExecutor.setExecutionTargets(List.of(TARGET_B, TARGET_A));
    transcodeExecutor.limitCopies(TARGET_B, 1);
    startedSession();
    var refused = startedRefusedCopy(TARGET_B);
    var refusedId = refused.getSessionId();

    var delivery = deliverAsync(refusedId, "segment0.m4s");
    transcodeExecutor.awaitStartedTarget(TARGET_A);

    assertThat(runningVariants(switching.session())).containsExactlyInAnyOrder("480p", "1080p");
    assertThat(runningCopyTarget(refused)).contains(TARGET_A);
    upload(refusedId, "segment0.m4s", new byte[] {0});
    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    deliverSwitch(switching);
  }

  @Test
  @DisplayName(
      "Should fail a refused copy's request without waiting when the only other stream session that keeps a left copy is busy")
  void
      shouldFailARefusedCopysRequestWithoutWaitingWhenTheOnlyOtherStreamSessionThatKeepsALeftCopyIsBusy()
          throws Exception {
    transcodeExecutor.limitCopies(ExecutionTargetId.LOCAL, 2);
    var busy = switchingTo1080p(startedCopyLadderSession());
    var refused = startedRefusedCopy(ExecutionTargetId.LOCAL);
    var busyMutex = sessionMutex.getMutex(busy.sessionId());

    busyMutex.lock();
    try {
      var delivery = deliverAsync(refused.getSessionId(), "segment0.m4s");

      assertThat(delivery.get(2, TimeUnit.SECONDS))
          .isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(runningVariants(busy.session())).containsExactlyInAnyOrder("480p", "1080p");
    } finally {
      busyMutex.unlock();
    }

    deliverSwitch(busy);
  }

  @Test
  @DisplayName(
      "Should stop the left copy of a stream session that is not busy when another stream session that keeps a left copy is busy")
  void
      shouldStopTheLeftCopyOfAStreamSessionThatIsNotBusyWhenAnotherStreamSessionThatKeepsALeftCopyIsBusy()
          throws Exception {
    transcodeExecutor.limitCopies(ExecutionTargetId.LOCAL, 4);
    var busy = switchingTo1080p(startedCopyLadderSession());
    var idle = switchingTo1080p(startedCopyLadderSession());
    var refused = startedRefusedCopy(ExecutionTargetId.LOCAL);
    var refusedId = refused.getSessionId();
    var busyMutex = sessionMutex.getMutex(busy.sessionId());

    busyMutex.lock();
    try {
      var delivery = deliverAsync(refusedId, "segment0.m4s");
      transcodeExecutor.awaitStartedTarget(ExecutionTargetId.LOCAL);

      assertThat(runningVariants(busy.session())).containsExactlyInAnyOrder("480p", "1080p");
      assertThat(runningVariants(idle.session())).containsExactly("1080p");
      upload(refusedId, "segment0.m4s", new byte[] {0});
      assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    } finally {
      busyMutex.unlock();
    }

    deliverSwitch(busy);
    deliverSwitch(idle);
  }

  @Test
  @DisplayName(
      "Should keep another stream session's left copy when a variant finds no free worker job slot")
  void shouldKeepAnotherStreamSessionsLeftCopyWhenAVariantFindsNoFreeWorkerJobSlot()
      throws Exception {
    rebuildRig(10, new MutexFactory<>());
    var requesting = suspendedLadderSession();
    var switching = switchingTo1080p(startedCopyLadderSession());
    startedLadderSession();
    transcodeExecutor.limitJobSlots(1);
    assertThat(transcodeExecutor.availableSlots()).isZero();

    var delivery = deliverAsync(requesting.getSessionId(), "1080p", "1080p/segment0.m4s");

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(runningVariants(switching.session())).containsExactlyInAnyOrder("480p", "1080p");
    deliverSwitch(switching);
  }

  @Test
  @DisplayName(
      "Should start a refused copy once one request has stopped a left copy for it when another request of the copy arrives during that stop")
  void
      shouldStartARefusedCopyOnceOneRequestHasStoppedALeftCopyForItWhenAnotherRequestOfTheCopyArrivesDuringThatStop()
          throws Exception {
    var holding = new StopHoldingExecutor();
    transcodeExecutor = holding;
    var rig = rigWith(holding);
    lifecycle = rig.lifecycle();
    publications = rig.mediaSegmentPublications();
    coordinator = rig.coordinator();
    holding.limitCopies(ExecutionTargetId.LOCAL, 2);
    var switching = switchingTo1080p(startedCopyLadderSession());
    var refused = startedRefusedCopy(ExecutionTargetId.LOCAL);
    var refusedId = refused.getSessionId();
    var copy = StreamSession.defaultVariant();
    holding.holdStopOf(switching.sessionId());

    try (var reclaiming =
        BoundedTask.start(() -> coordinator.deliver(refusedId, copy, "segment0.m4s"))) {
      holding.awaitHeldStop();
      try (var arriving =
          BoundedTask.start(() -> coordinator.deliver(refusedId, copy, "init.mp4"))) {
        await()
            .pollInterval(Duration.ofMillis(1))
            .atMost(Duration.ofSeconds(5))
            .until(arriving::isAwaitingALatchWithDeadline);
        holding.releaseHeldStop();
        holding.awaitStartedTarget(ExecutionTargetId.LOCAL);

        upload(refusedId, "init.mp4", new byte[] {0x66});
        upload(refusedId, "segment0.m4s", new byte[] {0});
        assertThat(arriving.await(Duration.ofSeconds(2))).isInstanceOf(SegmentDelivery.Ready.class);
        assertThat(reclaiming.await(Duration.ofSeconds(2)))
            .isInstanceOf(SegmentDelivery.Ready.class);
      }
    }

    assertThat(runningVariants(switching.session())).containsExactly("1080p");
    deliverSwitch(switching);
  }

  @Test
  @DisplayName(
      "Should hold a request of a failed copy until a stall deadline when a newly connected worker reopens recovery and another request reclaims a copy place for it")
  void shouldHoldARequestOfAFailedCopyUntilAStallDeadlineWhenAnotherRequestReclaimsACopyPlace()
      throws Exception {
    var holding = new StopHoldingExecutor();
    transcodeExecutor = holding;
    var rig = rigWith(holding);
    lifecycle = rig.lifecycle();
    publications = rig.mediaSegmentPublications();
    coordinator = rig.coordinator();
    holding.setExecutionTargets(List.of(TARGET_A));
    holding.limitCopies(TARGET_A, 1);
    var donor = startedCopyLadderSession();
    var failedId = startedRefusedCopy(TARGET_A).getSessionId();
    var copy = StreamSession.defaultVariant();
    assertThat(coordinator.deliver(failedId, copy, "segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    // The failed copy's last job attempt ended long before a worker connects.
    clock.advance(Duration.ofHours(1));
    holding.limitCopies(TARGET_A, 2);
    var switching = switchingTo1080p(donor);
    holding.setExecutionTargets(List.of(TARGET_A, TARGET_B));
    var startedTargetsBefore = holding.getStartedTargets().size();
    holding.holdStopOf(switching.sessionId());

    try (var reclaiming =
        BoundedTask.start(() -> coordinator.deliver(failedId, copy, "segment0.m4s"))) {
      holding.awaitHeldStop();
      try (var waiting = BoundedTask.start(() -> coordinator.deliver(failedId, copy, "init.mp4"))) {
        await()
            .pollInterval(Duration.ofMillis(1))
            .atMost(Duration.ofSeconds(5))
            .until(waiting::isAwaitingALatchWithDeadline);
        assertThat(lifecycle.timeUntilStall(failedId, copy)).isPositive();
        holding.releaseHeldStop();
        holding.awaitStartedTargetCount(startedTargetsBefore + 1);

        upload(failedId, "init.mp4", new byte[] {0x66});
        upload(failedId, "segment0.m4s", new byte[] {0});
        assertThat(waiting.await(Duration.ofSeconds(2))).isInstanceOf(SegmentDelivery.Ready.class);
        assertThat(reclaiming.await(Duration.ofSeconds(2)))
            .isInstanceOf(SegmentDelivery.Ready.class);
      }
    }

    assertThat(holding.getStartedTargets()).last().isEqualTo(TARGET_A);
    assertThat(runningVariants(switching.session())).containsExactly("1080p");
    deliverSwitch(switching);
  }

  // Each donor's left copy holds one of the worker's four copy places. The first request finds its
  // segment stored on its next pass, so the refused copy's job attempt stays for the next request.
  @Test
  @DisplayName(
      "Should start a refused copy once when one request arrives right after another request's reclaim ends and a third arrives during the second's reclaim")
  void
      shouldStartARefusedCopyOnceWhenOneRequestArrivesRightAfterAReclaimEndsAndAnotherDuringTheNext()
          throws Exception {
    var holding = new StopHoldingExecutor();
    transcodeExecutor = holding;
    var refusedId = UUID.randomUUID();
    var gate = new UnlockGate(refusedId);
    rebuildRig(10, gate.mutexFactory());
    holding.limitCopies(ExecutionTargetId.LOCAL, 4);
    var donors =
        List.of(
            switchingTo1080p(startedCopyLadderSession()),
            switchingTo1080p(startedCopyLadderSession()));
    startedRefusedCopy(ExecutionTargetId.LOCAL, refusedId);
    var copy = StreamSession.defaultVariant();
    var startedBefore = holding.getStartedRequests().size();
    donors.forEach(donor -> holding.holdStopOf(donor.sessionId()));

    try (var reclaiming =
        BoundedTask.start(() -> coordinator.deliver(refusedId, copy, "segment0.m4s"))) {
      holding.awaitHeldStop();
      segmentStore.addSegment(refusedId, "segment0.m4s", new byte[] {0});
      gate.parkAfterNextUnlock();
      holding.releaseHeldStop();
      gate.awaitParked();
      try (var next =
          BoundedTask.start(() -> coordinator.deliver(refusedId, copy, "segment1.m4s"))) {
        try {
          holding.awaitHeldStop();
        } finally {
          gate.release();
        }

        assertThat(reclaiming.await(Duration.ofSeconds(2)))
            .isInstanceOf(SegmentDelivery.Ready.class);
        try (var during =
            BoundedTask.start(() -> coordinator.deliver(refusedId, copy, "segment2.m4s"))) {
          awaitEndOrWaitWithDeadline(during);
          assertThat(startedSince(startedBefore))
              .as("no competing copy while donor 2 is stopping")
              .isEmpty();
          holding.releaseHeldStop();
          holding.awaitStartedRequestCount(startedBefore + 1);
          upload(refusedId, "segment1.m4s", new byte[] {1});
          upload(refusedId, "segment2.m4s", new byte[] {2});

          assertThat(next.await(Duration.ofSeconds(2))).isInstanceOf(SegmentDelivery.Ready.class);
          assertThat(during.await(Duration.ofSeconds(2))).isInstanceOf(SegmentDelivery.Ready.class);
        }
      }
    }

    assertThat(startedSince(startedBefore)).hasSize(1);
    for (var donor : donors) {
      assertThat(runningVariants(donor.session())).containsExactly("1080p");
      deliverSwitch(donor);
    }
  }

  private static void awaitEndOrWaitWithDeadline(BoundedTask<SegmentDelivery> delivery) {
    await()
        .pollInterval(Duration.ofMillis(1))
        .atMost(Duration.ofSeconds(5))
        .until(() -> delivery.isDone() || delivery.isAwaitingALatchWithDeadline());
  }

  @Test
  @DisplayName(
      "Should start a refused copy for a later request when an earlier request's donor stop failed unexpectedly")
  void shouldStartARefusedCopyForALaterRequestWhenAnEarlierRequestsDonorStopFailedUnexpectedly()
      throws Exception {
    var failing = new UnexpectedStopFailureExecutor();
    transcodeExecutor = failing;
    rebuildRig(10, sessionMutex);
    failing.limitCopies(ExecutionTargetId.LOCAL, 2);
    var donor = switchingTo1080p(startedCopyLadderSession());
    var refusedId = startedRefusedCopy(ExecutionTargetId.LOCAL).getSessionId();
    var copy = StreamSession.defaultVariant();
    var startedBefore = failing.getStartedRequests().size();
    failing.failStopsOf(donor.sessionId());

    try (var failed =
        BoundedTask.start(() -> coordinator.deliver(refusedId, copy, "segment0.m4s"))) {
      assertThatThrownBy(() -> failed.await(Duration.ofSeconds(2)))
          .isInstanceOf(UncheckedIOException.class);
    }

    failing.endStopFailures();
    try (var next = BoundedTask.start(() -> coordinator.deliver(refusedId, copy, "segment0.m4s"))) {
      failing.awaitStartedRequestCount(startedBefore + 1);
      upload(refusedId, "segment0.m4s", new byte[] {0});
      assertThat(next.await(Duration.ofSeconds(2))).isInstanceOf(SegmentDelivery.Ready.class);
    }

    assertThat(runningVariants(donor.session())).containsExactly("1080p");
    deliverSwitch(donor);
  }

  @Test
  @DisplayName("Should not restart a refused copy when destruction overtakes a donor stop")
  void shouldNotRestartARefusedCopyWhenDestructionOvertakesADonorStop() throws Exception {
    var holding = new StopHoldingExecutor();
    transcodeExecutor = holding;
    var rig = rigWith(holding);
    lifecycle = rig.lifecycle();
    publications = rig.mediaSegmentPublications();
    coordinator = rig.coordinator();
    holding.limitCopies(ExecutionTargetId.LOCAL, 2);
    var donor = switchingTo1080p(startedCopyLadderSession());
    var id = startedRefusedCopy(ExecutionTargetId.LOCAL).getSessionId();
    var request = lifecycle.prepareRequestedVariant(id, StreamSession.defaultVariant(), "init.mp4");
    holding.holdStopOf(donor.sessionId());

    try (var recovery = BoundedTask.start(() -> lifecycle.recoverResolved(request).result())) {
      holding.awaitHeldStop();
      try (var removal = BoundedTask.start(() -> lifecycle.removeSession(id))) {
        assertThat(removal.await(Duration.ofSeconds(2))).isTrue();
        lifecycle.stopForDestroy(id);
        coordinator.forgetSession(id);
      } finally {
        holding.releaseHeldStop();
      }

      assertThat(recovery.await(Duration.ofSeconds(2))).isEqualTo(RecoveryResult.SESSION_GONE);
    }

    assertThat(runtimeRegistry.findById(id)).isEmpty();
    assertThat(holding.getStartedTargets()).isEmpty();
    deliverSwitch(donor);
  }

  // A stream session whose every variant copies the video, so the variant that its player leaves
  // is a copy.
  private StreamSession startedCopyLadderSession() {
    return started(defaultLadderSessionBuilder().transcodeDecision(remuxDecision()).build());
  }

  // A stream session that copies the video, whose first job attempt the target refused.
  private StreamSession startedRefusedCopy(ExecutionTargetId target) {
    return startedRefusedCopy(target, UUID.randomUUID());
  }

  private StreamSession startedRefusedCopy(ExecutionTargetId target, UUID sessionId) {
    var session = started(defaultSessionBuilder().sessionId(sessionId).build());
    assertThat(transcodeExecutor.refusedCopyStart(session.getHandle().orElseThrow().attemptId()))
        .contains(target);
    return session;
  }

  private Optional<ExecutionTargetId> runningCopyTarget(StreamSession copy) {
    return transcodeExecutor.runningExecutionTarget(
        copy.getSessionId(), StreamSession.defaultVariant());
  }

  private record SwitchingSession(
      StreamSession session, CompletableFuture<SegmentDelivery> switched) {

    private UUID sessionId() {
      return session.getSessionId();
    }
  }

  // Plays the first-listed variant, then holds a request for 1080p, so the stream session keeps
  // 480p as its left variant beside the running switched variant.
  private SwitchingSession switchingLadderSession() {
    return switchingTo1080p(startedLadderSession());
  }

  private SwitchingSession switchingTo1080p(StreamSession started) {
    var session = playingFirstListedVariant(started, 3);
    var switched = heldDelivery(session.getSessionId(), "1080p", "1080p/segment3.m4s");
    return new SwitchingSession(session, switched);
  }

  private void deliverSwitch(SwitchingSession switching) throws Exception {
    upload(switching.sessionId(), "1080p/segment3.m4s", new byte[] {3});
    assertThat(switching.switched().get(2, TimeUnit.SECONDS))
        .isInstanceOf(SegmentDelivery.Ready.class);
  }

  private StreamSession suspendedLadderSession() {
    return suspended(defaultLadderSessionBuilder().build());
  }

  private StreamSession suspended(StreamSession session) {
    runtimeRegistry.save(session);
    lifecycle.startFirstListedVariant(session);
    lifecycle.suspend(session.getSessionId());
    return session;
  }

  private void rebuildRig(int maxConcurrentTranscodes, MutexFactory<UUID> sessionMutex) {
    this.sessionMutex = sessionMutex;
    properties =
        StreamingProperties.builder()
            .maxConcurrentTranscodes(maxConcurrentTranscodes)
            .targetSegmentDuration(Duration.ofSeconds(6))
            .sessionTimeout(Duration.ofSeconds(60))
            .producerStallThreshold(STALL_THRESHOLD)
            .build();
    var rig = rigBuilder(transcodeExecutor, segmentStore).build();
    lifecycle = rig.lifecycle();
    publications = rig.mediaSegmentPublications();
    coordinator = rig.coordinator();
  }

  @Test
  @DisplayName(
      "Should keep another stream session's left variant when the variant that its player switched to does not run")
  void shouldKeepAnotherStreamSessionsLeftVariantWhenTheVariantThatItsPlayerSwitchedToDoesNotRun()
      throws Exception {
    var requesting = suspendedLadderSession();
    var switching = switchingLadderSession();
    transcodeExecutor.refuseTarget(ExecutionTargetId.LOCAL);
    transcodeExecutor.markDead(switching.sessionId(), "1080p");
    assertThat(switching.switched().get(2, TimeUnit.SECONDS))
        .isInstanceOf(SegmentDelivery.Unrecoverable.class);
    startedLadderSession();
    startedLadderSession();
    assertThat(lifecycle.freeConfiguredTranscodeSlots()).isZero();

    var delivery = deliverAsync(requesting.getSessionId(), "1080p", "1080p/segment0.m4s");

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(runningVariants(switching.session())).containsExactly("480p");
  }

  @Test
  @DisplayName(
      "Should keep another stream session's left variant when its job attempt runs on a worker that cannot run the start")
  void
      shouldKeepAnotherStreamSessionsLeftVariantWhenItsJobAttemptRunsOnAWorkerThatCannotRunTheStart()
          throws Exception {
    rebuildRig(10, new MutexFactory<>());
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B));
    transcodeExecutor.setTargetEncodableVideoCodecFamilies(TARGET_A, Set.of("h264"));
    transcodeExecutor.setTargetEncodableVideoCodecFamilies(TARGET_B, Set.of("hevc"));
    var requesting =
        suspended(
            defaultLadderSessionBuilder().transcodeDecision(fullTranscodeDecision("hevc")).build());
    var switching = switchingLadderSession();
    transcodeExecutor.limitJobSlots(2);
    assertThat(transcodeExecutor.availableSlots()).isZero();

    var delivery = deliverAsync(requesting.getSessionId(), "1080p", "1080p/segment0.m4s");

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(runningVariants(switching.session())).containsExactlyInAnyOrder("480p", "1080p");
    deliverSwitch(switching);
  }

  @Test
  @DisplayName(
      "Should keep the variant that the player leaves when it runs on a worker that cannot run the switched variant's pinned encoder")
  void
      shouldKeepTheVariantThatThePlayerLeavesWhenItRunsOnAWorkerThatCannotRunTheSwitchedVariantsPinnedEncoder()
          throws Exception {
    var session = sessionPlaying1080pOnTargetBWith480pPinnedToTargetA(1);
    var other = startedLadderSession();
    assertThat(transcodeExecutor.runningExecutionTarget(other.getSessionId(), "480p"))
        .contains(TARGET_A);

    var switched = deliverAsync(session.getSessionId(), "480p", "480p/segment5.m4s");

    assertThat(switched.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(runningVariants(session)).containsExactly("1080p");
    assertThat(runningVariants(other)).containsExactly("480p");
  }

  @Test
  @DisplayName(
      "Should stop another stream session's left variant on the worker that runs the pinned encoder when only a worker that cannot run it has a free slot")
  void
      shouldStopAnotherStreamSessionsLeftVariantOnTheWorkerThatRunsThePinnedEncoderWhenOnlyAWorkerThatCannotRunItHasAFreeSlot()
          throws Exception {
    var session = sessionPlaying1080pOnTargetBWith480pPinnedToTargetA(3);
    var switching = switchingLadderSession();
    assertThat(transcodeExecutor.runningExecutionTarget(switching.sessionId(), "480p"))
        .contains(TARGET_A);
    assertThat(
            transcodeExecutor.availableSlots(
                VariantRequirements.initial(session.getTranscodeDecision())))
        .isOne();
    var startedBefore = transcodeExecutor.getStartedRequests().size();

    var switched = deliverAsync(session.getSessionId(), "480p", "480p/segment5.m4s");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);

    assertThat(runningVariants(switching.session())).containsExactly("1080p");
    assertThat(transcodeExecutor.runningExecutionTarget(session.getSessionId(), "480p"))
        .contains(TARGET_A);
    upload(session.getSessionId(), "480p/segment5.m4s", new byte[] {5});
    assertThat(switched.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    deliverSwitch(switching);
  }

  @Test
  @DisplayName(
      "Should keep the variant that the player leaves when it runs on a worker that cannot run the replacement of the switched variant's dead job attempt")
  void
      shouldKeepTheVariantThatThePlayerLeavesWhenItRunsOnAWorkerThatCannotRunTheReplacementOfTheSwitchedVariantsDeadJobAttempt()
          throws Exception {
    var session = sessionPlaying1080pOnTargetBWith480pPinnedToTargetA(1);
    var sessionId = session.getSessionId();
    var switched = heldDelivery(sessionId, "480p", "480p/segment5.m4s");
    assertThat(runningVariants(session)).containsExactlyInAnyOrder("480p", "1080p");
    var mutex = sessionMutex.getMutex(sessionId);

    StreamSession other;
    mutex.lock();
    try {
      transcodeExecutor.markDead(sessionId, "480p");
      other = startedLadderSession();
    } finally {
      mutex.unlock();
    }

    assertThat(switched.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(runningVariants(session)).containsExactly("1080p");
    assertThat(transcodeExecutor.runningExecutionTarget(other.getSessionId(), "480p"))
        .contains(TARGET_A);
  }

  // TARGET_A runs only libx264 with one job slot, and TARGET_B only h264_nvenc with the given job
  // slots. The stream session chose libx264 for 480p and h264_nvenc for 1080p. It plays 480p on
  // TARGET_A, then switches to 1080p on TARGET_B. Once 1080p delivers, 480p stops.
  private StreamSession sessionPlaying1080pOnTargetBWith480pPinnedToTargetA(int targetBJobSlots)
      throws Exception {
    rebuildRig(10, new MutexFactory<>());
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B));
    transcodeExecutor.setTargetEncoders(TARGET_A, List.of(libx264()));
    transcodeExecutor.setTargetEncoders(TARGET_B, List.of(h264Nvenc()));
    transcodeExecutor.limitJobSlots(TARGET_A, 1);
    transcodeExecutor.limitJobSlots(TARGET_B, targetBJobSlots);
    var chosen =
        Map.of(
            "480p",
            new VariantEncoder(libx264(), EncoderPreset.FASTER),
            "1080p",
            new VariantEncoder(h264Nvenc(), EncoderPreset.FASTER));
    var session =
        playingFirstListedVariant(
            started(defaultLadderSessionBuilder().variantEncoders(chosen).build()), 3);
    var sessionId = session.getSessionId();
    var startedBefore = transcodeExecutor.getStartedRequests().size();
    var switched = deliverAsync(sessionId, "1080p", "1080p/segment3.m4s");
    transcodeExecutor.awaitStartedRequestCount(startedBefore + 1);
    upload(sessionId, "1080p/segment3.m4s", new byte[] {3});
    assertThat(switched.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(runningVariants(session)).containsExactly("1080p");
    assertThat(transcodeExecutor.runningExecutionTarget(sessionId, "1080p")).contains(TARGET_B);
    return session;
  }

  @Test
  @DisplayName(
      "Should keep another stream session's left variant when that left variant's job attempt no longer runs")
  void shouldKeepAnotherStreamSessionsLeftVariantWhenThatLeftVariantsJobAttemptNoLongerRuns()
      throws Exception {
    var requesting = suspendedLadderSession();
    var switching = switchingLadderSession();
    transcodeExecutor.markDead(switching.sessionId(), "480p");
    startedLadderSession();
    assertThat(lifecycle.freeConfiguredTranscodeSlots()).isZero();

    var delivery = deliverAsync(requesting.getSessionId(), "1080p", "1080p/segment0.m4s");

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(switching.session().getVariantHandles()).containsOnlyKeys("480p", "1080p");
    deliverSwitch(switching);
  }

  @Test
  @DisplayName(
      "Should answer a request without waiting when the only other stream session that keeps a left variant is busy")
  void shouldAnswerARequestWithoutWaitingWhenTheOnlyOtherStreamSessionThatKeepsALeftVariantIsBusy()
      throws Exception {
    rebuildRig(3, new MutexFactory<>());
    var requesting = suspendedLadderSession();
    var busy = switchingLadderSession();
    startedLadderSession();
    var busyMutex = sessionMutex.getMutex(busy.sessionId());

    busyMutex.lock();
    try {
      var delivery = deliverAsync(requesting.getSessionId(), "1080p", "1080p/segment0.m4s");

      assertThat(delivery.get(2, TimeUnit.SECONDS))
          .isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(runningVariants(busy.session())).containsExactlyInAnyOrder("480p", "1080p");
    } finally {
      busyMutex.unlock();
    }

    deliverSwitch(busy);
  }

  @Test
  @DisplayName(
      "Should stop the left variant of a stream session that is not busy when another stream session that keeps a left variant is busy")
  void
      shouldStopTheLeftVariantOfAStreamSessionThatIsNotBusyWhenAnotherStreamSessionThatKeepsALeftVariantIsBusy()
          throws Exception {
    rebuildRig(4, new MutexFactory<>());
    var requesting = suspendedLadderSession();
    var requestingId = requesting.getSessionId();
    var busy = switchingLadderSession();
    var idle = switchingLadderSession();
    assertThat(lifecycle.freeConfiguredTranscodeSlots()).isZero();
    var busyMutex = sessionMutex.getMutex(busy.sessionId());

    busyMutex.lock();
    try {
      var delivery = heldDelivery(requestingId, "1080p", "1080p/segment0.m4s");

      assertThat(runningVariants(busy.session())).containsExactlyInAnyOrder("480p", "1080p");
      assertThat(runningVariants(idle.session())).containsExactly("1080p");
      upload(requestingId, "1080p/segment0.m4s", new byte[] {0});
      assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    } finally {
      busyMutex.unlock();
    }

    deliverSwitch(busy);
    deliverSwitch(idle);
  }

  @Test
  @DisplayName(
      "Should answer a request and keep another stream session's left variant when that left variant cannot be stopped")
  void
      shouldAnswerARequestAndKeepAnotherStreamSessionsLeftVariantWhenThatLeftVariantCannotBeStopped()
          throws Exception {
    var requesting = suspendedLadderSession();
    var switching = switchingLadderSession();
    startedLadderSession();
    transcodeExecutor.failOnStopVariant(switching.sessionId());

    var delivery = deliverAsync(requesting.getSessionId(), "1080p", "1080p/segment0.m4s");

    assertThat(delivery.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(switching.session().getVariantHandles()).containsOnlyKeys("480p", "1080p");
    deliverSwitch(switching);
  }

  @Test
  @DisplayName(
      "Should keep a variant that an initialization request started running when a held media segment of the played variant is delivered")
  void
      shouldKeepAVariantThatAnInitializationRequestStartedRunningWhenAHeldMediaSegmentOfThePlayedVariantIsDelivered()
          throws Exception {
    var session = ladderSessionPlayingFirstListedVariant(3);
    var sessionId = session.getSessionId();
    var playing = heldDelivery(sessionId, "480p", "480p/segment3.m4s");
    var initialization = heldDelivery(sessionId, "1080p", "1080p/init.mp4");
    upload(sessionId, "1080p/init.mp4", new byte[] {0x66});
    assertThat(initialization.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);

    upload(sessionId, "480p/segment3.m4s", new byte[] {3});

    assertThat(playing.get(2, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(runningVariants(session)).containsExactlyInAnyOrder("480p", "1080p");
  }

  @Test
  @DisplayName(
      "Should deliver the switched variant's first media segment when the variant that the player left cannot be stopped")
  void
      shouldDeliverTheSwitchedVariantsFirstMediaSegmentWhenTheVariantThatThePlayerLeftCannotBeStopped()
          throws Exception {
    var session = ladderSessionPlayingFirstListedVariant(3);
    var sessionId = session.getSessionId();
    var switched = heldDelivery(sessionId, "1080p", "1080p/segment3.m4s");
    transcodeExecutor.failOnStopVariant(sessionId);

    upload(sessionId, "1080p/segment3.m4s", new byte[] {3});

    assertThat(StoredSegments.bytes(switched.get(2, TimeUnit.SECONDS))).containsExactly(3);
  }

  @Test
  @DisplayName(
      "Should close the switched variant's first media segment when stopping the variant that the player left fails unexpectedly")
  void
      shouldCloseTheSwitchedVariantsFirstMediaSegmentWhenStoppingTheVariantThatThePlayerLeftFailsUnexpectedly() {
    var failing = new UnexpectedStopFailureExecutor();
    transcodeExecutor = failing;
    var rig = rigWith(failing);
    lifecycle = rig.lifecycle();
    publications = rig.mediaSegmentPublications();
    coordinator = rig.coordinator();
    var sessionId = ladderSessionPlayingFirstListedVariant(3).getSessionId();
    var switched = heldDelivery(sessionId, "1080p", "1080p/segment3.m4s");
    failing.failStopsOf(sessionId);

    upload(sessionId, "1080p/segment3.m4s", new byte[] {3});

    assertThatThrownBy(() -> switched.get(2, TimeUnit.SECONDS))
        .hasCauseInstanceOf(UncheckedIOException.class);
    assertThat(segmentStore.openSegmentCount()).isZero();
  }

  /**
   * Holds one request's thread at the session mutex once the given condition holds, so a second
   * request can run between the first request's steps.
   */
  private static final class SwitchGate {

    private final BooleanSupplier holdWhen;
    private final CountDownLatch gated = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private final CountDownLatch heldStepDone = new CountDownLatch(1);
    private final ReentrantLock lock = new GateLock();
    private volatile Thread gatedThread;

    private SwitchGate(BooleanSupplier holdWhen) {
      this.holdWhen = holdWhen;
    }

    private MutexFactory<UUID> mutexFactory() {
      return new MutexFactory<>() {
        @Override
        public ReentrantLock getMutex(UUID sessionId) {
          return lock;
        }
      };
    }

    private SegmentDelivery gateCurrentThread(Supplier<SegmentDelivery> request) {
      gatedThread = Thread.currentThread();
      return request.get();
    }

    // Waits on the gate's latch in bounded steps, so no thread stays parked when the request never
    // reaches the gate.
    private void awaitGatedOrStarted(FakeTranscodeExecutor executor, int startedRequestCount)
        throws InterruptedException {
      var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (!gated.await(10, TimeUnit.MILLISECONDS)) {
        if (executor.getStartedRequests().size() >= startedRequestCount) {
          return;
        }

        assertThat(System.nanoTime())
            .as("the request must reach the switch gate or start its variant")
            .isLessThan(deadline);
      }
    }

    // Returns after the held step has run, so the test changes nothing during that step.
    private void releaseAndAwaitHeldStep() throws InterruptedException {
      var held = gated.getCount() == 0;
      released.countDown();
      if (held) {
        assertThat(heldStepDone.await(5, TimeUnit.SECONDS))
            .as("the held step must finish")
            .isTrue();
      }
    }

    private final class GateLock extends ReentrantLock {

      private volatile boolean holdingHeldStep;

      @Override
      public void unlock() {
        super.unlock();
        if (Thread.currentThread() == gatedThread && holdingHeldStep) {
          holdingHeldStep = false;
          heldStepDone.countDown();
        }
      }

      @Override
      public void lock() {
        if (Thread.currentThread() == gatedThread
            && gated.getCount() > 0
            && holdWhen.getAsBoolean()) {
          gated.countDown();
          try {
            assertThat(released.await(5, TimeUnit.SECONDS))
                .as("the switch gate must be released")
                .isTrue();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting at the switch gate", e);
          }

          super.lock();
          holdingHeldStep = true;
          return;
        }

        super.lock();
      }
    }
  }

  private void exhaustRecovery(StreamSession session) {
    transcodeExecutor.setExecutionTargets(List.of(TARGET_A, TARGET_B));
    transcodeExecutor.refuseTarget(TARGET_A);
    transcodeExecutor.refuseTarget(TARGET_B);
    transcodeExecutor.markDead(session.getSessionId());
    var delivery =
        coordinator.deliver(session.getSessionId(), StreamSession.defaultVariant(), "segment0.m4s");
    assertThat(delivery).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.FAILED);
  }

  /**
   * Blocks one specific thread at a segment lookup while the armed condition holds, exactly once.
   */
  private static final class TrapSegmentStore extends FakeSegmentStore {

    private final CountDownLatch reachedTrap = new CountDownLatch(1);
    private final CountDownLatch releaseTrap = new CountDownLatch(1);
    private final AtomicBoolean tripped = new AtomicBoolean();
    private volatile Thread trappedThread;
    private volatile BooleanSupplier trapCondition;

    private void armTrap(Thread thread, BooleanSupplier condition) {
      trappedThread = thread;
      trapCondition = condition;
    }

    @Override
    public boolean segmentExists(UUID sessionId, String segmentName) {
      trapArmedThread();
      return super.segmentExists(sessionId, segmentName);
    }

    @Override
    public Optional<StoredSegment> openSegment(UUID sessionId, String segmentName) {
      trapArmedThread();
      return super.openSegment(sessionId, segmentName);
    }

    private void trapArmedThread() {
      if (Thread.currentThread() == trappedThread
          && trapCondition.getAsBoolean()
          && tripped.compareAndSet(false, true)) {
        reachedTrap.countDown();
        awaitTrapRelease();
      }
    }

    private void awaitTrapRelease() {
      try {
        if (!releaseTrap.await(5, TimeUnit.SECONDS)) {
          throw new AssertionError("Timed out waiting to release trapped segment lookup");
        }
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** Holds the first read of one segment until the test releases it. */
  private static final class ReadTrapSegmentStore extends FakeSegmentStore {

    private final String trappedSegmentName;
    private final CountDownLatch reachedTrap = new CountDownLatch(1);
    private final CountDownLatch releaseTrap = new CountDownLatch(1);
    private final AtomicBoolean tripped = new AtomicBoolean();

    private ReadTrapSegmentStore(String trappedSegmentName) {
      this.trappedSegmentName = trappedSegmentName;
    }

    private void awaitTrappedRead() throws InterruptedException {
      assertThat(reachedTrap.await(5, TimeUnit.SECONDS))
          .as("a request must read the trapped segment")
          .isTrue();
    }

    private void releaseTrappedRead() {
      releaseTrap.countDown();
    }

    @Override
    public Optional<StoredSegment> openSegment(UUID sessionId, String segmentName) {
      var opened = super.openSegment(sessionId, segmentName);
      if (opened.isPresent()
          && segmentName.equals(trappedSegmentName)
          && tripped.compareAndSet(false, true)) {
        reachedTrap.countDown();
        awaitRelease();
      }

      return opened;
    }

    private void awaitRelease() {
      try {
        if (!releaseTrap.await(5, TimeUnit.SECONDS)) {
          throw new AssertionError("Timed out waiting to release the trapped segment read");
        }
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** Holds the next stop of each held stream session's variants until the test releases it. */
  private static final class StopHoldingExecutor extends FakeTranscodeExecutor {

    private final Set<UUID> heldSessionIds = ConcurrentHashMap.newKeySet();
    private final BlockingQueue<CountDownLatch> heldStops = new LinkedBlockingQueue<>();
    // The test thread's latest held stop.
    private CountDownLatch awaitedStop;

    private void holdStopOf(UUID sessionId) {
      heldSessionIds.add(sessionId);
    }

    private void awaitHeldStop() throws InterruptedException {
      awaitedStop = heldStops.poll(5, TimeUnit.SECONDS);
      assertThat(awaitedStop).as("a request must stop a held stream session's variant").isNotNull();
    }

    private void releaseHeldStop() {
      awaitedStop.countDown();
    }

    @Override
    public void stopVariant(UUID sessionId, String variantLabel, UUID attemptId) {
      if (heldSessionIds.remove(sessionId)) {
        var release = new CountDownLatch(1);
        heldStops.add(release);
        awaitRelease(release);
      }

      super.stopVariant(sessionId, variantLabel, attemptId);
    }

    private static void awaitRelease(CountDownLatch release) {
      try {
        if (!release.await(5, TimeUnit.SECONDS)) {
          throw new AssertionError("Timed out waiting to release the held stop");
        }
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** Holds the next look for a worker's free job slots until the test releases it. */
  private static final class SlotLookupHoldingExecutor extends FakeTranscodeExecutor {

    private final AtomicBoolean holdNext = new AtomicBoolean();
    private final CountDownLatch reachedLookup = new CountDownLatch(1);
    private final CountDownLatch releaseLookup = new CountDownLatch(1);

    private void holdNextSlotLookup() {
      holdNext.set(true);
    }

    private void awaitHeldSlotLookup() throws InterruptedException {
      assertThat(reachedLookup.await(5, TimeUnit.SECONDS))
          .as("a request must look for a worker's free job slots")
          .isTrue();
    }

    private void releaseHeldSlotLookup() {
      releaseLookup.countDown();
    }

    @Override
    public int availableSlots(VariantRequirements requirements) {
      if (holdNext.compareAndSet(true, false)) {
        reachedLookup.countDown();
        awaitRelease();
      }

      return super.availableSlots(requirements);
    }

    private void awaitRelease() {
      try {
        if (!releaseLookup.await(5, TimeUnit.SECONDS)) {
          throw new AssertionError("Timed out waiting to release the held slot lookup");
        }
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** Once armed, parks the requester right after it next unlocks its stream session's mutex. */
  private static final class UnlockGate {

    private final UUID requesterId;
    private final ReentrantLock lock = new GateLock();
    private final CountDownLatch parked = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    // Armed while the requester waits in a held stop, whose release orders it before the unlock.
    private boolean armed;

    private UnlockGate(UUID requesterId) {
      this.requesterId = requesterId;
    }

    private MutexFactory<UUID> mutexFactory() {
      return new MutexFactory<>() {
        @Override
        public ReentrantLock getMutex(UUID sessionId) {
          return sessionId.equals(requesterId) ? lock : super.getMutex(sessionId);
        }

        @Override
        public boolean isAnyMutexHeldByCurrentThread() {
          return lock.isHeldByCurrentThread() || super.isAnyMutexHeldByCurrentThread();
        }
      };
    }

    private void parkAfterNextUnlock() {
      armed = true;
    }

    private void awaitParked() throws InterruptedException {
      assertThat(parked.await(5, TimeUnit.SECONDS))
          .as("the requester must unlock its stream session's mutex")
          .isTrue();
    }

    private void release() {
      released.countDown();
    }

    private final class GateLock extends ReentrantLock {

      @Override
      public void unlock() {
        super.unlock();
        if (!armed || parked.getCount() == 0) {
          return;
        }

        parked.countDown();
        try {
          assertThat(released.await(5, TimeUnit.SECONDS)).as("the gate must be released").isTrue();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new AssertionError("Interrupted while parked after an unlock", e);
        }
      }
    }
  }

  /** Fails every later stop of one stream session's variants with a failure no caller expects. */
  private static final class UnexpectedStopFailureExecutor extends FakeTranscodeExecutor {

    private volatile UUID failingSessionId;

    private void failStopsOf(UUID sessionId) {
      failingSessionId = sessionId;
    }

    private void endStopFailures() {
      failingSessionId = null;
    }

    @Override
    public void stopVariant(UUID sessionId, String variantLabel, UUID attemptId) {
      if (sessionId.equals(failingSessionId)) {
        throw new UncheckedIOException(
            new IOException("Simulated unexpected variant stop failure"));
      }

      super.stopVariant(sessionId, variantLabel, attemptId);
    }
  }

  /**
   * Removes a session immediately after returning one lookup result, reproducing a destroy race.
   */
  private static final class DestroyAfterLookupRegistry extends FakeRuntimeStreamSessionRegistry {

    private Runnable destroyAction;

    private void destroyAfterNextLookup(Runnable action) {
      destroyAction = action;
    }

    @Override
    public Optional<StreamSession> findById(UUID sessionId) {
      var result = super.findById(sessionId);
      var action = destroyAction;
      if (action != null) {
        destroyAction = null;
        action.run();
      }

      return result;
    }
  }

  /** Signals when a thread waits for the session mutex while another thread holds it. */
  private static final class ContendedSessionMutex {

    private final CountDownLatch contended = new CountDownLatch(1);
    private final ReentrantLock lock = new ContentionSignalingLock();

    private MutexFactory<UUID> mutexFactory() {
      return new MutexFactory<>() {
        @Override
        public ReentrantLock getMutex(UUID sessionId) {
          return lock;
        }
      };
    }

    private void awaitContention() throws InterruptedException {
      assertThat(contended.await(5, TimeUnit.SECONDS))
          .as("a thread must wait for the session mutex")
          .isTrue();
    }

    private final class ContentionSignalingLock extends ReentrantLock {

      @Override
      public void lock() {
        if (tryLock()) {
          return;
        }

        contended.countDown();
        super.lock();
      }
    }
  }

  /** Holds a targeted start open while session destruction races recovery. */
  private static final class EvidenceGatingExecutor extends FakeTranscodeExecutor {

    private volatile CountDownLatch targetedStartEntered;
    private volatile CountDownLatch targetedStartGate;

    private void holdTargetedStarts() {
      targetedStartEntered = new CountDownLatch(1);
      targetedStartGate = new CountDownLatch(1);
    }

    private void awaitTargetedStartEntered() throws InterruptedException {
      assertThat(targetedStartEntered.await(5, TimeUnit.SECONDS)).isTrue();
    }

    private void releaseTargetedStarts() {
      targetedStartGate.countDown();
    }

    @Override
    public TargetedStart start(TranscodeRequest request, ExecutionTargetId target) {
      var entered = targetedStartEntered;
      if (entered != null) {
        entered.countDown();
        awaitQuietly(targetedStartGate);
      }

      return super.start(request, target);
    }

    private static void awaitQuietly(CountDownLatch latch) {
      try {
        latch.await(5, TimeUnit.SECONDS);
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
