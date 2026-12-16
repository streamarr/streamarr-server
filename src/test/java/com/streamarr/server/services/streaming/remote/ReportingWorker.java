package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.dispatched;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.ByteString;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptCompleted;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptProgress;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.JobAttemptStopped;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.ProbeAttemptEndedWithoutReport;
import com.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.v1.ProbeAttemptReportMetadata;
import com.streamarr.transcode.v1.ProbeAttemptResult;
import com.streamarr.transcode.v1.ProbeContainerInfo;
import com.streamarr.transcode.v1.ProbeFailure;
import com.streamarr.transcode.v1.ProbeMediaInfo;
import com.streamarr.transcode.v1.ProbeRequest;
import com.streamarr.transcode.v1.ReportSubtitleExtractionAttemptRequest;
import com.streamarr.transcode.v1.ReportSubtitleExtractionAttemptResponse;
import com.streamarr.transcode.v1.SegmentContentType;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import com.streamarr.transcode.v1.StreamMeasurementIntervals;
import com.streamarr.transcode.v1.SubtitleExtractionAttemptEndedWithoutReport;
import com.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.v1.UploadSegmentRequest;
import com.streamarr.transcode.v1.UploadSegmentResponse;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VideoEncodersChanged;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.function.Supplier;

/**
 * A worker whose session, upload and report calls a test drives without a socket. A worker of
 * {@link #connectedTo} probes and measures at version 1 with 8 units of each probe capacity, unless
 * the test registers others; a worker of {@link #connect} registers exactly as the test says.
 */
final class ReportingWorker {

  static final int PROBE_VERSION = 1;
  static final int MEASUREMENT_VERSION = 1;
  private static final ByteString SEGMENT_BYTES = ByteString.copyFromUtf8("segment");
  private static final StreamObserver<EstablishWorkerSessionResponse> ACCEPTING_TRANSPORT =
      new StreamObserver<>() {
        @Override
        public void onNext(EstablishWorkerSessionResponse response) {
          // The transport delivers every command.
        }

        @Override
        public void onError(Throwable failure) {
          // The worker records how the session ended.
        }

        @Override
        public void onCompleted() {
          // The worker records how the session ended.
        }
      };

  private final InProcessListener listener;
  private final UUID workerId;
  private final UUID sourceNamespaceId;
  private final WorkerIdentity identity;
  private SessionCommands commands;
  private StreamObserver<EstablishWorkerSessionRequest> session;
  // The worker session that the last reconnect replaced.
  private StreamObserver<EstablishWorkerSessionRequest> earlierSession;
  private Optional<ExecutionTargetId> executionTarget = Optional.empty();

  private ReportingWorker(
      InProcessListener listener, WorkerIdentity identity, UUID sourceNamespaceId) {
    this.listener = listener;
    this.identity = identity;
    this.sourceNamespaceId = sourceNamespaceId;
    workerId = fromProto(identity.getWorkerId());
  }

  /** A worker of its own server, which enforces the limits. */
  static ReportingWorker connectedTo(ProbeReportLimits limits) throws Exception {
    return connectedTo(WorkerSessionServerConfiguration.builder().probeReportLimits(limits));
  }

  /** A worker of its own server with the configuration. */
  static ReportingWorker connectedTo(
      WorkerSessionServerConfiguration.WorkerSessionServerConfigurationBuilder configuration)
      throws Exception {
    return connectedTo(configuration, capacities());
  }

  /** A worker of its own server with the configuration, which grants the capacities. */
  static ReportingWorker connectedTo(
      WorkerSessionServerConfiguration.WorkerSessionServerConfigurationBuilder configuration,
      WorkerRegistration.Builder capacities)
      throws Exception {
    var listener =
        InProcessListener.serving(
            InProcessListener.defaultSessions().configuration(configuration.build()));
    return probeWorker(listener, capacities);
  }

  /** Another worker of this worker's server. */
  ReportingWorker anotherWorker() throws Exception {
    return probeWorker(listener, capacities());
  }

  /** A worker that opens a session through the listener and sends exactly this registration. */
  static ReportingWorker connect(InProcessListener listener, WorkerRegistration registration) {
    return connect(listener, registration, ACCEPTING_TRANSPORT);
  }

