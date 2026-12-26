package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.dispatched;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.hardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.keyframeVerifiedHardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.streamCopyDecision;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.softwareEncoderAskedFor;
import static com.streamarr.server.services.streaming.remote.SegmentUploadRefusals.statusDetails;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.SourceEndedEarly;
import com.streamarr.server.domain.streaming.SourceStreamEnd;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.exceptions.ProbeExecutionException;
import com.streamarr.server.fakes.BlockingSegmentStore;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.ForwardingPreparedSegment;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.StoredSegment;
import com.streamarr.server.services.streaming.WorkerVerifiedCodecFamilies;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.events.JobAttemptCompletedEvent;
import com.streamarr.server.services.streaming.events.JobAttemptProgressedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import com.streamarr.server.services.streaming.probe.ProbeCapacity;
import com.streamarr.server.services.streaming.remote.upload.SegmentUploadLimits;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptCompleted;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.JobAttemptProgress;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.JobAttemptStopped;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.ProbeAttemptResult;
import com.streamarr.transcode.v1.ProbeCapacityChanged;
import com.streamarr.transcode.v1.ProbeRequest;
import com.streamarr.transcode.v1.SegmentContentType;
import com.streamarr.transcode.v1.SegmentUploadLimitReached;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import com.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.v1.TranscodeExecution;
import com.streamarr.transcode.v1.TranscodeMode;
import com.streamarr.transcode.v1.UploadSegmentRequest;
import com.streamarr.transcode.v1.UploadSegmentResponse;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VariantSpec;
import com.streamarr.transcode.v1.VideoCodecFamily;
import com.streamarr.transcode.v1.VideoDecision;
import com.streamarr.transcode.v1.VideoEncoderBackend;
import com.streamarr.transcode.v1.VideoEncodersChanged;
import com.streamarr.transcode.v1.VideoMode;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import com.streamarr.transcode.v1.WorkerVerifiedVideoEncoder;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Worker Session gRPC Service Tests")
class WorkerSessionGrpcServiceTest {

  private static final String ENCODER_BACKEND_MISMATCH_METRIC =
      "streamarr.streaming.encoder_backend_mismatches";
  private static final String MISSING_ENCODER_METRIC = "streamarr.streaming.missing_encoder";
  private static final String UNKNOWN_JOB_ATTEMPT_REPORTS_METRIC =
      "streamarr.streaming.unknown_job_attempt_reports";
  private static final WorkerVerifiedVideoEncoder LIBX264 =
      softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264");

  @Test
  @DisplayName(
      "Should keep the worker session and leave the probe pending when a worker sends a probe"
          + " result as a session event")
  void shouldKeepWorkerSessionAndLeaveProbePendingWhenWorkerSendsProbeResultAsSessionEvent()
      throws Exception {
    var worker = ReportingWorker.connectedTo(WorkerSessionServerConfiguration.builder());
    var probe = worker.dispatch();
    var report = ReportingWorker.invalidMedia(probe.request()).build();

    worker.send(
        EstablishWorkerSessionRequest.parseFrom(formerProbeResultEvent(report.getResult())));

    assertThat(probe.outcome()).as("The probe waits for its probe timeout").isNotDone();
    assertThat(worker.sessionEnd()).as("The server keeps the worker session").isNotDone();
    assertThat(worker.isConnected()).isTrue();
    assertThat(worker.report(probe.request(), report).isAnswered())
        .as("The report call still completes the probe")
        .isTrue();
    assertThat(probe.outcome().get(1, TimeUnit.SECONDS)).isEqualTo(report);
  }

  // A worker built before the report call sends its probe result as field 6 of the session event,
  // a number that the contract reserves.
  private static ByteString formerProbeResultEvent(ProbeAttemptResult result) {
    return UnknownFieldSet.newBuilder()
        .addField(
            6, UnknownFieldSet.Field.newBuilder().addLengthDelimited(result.toByteString()).build())
        .build()
        .toByteString();
  }

  @Test
  @DisplayName(
      "Should start as many probes as the changed capacity grants when the worker session reports"
          + " a new capacity")
  void shouldStartAsManyProbesAsTheChangedCapacityGrantsWhenTheWorkerSessionReportsANewCapacity()
      throws Exception {
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var session =
        workerSession(listener.service(), workerId, new CollectingResponseObserver(responses));
    var registration = registration(worker(workerId), sourceNamespaceId).toBuilder();
    registration
        .setBackgroundProbeCapacity(1)
        .setKeyframePacketScanCapacity(1)
        .getCapabilitiesBuilder()
        .addProbeVersions(1);
    session.onNext(
        EstablishWorkerSessionRequest.newBuilder().setRegistration(registration).build());

    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setProbeCapacityChanged(
                ProbeCapacityChanged.newBuilder()
                    .setBackgroundProbeCapacity(3)
                    .setKeyframePacketScanCapacity(1))
            .build());

