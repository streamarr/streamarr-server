package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.ProbeFixture.keyframesEvery;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.awaitExposedWorker;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.plaintextChannelBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.serverConfigurationBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.v1.TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE;
import static com.streamarr.transcode.v1.TranscodeMode.TRANSCODE_MODE_REMUX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.ExactSegmentStarts;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.StartRefusal;
import com.streamarr.server.services.streaming.TargetedStart;
import com.streamarr.server.services.streaming.VariantRequirements;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.events.DolbyVisionConversionFailedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.ProbeCapacityChanged;
import com.streamarr.transcode.v1.TranscodeWorkerServiceGrpc;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VideoCodecFamily;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import com.streamarr.transcode.v1.WorkerSessionAccepted;
import io.grpc.ManagedChannel;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.context.ApplicationEventPublisher;

@Tag("IntegrationTest")
@DisplayName("Remote Format Failure Integration Tests")
@Timeout(30)
class RemoteFormatFailureIT {

  private static final int PROBE_VERSION = 1;

  @Test
  @DisplayName(
      "Should stop copy recovery when its output mismatch arrives before handle installation")
  void shouldStopCopyRecoveryWhenItsOutputMismatchArrivesBeforeHandleInstallation()
      throws Exception {
    var events = new CapturingEventPublisher();
    try (var rig = new FailureRig(events);
        var worker = new TestWorker(rig)) {
      var handle = rig.executor.start(rig.requestBuilder().build());
      var job = worker.nextJob();
      worker.fail(job);
      rig.awaitStopped();
      rig.session.setHandle(handle);

      assertThat(rig.deliver()).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(worker.jobs).hasSize(1);
      await()
          .atMost(5, TimeUnit.SECONDS)
          .untilAsserted(() ->
              assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class))
                  .containsExactly(eventFor(job)));
    }
  }

  @Test
  @DisplayName("Should retain the typed failure when a segment waiter wakes")
  void shouldRetainTypedFailureWhenSegmentWaiterWakes() throws Exception {
    try (var rig = new FailureRig(new CapturingEventPublisher());
        var worker = new TestWorker(rig);
        var waiting =
            rig.sessions
                .heldSegmentRequests()
                .nextWake(rig.session.getRegistration(), StreamSession.defaultVariant())) {
      rig.executor.start(rig.requestBuilder().build());
      worker.fail(worker.nextJob());

      assertThat(waiting.await(Duration.ofSeconds(5))).isTrue();
      assertThat(
              rig.executor.terminalFailure(
                  rig.session.getRegistration(), StreamSession.defaultVariant()))
          .contains(TranscodeFailure.OUTPUT_MISMATCH);
    }
  }

  @Test
  @DisplayName("Should retain a terminal copy failure when the session is suspended")
  void shouldRetainTerminalCopyFailureWhenSessionIsSuspended() throws Exception {
    try (var rig = new FailureRig(new CapturingEventPublisher());
        var worker = new TestWorker(rig)) {
      rig.session.setHandle(rig.executor.start(rig.requestBuilder().build()));
      worker.fail(worker.nextJob());
      rig.awaitStopped();

      rig.streaming
          .lifecycle()
          .suspendIfLastAccessedBefore(rig.session.getRegistration(), Instant.MAX);

      assertThat(
              rig.executor.terminalFailure(
                  rig.session.getRegistration(), StreamSession.defaultVariant()))
          .contains(TranscodeFailure.OUTPUT_MISMATCH);
      assertThat(rig.deliver()).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      var restartRequest = rig.requestBuilder().build();
      assertThatThrownBy(() -> rig.executor.start(restartRequest))
          .isInstanceOf(TranscodeException.class);
      assertThat(worker.jobs).hasSize(1);
    }
  }

  @Test
  @DisplayName("Should discard a terminal copy failure when the stream session ends")
  void shouldDiscardTerminalCopyFailureWhenStreamSessionEnds() throws Exception {
    try (var rig = new FailureRig(new CapturingEventPublisher());
        var worker = new TestWorker(rig)) {
      rig.session.setHandle(rig.executor.start(rig.requestBuilder().build()));
      worker.fail(worker.nextJob());
      rig.awaitStopped();
      var service =
          streamSessionServiceBuilder()
              .meterRegistry(new SimpleMeterRegistry())
              .runtimeRegistry(rig.registry)
              .producerLifecycle(rig.streaming.lifecycle())
              .deliveryCoordinator(rig.streaming.coordinator())
              .unservedSegments(rig.streaming.unservedSegments())
              .segmentStore(rig.segments)
              .build();

      service.endStreamSession(rig.session.getRegistration());

      assertThat(rig.registry.findById(rig.session.getStreamSessionId())).isEmpty();
      assertThat(
              rig.executor.terminalFailure(
                  rig.session.getRegistration(), StreamSession.defaultVariant()))
          .isEmpty();
    }
  }

  @Test
  @DisplayName("Should publish outside worker locks when the listener stops another producer")
  void shouldPublishOutsideWorkerLocksWhenListenerStopsAnotherProducer() throws Exception {
    var handled = new CompletableFuture<Void>();
    var events = new CapturingEventPublisher();
    try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
      var sessions = new CompletableFuture<WorkerSessions>();
      ApplicationEventPublisher publisher =
          event -> {
            events.publishEvent(event);
            if (!(event instanceof VideoCopyOutputMismatchEvent mismatch)) {
              return;
            }

            try {
              var listenerSessions = sessions.get(5, TimeUnit.SECONDS);
              assertThat(
                      listenerSessions.terminalFailure(
                          mismatch.registration(), StreamSession.defaultVariant()))
                  .contains(TranscodeFailure.OUTPUT_MISMATCH);
              tasks
                  .submit(() ->
                      listenerSessions.stopStreamSessionAndForgetFailures(mismatch.registration()))
                  .get(5, TimeUnit.SECONDS);
              handled.complete(null);
            } catch (Exception failure) {
              handled.completeExceptionally(failure);
            }
          };
      try (var rig = new FailureRig(publisher);
          var worker = new TestWorker(rig)) {
        sessions.complete(rig.sessions);
        rig.executor.start(rig.requestBuilder().build());
        worker.fail(worker.nextJob());

        handled.get(5, TimeUnit.SECONDS);

        assertThat(
                rig.executor.terminalFailure(
                    rig.session.getRegistration(), StreamSession.defaultVariant()))
            .isEmpty();
        assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class)).hasSize(1);
      }
    }
  }

  @Test
  @DisplayName("Should ignore duplicate and unknown failures when an attempt already ended")
  void shouldIgnoreDuplicateAndUnknownFailuresWhenAttemptAlreadyEnded() throws Exception {
    var events = new CapturingEventPublisher();
    try (var rig = new FailureRig(events);
        var worker = new TestWorker(rig)) {
      rig.executor.start(rig.requestBuilder().build());
      var job = worker.nextJob();
      worker.fail(job);
      worker.fail(job);
      worker.fail(job.toBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build());
      worker.awaitProcessed(rig.sessions);

      assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class))
          .containsExactly(eventFor(job));
      assertThat(
              rig.executor.terminalFailure(
                  rig.session.getRegistration(), StreamSession.defaultVariant()))
          .contains(TranscodeFailure.OUTPUT_MISMATCH);
    }
  }

  @Test
  @DisplayName("Should keep the replacement running when the executor repeats the previous stop")
  void shouldKeepTheReplacementRunningWhenTheExecutorRepeatsThePreviousStop() throws Exception {
    try (var rig = new FailureRig(new CapturingEventPublisher());
        var worker = new TestWorker(rig)) {
      var sessionId = rig.session.getStreamSessionId();
      var label = StreamSession.defaultVariant();
      var first = rig.executor.start(rig.requestBuilder().build());
      assertThat(fromProto(worker.nextJob().getJobAttemptId())).isEqualTo(first.attemptId());
      rig.executor.stopVariant(reg(sessionId), label, first.attemptId());
      assertThat(rig.executor.isRunning(reg(sessionId), label)).isFalse();
      var replacement = rig.executor.start(rig.requestBuilder().build());
      assertThat(fromProto(worker.nextJob().getJobAttemptId())).isEqualTo(replacement.attemptId());

      rig.executor.stopVariant(reg(sessionId), label, first.attemptId());

      assertThat(rig.executor.isRunning(reg(sessionId), label)).isTrue();
    }
  }

  @Test
  @DisplayName("Should ignore a stale attempt failure when a replacement producer is running")
  void shouldIgnoreStaleAttemptFailureWhenReplacementProducerIsRunning() throws Exception {
    var events = new CapturingEventPublisher();
    try (var rig = new FailureRig(events);
        var worker = new TestWorker(rig)) {
      rig.executor.start(rig.requestBuilder().build());
      var oldJob = worker.nextJob();
      rig.executor.stopVariant(
          rig.session.getRegistration(),
          StreamSession.defaultVariant(),
          fromProto(oldJob.getJobAttemptId()));
      rig.executor.start(rig.requestBuilder().build());
      var newJob = worker.nextJob();

      worker.fail(oldJob);
      worker.awaitProcessed(rig.sessions);

      assertThat(
              rig.executor.isRunning(rig.session.getRegistration(), StreamSession.defaultVariant()))
          .isTrue();
      assertThat(
              rig.executor.terminalFailure(
                  rig.session.getRegistration(), StreamSession.defaultVariant()))
          .isEmpty();
      assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class)).isEmpty();
      worker.fail(newJob);
      rig.awaitStopped();
      await()
          .atMost(5, TimeUnit.SECONDS)
          .untilAsserted(() ->
              assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class))
                  .containsExactly(eventFor(newJob)));
    }
  }

  @Test
  @DisplayName("Should preserve failure fencing when its worker reconnects")
  void shouldPreserveFailureFencingWhenItsWorkerReconnects() throws Exception {
    try (var rig = new FailureRig(new CapturingEventPublisher());
        var worker = new TestWorker(rig)) {
      rig.executor.start(rig.requestBuilder().build());
      worker.fail(worker.nextJob());
      rig.awaitStopped();
      worker.close();
      try (var replacement = new TestWorker(rig, worker.workerId)) {
        // The previous session shares the worker ID and can satisfy the constructor's wait, so
        // only the replacement's own target shows that the server installed the replacement.
        var requirements = VariantRequirements.initial(rig.session.getTranscodeDecision());
        await()
            .atMost(5, TimeUnit.SECONDS)
            .until(() -> rig.executor.executionTargets(requirements).contains(replacement.target));
        var restartRequest = rig.requestBuilder().build();
        assertThatThrownBy(() -> rig.executor.start(restartRequest))
            .isInstanceOf(TranscodeException.class);
        var targetedRequest = rig.requestBuilder().build();
        assertThat(rig.executor.start(targetedRequest, replacement.target))
            .isEqualTo(new TargetedStart.Refused(StartRefusal.INCOMPATIBLE));
        assertThat(replacement.jobs).isEmpty();
        assertThat(
                rig.executor.terminalFailure(
                    rig.session.getRegistration(), StreamSession.defaultVariant()))
            .contains(TranscodeFailure.OUTPUT_MISMATCH);
      }
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = JobAttemptFailure.class,
      names = {
        "JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED",
        "JOB_ATTEMPT_FAILURE_SOURCE_UNAVAILABLE",
        "JOB_ATTEMPT_FAILURE_STARTUP_FAILED",
        "JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED"
      })
  @DisplayName("Should retain ordinary recovery when the worker reports an ordinary job failure")
  void shouldRetainOrdinaryRecoveryWhenWorkerReportsOrdinaryJobFailure(JobAttemptFailure failure)
      throws Exception {
    var events = new CapturingEventPublisher();
    try (var rig = new FailureRig(events);
        var worker = new TestWorker(rig);
        var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
      rig.session.setHandle(rig.executor.start(rig.requestBuilder().build()));
      worker.fail(worker.nextJob(), failure);
      rig.awaitStopped();
      var delivery = tasks.submit(rig::deliver);
      var recovered = worker.nextJob();
      rig.segments.storeSegment(rig.session.getRegistration(), "init.mp4", new byte[] {1});
      rig.sessions.heldSegmentRequests().wakeSession(rig.session.getRegistration());

      assertThat(delivery.get(5, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(worker.jobs).hasSize(2);
      assertThat(recovered.getDecision().getMode()).isEqualTo(TRANSCODE_MODE_REMUX);
      assertThat(
              rig.executor.terminalFailure(
                  rig.session.getRegistration(), StreamSession.defaultVariant()))
          .isEmpty();
      assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class)).isEmpty();
    }
  }

  @ParameterizedTest
  @CsvSource({
    "REMUX,true",
    "AUDIO_TRANSCODE,true",
    "VIDEO_TRANSCODE,false",
    "FULL_TRANSCODE,false"
  })
  @DisplayName("Should treat output mismatch as terminal when the decision copies or encodes video")
  void shouldTreatOutputMismatchAsTerminalWhenDecisionCopiesOrEncodesVideo(
      TranscodeMode mode, boolean copiesVideo) throws Exception {
    var events = new CapturingEventPublisher();
    try (var rig = new FailureRig(events);
        var worker = new TestWorker(rig)) {
      rig.executor.start(rig.requestBuilder().transcodeDecision(rig.decision(mode)).build());
      var job = worker.nextJob();
      worker.fail(job);
      worker.awaitProcessed(rig.sessions);

      assertThat(
              rig.executor.terminalFailure(
                  rig.session.getRegistration(), StreamSession.defaultVariant()))
          .contains(TranscodeFailure.OUTPUT_MISMATCH);
      assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class))
          .hasSize(copiesVideo ? 1 : 0);
      assertThat(events.getEventsOfType(TerminalTranscodeFailureEvent.class))
          .isEqualTo(
              copiesVideo
                  ? List.of()
                  : List.of(terminalEventFor(job, TranscodeFailure.OUTPUT_MISMATCH)));
    }
  }

  // The worker's Dolby Vision conversion failure repeats in every attempt with the same decision
  // (streamarr/streamarr-server#651): a copy moves to the copy with Dolby Vision stripped, and any
  // other decision ends with the typed failure.
  @ParameterizedTest
  @CsvSource({
    "REMUX,true",
    "AUDIO_TRANSCODE,true",
    "VIDEO_TRANSCODE,false",
    "FULL_TRANSCODE,false"
  })
  @DisplayName(
      "Should treat a Dolby Vision conversion failure as terminal when the decision copies or"
          + " encodes video")
  void shouldTreatADolbyVisionConversionFailureAsTerminalWhenTheDecisionCopiesOrEncodesVideo(
      TranscodeMode mode, boolean copiesVideo) throws Exception {
    var events = new CapturingEventPublisher();
    try (var rig = new FailureRig(events);
        var worker = new TestWorker(rig)) {
      rig.executor.start(rig.requestBuilder().transcodeDecision(rig.decision(mode)).build());
      var job = worker.nextJob();
      worker.fail(job, JobAttemptFailure.JOB_ATTEMPT_FAILURE_DOLBY_VISION_CONVERSION_FAILED);
      worker.awaitProcessed(rig.sessions);

      assertThat(
              rig.executor.terminalFailure(
                  rig.session.getRegistration(), StreamSession.defaultVariant()))
          .contains(TranscodeFailure.DOLBY_VISION_CONVERSION_FAILED);
      assertThat(events.getEventsOfType(DolbyVisionConversionFailedEvent.class))
          .isEqualTo(copiesVideo ? List.of(conversionEventFor(job)) : List.of());
      assertThat(events.getEventsOfType(TerminalTranscodeFailureEvent.class))
          .isEqualTo(
              copiesVideo
                  ? List.of()
                  : List.of(
                      terminalEventFor(job, TranscodeFailure.DOLBY_VISION_CONVERSION_FAILED)));
    }
  }

  // Every attempt of a copy cuts the same keyframe-merged segments, so each would exceed the cap
  // again; a new format attempt on the plain grid avoids it (ADR 0037, ADR 0052).
  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"REMUX", "AUDIO_TRANSCODE"})
  @DisplayName("Should treat a segment over the cap as terminal when the job copies the video")
  void shouldTreatASegmentOverTheCapAsTerminalWhenTheJobCopiesTheVideo(TranscodeMode mode)
      throws Exception {
    var events = new CapturingEventPublisher();
    var published = new CompletableFuture<TerminalTranscodeFailureEvent>();
    ApplicationEventPublisher publisher =
        event -> {
          events.publishEvent(event);
          if (event instanceof TerminalTranscodeFailureEvent terminal) {
            published.complete(terminal);
          }
        };
    try (var rig = new FailureRig(publisher);
        var worker = new TestWorker(rig)) {
      var request =
          rig.requestBuilder()
              .transcodeDecision(rig.decision(mode))
              .mediaSegmentCount(3)
              .exactSegmentStarts(
                  Optional.of(
                      new ExactSegmentStarts(List.of(0L, 6_000L, 18_000L), new Fraction(1, 1_000))))
              .build();
      rig.session.setHandle(rig.executor.start(request));
      var job = worker.nextJob();
      worker.fail(job, JobAttemptFailure.JOB_ATTEMPT_FAILURE_SEGMENT_CAP_EXCEEDED);

      assertThat(published.get(5, TimeUnit.SECONDS))
          .isEqualTo(terminalEventFor(job, TranscodeFailure.SEGMENT_CAP_EXCEEDED));
      assertThat(
              rig.executor.terminalFailure(
                  rig.session.getRegistration(), StreamSession.defaultVariant()))
          .contains(TranscodeFailure.SEGMENT_CAP_EXCEEDED);
      assertThat(events.getEventsOfType(TerminalTranscodeFailureEvent.class))
          .containsExactly(terminalEventFor(job, TranscodeFailure.SEGMENT_CAP_EXCEEDED));
      assertThat(rig.deliver()).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(worker.jobs).hasSize(1);
    }
  }

  // A plain grid whose final slot merges into its last segment lists every segment's start, yet an
  // encode on it keeps the plain grid's ordinary recovery for a segment over the cap (ADR 0037).
  @Test
  @DisplayName(
      "Should start a replacement attempt when an encode on a plain grid with a merged last"
          + " segment passes the segment cap")
  void shouldStartAReplacementAttemptWhenAnEncodeOnAMergedPlainGridPassesTheSegmentCap()
      throws Exception {
    var events = new CapturingEventPublisher();
    try (var rig = new FailureRig(events, mergedPlainGridEncodeSession());
        var worker = new TestWorker(rig);
        var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
      rig.streaming.lifecycle().startListedVariant(rig.session, firstListedVariant(rig.session));
      var failed = worker.nextJob();
      worker.fail(failed, JobAttemptFailure.JOB_ATTEMPT_FAILURE_SEGMENT_CAP_EXCEEDED);
      rig.awaitStopped();
      var delivery = tasks.submit(rig::deliver);
      var recovered = worker.nextJob();
      rig.segments.storeSegment(rig.session.getRegistration(), "init.mp4", new byte[] {1});
      rig.sessions.heldSegmentRequests().wakeSession(rig.session.getRegistration());

      assertThat(delivery.get(5, TimeUnit.SECONDS)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(List.of(failed, recovered))
          .extracting(job -> job.getExecution().getMediaSegmentCount())
          .containsExactly(2, 2);
      assertThat(recovered.getDecision().getMode()).isEqualTo(TRANSCODE_MODE_FULL_TRANSCODE);
      assertThat(
              rig.executor.terminalFailure(
                  rig.session.getRegistration(), StreamSession.defaultVariant()))
          .isEmpty();
      assertThat(events.getEventsOfType(TerminalTranscodeFailureEvent.class)).isEmpty();
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"REMUX", "AUDIO_TRANSCODE", "VIDEO_TRANSCODE", "FULL_TRANSCODE"})
  @DisplayName("Should treat an invalid specification as terminal when the job runs in any mode")
  void shouldTreatInvalidSpecificationAsTerminalWhenJobRunsInAnyMode(TranscodeMode mode)
      throws Exception {
    var events = new CapturingEventPublisher();
    try (var rig = new FailureRig(events);
        var worker = new TestWorker(rig)) {
      rig.executor.start(rig.requestBuilder().transcodeDecision(rig.decision(mode)).build());
      var job = worker.nextJob();
      worker.fail(job, JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
      worker.awaitProcessed(rig.sessions);

      assertThat(
              rig.executor.terminalFailure(
                  rig.session.getRegistration(), StreamSession.defaultVariant()))
          .contains(TranscodeFailure.INVALID_SPECIFICATION);
      assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class)).isEmpty();
      assertThat(events.getEventsOfType(TerminalTranscodeFailureEvent.class))
          .containsExactly(terminalEventFor(job, TranscodeFailure.INVALID_SPECIFICATION));
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"VIDEO_TRANSCODE", "FULL_TRANSCODE"})
  @DisplayName(
      "Should treat a first segment that opened late as terminal, and count it, when an encoded"
          + " attempt reports it")
  void shouldTreatAFirstSegmentThatOpenedLateAsTerminalWhenAnEncodedAttemptReportsIt(
      TranscodeMode mode) throws Exception {
    var events = new CapturingEventPublisher();
    try (var rig = new FailureRig(events);
        var worker = new TestWorker(rig)) {
      rig.executor.start(rig.requestBuilder().transcodeDecision(rig.decision(mode)).build());
      var job = worker.nextJob();
      worker.fail(job, JobAttemptFailure.JOB_ATTEMPT_FAILURE_FIRST_SEGMENT_OPENED_LATE);
      worker.awaitProcessed(rig.sessions);

      assertThat(
              rig.executor.terminalFailure(
                  rig.session.getRegistration(), StreamSession.defaultVariant()))
          .contains(TranscodeFailure.FIRST_SEGMENT_OPENED_LATE);
      assertThat(events.getEventsOfType(TerminalTranscodeFailureEvent.class))
          .containsExactly(terminalEventFor(job, TranscodeFailure.FIRST_SEGMENT_OPENED_LATE));
      assertThat(
              rig.meters
                  .counter(
                      "streamarr.streaming.terminal_job_attempt_failures",
                      "reason",
                      "first_segment_opened_late")
                  .count())
          .isEqualTo(1);
    }
  }

  @ParameterizedTest
  @CsvSource({
    "REMUX,JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION",
    "VIDEO_TRANSCODE,JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH",
    "VIDEO_TRANSCODE,JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION",
    "FULL_TRANSCODE,JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH",
    "FULL_TRANSCODE,JOB_ATTEMPT_FAILURE_FIRST_SEGMENT_OPENED_LATE"
  })
  @DisplayName("Should send no replacement attempt when a segment request follows a final failure")
  void shouldSendNoReplacementAttemptWhenSegmentRequestFollowsFinalFailure(
      TranscodeMode mode, JobAttemptFailure failure) throws Exception {
    try (var rig = new FailureRig(new CapturingEventPublisher());
        var worker = new TestWorker(rig)) {
      var request = rig.requestBuilder().transcodeDecision(rig.decision(mode)).build();
      rig.session.setHandle(rig.executor.start(request));
      worker.fail(worker.nextJob(), failure);
      rig.awaitStopped();

      assertThat(rig.deliver()).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThatThrownBy(() -> rig.executor.start(request)).isInstanceOf(TranscodeException.class);
      assertThat(worker.jobs).hasSize(1);
    }
  }

  @Test
  @DisplayName("Should discard retained output failures when the worker session server closes")
  void shouldDiscardRetainedOutputFailuresWhenWorkerSessionServerCloses() throws Exception {
    try (var rig = new FailureRig(new CapturingEventPublisher());
        var worker = new TestWorker(rig)) {
      rig.executor.start(rig.requestBuilder().build());
      worker.fail(worker.nextJob());
      rig.awaitStopped();

      rig.sessions.close();
      rig.sessions.start();

      assertThat(
              rig.executor.terminalFailure(
                  rig.session.getRegistration(), StreamSession.defaultVariant()))
          .isEmpty();
    }
  }

  @Test
  @DisplayName("Should ignore a delayed output failure when its stream session ended")
  void shouldIgnoreDelayedOutputFailureWhenStreamSessionEnded() throws Exception {
    var events = new CapturingEventPublisher();
    try (var rig = new FailureRig(events);
        var worker = new TestWorker(rig)) {
      rig.executor.start(rig.requestBuilder().build());
      var job = worker.nextJob();
      rig.executor.stopAndForgetFailures(rig.session.getRegistration());

      worker.fail(job);
      worker.awaitProcessed(rig.sessions);

      assertThat(
              rig.executor.terminalFailure(
                  rig.session.getRegistration(), StreamSession.defaultVariant()))
          .isEmpty();
      assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class)).isEmpty();
    }
  }

  // 13.5 s on the 6 s grid reaches 1.5 s into a third slot, which merges into the second segment.
  private static StreamSession mergedPlainGridEncodeSession() {
    var duration = Duration.ofMillis(13_500);
    return defaultSessionBuilder()
        .transcodeDecision(fullTranscodeDecision("h264"))
        .mediaProbe(
            defaultProbeBuilder()
                .duration(duration)
                .keyframes(keyframesEvery(Duration.ofSeconds(2), duration))
                .build())
        .build();
  }

  private static TerminalTranscodeFailureEvent terminalEventFor(
      VariantJob job, TranscodeFailure failure) {
    return TerminalTranscodeFailureEvent.builder()
        .registration(reg(fromProto(job.getStreamSessionId())))
        .jobAttemptId(fromProto(job.getJobAttemptId()))
        .variantLabel(job.getVariant().getVariantLabel())
        .failure(failure)
        .build();
  }

  private static VideoCopyOutputMismatchEvent eventFor(VariantJob job) {
    return new VideoCopyOutputMismatchEvent(
        reg(fromProto(job.getStreamSessionId())),
        fromProto(job.getJobAttemptId()),
        job.getVariant().getVariantLabel());
  }

  private static DolbyVisionConversionFailedEvent conversionEventFor(VariantJob job) {
    return new DolbyVisionConversionFailedEvent(
        reg(fromProto(job.getStreamSessionId())),
        fromProto(job.getJobAttemptId()),
        job.getVariant().getVariantLabel());
  }

  private static final class FailureRig implements AutoCloseable {
    private final FakeSegmentStore segments = new FakeSegmentStore();
    private final FakeRuntimeStreamSessionRegistry registry =
        new FakeRuntimeStreamSessionRegistry();
    private final StreamSession session;
    private final WorkerSessionServer server;
    private final WorkerSessions sessions;
    private final RemoteTranscodeExecutor executor;
    private final StreamingRigFixture.StreamingRig streaming;
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private FailureRig(ApplicationEventPublisher events) throws Exception {
      this(events, defaultSessionBuilder().build());
    }

    private FailureRig(ApplicationEventPublisher events, StreamSession session) throws Exception {
      this.session = session;
      var configuration = serverConfigurationBuilder().build();
      server = new WorkerSessionServer(configuration);
      sessions =
          WorkerSessions.builder()
              .stillRegistered(_ -> true)
              .configuration(configuration)
              .listener(server)
              .meterRegistry(meters)
              .segmentStore(segments)
              .eventPublisher(events)
              .build();
      sessions.start();
      executor = new RemoteTranscodeExecutor(sessions, SOURCE_NAMESPACE_ID, Path.of("/media"));
      registry.register(session);
      streaming =
          StreamingRigFixture.streamingRigBuilder()
              .transcodeExecutor(executor)
              .segmentStore(segments)
              .runtimeRegistry(registry)
              .properties(StreamingProperties.builder().build())
              .heldRequests(sessions.heldSegmentRequests())
              .build();
    }

    private TranscodeRequest.TranscodeRequestBuilder requestBuilder() {
      return TranscodeRequest.builder()
          .registration(session.getRegistration())
          .sourcePath(session.getSourcePath())
          .transcodeDecision(session.getTranscodeDecision())
          .targetSegmentDuration(6)
          .mediaSegmentCount(1200)
          .encoderPreset(Optional.of(EncoderPreset.FASTER))
          .width(1920)
          .height(1080)
          .bitrate(5_000_000);
    }

    private TranscodeDecision decision(TranscodeMode mode) {
      var original = session.getTranscodeDecision();
      return TranscodeDecision.builder()
          .transcodeMode(mode)
          .videoCodecFamily(original.videoCodecFamily())
          .audioDecision(original.audioDecision())
          .subtitleDecision(original.subtitleDecision())
          .videoSource(original.videoSource())
          .build();
    }

    private SegmentDelivery deliver() {
      return streaming
          .coordinator()
          .deliver(session.getRegistration(), StreamSession.defaultVariant(), "init.mp4");
    }

    private void awaitStopped() {
      await()
          .atMost(5, TimeUnit.SECONDS)
          .until(
              () -> !executor.isRunning(session.getRegistration(), StreamSession.defaultVariant()));
    }

    @Override
    public void close() {
      sessions.close();
    }
  }

  private static final class TestWorker implements AutoCloseable {
    private final UUID workerId;
    private final ExecutionTargetId target;
    private final ManagedChannel channel;
    private final StreamObserver<EstablishWorkerSessionRequest> requests;
    private final List<VariantJob> jobs = new CopyOnWriteArrayList<>();
    private final LinkedBlockingQueue<VariantJob> received = new LinkedBlockingQueue<>();
    private int backgroundProbeCapacity = 1;

    private TestWorker(FailureRig rig) throws Exception {
      this(rig, UUID.randomUUID());
    }

    // Returns once the rig's sessions expose the worker.
    private TestWorker(FailureRig rig, UUID workerId) throws Exception {
      this.workerId = workerId;
      channel = plaintextChannelBuilder(rig.server.port(), workerId).build();
      var accepted = new CompletableFuture<WorkerSessionAccepted>();
      requests =
          TranscodeWorkerServiceGrpc.newStub(channel)
              .establishWorkerSession(
                  new StreamObserver<>() {
                    @Override
                    public void onNext(EstablishWorkerSessionResponse response) {
                      if (response.hasSessionAccepted()) {
                        accepted.complete(response.getSessionAccepted());
                        return;
                      }

                      if (response.hasStartVariant()) {
                        var job = response.getStartVariant().getJob();
                        jobs.add(job);
                        received.add(job);
                      }
                    }

                    @Override
                    public void onError(Throwable failure) {
                      accepted.completeExceptionally(failure);
                    }

                    @Override
                    public void onCompleted() {
                      // TestWorker.close owns channel cleanup; completion needs no additional
                      // action.
                    }
                  });
      requests.onNext(
          EstablishWorkerSessionRequest.newBuilder()
              .setRegistration(
                  WorkerRegistration.newBuilder()
                      .setWorker(
                          WorkerIdentity.newBuilder()
                              .setWorkerId(toProto(workerId))
                              .setBootId(toProto(UUID.randomUUID())))
                      .setCapabilities(
                          WorkerCapabilities.newBuilder()
                              .addProbeVersions(PROBE_VERSION)
                              .addSourceNamespaceIds(toProto(SOURCE_NAMESPACE_ID))
                              .addVideoEncoders(
                                  softwareEncoder(
                                      VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264")))
                      .setAvailableSlots(2)
                      .setBackgroundProbeCapacity(backgroundProbeCapacity)
                      .setKeyframePacketScanCapacity(1))
              .build());
      target =
          ExecutionTargetId.forWorkerSession(
              fromProto(accepted.get(5, TimeUnit.SECONDS).getWorkerSessionId()));
      awaitExposedWorker(rig.sessions, SOURCE_NAMESPACE_ID, workerId);
    }

    private VariantJob nextJob() throws InterruptedException {
      var job = received.poll(5, TimeUnit.SECONDS);
      assertThat(job).isNotNull();
      return job;
    }

    private void fail(VariantJob job) {
      fail(job, JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH);
    }

    private void fail(VariantJob job, JobAttemptFailure failure) {
      requests.onNext(
          EstablishWorkerSessionRequest.newBuilder()
              .setJobAttemptFailed(
                  JobAttemptFailed.newBuilder()
                      .setJobAttemptId(job.getJobAttemptId())
                      .setFailure(failure))
              .build());
    }

    // The server reads a session's messages in order, so once it reports the capacity that this
    // message changes, it has read the failures before the message. The session sends nothing back
    // for a failure that it ignores, so no hook can replace the wait.
    private void awaitProcessed(WorkerSessions sessions) {
      var changed =
          sessions.probeCapacity(SOURCE_NAMESPACE_ID, PROBE_VERSION).backgroundProbeCapacity() + 1;
      backgroundProbeCapacity++;
      requests.onNext(
          EstablishWorkerSessionRequest.newBuilder()
              .setProbeCapacityChanged(
                  ProbeCapacityChanged.newBuilder()
                      .setBackgroundProbeCapacity(backgroundProbeCapacity)
                      .setKeyframePacketScanCapacity(1))
              .build());
      await()
          .atMost(5, TimeUnit.SECONDS)
          .until(() ->
              sessions.probeCapacity(SOURCE_NAMESPACE_ID, PROBE_VERSION).backgroundProbeCapacity()
                  == changed);
    }

    @Override
    public void close() throws InterruptedException {
      channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }
  }
}