  /**
   * As {@link #connect(InProcessListener, WorkerRegistration)}, over a transport that sees each
   * command first. A transport that throws fails the server's send, as gRPC does.
   */
  static ReportingWorker connect(
      InProcessListener listener,
      WorkerRegistration registration,
      StreamObserver<EstablishWorkerSessionResponse> transport) {
    var worker = registering(listener, registration);
    worker.openListed(registration, transport);
    return worker;
  }

  /**
   * As {@link #connect(InProcessListener, WorkerRegistration, StreamObserver)}, while a dispatch
   * holds the sessions' monitor. Such a worker has no {@link #executionTarget}.
   */
  static ReportingWorker connectDuringDispatch(
      InProcessListener listener,
      WorkerRegistration registration,
      StreamObserver<EstablishWorkerSessionResponse> transport) {
    var worker = registering(listener, registration);
    worker.open(registration, transport);
    return worker;
  }

  private static ReportingWorker registering(
      InProcessListener listener, WorkerRegistration registration) {
    var namespaces = registration.getCapabilities().getSourceNamespaceIdsList();
    return new ReportingWorker(
        listener,
        registration.getWorker(),
        namespaces.isEmpty() ? UUID.randomUUID() : fromProto(namespaces.getFirst()));
  }

  private static ReportingWorker probeWorker(
      InProcessListener listener, WorkerRegistration.Builder registration) {
    var identity =
        WorkerIdentity.newBuilder()
            .setWorkerId(toProto(UUID.randomUUID()))
            .setBootId(toProto(UUID.randomUUID()))
            .build();
    var worker = new ReportingWorker(listener, identity, UUID.randomUUID());
    worker.registerProbeWorker(registration);
    return worker;
  }

  static WorkerRegistration.Builder capacities() {
    return WorkerRegistration.newBuilder()
        .setPlaybackProbeCapacity(8)
        .setBackgroundProbeCapacity(8)
        .setKeyframePacketScanCapacity(8);
  }

  private void registerProbeWorker(WorkerRegistration.Builder registration) {
    registration
        .setWorker(identity)
        .setAvailableSlots(1)
        .getCapabilitiesBuilder()
        .mergeFrom(
            WorkerCapabilities.newBuilder()
                .addSourceNamespaceIds(toProto(sourceNamespaceId))
                .addProbeVersions(PROBE_VERSION)
                .addMeasurementVersions(MEASUREMENT_VERSION)
                .build());
    openListed(registration.build(), ACCEPTING_TRANSPORT);
  }

  private void openListed(
      WorkerRegistration registration, StreamObserver<EstablishWorkerSessionResponse> transport) {
    var listedBefore = listedTargets();
    open(registration, transport);
    executionTarget =
        listedTargets().stream().filter(target -> !listedBefore.contains(target)).findFirst();
  }

  private void open(
      WorkerRegistration registration, StreamObserver<EstablishWorkerSessionResponse> transport) {
    var sessionCommands = new SessionCommands(transport);
    commands = sessionCommands;
    session = asThisWorker(() -> listener.service().establishWorkerSession(sessionCommands));
    session.onNext(
        EstablishWorkerSessionRequest.newBuilder().setRegistration(registration).build());
  }

  // A decision that requires nothing lists every worker session of the source namespace.
  private Set<ExecutionTargetId> listedTargets() {
    return listener
        .sessions()
        .eligibleWorkers(
            sourceNamespaceId, TranscodeDecision.getDefaultInstance(), Optional.empty());
  }

  // Opens the call as the identity interceptor does: with this worker's authenticated id.
  private <T> T asThisWorker(Supplier<T> call) {
    var context =
        Context.current()
            .withValue(WorkerIdentityServerInterceptor.AUTHENTICATED_WORKER_ID, workerId);
    var previous = context.attach();
    try {
      return call.get();
    } finally {
      context.detach(previous);
    }
  }

  /**
   * Registers again on a new worker session, as a worker that reconnects does. Returns the id of
   * the worker session that the new one replaces.
   */
  Uuid reconnect() throws Exception {
    var earlier = sessionId();
    earlierSession = session;
    registerProbeWorker(capacities());
    return earlier;
  }