    var probes =
        List.of(probe(sourceNamespaceId), probe(sourceNamespaceId), probe(sourceNamespaceId));
    try {
      assertThat(probes)
          .allSatisfy(probe ->
              assertThat(sessions.dispatchProbe(probe))
                  .isInstanceOf(ProbeDispatch.Dispatched.class));
      assertThat(responses)
          .filteredOn(EstablishWorkerSessionResponse::hasStartProbe)
          .extracting(response -> response.getStartProbe().getRequest())
          .containsExactlyElementsOf(probes);
    } finally {
      // The worker leaves, so its probes end now instead of timing out after the test.
      session.onError(Status.CANCELLED.asRuntimeException());
    }
  }

  // ADR 0044: a worker stops offering a failed hardware encoder and offers it again once it passes
  // its check.
  @Test
  @DisplayName(
      "Should ask the worker for its software encoder when the worker session stops offering its"
          + " hardware encoder")
  void shouldAskTheWorkerForItsSoftwareEncoderWhenTheWorkerSessionStopsOfferingItsHardwareEncoder()
      throws Exception {
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var session =
        workerSession(listener.service(), workerId, new CollectingResponseObserver(responses));
    var nvenc =
        keyframeVerifiedHardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc");
    var registration = registration(worker(workerId), sourceNamespaceId).toBuilder();
    registration.getCapabilitiesBuilder().addVideoEncoders(nvenc);
    session.onNext(
        EstablishWorkerSessionRequest.newBuilder().setRegistration(registration).build());
    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setVideoEncodersChanged(
                VideoEncodersChanged.newBuilder().addVideoEncoders(nvenc).addVideoEncoders(LIBX264))
            .build());

    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setVideoEncodersChanged(VideoEncodersChanged.newBuilder().addVideoEncoders(LIBX264))
            .build());

    var job = variantJob(sourceNamespaceId).toBuilder().setDecision(h264Encode()).build();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    assertThat(responses.getLast().getStartVariant().getJob())
        .isEqualTo(softwareEncoderAskedFor(job));
  }

  @ParameterizedTest(name = "half-close={0}")
  @ValueSource(booleans = {true, false})
  @DisplayName(
      "Should leave the current session connected when another call ends before registration")
  void shouldLeaveCurrentSessionConnectedWhenAnotherCallEndsBeforeRegistration(boolean halfClose)
      throws Exception {
    var workerId = UUID.randomUUID();
    var namespace = UUID.randomUUID();
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    ReportingWorker.connect(
        listener, registration(worker(workerId), namespace), new IgnoringResponseObserver());
    var service = listener.service();
    var responses =
        new StreamObserver<EstablishWorkerSessionResponse>() {
          private int completions;

          @Override
          public void onNext(EstablishWorkerSessionResponse response) {
            throw new AssertionError("No command before registration");
          }

          @Override
          public void onError(Throwable failure) {
            throw new AssertionError(failure);
          }

          @Override
          public void onCompleted() {
            completions++;
          }
        };
    var session = workerSession(service, workerId, responses);

    if (halfClose) {
      session.onCompleted();
    } else {
      session.onError(Status.CANCELLED.asRuntimeException());
    }

    assertThat(responses.completions).isEqualTo(halfClose ? 1 : 0);
    assertThat(sessions.hasConnectedWorker(namespace)).isTrue();
  }

  @Test
  @DisplayName("Should finish the old call only once when a replaced worker half-closes")
  void shouldFinishOldCallOnlyOnceWhenReplacedWorkerHalfCloses() throws Exception {
    var workerId = UUID.randomUUID();
    var namespace = UUID.randomUUID();
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var service = listener.service();
    var responses = new TerminalErrorObserver();
    var old = workerSession(service, workerId, responses);
    var registration =
        EstablishWorkerSessionRequest.newBuilder()
            .setRegistration(registration(worker(workerId), namespace))
            .build();
    old.onNext(registration);
    workerSession(service, workerId, new IgnoringResponseObserver()).onNext(registration);

    assertThat(Status.fromThrowable(responses.error).getCode()).isEqualTo(Status.Code.ABORTED);
    old.onCompleted();
    assertThat(sessions.hasConnectedWorker(namespace)).isTrue();
  }

  @ParameterizedTest(name = "half-close={0}")
  @ValueSource(booleans = {true, false})
  @DisplayName("Should detach and discard waiting commands when input ends during a start")
  void shouldDetachAndDiscardWaitingCommandsWhenInputEndsDuringStart(boolean halfClose)
      throws Exception {
    var workerId = UUID.randomUUID();
    var namespace = UUID.randomUUID();
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var service = listener.service();
    var sending = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var events = new CopyOnWriteArrayList<String>();
    var observer =
        new StreamObserver<EstablishWorkerSessionResponse>() {
          @Override
          public void onNext(EstablishWorkerSessionResponse response) {
            if (response.hasStartVariant()) {
              sending.countDown();
              try {
                assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
              } catch (InterruptedException e) {
                throw new AssertionError(e);
              }
            }

            events.add(response.getCommandCase().name());
          }

          @Override
          public void onError(Throwable failure) {
            throw new AssertionError(failure);
          }

          @Override
          public void onCompleted() {
            events.add("completed");
          }
        };
    var session = workerSession(service, workerId, observer);
    var registration = registration(worker(workerId), namespace).toBuilder();
    registration
        .setAvailableSlots(2)
        .setBackgroundProbeCapacity(1)
        .getCapabilitiesBuilder()
        .addProbeVersions(1);
    session.onNext(
        EstablishWorkerSessionRequest.newBuilder().setRegistration(registration).build());
    assertThat(sessions.probeCapacity(namespace, 1)).isNotEqualTo(ProbeCapacity.NONE);
    var listed =
        sessions.eligibleWorkers(
            namespace, TranscodeDecision.getDefaultInstance(), Optional.empty());
    assertThat(listed).hasSize(1);
    var target = listed.iterator().next();
    var inFlight = dispatched(sessions.dispatchProbe(probe(namespace)));

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var dispatch =
          executor.submit(
              () -> sessions.dispatch(registered(variantJob(namespace)), Optional.empty()));
      var waiting =
          new FutureTask<>(() ->
              sessions.dispatchTo(target, registered(variantJob(namespace)), Optional.empty()));
      var completion = new FutureTask<Void>(session::onCompleted, null);
      try {
        assertThat(sending.await(5, TimeUnit.SECONDS)).isTrue();
        LiveWorkerConnectionRegistryFixture.startBlocked(waiting);
        if (halfClose) {
          executor.execute(completion);
        } else {
          executor
              .submit(() -> session.onError(Status.CANCELLED.asRuntimeException()))
              .get(3, TimeUnit.SECONDS);
        }

        // Ending the input drains the session, which fails the probe in flight. The capacity read
        // avoids the sessions' monitor, so the dispatch parked in its send does not block it.
        assertThat(inFlight)
            .failsWithin(Duration.ofSeconds(3))
            .withThrowableOfType(ExecutionException.class)
            .withCauseInstanceOf(ProbeExecutionException.class);
        assertThat(sessions.probeCapacity(namespace, 1)).isEqualTo(ProbeCapacity.NONE);
      } finally {
        release.countDown();
      }

      if (halfClose) {
        completion.get(5, TimeUnit.SECONDS);
      }

      assertThat(waiting.get(5, TimeUnit.SECONDS)).isInstanceOf(JobDispatch.Refused.class);
      assertThat(dispatch.get(5, TimeUnit.SECONDS)).isEmpty();
    }

    var expected = new ArrayList<>(List.of("SESSION_ACCEPTED", "START_PROBE", "START_VARIANT"));
    if (halfClose) {
      expected.add("completed");
    }

    assertThat(events).containsExactlyElementsOf(expected);
  }

  @Test
  @DisplayName("Should retry registration when sending the acceptance response fails")
  void shouldRetryRegistrationWhenSendingAcceptanceResponseFails() throws Exception {
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var service = listener.service();
    var session = workerSession(service, workerId, new FailingOnceResponseObserver());
    var registration =
        EstablishWorkerSessionRequest.newBuilder()
            .setRegistration(registration(worker(workerId), sourceNamespaceId))
            .build();

    assertThatThrownBy(() -> session.onNext(registration))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Simulated response delivery failure");
    session.onNext(registration);

    assertThat(sessions.hasConnectedWorker(sourceNamespaceId)).isTrue();
  }

  @Test
  @DisplayName("Should stop running the variant when a worker fails its job attempt")
  void shouldStopRunningVariantWhenWorkerFailsJobAttempt() throws Exception {
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var service = listener.service();
    var session = workerSession(service, workerId, new IgnoringResponseObserver());
    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setRegistration(registration(worker(workerId), sourceNamespaceId))
            .build());
    var job = variantJob(sourceNamespaceId);
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    var streamSessionId = fromProto(job.getStreamSessionId());
    var variantLabel = job.getVariant().getVariantLabel();
    assertThat(sessions.isRunning(reg(streamSessionId), variantLabel)).isTrue();

    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setJobAttemptFailed(
                JobAttemptFailed.newBuilder()
                    .setJobAttemptId(job.getJobAttemptId())
                    .setFailure(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED))
            .build());

    assertThat(sessions.isRunning(reg(streamSessionId), variantLabel)).isFalse();
  }

  @Test
  @DisplayName(
      "Should keep the worker session and its running job when a worker reports results for"
          + " unknown job attempts")
  void shouldKeepWorkerSessionAndRunningJobWhenWorkerReportsResultsForUnknownJobAttempts()
      throws Exception {
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var service = listener.service();
    var session = workerSession(service, workerId, new IgnoringResponseObserver());
    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setRegistration(registration(worker(workerId), sourceNamespaceId))
            .build());
    var job = variantJob(sourceNamespaceId);
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    var streamSessionId = fromProto(job.getStreamSessionId());

    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setJobAttemptCompleted(
                JobAttemptCompleted.newBuilder().setJobAttemptId(toProto(UUID.randomUUID())))
            .build());
    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setJobAttemptStopped(
                JobAttemptStopped.newBuilder().setJobAttemptId(toProto(UUID.randomUUID())))
            .build());

    assertThat(sessions.hasConnectedWorker(sourceNamespaceId)).isTrue();
    assertThat(sessions.isRunning(reg(streamSessionId), job.getVariant().getVariantLabel()))
        .isTrue();
    assertThat(sessions.availableSlots(sourceNamespaceId)).isZero();
  }

  // ADR 0052: a request that the completion wakes must find the short copy that it showed.
  @Test
  @DisplayName(
      "Should publish the completion with the job attempt's start while the attempt still runs"
          + " when its worker reports it completed")
  void shouldPublishTheCompletionWithItsStartWhileTheAttemptStillRunsWhenItsWorkerReportsIt()
      throws Exception {
    var runningAtCompletion = new ArrayList<Boolean>();
    var completions = new ArrayList<JobAttemptCompletedEvent>();
    var sessionsHolder = new AtomicReference<WorkerSessions>();
    var listener =
        InProcessListener.serving(
            InProcessListener.defaultSessions()
                .eventPublisher(event -> {
                  if (event instanceof JobAttemptCompletedEvent completion) {
                    completions.add(completion);
                    runningAtCompletion.add(
                        sessionsHolder
                            .get()
                            .isRunning(completion.registration(), completion.variantLabel()));
                  }
                }));
    var sessions = listener.sessions();
    sessionsHolder.set(sessions);
    var service = listener.service();
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var session = workerSession(service, workerId, new IgnoringResponseObserver());
    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setRegistration(registration(worker(workerId), sourceNamespaceId))
            .build());
    var job =
        variantJob(sourceNamespaceId).toBuilder()
            .setExecution(TranscodeExecution.newBuilder().setStartSequenceNumber(7))
            .build();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();

    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setJobAttemptCompleted(
                JobAttemptCompleted.newBuilder().setJobAttemptId(job.getJobAttemptId()))
            .build());

    assertThat(completions)
        .containsExactly(
            JobAttemptCompletedEvent.builder()
                .registration(reg(fromProto(job.getStreamSessionId())))
                .jobAttemptId(fromProto(job.getJobAttemptId()))
                .variantLabel(job.getVariant().getVariantLabel())
                .startSequenceNumber(7)
                .build());
    assertThat(runningAtCompletion).containsExactly(true);
    assertThat(
            sessions.isRunning(
                reg(fromProto(job.getStreamSessionId())), job.getVariant().getVariantLabel()))
        .isFalse();
  }

  @Test
  @DisplayName(
      "Should wake the session's held audio rendition requests after publishing a completion when"
          + " a seek stopped the job attempt during the publication")
  void shouldWakeHeldAudioRenditionRequestsAfterACompletionWhenASeekStoppedTheAttemptDuringIt()
      throws Exception {
    var heldAfterTheSeek = new AtomicReference<HeldSegmentRequests.Wake>();
    var sessionsHolder = new AtomicReference<WorkerSessions>();
    var listener =
        InProcessListener.serving(
            InProcessListener.defaultSessions()
                .eventPublisher(event -> {
                  if (event instanceof JobAttemptCompletedEvent completion) {
                    sessionsHolder
                        .get()
                        .stopVariant(
                            completion.registration(),
                            completion.variantLabel(),
                            completion.jobAttemptId());
                    heldAfterTheSeek.set(
                        sessionsHolder
                            .get()
                            .heldSegmentRequests()
                            .nextAudioRenditionWake(completion.registration(), 2));
                  }
                }));
    var sessions = listener.sessions();
    sessionsHolder.set(sessions);
    var service = listener.service();
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var session =
        workerSession(service, workerId, new CollectingResponseObserver(new ArrayList<>()));
    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setRegistration(registration(worker(workerId), sourceNamespaceId))
            .build());
    var job = variantJob(sourceNamespaceId);
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();

    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setJobAttemptCompleted(
                JobAttemptCompleted.newBuilder().setJobAttemptId(job.getJobAttemptId()))
            .build());

    try (var wake = heldAfterTheSeek.get()) {
      assertThat(wake.await(Duration.ZERO)).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should publish where the source ended early when a worker reports it with the completion")
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  void shouldPublishWhereTheSourceEndedEarlyWhenAWorkerReportsItWithTheCompletion()
      throws Exception {
    var events = new CapturingEventPublisher();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().eventPublisher(events));
    var sessions = listener.sessions();
    var service = listener.service();
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var session = workerSession(service, workerId, new IgnoringResponseObserver());
    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setRegistration(registration(worker(workerId), sourceNamespaceId))
            .build());
    var job = variantJob(sourceNamespaceId);
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();

    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setJobAttemptCompleted(
                JobAttemptCompleted.newBuilder()
                    .setJobAttemptId(job.getJobAttemptId())
                    .setSourceEndedEarly(
                        com.streamarr.transcode.v1.SourceEndedEarly.newBuilder()
                            .setLastSegmentWithSourceMedia(10)
                            .addStreamIndexesWithMediaAfterLastSegment(1)))
            .build());

    assertThat(events.getEventsOfType(JobAttemptCompletedEvent.class))
        .singleElement()
        .extracting(JobAttemptCompletedEvent::sourceEndedEarly)
        .isEqualTo(Optional.of(new SourceEndedEarly(10, List.of(1))));
  }

  @Test
  @DisplayName(
      "Should publish each well-formed stream end when a worker reports the ends with the"
          + " completion")
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  void shouldPublishEachWellFormedStreamEndWhenAWorkerReportsTheEndsWithTheCompletion()
      throws Exception {
    var events = new CapturingEventPublisher();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().eventPublisher(events));
    var sessions = listener.sessions();
    var service = listener.service();
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var session = workerSession(service, workerId, new IgnoringResponseObserver());
    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setRegistration(registration(worker(workerId), sourceNamespaceId))
            .build());
    var job = variantJob(sourceNamespaceId);
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();

    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setJobAttemptCompleted(
                JobAttemptCompleted.newBuilder()
                    .setJobAttemptId(job.getJobAttemptId())
                    .addStreamEnds(streamEnd(0, Duration.ofSeconds(64, 1)))
                    .addStreamEnds(streamEnd(1, Duration.ofMillis(84_021)))
                    .addStreamEnds(streamEnd(2, Duration.ofSeconds(-1)))
                    .addStreamEnds(
                        streamEnd(3, Duration.ofSeconds(5)).toBuilder()
                            .setEndTime(
                                com.google.protobuf.Duration.newBuilder()
                                    .setSeconds(5)
                                    .setNanos(1_000_000_000)))
                    .addStreamEnds(
                        com.streamarr.transcode.v1.SourceStreamEnd.newBuilder().setStreamIndex(4))
                    .addStreamEnds(
                        streamEnd(5, Duration.ofSeconds(5)).toBuilder().clearStreamIndex()))
            .build());

    assertThat(events.getEventsOfType(JobAttemptCompletedEvent.class))
        .singleElement()
        .extracting(JobAttemptCompletedEvent::streamEnds)
        .isEqualTo(
            List.of(
                new SourceStreamEnd(0, Duration.ofSeconds(64, 1)),
                new SourceStreamEnd(1, Duration.ofMillis(84_021))));
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.streamarr.transcode.v1.SourceStreamEnd streamEnd(int index, Duration end) {
    return com.streamarr.transcode.v1.SourceStreamEnd.newBuilder()
        .setStreamIndex(index)
        .setEndTime(
            com.google.protobuf.Duration.newBuilder()
                .setSeconds(end.getSeconds())
                .setNanos(end.getNano()))
        .build();
  }

  @Test
  @DisplayName(
      "Should publish no completion when a worker reports the completion of a job attempt that"
          + " the server stopped")
  void shouldPublishNoCompletionWhenAWorkerReportsTheCompletionOfAJobAttemptThatTheServerStopped()
      throws Exception {
    var events = new CapturingEventPublisher();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().eventPublisher(events));
    var sessions = listener.sessions();
    var service = listener.service();
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var session =
        workerSession(
            service, workerId, new CollectingResponseObserver(new CopyOnWriteArrayList<>()));
    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setRegistration(registration(worker(workerId), sourceNamespaceId))
            .build());
    var job = variantJob(sourceNamespaceId);
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    assertThat(
            sessions.stopVariant(
                reg(fromProto(job.getStreamSessionId())),
                job.getVariant().getVariantLabel(),
                fromProto(job.getJobAttemptId())))
        .isTrue();

    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setJobAttemptCompleted(
                JobAttemptCompleted.newBuilder().setJobAttemptId(job.getJobAttemptId()))
            .build());

    assertThat(events.getEventsOfType(JobAttemptCompletedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should count no unknown job attempt report when a worker reports the end of a job attempt"
          + " that the server stopped")
  void shouldCountNoUnknownJobAttemptReportWhenWorkerReportsEndOfJobAttemptThatServerStopped()
      throws Exception {
    var meterRegistry = new SimpleMeterRegistry();
    var started = startedEncode(meterRegistry);
    var job = started.job();
    assertThat(
            started
                .sessions()
                .stopVariant(
                    reg(fromProto(job.getStreamSessionId())),
                    job.getVariant().getVariantLabel(),
                    fromProto(job.getJobAttemptId())))
        .isTrue();

    started
        .session()
        .onNext(
            EstablishWorkerSessionRequest.newBuilder()
                .setJobAttemptStopped(
                    JobAttemptStopped.newBuilder().setJobAttemptId(job.getJobAttemptId()))
                .build());

    assertThat(meterRegistry.get(UNKNOWN_JOB_ATTEMPT_REPORTS_METRIC).counter().count()).isZero();
  }

  @Test
  @DisplayName(
      "Should count an unknown job attempt report when a worker reports the end of a job attempt"
          + " that the server neither runs nor stopped")
  void
      shouldCountUnknownJobAttemptReportWhenWorkerReportsEndOfJobAttemptServerNeitherRunsNorStopped()
          throws Exception {
    var meterRegistry = new SimpleMeterRegistry();
    var started = startedEncode(meterRegistry);
    var job = started.job();
    started
        .sessions()
        .stopVariant(
            reg(fromProto(job.getStreamSessionId())),
            job.getVariant().getVariantLabel(),
            fromProto(job.getJobAttemptId()));
    var stopReport =
        EstablishWorkerSessionRequest.newBuilder()
            .setJobAttemptStopped(
                JobAttemptStopped.newBuilder().setJobAttemptId(job.getJobAttemptId()))
            .build();
    started.session().onNext(stopReport);

    started.session().onNext(stopReport);
    started
        .session()
        .onNext(
            EstablishWorkerSessionRequest.newBuilder()
                .setJobAttemptCompleted(
                    JobAttemptCompleted.newBuilder().setJobAttemptId(toProto(UUID.randomUUID())))
                .build());

    assertThat(meterRegistry.get(UNKNOWN_JOB_ATTEMPT_REPORTS_METRIC).counter().count())
        .isEqualTo(2);
  }

  @Test
  @DisplayName(
      "Should count no unknown job attempt report when a worker reports the failure of a job"
          + " attempt that the server stopped")
  void shouldCountNoUnknownJobAttemptReportWhenWorkerReportsFailureOfJobAttemptThatServerStopped()
      throws Exception {
    var meterRegistry = new SimpleMeterRegistry();
    var started = startedEncode(meterRegistry);
    var job = started.job();
    assertThat(
            started
                .sessions()
                .stopVariant(
                    reg(fromProto(job.getStreamSessionId())),
                    job.getVariant().getVariantLabel(),
                    fromProto(job.getJobAttemptId())))
        .isTrue();

    started.session().onNext(failureReport(job.getJobAttemptId()));

    assertThat(meterRegistry.get(UNKNOWN_JOB_ATTEMPT_REPORTS_METRIC).counter().count()).isZero();
  }

  @Test
  @DisplayName(
      "Should count an unknown job attempt report when a worker reports the failure of a job"
          + " attempt that the server neither runs nor stopped")
  void
      shouldCountUnknownJobAttemptReportWhenWorkerReportsFailureOfJobAttemptServerNeitherRunsNorStopped()
          throws Exception {
    var meterRegistry = new SimpleMeterRegistry();
    var started = startedEncode(meterRegistry);
    var job = started.job();
    started
        .sessions()
        .stopVariant(
            reg(fromProto(job.getStreamSessionId())),
            job.getVariant().getVariantLabel(),
            fromProto(job.getJobAttemptId()));
    var failureReport = failureReport(job.getJobAttemptId());
    started.session().onNext(failureReport);

    started.session().onNext(failureReport);
    started.session().onNext(failureReport(toProto(UUID.randomUUID())));

    assertThat(meterRegistry.get(UNKNOWN_JOB_ATTEMPT_REPORTS_METRIC).counter().count())
        .isEqualTo(2);
  }

  @Test
  @DisplayName(
      "Should keep the replacement running and the stream session playable when a worker"
          + " reports an output mismatch for a job attempt that the server stopped")
  void
      shouldKeepReplacementRunningAndSessionPlayableWhenWorkerReportsOutputMismatchForStoppedJobAttempt()
          throws Exception {
    var started = startedEncode(new SimpleMeterRegistry());
    var job = started.job();
    var streamSessionId = fromProto(job.getStreamSessionId());
    started
        .sessions()
        .stopVariant(
            reg(streamSessionId),
            job.getVariant().getVariantLabel(),
            fromProto(job.getJobAttemptId()));
    var replacement = job.toBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build();
    assertThat(started.sessions().dispatch(registered(replacement), Optional.empty())).isPresent();

    started
        .session()
        .onNext(
            EstablishWorkerSessionRequest.newBuilder()
                .setJobAttemptFailed(
                    JobAttemptFailed.newBuilder()
                        .setJobAttemptId(job.getJobAttemptId())
                        .setFailure(JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH))
                .build());

    assertThat(started.isRunning()).isTrue();
    assertThat(started.sessions().terminalFailure(reg(streamSessionId))).isEmpty();
  }

  @Test
  @DisplayName(
      "Should name the worker that refused a copy when the worker reports that its copy cap is"
          + " reached")
  void shouldNameTheWorkerThatRefusedACopyWhenTheWorkerReportsThatItsCopyCapIsReached()
      throws Exception {
    var started = startedJob(streamCopyDecision());
    var attemptId = started.job().getJobAttemptId();

    started.session().onNext(failureReport(attemptId, JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED));

    assertThat(started.refusedCopyStart())
        .contains(new ExecutionTargetId(started.workerSessionId().toString()));
  }

  @Test
  @DisplayName("Should name no refusing worker when a copy fails to start below the copy cap")
  void shouldNameNoRefusingWorkerWhenACopyFailsToStartBelowTheCopyCap() throws Exception {
    var started = startedJob(streamCopyDecision());
    var attemptId = started.job().getJobAttemptId();

    started.session().onNext(failureReport(attemptId, JOB_ATTEMPT_FAILURE_STARTUP_FAILED));

    assertThat(started.isRunning()).isFalse();
    assertThat(started.refusedCopyStart()).isEmpty();
  }

  @Test
  @DisplayName("Should name no refusing worker when a worker reports a full copy cap for an encode")
  void shouldNameNoRefusingWorkerWhenAWorkerReportsAFullCopyCapForAnEncode() throws Exception {
    var started = startedEncode(new SimpleMeterRegistry());
    var attemptId = started.job().getJobAttemptId();

    started.session().onNext(failureReport(attemptId, JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED));

    assertThat(started.isRunning()).isFalse();
    assertThat(started.refusedCopyStart()).isEmpty();
  }

  @Test
  @DisplayName("Should name no refusing worker when a copy fails after it started")
  void shouldNameNoRefusingWorkerWhenACopyFailsAfterItStarted() throws Exception {
    var started = startedJob(streamCopyDecision());
    var attemptId = started.job().getJobAttemptId();

    started.session().onNext(failureReport(attemptId, JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED));

    assertThat(started.isRunning()).isFalse();
    assertThat(started.refusedCopyStart()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep ordinary recovery when an older worker reports the retired copied audio failure")
  void shouldKeepOrdinaryRecoveryWhenAnOlderWorkerReportsTheRetiredCopiedAudioFailure()
      throws Exception {
    var started = startedJob(streamCopyDecision());
    var job = started.job();
    var retiredCopiedAudioFailure = 11;

    started
        .session()
        .onNext(
            EstablishWorkerSessionRequest.newBuilder()
                .setJobAttemptFailed(
                    JobAttemptFailed.newBuilder()
                        .setJobAttemptId(job.getJobAttemptId())
                        .setFailureValue(retiredCopiedAudioFailure))
                .build());

    assertThat(started.isRunning()).isFalse();
    assertThat(started.sessions().terminalFailure(reg(fromProto(job.getStreamSessionId()))))
        .isEmpty();
    assertThat(started.refusedCopyStart()).isEmpty();
  }

  @Test
  @DisplayName("Should forget the worker that refused a copy when its stream session ends")
  void shouldForgetTheWorkerThatRefusedACopyWhenItsStreamSessionEnds() throws Exception {
    var started = startedJob(streamCopyDecision());
    var attemptId = started.job().getJobAttemptId();
    started.session().onNext(failureReport(attemptId, JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED));
    assertThat(started.refusedCopyStart()).isPresent();

    started
        .sessions()
        .stopStreamSessionAndForgetFailures(reg(fromProto(started.job().getStreamSessionId())));

    assertThat(started.refusedCopyStart()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should name the worker that refused an encode once when the worker reports that it runs its"
          + " maximum number of encodes")
  void shouldNameTheWorkerThatRefusedAnEncodeOnceWhenTheWorkerReportsItRunsItsMaximumEncodes()
      throws Exception {
    var started = startedEncode(new SimpleMeterRegistry());
    var attemptId = started.job().getJobAttemptId();

    started.session().onNext(failureReport(attemptId, JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED));

    assertThat(started.isRunning()).isFalse();
    assertThat(
            started.sessions().terminalFailure(reg(fromProto(started.job().getStreamSessionId()))))
        .isEmpty();
    assertThat(started.takeStartRefusedAsFull())
        .contains(new ExecutionTargetId(started.workerSessionId().toString()));
    assertThat(started.takeStartRefusedAsFull()).isEmpty();
  }

  @Test
  @DisplayName("Should forget the worker that refused an encode when its stream session ends")
  void shouldForgetTheWorkerThatRefusedAnEncodeWhenItsStreamSessionEnds() throws Exception {
    var started = startedEncode(new SimpleMeterRegistry());
    var attemptId = started.job().getJobAttemptId();
    started.session().onNext(failureReport(attemptId, JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED));

    started
        .sessions()
        .stopStreamSessionAndForgetFailures(reg(fromProto(started.job().getStreamSessionId())));

    assertThat(started.takeStartRefusedAsFull()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep the established session and its running job when a worker repeats"
          + " registration")
  void shouldKeepEstablishedSessionAndRunningJobWhenWorkerRepeatsRegistration() throws Exception {
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var service = listener.service();
    var session = workerSession(service, workerId, new IgnoringResponseObserver());
    var registration =
        EstablishWorkerSessionRequest.newBuilder()
            .setRegistration(registration(worker(workerId), sourceNamespaceId))
            .build();
    session.onNext(registration);
    var job = variantJob(sourceNamespaceId);
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    var streamSessionId = fromProto(job.getStreamSessionId());
    var establishedWorkers =
        sessions.eligibleWorkers(sourceNamespaceId, streamCopyDecision(), Optional.empty());

    session.onNext(registration);

    // A re-registration would mint a new worker session and abandon the job it was running.
    assertThat(sessions.eligibleWorkers(sourceNamespaceId, streamCopyDecision(), Optional.empty()))
        .isEqualTo(establishedWorkers);
    assertThat(sessions.isRunning(reg(streamSessionId), job.getVariant().getVariantLabel()))
        .isTrue();
  }

  @Test
  @DisplayName("Should reject a registration when it advertises two encoders for one codec family")
  void shouldRejectRegistrationWhenItAdvertisesTwoEncodersForOneCodecFamily() throws Exception {
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var service = listener.service();
    var responses = new TerminalErrorObserver();
    var session = workerSession(service, workerId, responses);
    var registration = registration(worker(workerId), sourceNamespaceId).toBuilder();
    registration
        .getCapabilitiesBuilder()
        .addVideoEncoders(hardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc"))
        .addVideoEncoders(LIBX264);

    session.onNext(
        EstablishWorkerSessionRequest.newBuilder().setRegistration(registration).build());

    assertThat(responses.error).isNotNull();
    assertThat(Status.fromThrowable(responses.error).getCode())
        .isEqualTo(Status.Code.INVALID_ARGUMENT);
    assertThat(sessions.hasConnectedWorker(sourceNamespaceId)).isFalse();
  }

  @Test
  @DisplayName(
      "Should reject a registration when it lists two software encoders for one codec family")
  void shouldRejectRegistrationWhenItListsTwoSoftwareEncodersForOneCodecFamily() throws Exception {
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var service = listener.service();
    var responses = new TerminalErrorObserver();
    var session = workerSession(service, workerId, responses);
    var registration = registration(worker(workerId), sourceNamespaceId).toBuilder();
    registration
        .getCapabilitiesBuilder()
        .addSoftwareVideoEncoders(LIBX264)
        .addSoftwareVideoEncoders(
            softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "x264"));

    session.onNext(
        EstablishWorkerSessionRequest.newBuilder().setRegistration(registration).build());

    assertThat(Status.fromThrowable(responses.error).getCode())
        .isEqualTo(Status.Code.INVALID_ARGUMENT);
    assertThat(sessions.hasConnectedWorker(sourceNamespaceId)).isFalse();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(ReportedEncoderBackend.class)
  @DisplayName(
      "Should stop a job attempt when its start report names an encoder backend other than the pinned one")
  void shouldStopJobAttemptWhenItsStartReportNamesEncoderBackendOtherThanPinnedOne(
      ReportedEncoderBackend reported) throws Exception {
    var meterRegistry = new SimpleMeterRegistry();
    var started = startedEncode(meterRegistry);

    started.session().onNext(jobAttemptStarted(started.job(), reported.backend()));

    assertThat(started.isRunning()).isFalse();
    assertThat(started.responses())
        .filteredOn(EstablishWorkerSessionResponse::hasStopVariant)
        .singleElement()
        .extracting(response -> response.getStopVariant().getJobAttemptId())
        .isEqualTo(started.job().getJobAttemptId());
    assertThat(meterRegistry.get(ENCODER_BACKEND_MISMATCH_METRIC).counter().count()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should send no further encode of the codec family to a worker when its start"
          + " report named another encoder backend")
  void
      shouldSendNoFurtherEncodeOfTheCodecFamilyToAWorkerWhenItsStartReportNamedAnotherEncoderBackend()
          throws Exception {
    var started = startedEncode(new SimpleMeterRegistry());
    var nextEncode =
        started.job().toBuilder()
            .setStreamSessionId(toProto(UUID.randomUUID()))
            .setJobAttemptId(toProto(UUID.randomUUID()))
            .build();

    started
        .session()
        .onNext(jobAttemptStarted(started.job(), ReportedEncoderBackend.DIFFERENT.backend()));

    assertThat(started.sessions().dispatch(registered(nextEncode), Optional.empty())).isEmpty();
    assertThat(started.responses()).noneMatch(response -> isStartOf(response, nextEncode));
  }

  @Test
  @DisplayName(
      "Should store no initialization segment that an encode attempt uploads before its start report names another encoder backend")
  void
      shouldStoreNoInitializationSegmentThatEncodeAttemptUploadsBeforeItsStartReportNamesAnotherBackend()
          throws Exception {
    var started =
        startedEncode(
            WorkerSessionServerConfiguration.builder()
                .startReportTimeout(Duration.ofMillis(100))
                .build(),
            new SimpleMeterRegistry());
    var response = new RecordingUploadResponseObserver();

    started.uploadInitializationSegment(response);
    started
        .session()
        .onNext(jobAttemptStarted(started.job(), ReportedEncoderBackend.DIFFERENT.backend()));

    assertThat(response.error()).isNotNull();
    assertThat(Status.fromThrowable(response.error()).getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(started.hasStoredInitializationSegment()).isFalse();
    assertThat(started.isRunning()).isFalse();
  }

  @Test
  @DisplayName(
      "Should report the worker's missing encoder until it reconnects with that encoder and drop the report when it disconnects")
  void
      shouldReportWorkersMissingEncoderUntilItReconnectsWithThatEncoderAndDropReportWhenItDisconnects()
          throws Exception {
    var meterRegistry = new SimpleMeterRegistry();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().meterRegistry(meterRegistry));
    var service = listener.service();
    var workerId = UUID.randomUUID();
    var registration = registration(worker(workerId), UUID.randomUUID()).toBuilder();
    registration.getCapabilitiesBuilder().addVideoEncoders(LIBX264);
    workerSession(service, workerId, new TerminalErrorObserver())
        .onNext(EstablishWorkerSessionRequest.newBuilder().setRegistration(registration).build());
    var missingAv1 = missingEncoder(meterRegistry, workerId, "av1");

    registration
        .getCapabilitiesBuilder()
        .addVideoEncoders(softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "libsvtav1"));
    var reconnected = workerSession(service, workerId, new IgnoringResponseObserver());
    reconnected.onNext(
        EstablishWorkerSessionRequest.newBuilder().setRegistration(registration).build());
    var missingAv1AfterReconnect = missingEncoder(meterRegistry, workerId, "av1");
    reconnected.onError(Status.CANCELLED.asRuntimeException());

    assertThat(missingAv1).isEqualTo(1);
    assertThat(missingAv1AfterReconnect).isZero();
    assertThat(meterRegistry.find(MISSING_ENCODER_METRIC).gauges()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should report the codec family as missing once a start report withdraws the worker's encoder for it")
  void shouldReportCodecFamilyAsMissingOnceStartReportWithdrawsWorkersEncoderForIt()
      throws Exception {
    var meterRegistry = new SimpleMeterRegistry();
    var started = startedEncode(meterRegistry);
    var workerId = fromProto(started.worker().getWorkerId());
    var missingH264BeforeReport = missingEncoder(meterRegistry, workerId, "h264");

    started
        .session()
        .onNext(jobAttemptStarted(started.job(), ReportedEncoderBackend.DIFFERENT.backend()));

    assertThat(missingH264BeforeReport).isZero();
    assertThat(missingEncoder(meterRegistry, workerId, "h264")).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should report H.264 as missing when the worker's H.264 encoder is hardware without keyframe verification")
  void shouldReportH264AsMissingWhenWorkersH264EncoderIsHardwareWithoutKeyframeVerification()
      throws Exception {
    var missingH264 =
        missingH264AfterRegistering(
            hardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc"));

    assertThat(missingH264).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should report no missing H.264 when the worker's H.264 encoder is keyframe-verified hardware")
  void shouldReportNoMissingH264WhenWorkersH264EncoderIsKeyframeVerifiedHardware()
      throws Exception {
    var missingH264 =
        missingH264AfterRegistering(
            keyframeVerifiedHardwareEncoder(
                VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc"));

    assertThat(missingH264).isZero();
  }

  private static double missingH264AfterRegistering(WorkerVerifiedVideoEncoder h264Encoder)
      throws Exception {
    var meterRegistry = new SimpleMeterRegistry();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().meterRegistry(meterRegistry));
    var service = listener.service();
    var workerId = UUID.randomUUID();
    var registration = registration(worker(workerId), UUID.randomUUID()).toBuilder();
    registration
        .getCapabilitiesBuilder()
        .addVideoEncoders(h264Encoder)
        .addVideoEncoders(softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "libsvtav1"));
    workerSession(service, workerId, new IgnoringResponseObserver())
        .onNext(EstablishWorkerSessionRequest.newBuilder().setRegistration(registration).build());
    return missingEncoder(meterRegistry, workerId, "h264");
  }

  @Test
  @DisplayName(
      "Should report a worker's verified codec families when every playback slot of that worker is busy")
  void shouldReportWorkersVerifiedCodecFamiliesWhenEveryPlaybackSlotOfThatWorkerIsBusy()
      throws Exception {
    // The started encode holds the worker's only playback slot.
    var started = startedEncode(new SimpleMeterRegistry());
    var workerId = fromProto(started.worker().getWorkerId());

    var workers =
        started.sessions().verifiedVideoCodecFamiliesByWorker(started.sourceNamespaceId());

    assertThat(started.isRunning()).isTrue();
    assertThat(workers).containsExactly(new WorkerVerifiedCodecFamilies(workerId, Set.of("h264")));
  }

  private static double missingEncoder(
      SimpleMeterRegistry meterRegistry, UUID workerId, String codecFamily) {
    return meterRegistry
        .get(MISSING_ENCODER_METRIC)
        .tag("worker", workerId.toString())
        .tag("codec_family", codecFamily)
        .gauge()
        .value();
  }

  @Test
  @DisplayName(
      "Should keep a job attempt running when its start report names the pinned encoder backend")
  void shouldKeepJobAttemptRunningWhenItsStartReportNamesPinnedEncoderBackend() throws Exception {
    var meterRegistry = new SimpleMeterRegistry();
    var started = startedEncode(meterRegistry);

    started.session().onNext(jobAttemptStarted(started.job(), Optional.of(LIBX264.getBackend())));

    assertThat(started.isRunning()).isTrue();
    assertThat(meterRegistry.get(ENCODER_BACKEND_MISMATCH_METRIC).counter().count()).isZero();
  }

  @Test
  @DisplayName("Should keep a stream copy running when its start report names no encoder backend")
  void shouldKeepStreamCopyRunningWhenItsStartReportNamesNoEncoderBackend() throws Exception {
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var service = listener.service();
    var session = workerSession(service, workerId, new IgnoringResponseObserver());
    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setRegistration(registration(worker(workerId), sourceNamespaceId))
            .build());
    var job = variantJob(sourceNamespaceId).toBuilder().setDecision(streamCopyDecision()).build();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();

    session.onNext(jobAttemptStarted(job, Optional.empty()));

    assertThat(
            sessions.isRunning(
                reg(fromProto(job.getStreamSessionId())), job.getVariant().getVariantLabel()))
        .isTrue();
  }

  @Test
  @DisplayName("Should reject an upload when no authenticated worker identity is present")
  void shouldRejectUploadWhenNoAuthenticatedWorkerIdentityIsPresent() {
    var service = InProcessListener.withDefaults().service();
    var response = new RecordingUploadResponseObserver();

    var rejectedUpload = service.uploadSegment(response);
    rejectedUpload.onNext(UploadSegmentRequest.getDefaultInstance());
    rejectedUpload.onError(Status.CANCELLED.asRuntimeException());
    rejectedUpload.onCompleted();

    assertThat(response.error()).isNotNull();
    assertThat(Status.fromThrowable(response.error()).getCode())
        .isEqualTo(Status.Code.UNAUTHENTICATED);
    assertThat(response.errorCount()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should reject an upload without the segment upload limit marker when the global concurrent"
          + " upload limit is exhausted")
  void
      shouldRejectUploadWithoutTheSegmentUploadLimitMarkerWhenGlobalConcurrentUploadLimitIsExhausted()
          throws Exception {
    var service = InProcessListener.withDefaults().service();
    var uploads = new ArrayList<StreamObserver<UploadSegmentRequest>>();
    // A distinct worker per upload, so the global ceiling is what rejects rather than any single
    // worker's allowance.
    for (var index = 0; index < 32; index++) {
      uploads.add(upload(service, UUID.randomUUID(), new RecordingUploadResponseObserver()));
    }
    var rejected = new RecordingUploadResponseObserver();

    var ignored = upload(service, UUID.randomUUID(), rejected);

    assertThat(rejected.error()).isNotNull();
    assertThat(Status.fromThrowable(rejected.error()).getCode())
        .isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    assertThat(statusDetails(rejected.error()))
        .noneMatch(detail -> detail.is(SegmentUploadLimitReached.class));
    ignored.onNext(UploadSegmentRequest.getDefaultInstance());
    ignored.onError(Status.CANCELLED.asRuntimeException());
    ignored.onCompleted();

    uploads.removeFirst().onError(Status.CANCELLED.asRuntimeException());
    var resumed = new RecordingUploadResponseObserver();
    var resumedUpload = upload(service, UUID.randomUUID(), resumed);

    assertThat(resumed.error()).isNull();
    resumedUpload.onError(Status.CANCELLED.asRuntimeException());
    resumedUpload.onNext(UploadSegmentRequest.getDefaultInstance());
    resumedUpload.onError(Status.CANCELLED.asRuntimeException());
    uploads.forEach(upload -> upload.onError(Status.CANCELLED.asRuntimeException()));
  }

  @Test
  @DisplayName(
      "Should admit as many uploads from a worker as its accepted session states and refuse one"
          + " more when the worker reaches that segment upload limit")
  void shouldAdmitAsManyUploadsAsTheAcceptedSessionStatesWhenTheWorkerReachesItsSegmentUploadLimit()
      throws Exception {
    var workerId = UUID.randomUUID();
    var service = InProcessListener.withDefaults().service();
    var responses = new ArrayList<EstablishWorkerSessionResponse>();
    var session = workerSession(service, workerId, new CollectingResponseObserver(responses));
    session.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setRegistration(registration(worker(workerId), UUID.randomUUID()))
            .build());
    var limit = responses.getFirst().getSessionAccepted().getSegmentUploadLimit();
    assertThat(limit).isPositive();
    var uploads = new ArrayList<StreamObserver<UploadSegmentRequest>>();
    var admitted = new ArrayList<RecordingUploadResponseObserver>();
    for (var index = 0; index < limit; index++) {
      var response = new RecordingUploadResponseObserver();
      uploads.add(upload(service, workerId, response));
      admitted.add(response);
    }

    var refused = new RecordingUploadResponseObserver();

    var excess = upload(service, workerId, refused);

    assertThat(admitted).allSatisfy(response -> assertThat(response.error()).isNull());
    assertThat(refused.error()).isNotNull();
    assertThat(Status.fromThrowable(refused.error()).getCode())
        .isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    excess.onError(Status.CANCELLED.asRuntimeException());
    uploads.forEach(upload -> upload.onError(Status.CANCELLED.asRuntimeException()));
  }

  @Test
  @DisplayName(
      "Should mark the refusal as the worker's segment upload limit when a worker opens one upload"
          + " more than that limit")
  void shouldMarkTheRefusalAsTheWorkersSegmentUploadLimitWhenWorkerOpensOneUploadMoreThanThatLimit()
      throws Exception {
    var workerId = UUID.randomUUID();
    var service = InProcessListener.withDefaults().service();
    var uploads = new ArrayList<StreamObserver<UploadSegmentRequest>>();
    for (var index = 0; index < SegmentUploadLimits.MAXIMUM_SEGMENT_UPLOADS_PER_WORKER; index++) {
      uploads.add(upload(service, workerId, new RecordingUploadResponseObserver()));
    }

    var refused = new RecordingUploadResponseObserver();

    var excess = upload(service, workerId, refused);

    assertThat(refused.error()).isNotNull();
    assertThat(Status.fromThrowable(refused.error()).getCode())
        .isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    assertThat(statusDetails(refused.error()))
        .singleElement()
        .matches(detail -> detail.is(SegmentUploadLimitReached.class));
    excess.onError(Status.CANCELLED.asRuntimeException());
    uploads.forEach(upload -> upload.onError(Status.CANCELLED.asRuntimeException()));
  }

  @Test
  @DisplayName(
      "Should reject an upload without the segment upload limit marker when the global declared"
          + " byte budget is exhausted")
  void shouldRejectUploadWithoutTheSegmentUploadLimitMarkerWhenGlobalDeclaredByteBudgetIsExhausted()
      throws Exception {
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var worker = worker(workerId);
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var workerSessionId =
        ReportingWorker.connect(
                listener, registration(worker, sourceNamespaceId), new IgnoringResponseObserver())
            .workerSessionId();
    var job = variantJob(sourceNamespaceId);
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    var service = listener.service();
    var metadata =
        metadataBuilder(workerSessionId, worker, job)
            .setContentLengthBytes(128L * 1024 * 1024)
            .build();
    var uploads = new ArrayList<StreamObserver<UploadSegmentRequest>>();
    for (var index = 0; index < 4; index++) {
      var response = new RecordingUploadResponseObserver();
      var upload = upload(service, workerId, response);
      upload.onNext(UploadSegmentRequest.newBuilder().setMetadata(metadata).build());
      assertThat(response.error()).isNull();
      uploads.add(upload);
    }
    var rejected = new RecordingUploadResponseObserver();
    var excess = upload(service, workerId, rejected);

    excess.onNext(UploadSegmentRequest.newBuilder().setMetadata(metadata).build());

    assertThat(rejected.error()).isNotNull();
    assertThat(Status.fromThrowable(rejected.error()).getCode())
        .isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    assertThat(statusDetails(rejected.error()))
        .noneMatch(detail -> detail.is(SegmentUploadLimitReached.class));

    uploads.removeFirst().onError(Status.CANCELLED.asRuntimeException());
    var resumed = new RecordingUploadResponseObserver();
    var resumedUpload = upload(service, workerId, resumed);
    resumedUpload.onNext(UploadSegmentRequest.newBuilder().setMetadata(metadata).build());

    assertThat(resumed.error()).isNull();
    resumedUpload.onError(Status.CANCELLED.asRuntimeException());
    uploads.forEach(upload -> upload.onError(Status.CANCELLED.asRuntimeException()));
  }

  @ParameterizedTest
  @ValueSource(ints = {64 * 1024 + 4096, 16 * 1024 * 1024 + 1, 128 * 1024 * 1024})
  @DisplayName("Should preserve every byte when a segment arrives in multiple frames")
  void shouldPreserveEveryByteWhenSegmentArrivesInMultipleFrames(int segmentBytes)
      throws Exception {
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var worker = worker(workerId);
    var segmentStore = new FakeSegmentStore();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().segmentStore(segmentStore));
    var sessions = listener.sessions();
    var workerSessionId =
        ReportingWorker.connect(
                listener, registration(worker, sourceNamespaceId), new IgnoringResponseObserver())
            .workerSessionId();
    var job = variantJob(sourceNamespaceId);
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    var service = listener.service();
    var response = new SuccessfulUploadResponseObserver();
    var segmentData = new byte[segmentBytes];
    Arrays.fill(segmentData, (byte) 1);
    Arrays.fill(segmentData, segmentBytes - 4096, segmentBytes, (byte) 2);
    var upload = upload(service, workerId, response);

    upload.onNext(
        UploadSegmentRequest.newBuilder()
            .setMetadata(
                metadataBuilder(workerSessionId, worker, job)
                    .setContentLengthBytes(segmentData.length))
            .build());
    for (var offset = 0; offset < segmentBytes; offset += 64 * 1024) {
      var length = Math.min(64 * 1024, segmentBytes - offset);
      upload.onNext(
          UploadSegmentRequest.newBuilder()
              .setData(ByteString.copyFrom(segmentData, offset, length))
              .build());
    }

    upload.onCompleted();

    assertThat(response.error()).isNull();
    assertThat(response.completed()).isTrue();
    assertThat(response.response().getAcceptedLengthBytes()).isEqualTo(segmentData.length);
    assertThat(
            StoredSegments.bytes(
                segmentStore,
                fromProto(job.getStreamSessionId()),
                job.getVariant().getVariantLabel() + "/segment0.m4s"))
        .isEqualTo(segmentData);
  }

  @Test
  @DisplayName("Should leave no file behind when the worker abandons an upload part-way")
  void shouldLeaveNoFileBehindWhenWorkerAbandonsUploadPartWay(@TempDir Path segmentFolder)
      throws Exception {
    var segmentStore = new LocalSegmentStore(segmentFolder);
    var started = startedUpload(segmentStore, new RecordingUploadResponseObserver(), 8);
    started.upload().onNext(dataFrame(new byte[] {1, 2, 3, 4}));

    started.upload().onError(Status.CANCELLED.asRuntimeException());

    assertThat(segmentFolder).isEmptyDirectory();
    assertThat(segmentStore.segmentExists(reg(started.streamSessionId()), started.segmentName()))
        .isFalse();
  }

  @Test
  @DisplayName("Should leave no file behind when an upload sends more bytes than it declared")
  void shouldLeaveNoFileBehindWhenUploadSendsMoreBytesThanItDeclared(@TempDir Path segmentFolder)
      throws Exception {
    var response = new RecordingUploadResponseObserver();
    var started = startedUpload(new LocalSegmentStore(segmentFolder), response, 4);
    started.upload().onNext(dataFrame(new byte[] {1, 2, 3}));

    started.upload().onNext(dataFrame(new byte[] {4, 5}));

    assertThat(Status.fromThrowable(response.error()).getCode())
        .isEqualTo(Status.Code.INVALID_ARGUMENT);
    assertThat(segmentFolder).isEmptyDirectory();
  }

  @Test
  @DisplayName(
      "Should reject an upload once when it sends more bytes than it declared and its temporary"
          + " file cannot be discarded")
  void
      shouldRejectUploadOnceWhenItSendsMoreBytesThanItDeclaredAndItsTemporaryFileCannotBeDiscarded()
          throws Exception {
    var response = new RecordingUploadResponseObserver();
    var started = startedUpload(new CloseFailingSegmentStore(), response, 4);
    started.upload().onNext(dataFrame(new byte[] {1, 2, 3}));

    started.upload().onNext(dataFrame(new byte[] {4, 5}));

    assertThat(response.errorCount()).isEqualTo(1);
    assertThat(Status.fromThrowable(response.error()).getCode())
        .isEqualTo(Status.Code.INVALID_ARGUMENT);
    assertThat(uploadDiscardFailures(started.meterRegistry())).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should report one storage failure as the first data message arrives when an upload's bytes"
          + " cannot be written")
  void shouldReportOneStorageFailureAsTheFirstDataMessageArrivesWhenUploadsBytesCannotBeWritten()
      throws Exception {
    var response = new RecordingUploadResponseObserver();
    var started = startedUpload(new WriteFailingSegmentStore(), response, 4);

    started.upload().onNext(dataFrame(new byte[] {1, 2}));

    assertThat(response.errorCount()).isEqualTo(1);
    assertThat(Status.fromThrowable(response.error()).getCode()).isEqualTo(Status.Code.INTERNAL);
    started.upload().onNext(dataFrame(new byte[] {3, 4}));
    started.upload().onCompleted();
    assertThat(response.errorCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should report one storage failure when an upload's storage cannot be prepared")
  void shouldReportOneStorageFailureWhenUploadsStorageCannotBePrepared() throws Exception {
    var response = new RecordingUploadResponseObserver();
    var unpreparable =
        new FakeSegmentStore() {
          @Override
          public PreparedSegment prepareSegment(
              StreamSessionRegistration registration, String segmentName) {
            throw new IllegalStateException("Simulated storage outage");
          }
        };

    var started = startedUpload(unpreparable, response, 4);
    started.upload().onNext(dataFrame(new byte[] {1, 2, 3, 4}));
    started.upload().onCompleted();

    assertThat(response.errorCount()).isEqualTo(1);
    assertThat(Status.fromThrowable(response.error()).getCode()).isEqualTo(Status.Code.INTERNAL);
  }

  // An upload whose metadata, declaring the content length, has reached the server.
  private static StartedUpload startedUpload(
      SegmentStore segmentStore,
      StreamObserver<UploadSegmentResponse> response,
      int contentLengthBytes)
      throws Exception {
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var worker = worker(workerId);
    var meterRegistry = new SimpleMeterRegistry();
    var listener =
        InProcessListener.serving(
            InProcessListener.defaultSessions()
                .meterRegistry(meterRegistry)
                .segmentStore(segmentStore));
    var sessions = listener.sessions();
    var workerSessionId =
        ReportingWorker.connect(
                listener, registration(worker, sourceNamespaceId), new IgnoringResponseObserver())
            .workerSessionId();
    var job = variantJob(sourceNamespaceId);
    segmentStore.acceptSegmentsOf(registered(job).registration());
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    var upload = upload(listener.service(), workerId, response);
    upload.onNext(
        UploadSegmentRequest.newBuilder()
            .setMetadata(
                metadataBuilder(workerSessionId, worker, job)
                    .setContentLengthBytes(contentLengthBytes))
            .build());
    return StartedUpload.builder()
        .upload(upload)
        .streamSessionId(fromProto(job.getStreamSessionId()))
        .segmentName(job.getVariant().getVariantLabel() + "/segment0.m4s")
        .meterRegistry(meterRegistry)
        .build();
  }

  private static UploadSegmentRequest dataFrame(byte[] data) {
    return UploadSegmentRequest.newBuilder().setData(ByteString.copyFrom(data)).build();
  }

  private static double uploadDiscardFailures(SimpleMeterRegistry meterRegistry) {
    return meterRegistry
        .counter("streamarr.streaming.contained_failures", "operation", "segment_upload_discard")
        .count();
  }

  @Builder
  private record StartedUpload(
      StreamObserver<UploadSegmentRequest> upload,
      UUID streamSessionId,
      String segmentName,
      SimpleMeterRegistry meterRegistry) {}

  private static final class WriteFailingSegmentStore extends FakeSegmentStore {

    @Override
    public PreparedSegment prepareSegment(
        StreamSessionRegistration registration, String segmentName) {
      return new ForwardingPreparedSegment(super.prepareSegment(registration, segmentName)) {
        @Override
        public void append(ByteBuffer bytes) {
          throw new IllegalStateException("Simulated segment write failure");
        }
      };
    }
  }

  private static final class CloseFailingSegmentStore extends FakeSegmentStore {

    @Override
    public PreparedSegment prepareSegment(
        StreamSessionRegistration registration, String segmentName) {
      return failingOnClose(super.prepareSegment(registration, segmentName));
    }
  }

  private static SegmentStore.PreparedSegment failingOnClose(
      SegmentStore.PreparedSegment prepared) {
    return new ForwardingPreparedSegment(prepared) {
      @Override
      public void close() {
        prepared.close();
        throw new IllegalStateException("Simulated prepared segment cleanup failure");
      }
    };
  }

  @Test
  @DisplayName("Should reject an upload when ownership is lost before its data arrives")
  void shouldRejectUploadWhenOwnershipIsLostBeforeItsDataArrives() throws Exception {
    var segmentStore = new BlockingSegmentStore();

    var result = uploadThatLosesOwnership(segmentStore);

    assertThat(result.response().error()).isNotNull();
    assertThat(Status.fromThrowable(result.response().error()).getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(segmentStore.segmentExists(reg(result.streamSessionId()), result.segmentName()))
        .isFalse();
  }

  @Test
  @DisplayName("Should report one storage failure when rejected upload cleanup fails")
  void shouldReportOneStorageFailureWhenRejectedUploadCleanupFails() throws Exception {
    var segmentStore = new CloseFailingBlockingSegmentStore();

    var result = uploadThatLosesOwnership(segmentStore);

    assertThat(result.response().errorCount()).isEqualTo(1);
    assertThat(Status.fromThrowable(result.response().error()).getCode())
        .isEqualTo(Status.Code.INTERNAL);
    assertThat(uploadDiscardFailures(result.meterRegistry())).isEqualTo(1);
  }

  private static OwnershipLossResult uploadThatLosesOwnership(BlockingSegmentStore segmentStore)
      throws Exception {
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var worker = worker(workerId);
    var meterRegistry = new SimpleMeterRegistry();
    var listener =
        InProcessListener.serving(
            InProcessListener.defaultSessions()
                .meterRegistry(meterRegistry)
                .segmentStore(segmentStore));
    var sessions = listener.sessions();
    var reportingWorker =
        ReportingWorker.connect(
            listener, registration(worker, sourceNamespaceId), new IgnoringResponseObserver());
    var workerSessionId = reportingWorker.workerSessionId();
    var job = variantJob(sourceNamespaceId);
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    var service = listener.service();
    var response = new RecordingUploadResponseObserver();
    var segmentData = ByteString.copyFromUtf8("segment");
    var upload = upload(service, workerId, response);
    var metadata =
        UploadSegmentRequest.newBuilder()
            .setMetadata(
                metadataBuilder(workerSessionId, worker, job)
                    .setContentLengthBytes(segmentData.size()))
            .build();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var publication =
          executor.submit(() -> {
            upload.onNext(metadata);
            upload.onNext(UploadSegmentRequest.newBuilder().setData(segmentData).build());
            upload.onCompleted();
          });
      try {
        assertThat(segmentStore.awaitPreparation(Duration.ofSeconds(5))).isTrue();
        reportingWorker.disconnect();
        segmentStore.continuePreparation();
        publication.get(5, TimeUnit.SECONDS);
      } finally {
        segmentStore.continuePreparation();
      }
    }

    return OwnershipLossResult.builder()
        .response(response)
        .streamSessionId(fromProto(job.getStreamSessionId()))
        .segmentName(job.getVariant().getVariantLabel() + "/segment0.m4s")
        .meterRegistry(meterRegistry)
        .build();
  }

  @Builder
  private record OwnershipLossResult(
      RecordingUploadResponseObserver response,
      UUID streamSessionId,
      String segmentName,
      SimpleMeterRegistry meterRegistry) {}

  private enum ReportedEncoderBackend {
    DIFFERENT(
        Optional.of(
            hardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc").getBackend())),
    ABSENT(Optional.empty());

    private final Optional<VideoEncoderBackend> backend;

    ReportedEncoderBackend(Optional<VideoEncoderBackend> backend) {
      this.backend = backend;
    }

    private Optional<VideoEncoderBackend> backend() {
      return backend;
    }
  }

  private static StartedJob startedEncode(SimpleMeterRegistry meterRegistry) throws Exception {
    return startedEncode(WorkerSessionServerConfiguration.builder().build(), meterRegistry);
  }

  private static StartedJob startedEncode(
      WorkerSessionServerConfiguration configuration, SimpleMeterRegistry meterRegistry)
      throws Exception {
    return startedJob(configuration, meterRegistry, h264Encode());
  }

  private static TranscodeDecision h264Encode() {
    return TranscodeDecision.newBuilder()
        .setMode(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE)
        .setVideo(
            VideoDecision.newBuilder()
                .setMode(VideoMode.VIDEO_MODE_ENCODE)
                .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264))
        .build();
  }

  private static StartedJob startedJob(TranscodeDecision decision) throws Exception {
    return startedJob(
        WorkerSessionServerConfiguration.builder().build(), new SimpleMeterRegistry(), decision);
  }

  // Starts a job with the decision on a worker that encodes H.264 in software with one slot.
  private static StartedJob startedJob(
      WorkerSessionServerConfiguration configuration,
      SimpleMeterRegistry meterRegistry,
      TranscodeDecision decision)
      throws Exception {
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var segmentStore = new FakeSegmentStore();
    var listener =
        InProcessListener.serving(
            InProcessListener.defaultSessions()
                .configuration(configuration)
                .meterRegistry(meterRegistry)
                .segmentStore(segmentStore));
    var sessions = listener.sessions();
    var service = listener.service();
    var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var session = workerSession(service, workerId, new CollectingResponseObserver(responses));
    var registration = registration(worker(workerId), sourceNamespaceId).toBuilder();
    registration.getCapabilitiesBuilder().addVideoEncoders(LIBX264);
    session.onNext(
        EstablishWorkerSessionRequest.newBuilder().setRegistration(registration).build());
    var job = variantJob(sourceNamespaceId).toBuilder().setDecision(decision).build();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    return StartedJob.builder()
        .sessions(sessions)
        .service(service)
        .segmentStore(segmentStore)
        .worker(registration.getWorker())
        .sourceNamespaceId(sourceNamespaceId)
        .workerSessionId(fromProto(responses.getFirst().getSessionAccepted().getWorkerSessionId()))
        .session(session)
        .job(job)
        .responses(responses)
        .build();
  }

  @Builder
  private record StartedJob(
      WorkerSessions sessions,
      WorkerSessionGrpcService service,
      FakeSegmentStore segmentStore,
      WorkerIdentity worker,
      UUID sourceNamespaceId,
      UUID workerSessionId,
      StreamObserver<EstablishWorkerSessionRequest> session,
      VariantJob job,
      List<EstablishWorkerSessionResponse> responses) {

    private boolean isRunning() {
      return sessions.isRunning(
          reg(fromProto(job.getStreamSessionId())), job.getVariant().getVariantLabel());
    }

    private Optional<ExecutionTargetId> refusedCopyStart() {
      return sessions.refusedCopyStart(
          reg(fromProto(job.getStreamSessionId())), fromProto(job.getJobAttemptId()));
    }

    private Optional<ExecutionTargetId> takeStartRefusedAsFull() {
      return sessions.takeStartRefusedAsFull(
          reg(fromProto(job.getStreamSessionId())), fromProto(job.getJobAttemptId()));
    }

    private void uploadInitializationSegment(StreamObserver<UploadSegmentResponse> response)
        throws Exception {
      var segmentData = ByteString.copyFromUtf8("init");
      var upload = upload(service, fromProto(worker.getWorkerId()), response);
      upload.onNext(
          UploadSegmentRequest.newBuilder()
              .setMetadata(
                  metadataBuilder(workerSessionId, worker, job)
                      .setSegmentName(SegmentNames.INITIALIZATION_SEGMENT_NAME)
                      .setContentLengthBytes(segmentData.size()))
              .build());
      upload.onNext(UploadSegmentRequest.newBuilder().setData(segmentData).build());
      upload.onCompleted();
    }

    private boolean hasStoredInitializationSegment() {
      return segmentStore.segmentExists(
          reg(fromProto(job.getStreamSessionId())),
          job.getVariant().getVariantLabel() + "/" + SegmentNames.INITIALIZATION_SEGMENT_NAME);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @DisplayName("Should ignore an output mismatch when its worker connection is no longer current")
  void shouldIgnoreOutputMismatchWhenWorkerConnectionIsNoLongerCurrent(boolean reconnected)
      throws Exception {
    var events = new CapturingEventPublisher();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().eventPublisher(events));
    var sessions = listener.sessions();
    var service = listener.service();
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var oldConnection = workerSession(service, workerId, new IgnoringResponseObserver());
    oldConnection.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setRegistration(registration(worker(workerId), sourceNamespaceId))
            .build());
    var job = variantJob(sourceNamespaceId).toBuilder().setDecision(streamCopyDecision()).build();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    oldConnection.onError(Status.CANCELLED.asRuntimeException());
    if (reconnected) {
      var current = workerSession(service, workerId, new IgnoringResponseObserver());
      current.onNext(
          EstablishWorkerSessionRequest.newBuilder()
              .setRegistration(registration(worker(workerId), sourceNamespaceId))
              .build());
      assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    }

    oldConnection.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setJobAttemptFailed(
                JobAttemptFailed.newBuilder()
                    .setJobAttemptId(job.getJobAttemptId())
                    .setFailure(JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH))
            .build());

    assertThat(sessions.terminalFailure(reg(fromProto(job.getStreamSessionId())))).isEmpty();
    assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class)).isEmpty();
    assertThat(
            sessions.isRunning(
                reg(fromProto(job.getStreamSessionId())), job.getVariant().getVariantLabel()))
        .isEqualTo(reconnected);
  }

  // A report need not carry an output end: a held encode's keyframe search runs before FFmpeg
  // writes, and FFmpeg writes nothing while an attempt's audio input reads on after the audio's
  // last packet. Each such report counts the bytes read instead.
  @ParameterizedTest(name = "running: {0}, the report carries {1}")
  @CsvSource({
    "true, KEYFRAME_SEARCH_BYTES_READ",
    "false, KEYFRAME_SEARCH_BYTES_READ",
    "true, FFMPEG_BYTES_READ",
    "false, FFMPEG_BYTES_READ"
  })
  @DisplayName(
      "Should publish a job attempt's progress, whichever bytes read its report carries, only when"
          + " its worker session runs it")
  void shouldPublishAJobAttemptsProgressOnlyWhenItsWorkerSessionRunsIt(
      boolean running, BytesRead bytesRead) throws Exception {
    var events = new CapturingEventPublisher();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().eventPublisher(events));
    var sessions = listener.sessions();
    var service = listener.service();
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var connection = workerSession(service, workerId, new IgnoringResponseObserver());
    connection.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setRegistration(registration(worker(workerId), sourceNamespaceId))
            .build());
    var job = variantJob(sourceNamespaceId).toBuilder().setDecision(streamCopyDecision()).build();
    if (running) {
      assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    }

    connection.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setJobAttemptProgress(
                bytesRead.in(
                    JobAttemptProgress.newBuilder().setJobAttemptId(job.getJobAttemptId())))
            .build());

    var progressed =
        JobAttemptProgressedEvent.builder()
            .registration(reg(fromProto(job.getStreamSessionId())))
            .jobAttemptId(fromProto(job.getJobAttemptId()))
            .variantLabel(job.getVariant().getVariantLabel())
            .build();
    assertThat(events.getEventsOfType(JobAttemptProgressedEvent.class))
        .isEqualTo(running ? List.of(progressed) : List.of());
  }

  /** The bytes read that a progress report without an output end carries. */
  private enum BytesRead {
    KEYFRAME_SEARCH_BYTES_READ {
      @Override
      JobAttemptProgress.Builder in(JobAttemptProgress.Builder progress) {
        return progress.setKeyframeSearchBytesRead(65_536);
      }
    },
    FFMPEG_BYTES_READ {
      @Override
      JobAttemptProgress.Builder in(JobAttemptProgress.Builder progress) {
        return progress.setFfmpegBytesRead(65_536);
      }
    };

    abstract JobAttemptProgress.Builder in(JobAttemptProgress.Builder progress);
  }

  @Test
  @DisplayName(
      "Should announce each stored media segment but no initialization segment when a worker's"
          + " uploads complete")
  void shouldAnnounceEachStoredMediaSegmentButNoInitializationSegmentWhenUploadsComplete()
      throws Exception {
    var events = new CapturingEventPublisher();
    var segmentStore = new FakeSegmentStore();
    var listener =
        InProcessListener.serving(
            InProcessListener.defaultSessions().eventPublisher(events).segmentStore(segmentStore));
    var sessions = listener.sessions();
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var worker = worker(workerId);
    var workerSessionId =
        ReportingWorker.connect(
                listener, registration(worker, sourceNamespaceId), new IgnoringResponseObserver())
            .workerSessionId();
    var job = variantJob(sourceNamespaceId);
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    var service = listener.service();

    for (var segmentName : List.of("init.mp4", "segment0.m4s", "segment1.m4s")) {
      var response = new SuccessfulUploadResponseObserver();
      var upload = upload(service, workerId, response);
      upload.onNext(
          UploadSegmentRequest.newBuilder()
              .setMetadata(
                  metadataBuilder(workerSessionId, worker, job)
                      .setSegmentName(segmentName)
                      .setContentLengthBytes(1))
              .build());
      upload.onNext(
          UploadSegmentRequest.newBuilder().setData(ByteString.copyFrom(new byte[] {1})).build());
      upload.onCompleted();
      assertThat(response.completed()).as("upload of %s", segmentName).isTrue();
    }

    var streamSessionId = fromProto(job.getStreamSessionId());
    assertThat(events.getEventsOfType(MediaSegmentStoredEvent.class))
        .containsExactly(
            new MediaSegmentStoredEvent(reg(streamSessionId), "720p/segment0.m4s"),
            new MediaSegmentStoredEvent(reg(streamSessionId), "720p/segment1.m4s"))
        .allSatisfy(announced ->
            assertThat(
                    segmentStore.segmentExists(
                        announced.registration(), announced.storedSegmentName()))
                .as("the segment store keeps %s", announced.storedSegmentName())
                .isTrue());
  }

  @Test
  @DisplayName(
      "Should store each upload for the start of the stream session that its job attempt belongs to"
          + " when job attempts of two starts upload")
  void shouldStoreEachUploadForTheStartOfItsJobAttemptWhenJobAttemptsOfTwoStartsUpload()
      throws Exception {
    var segmentStore = new SegmentStoreByRegistration();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().segmentStore(segmentStore));
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var worker = worker(workerId);
    var registration =
        registration(worker, sourceNamespaceId).toBuilder().setAvailableSlots(2).build();
    var workerSessionId =
        ReportingWorker.connect(listener, registration, new IgnoringResponseObserver())
            .workerSessionId();
    var earlier = registered(variantJob(sourceNamespaceId));
    var streamSessionId = earlier.registration().streamSessionId();
    var restarted =
        new StreamSessionJob(
            StreamSessionRegistration.forStartOf(streamSessionId),
            variantJob(sourceNamespaceId).toBuilder()
                .setStreamSessionId(toProto(streamSessionId))
                .build());

    for (var job : List.of(earlier, restarted)) {
      assertThat(listener.sessions().dispatch(job, Optional.empty())).isPresent();
    }

    var uploads = Map.of(earlier, new byte[] {1}, restarted, new byte[] {2});
    for (var uploaded : uploads.entrySet()) {
      var segment = uploaded.getValue();
      var response = new SuccessfulUploadResponseObserver();
      var upload = upload(listener.service(), workerId, response);
      upload.onNext(
          UploadSegmentRequest.newBuilder()
              .setMetadata(
                  metadataBuilder(workerSessionId, worker, uploaded.getKey().job())
                      .setContentLengthBytes(segment.length))
              .build());
      upload.onNext(dataFrame(segment));
      upload.onCompleted();
      assertThat(response.completed()).isTrue();
    }

    assertThat(StoredSegments.bytes(segmentStore, earlier.registration(), "720p/segment0.m4s"))
        .containsExactly(1);
    assertThat(StoredSegments.bytes(segmentStore, restarted.registration(), "720p/segment0.m4s"))
        .containsExactly(2);
  }

  @Test
  @DisplayName(
      "Should accept and credit the second upload and keep the first stored bytes when a media"
          + " segment is uploaded twice")
  void shouldAcceptAndCreditSecondUploadAndKeepFirstStoredBytesWhenMediaSegmentIsUploadedTwice(
      @TempDir Path segmentFolder) throws Exception {
    var events = new CapturingEventPublisher();
    var segmentStore = new LocalSegmentStore(segmentFolder);
    var listener =
        InProcessListener.serving(
            InProcessListener.defaultSessions().eventPublisher(events).segmentStore(segmentStore));
    var sessions = listener.sessions();
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var worker = worker(workerId);
    var workerSessionId =
        ReportingWorker.connect(
                listener, registration(worker, sourceNamespaceId), new IgnoringResponseObserver())
            .workerSessionId();
    var job = variantJob(sourceNamespaceId);
    segmentStore.acceptSegmentsOf(registered(job).registration());
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    var service = listener.service();

    for (var segmentBytes : List.of(new byte[] {1}, new byte[] {2})) {
      var response = new SuccessfulUploadResponseObserver();
      var upload = upload(service, workerId, response);
      upload.onNext(
          UploadSegmentRequest.newBuilder()
              .setMetadata(
                  metadataBuilder(workerSessionId, worker, job)
                      .setSegmentName("segment0.m4s")
                      .setContentLengthBytes(1))
              .build());
      upload.onNext(
          UploadSegmentRequest.newBuilder().setData(ByteString.copyFrom(segmentBytes)).build());
      upload.onCompleted();
      assertThat(response.completed()).isTrue();
    }

    assertThat(
            StoredSegments.bytes(
                segmentStore, fromProto(job.getStreamSessionId()), "720p/segment0.m4s"))
        .containsExactly(1);
    assertThat(events.getEventsOfType(MediaSegmentPublishedEvent.class))
        .extracting(MediaSegmentPublishedEvent::segmentIndex)
        .containsExactly(0, 0);
  }

  // ADR 0037: each chunk of a media segment upload restarts the stall clock, so a large merged
  // segment that uploads slowly keeps its producer.
  @Test
  @DisplayName("Should publish no further chunk progress when the worker disconnects")
  void shouldPublishNoFurtherChunkProgressWhenTheWorkerDisconnects() throws Exception {
    var events = new CapturingEventPublisher();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().eventPublisher(events));
    var sessions = listener.sessions();
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var worker = worker(workerId);
    var reportingWorker =
        ReportingWorker.connect(
            listener, registration(worker, sourceNamespaceId), new IgnoringResponseObserver());
    var workerSessionId = reportingWorker.workerSessionId();
    var job = variantJob(sourceNamespaceId);
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    var service = listener.service();
    var upload = upload(service, workerId, new RecordingUploadResponseObserver());
    upload.onNext(
        UploadSegmentRequest.newBuilder()
            .setMetadata(
                metadataBuilder(workerSessionId, worker, job)
                    .setContentLengthBytes(1024L * 1024)
                    .build())
            .build());

    var chunk =
        UploadSegmentRequest.newBuilder().setData(ByteString.copyFrom(new byte[64 * 1024])).build();
    for (var i = 0; i < 3; i++) {
      upload.onNext(chunk);
    }

    var progressed =
        JobAttemptProgressedEvent.builder()
            .registration(reg(fromProto(job.getStreamSessionId())))
            .jobAttemptId(fromProto(job.getJobAttemptId()))
            .variantLabel(job.getVariant().getVariantLabel())
            .build();
    assertThat(events.getEventsOfType(JobAttemptProgressedEvent.class))
        .containsExactly(progressed, progressed, progressed);

    reportingWorker.disconnect();
    events.clear();
    upload.onNext(chunk);

    assertThat(events.getEventsOfType(JobAttemptProgressedEvent.class))
        .as("A late chunk from the disconnected worker must not restart the stall clock")
        .isEmpty();
    upload.onError(Status.CANCELLED.asRuntimeException());
  }

  @Test
  @DisplayName("Should ignore a delayed output mismatch when the worker registry is closed")
  void shouldIgnoreDelayedOutputMismatchWhenWorkerRegistryIsClosed() throws Exception {
    var events = new CapturingEventPublisher();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().eventPublisher(events));
    var sessions = listener.sessions();
    var service = listener.service();
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var connection = workerSession(service, workerId, new IgnoringResponseObserver());
    connection.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setRegistration(registration(worker(workerId), sourceNamespaceId))
            .build());
    var job = variantJob(sourceNamespaceId).toBuilder().setDecision(streamCopyDecision()).build();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();

    sessions.close();
    connection.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setJobAttemptFailed(
                JobAttemptFailed.newBuilder()
                    .setJobAttemptId(job.getJobAttemptId())
                    .setFailure(JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH))
            .build());

    assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class)).isEmpty();
  }

  private static EstablishWorkerSessionRequest failureReport(Uuid jobAttemptId) {
    return failureReport(jobAttemptId, JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
  }

  private static EstablishWorkerSessionRequest failureReport(
      Uuid jobAttemptId, JobAttemptFailure failure) {
    return EstablishWorkerSessionRequest.newBuilder()
        .setJobAttemptFailed(
            JobAttemptFailed.newBuilder().setJobAttemptId(jobAttemptId).setFailure(failure))
        .build();
  }

  private static boolean isStartOf(EstablishWorkerSessionResponse response, VariantJob job) {
    return response.hasStartVariant()
        && response.getStartVariant().getJob().getJobAttemptId().equals(job.getJobAttemptId());
  }

  private static EstablishWorkerSessionRequest jobAttemptStarted(
      VariantJob job, Optional<VideoEncoderBackend> backend) {
    var started = JobAttemptStarted.newBuilder().setJobAttemptId(job.getJobAttemptId());
    backend.ifPresent(started::setEncoderBackend);
    return EstablishWorkerSessionRequest.newBuilder().setJobAttemptStarted(started).build();
  }

  private static StreamObserver<EstablishWorkerSessionRequest> workerSession(
      WorkerSessionGrpcService service,
      UUID workerId,
      StreamObserver<EstablishWorkerSessionResponse> responseObserver)
      throws Exception {
    return Context.current()
        .withValue(WorkerIdentityServerInterceptor.AUTHENTICATED_WORKER_ID, workerId)
        .call(() -> service.establishWorkerSession(responseObserver));
  }

  private static StreamObserver<UploadSegmentRequest> upload(
      WorkerSessionGrpcService service,
      UUID workerId,
      StreamObserver<UploadSegmentResponse> responseObserver)
      throws Exception {
    return Context.current()
        .withValue(WorkerIdentityServerInterceptor.AUTHENTICATED_WORKER_ID, workerId)
        .call(() -> service.uploadSegment(responseObserver));
  }

  private static WorkerIdentity worker(UUID workerId) {
    return WorkerIdentity.newBuilder()
        .setWorkerId(toProto(workerId))
        .setBootId(toProto(UUID.randomUUID()))
        .build();
  }

  private static WorkerRegistration registration(WorkerIdentity worker, UUID sourceNamespaceId) {
    return WorkerRegistration.newBuilder()
        .setWorker(worker)
        .setCapabilities(
            WorkerCapabilities.newBuilder().addSourceNamespaceIds(toProto(sourceNamespaceId)))
        .setAvailableSlots(1)
        .build();
  }

  private static ProbeRequest probe(UUID sourceNamespaceId) {
    return ProbeRequest.newBuilder()
        .setProbeAttemptId(toProto(UUID.randomUUID()))
        .setProbeVersion(1)
        .setSource(
            MediaSourceRef.newBuilder()
                .setSourceNamespaceId(toProto(sourceNamespaceId))
                .setRelativeKey("movie.mkv"))
        .build();
  }

  private static VariantJob variantJob(UUID sourceNamespaceId) {
    return VariantJob.newBuilder()
        .setStreamSessionId(toProto(UUID.randomUUID()))
        .setJobId(toProto(UUID.randomUUID()))
        .setJobAttemptId(toProto(UUID.randomUUID()))
        .setSource(
            MediaSourceRef.newBuilder()
                .setSourceNamespaceId(toProto(sourceNamespaceId))
                .setRelativeKey("movie.mkv"))
        .setVariant(VariantSpec.newBuilder().setVariantLabel("720p"))
        .build();
  }

  private static SegmentUploadMetadata.Builder metadataBuilder(
      UUID workerSessionId, WorkerIdentity worker, VariantJob job) {
    return SegmentUploadMetadata.newBuilder()
        .setWorkerSessionId(toProto(workerSessionId))
        .setWorker(worker)
        .setStreamSessionId(job.getStreamSessionId())
        .setJobId(job.getJobId())
        .setJobAttemptId(job.getJobAttemptId())
        .setVariantLabel(job.getVariant().getVariantLabel())
        .setSegmentName("segment0.m4s")
        .setContentType(SegmentContentType.SEGMENT_CONTENT_TYPE_VIDEO_MP4);
  }

  // Keeps the segments of two starts apart, which share a stream session identifier.
  private static final class SegmentStoreByRegistration extends FakeSegmentStore {

    private final Map<StreamSessionRegistration, SegmentStore> stores = new ConcurrentHashMap<>();

    @Override
    public PreparedSegment prepareSegment(
        StreamSessionRegistration registration, String segmentName) {
      return storeOf(registration).prepareSegment(registration, segmentName);
    }

    @Override
    public Optional<StoredSegment> openSegment(
        StreamSessionRegistration registration, String segmentName) {
      return storeOf(registration).openSegment(registration, segmentName);
    }

    private SegmentStore storeOf(StreamSessionRegistration registration) {
      return stores.computeIfAbsent(registration, _ -> new FakeSegmentStore());
    }
  }

  private static final class CloseFailingBlockingSegmentStore extends BlockingSegmentStore {

    @Override
    public PreparedSegment prepareSegment(
        StreamSessionRegistration registration, String segmentName) {
      return failingOnClose(super.prepareSegment(registration, segmentName));
    }
  }

  private static final class RecordingUploadResponseObserver
      implements StreamObserver<UploadSegmentResponse> {

    private Throwable error;
    private int errorCount;

    @Override
    public void onNext(UploadSegmentResponse value) {
      throw new AssertionError("Rejected or cancelled upload should not receive a response");
    }

    @Override
    public void onError(Throwable throwable) {
      error = throwable;
      errorCount++;
    }

    @Override
    public void onCompleted() {
      throw new AssertionError("Rejected or cancelled upload should not complete successfully");
    }

    private Throwable error() {
      return error;
    }

    private int errorCount() {
      return errorCount;
    }
  }

  private static final class SuccessfulUploadResponseObserver
      implements StreamObserver<UploadSegmentResponse> {

    private UploadSegmentResponse response;
    private Throwable error;
    private boolean completed;

    @Override
    public void onNext(UploadSegmentResponse value) {
      response = value;
    }

    @Override
    public void onError(Throwable throwable) {
      error = throwable;
    }

    @Override
    public void onCompleted() {
      completed = true;
    }

    private UploadSegmentResponse response() {
      return response;
    }

    private Throwable error() {
      return error;
    }

    private boolean completed() {
      return completed;
    }
  }

  private record CollectingResponseObserver(List<EstablishWorkerSessionResponse> responses)
      implements StreamObserver<EstablishWorkerSessionResponse> {

    @Override
    public void onNext(EstablishWorkerSessionResponse value) {
      responses.add(value);
    }

    @Override
    public void onError(Throwable throwable) {
      throw new AssertionError("Registered worker should remain connected", throwable);
    }

    @Override
    public void onCompleted() {
      throw new AssertionError("Registered worker should remain connected");
    }
  }

  private static final class TerminalErrorObserver
      implements StreamObserver<EstablishWorkerSessionResponse> {

    private Throwable error;

    @Override
    public void onNext(EstablishWorkerSessionResponse value) {
      // This failure-path test reads only the terminal error.
    }

    @Override
    public void onError(Throwable throwable) {
      error = throwable;
    }

    @Override
    public void onCompleted() {
      throw new AssertionError("A rejected registration ends with an error");
    }
  }

  private static final class IgnoringResponseObserver
      implements StreamObserver<EstablishWorkerSessionResponse> {

    @Override
    public void onNext(EstablishWorkerSessionResponse value) {
      assertThat(value.getCommandCase())
          .isIn(
              EstablishWorkerSessionResponse.CommandCase.SESSION_ACCEPTED,
              EstablishWorkerSessionResponse.CommandCase.START_PROBE,
              EstablishWorkerSessionResponse.CommandCase.START_VARIANT);
    }

    @Override
    public void onError(Throwable throwable) {
      throw new AssertionError("Registered worker should remain connected", throwable);
    }

    @Override
    public void onCompleted() {
      throw new AssertionError("Registered worker should remain connected");
    }
  }

  private static final class FailingOnceResponseObserver
      implements StreamObserver<EstablishWorkerSessionResponse> {

    private boolean failed;

    @Override
    public void onNext(EstablishWorkerSessionResponse value) {
      if (!failed) {
        failed = true;
        throw new IllegalStateException("Simulated response delivery failure");
      }
      assertThat(value.getCommandCase())
          .isEqualTo(EstablishWorkerSessionResponse.CommandCase.SESSION_ACCEPTED);
    }

    @Override
    public void onError(Throwable throwable) {
      throw new AssertionError("Registration retry should remain connected", throwable);
    }

    @Override
    public void onCompleted() {
      throw new AssertionError("Registration retry should remain connected");
    }
  }
}