  Uuid sessionId() {
    return commands.responses.getFirst().getSessionAccepted().getWorkerSessionId();
  }

  UUID workerSessionId() {
    return fromProto(sessionId());
  }

  /** The execution target that the server began to list when this worker session registered. */
  ExecutionTargetId executionTarget() {
    assertThat(executionTarget).as("the target that this worker session added").isPresent();
    return executionTarget.orElseThrow();
  }

  WorkerIdentity identity() {
    return identity;
  }

  UUID workerId() {
    return workerId;
  }

  /** A background probe request for a source that the worker can read. */
  ProbeRequest.Builder probe() {
    return ProbeRequest.newBuilder()
        .setProbeAttemptId(toProto(UUID.randomUUID()))
        .setProbeVersion(PROBE_VERSION)
        .setSource(
            MediaSourceRef.newBuilder()
                .setSourceNamespaceId(toProto(sourceNamespaceId))
                .setRelativeKey("movie.mkv"));
  }

  DispatchedProbe dispatch() {
    return dispatch(probe());
  }

  DispatchedProbe dispatch(ProbeRequest.Builder probe) {
    var request = probe.build();
    return new DispatchedProbe(request, dispatched(listener.sessions().dispatchProbe(request)));
  }

  ProbeDispatch tryDispatch() {
    return listener.sessions().dispatchProbe(probe().build());
  }

  /** The first message of a report call of this worker's session for the probe attempt. */
  ProbeAttemptReportMetadata.Builder metadata(ProbeRequest request) {
    return ProbeAttemptReportMetadata.newBuilder()
        .setWorkerSessionId(sessionId())
        .setWorker(identity)
        .setProbeAttemptId(request.getProbeAttemptId());
  }

  ReportCall openReportCall() throws Exception {
    return ReportCall.open(listener.service(), workerId);
  }

  /** A report call that reaches the service without the identity that the interceptor sets. */
  ReportCall openReportCallWithoutWorkerIdentity() throws Exception {
    return ReportCall.openWithoutWorkerIdentity(listener.service());
  }

  /** Reports the probe attempt in a report call of its own, to its last message. */
  ReportCall report(ProbeRequest request, ProbeAttemptReport report) throws Exception {
    return openReportCall().report(metadata(request), report);
  }

  /** A probe report that keeps the contract: the worker could not read the source. */
  static ProbeAttemptReport.Builder invalidMedia(ProbeRequest request) {
    return ProbeAttemptReport.newBuilder()
        .setResult(
            ProbeAttemptResult.newBuilder()
                .setProbeAttemptId(request.getProbeAttemptId())
                .setProbeVersion(request.getProbeVersion())
                .setFailure(ProbeFailure.PROBE_FAILURE_INVALID_MEDIA));
  }

  /**
   * A probe report whose result takes exactly this many encoded bytes. The result names a container
   * format of the length that makes up the rest.
   */
  static ProbeAttemptReport.Builder reportWithResultOfLength(
      ProbeRequest request, int resultLength) {
    var formatLength = resultLength - resultWithFormat(request, "").getSerializedSize();
    var result = resultWithFormat(request, "x".repeat(formatLength));
    // A longer length of the format, or of a message around it, takes another byte.
    while (result.getSerializedSize() > resultLength) {
      formatLength--;
      result = resultWithFormat(request, "x".repeat(formatLength));
    }

    assertThat(result.getSerializedSize()).isEqualTo(resultLength);
    return ProbeAttemptReport.newBuilder().setResult(result);
  }

  private static ProbeAttemptResult resultWithFormat(ProbeRequest request, String format) {
    return ProbeAttemptResult.newBuilder()
        .setProbeAttemptId(request.getProbeAttemptId())
        .setProbeVersion(request.getProbeVersion())
        .setMedia(
            ProbeMediaInfo.newBuilder()
                .setContainer(ProbeContainerInfo.newBuilder().setFormat(format)))
        .build();
  }

  /** Adds this many keyframes to the report, each 90,000 ticks after the one before. */
  static ProbeAttemptReport.Builder withKeyframes(
      ProbeAttemptReport.Builder report, int keyframes) {
    return report
        .addAllKeyframePresentationTimeDeltas(Collections.nCopies(keyframes, 90_000L))
        .addAllKeyframeDecodeTimeDeltas(Collections.nCopies(keyframes, 90_000L));
  }

  /** One stream with this many keyframe intervals, each of 1,000 bytes in one packet. */
  static StreamMeasurementIntervals intervals(int streamIndex, int intervals) {
    return StreamMeasurementIntervals.newBuilder()
        .setStreamIndex(streamIndex)
        .addAllKeyframeIntervalBytes(Collections.nCopies(intervals, 1_000))
        .addAllKeyframeIntervalPacketCounts(Collections.nCopies(intervals, 1))
        .build();
  }

  /** Sends the event on the worker session. */
  void send(EstablishWorkerSessionRequest event) {
    session.onNext(event);
  }

  /** Sends the event on the worker session that the reconnect replaced, as a late message of it. */
  void sendOnEarlierSession(EstablishWorkerSessionRequest event) {
    earlierSession.onNext(event);
  }

  void reportStarted(JobAttemptStarted started) {
    send(EstablishWorkerSessionRequest.newBuilder().setJobAttemptStarted(started).build());
  }

  void reportProgress(JobAttemptProgress progress) {
    send(EstablishWorkerSessionRequest.newBuilder().setJobAttemptProgress(progress).build());
  }

  void reportFailed(JobAttemptFailed failed) {
    send(EstablishWorkerSessionRequest.newBuilder().setJobAttemptFailed(failed).build());
  }

  void reportCompleted(JobAttemptCompleted completed) {
    send(EstablishWorkerSessionRequest.newBuilder().setJobAttemptCompleted(completed).build());
  }

  void reportStopped(Uuid jobAttemptId) {
    send(
        EstablishWorkerSessionRequest.newBuilder()
            .setJobAttemptStopped(JobAttemptStopped.newBuilder().setJobAttemptId(jobAttemptId))
            .build());
  }

  void reportVideoEncoders(VideoEncodersChanged changed) {
    send(EstablishWorkerSessionRequest.newBuilder().setVideoEncodersChanged(changed).build());
  }

  /** Tells the server that the probe attempt has ended on the worker without a probe report. */
  void endWithoutReport(ProbeRequest request) {
    send(endedWithoutReport(request.getProbeAttemptId()));
  }

  /** The event that ends the probe attempt on the worker without a probe report. */
  static EstablishWorkerSessionRequest endedWithoutReport(Uuid probeAttemptId) {
    return EstablishWorkerSessionRequest.newBuilder()
        .setProbeAttemptEndedWithoutReport(
            ProbeAttemptEndedWithoutReport.newBuilder().setProbeAttemptId(probeAttemptId))
        .build();
  }

  /** Tells the server that the subtitle extraction attempt has ended without a report. */
  void endSubtitleExtractionWithoutReport(UUID attemptId) {
    send(
        EstablishWorkerSessionRequest.newBuilder()
            .setSubtitleExtractionAttemptEndedWithoutReport(
                SubtitleExtractionAttemptEndedWithoutReport.newBuilder()
                    .setSubtitleExtractionAttemptId(toProto(attemptId)))
            .build());
  }

  /** Opens a subtitle extraction report call of this worker; the answer reaches the observer. */
  StreamObserver<ReportSubtitleExtractionAttemptRequest> openSubtitleReportCall(
      StreamObserver<ReportSubtitleExtractionAttemptResponse> answer) {
    return asThisWorker(() -> listener.service().reportSubtitleExtractionAttempt(answer));
  }

  /** Ends the worker session as gRPC does when the worker's connection is lost. */
  void disconnect() {
    session.onError(Status.UNAVAILABLE.asRuntimeException());
  }

  /** Metadata of an fMP4 segment of the job, uploaded on this worker's session. */
  SegmentUploadMetadata.Builder segmentOf(VariantJob job, String segmentName) {
    return SegmentUploadMetadata.newBuilder()
        .setWorkerSessionId(sessionId())
        .setWorker(identity)
        .setStreamSessionId(job.getStreamSessionId())
        .setJobId(job.getJobId())
        .setJobAttemptId(job.getJobAttemptId())
        .setVariantLabel(job.getVariant().getVariantLabel())
        .setSegmentName(segmentName)
        .setContentType(SegmentContentType.SEGMENT_CONTENT_TYPE_VIDEO_MP4);
  }

  /** Uploads a short segment in an upload call of its own. Returns the status that ended it. */
  Status upload(SegmentUploadMetadata.Builder metadata) {
    var upload = startUpload(metadata);
    if (!upload.isEnded()) {
      upload.sendData();
    }

    return upload.isEnded() ? upload.status() : upload.complete();
  }

  /** Opens an upload call of this worker and sends the metadata of a short segment. */
  SegmentUpload startUpload(SegmentUploadMetadata.Builder metadata) {
    var upload = new SegmentUpload();
    upload.requests = asThisWorker(() -> listener.service().uploadSegment(upload));
    upload.send(
        UploadSegmentRequest.newBuilder()
            .setMetadata(metadata.clone().setContentLengthBytes(SEGMENT_BYTES.size()))
            .build());
    return upload;
  }

  /** Every message that the server sent on the worker session, the acceptance first. */
  List<EstablishWorkerSessionResponse> commands() {
    return List.copyOf(commands.responses);
  }

  /** Completes with the status that the server ended the worker session with. */
  CompletableFuture<Status> sessionEnd() {
    return commands.end;
  }

  /** The probe attempts that the server told the worker to cancel, in the order of the commands. */
  List<Uuid> canceledProbeAttempts() {
    return commands.responses.stream()
        .filter(EstablishWorkerSessionResponse::hasCancelProbe)
        .map(command -> command.getCancelProbe().getProbeAttemptId())
        .toList();
  }

  boolean isConnected() {
    return listener.sessions().hasConnectedWorker(sourceNamespaceId);
  }

  record DispatchedProbe(ProbeRequest request, Future<ProbeAttemptReport> outcome) {}

  /** One upload call that the test drives a message at a time; the server answers it once. */
  static final class SegmentUpload implements StreamObserver<UploadSegmentResponse> {

    private final CompletableFuture<Status> end = new CompletableFuture<>();
    private StreamObserver<UploadSegmentRequest> requests;

    private void send(UploadSegmentRequest request) {
      requests.onNext(request);
    }

    /** Sends the segment's bytes, which the server counts as the job attempt's progress. */
    void sendData() {
      send(UploadSegmentRequest.newBuilder().setData(SEGMENT_BYTES).build());
    }

    /** Half-closes the call and returns the status that the server ended it with. */
    Status complete() {
      requests.onCompleted();
      return status();
    }

    /** Ends the call as gRPC does when the worker cancels it. */
    void cancel() {
      requests.onError(Status.CANCELLED.asRuntimeException());
    }

    boolean isEnded() {
      return end.isDone();
    }

    Status status() {
      assertThat(end).as("The server ended the upload call").isDone();
      return end.join();
    }

    @Override
    public void onNext(UploadSegmentResponse response) {
      // The status that ends the call tells the test whether the server published the segment.
    }

    @Override
    public void onError(Throwable failure) {
      end.complete(Status.fromThrowable(failure));
    }

    @Override
    public void onCompleted() {
      end.complete(Status.OK);
    }
  }

  private static final class SessionCommands
      implements StreamObserver<EstablishWorkerSessionResponse> {

    private final StreamObserver<EstablishWorkerSessionResponse> transport;
    private final List<EstablishWorkerSessionResponse> responses = new CopyOnWriteArrayList<>();
    private final CompletableFuture<Status> end = new CompletableFuture<>();

    private SessionCommands(StreamObserver<EstablishWorkerSessionResponse> transport) {
      this.transport = transport;
    }

    @Override
    public void onNext(EstablishWorkerSessionResponse response) {
      transport.onNext(response);
      responses.add(response);
    }

    @Override
    public void onError(Throwable failure) {
      end.complete(Status.fromThrowable(failure));
      transport.onError(failure);
    }

    @Override
    public void onCompleted() {
      end.complete(Status.OK);
      transport.onCompleted();
    }
  }
}
