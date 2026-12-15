package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.EncoderInventory;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.services.streaming.ProbeCapacity;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.WorkerVerifiedCodecFamilies;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.subtitle.SubtitleExtractionCapacity;
import com.streamarr.transcode.v1.ProbeRequest;
import com.streamarr.transcode.v1.SubtitleExtractionRequest;
import com.streamarr.transcode.v1.VariantJob;
import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;

@Slf4j
public final class WorkerSessionServer
    implements AutoCloseable, ApplicationListener<ContextClosedEvent> {

  private static final int PERMITTED_CLIENT_KEEPALIVE_SECONDS = 10;
  private final WorkerSessionServerConfiguration configuration;
  private final WorkerSessions sessions;
  private final WorkerSessionServerRuntime runtime = new WorkerSessionServerRuntime(log);

  @Builder
  public WorkerSessionServer(
      @NonNull WorkerSessionServerConfiguration configuration,
      @NonNull SegmentStore segmentStore,
      @NonNull MeterRegistry meterRegistry,
      @NonNull ApplicationEventPublisher eventPublisher) {
    this.configuration = configuration;
    sessions =
        WorkerSessions.builder()
            .configuration(configuration)
            .segmentStore(segmentStore)
            .meterRegistry(meterRegistry)
            .eventPublisher(eventPublisher)
            .build();
  }

  public synchronized void start() throws IOException {
    sessions.start(new NetworkListener());
  }

  private final class NetworkListener implements WorkerSessions.Listener {

    @Override
    public void serve(WorkerSessionGrpcService service) throws IOException {
      startListener(
          NettyServerBuilder.forAddress(
                  new InetSocketAddress(configuration.address(), configuration.port()))
              .addService(
                  ServerInterceptors.intercept(service, new WorkerIdentityServerInterceptor())));
    }

    @Override
    public void close() {
      runtime.close();
    }
  }

  private void startListener(NettyServerBuilder builder) throws IOException {
    // A dead worker connection must be detected and closed so its upload admission slots are
    // released; without keepalive probes it would pin them until the OS gives up on the TCP peer.
    var keepalive = configuration.keepalive();
    runtime.start(
        Executors.newVirtualThreadPerTaskExecutor(),
        startingExecutor ->
            builder
                .executor(startingExecutor)
                .maxConcurrentCallsPerConnection(
                    WorkerSessionServerRuntime.MAXIMUM_CONCURRENT_CALLS_PER_CONNECTION)
                .maxInboundMessageSize(WorkerSessionServerRuntime.MAXIMUM_INBOUND_MESSAGE_BYTES)
                .keepAliveTime(keepalive.time().toMillis(), TimeUnit.MILLISECONDS)
                .keepAliveTimeout(keepalive.timeout().toMillis(), TimeUnit.MILLISECONDS)
                .permitKeepAliveTime(PERMITTED_CLIENT_KEEPALIVE_SECONDS, TimeUnit.SECONDS)
                .permitKeepAliveWithoutCalls(true)
                .build()
                .start());
  }

  /**
   * The segment requests held until a worker of this server stores their segment. A stored segment
   * or an ended job attempt wakes the requests held on its variant.
   */
  public HeldSegmentRequests heldSegmentRequests() {
    return sessions.heldSegmentRequests();
  }

  public synchronized int port() {
    return runtime.server().getPort();
  }

  public Optional<VariantDispatch> dispatch(
      VariantJob job, @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    return sessions.dispatch(job, pinnedEncoder);
  }

  /**
   * Use fresh attempt IDs. Reuse on one session is ambiguous even after an answered report. Returns
   * a refusal if no worker accepts. The first report message ends the probe deadline. Cancelling
   * requests a stop. Grace expiry fences the session even if the write stalls.
   */
  public ProbeDispatch dispatchProbe(ProbeRequest request) {
    return sessions.dispatchProbe(request);
  }

  /**
   * The most keyframe intervals, summed over its measured streams, that one probe report may hold.
   * The server states the same limit to each worker when it accepts the worker session.
   */
  public int measuredKeyframeIntervalLimit() {
    return sessions.measuredKeyframeIntervalLimit();
  }

  /**
   * The probe capacity of the connected workers that run probes of the version in the namespace. A
   * server that has not started has no connected worker. The read never waits for a dispatch or a
   * segment publication.
   */
  public ProbeCapacity probeCapacity(UUID sourceNamespaceId, int probeVersion) {
    return sessions.probeCapacity(sourceNamespaceId, probeVersion);
  }

  /**
   * Sends the attempt to a worker that runs its version, holds its source namespace and has a free
   * unit, or answers empty. Its report goes to the target. The subtitle extraction timeout ends the
   * attempt without a report and tells its worker to cancel it.
   */
  Optional<SubtitleExtractionAttempts.Running> startSubtitleExtraction(
      SubtitleExtractionRequest request, SubtitleReportTarget target) {
    return sessions.startSubtitleExtraction(request, target);
  }

  /**
   * The subtitle extraction capacity of the connected workers that run the version in the
   * namespace. A server that has not started has no connected worker.
   */
  public SubtitleExtractionCapacity subtitleExtractionCapacity(
      UUID sourceNamespaceId, int subtitleExtractionVersion) {
    return sessions.subtitleExtractionCapacity(sourceNamespaceId, subtitleExtractionVersion);
  }

  public Optional<VariantDispatch> dispatchTo(
      ExecutionTargetId target,
      VariantJob job,
      @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    return sessions.dispatchTo(target, job, pinnedEncoder);
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  public Set<ExecutionTargetId> eligibleWorkers(
      UUID sourceNamespaceId,
      @NonNull com.streamarr.transcode.v1.TranscodeDecision decision,
      @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    return sessions.eligibleWorkers(sourceNamespaceId, decision, pinnedEncoder);
  }

  public boolean stopVariant(UUID streamSessionId, String variantLabel, UUID attemptId) {
    return sessions.stopVariant(streamSessionId, variantLabel, attemptId);
  }

  public void yieldToSeek(ExecutionTargetId target, Set<UUID> jobAttemptIds, Duration holdLimit) {
    sessions.yieldToSeek(target, jobAttemptIds, holdLimit);
  }

  public void holdBack(ExecutionTargetId target, Map<UUID, Duration> releaseAfterByJobAttempt) {
    sessions.holdBack(target, releaseAfterByJobAttempt);
  }

  public void stopStreamSession(UUID streamSessionId) {
    sessions.stopStreamSession(streamSessionId);
  }

  public void destroyStreamSession(UUID streamSessionId) {
    sessions.destroyStreamSession(streamSessionId);
  }

  public boolean isRunning(UUID streamSessionId, String variantLabel) {
    return sessions.isRunning(streamSessionId, variantLabel);
  }

  public Optional<ExecutionTargetId> runningExecutionTarget(
      UUID streamSessionId, String variantLabel) {
    return sessions.runningExecutionTarget(streamSessionId, variantLabel);
  }

  public Optional<TranscodeFailure> terminalFailure(UUID streamSessionId) {
    return sessions.terminalFailure(streamSessionId);
  }

  public boolean hasHardwareEncoderFailed(UUID streamSessionId, String variantLabel) {
    return sessions.hasHardwareEncoderFailed(streamSessionId, variantLabel);
  }

  public Optional<ExecutionTargetId> refusedCopyStart(UUID jobAttemptId) {
    return sessions.refusedCopyStart(jobAttemptId);
  }

  public boolean hasConnectedWorker(UUID sourceNamespaceId) {
    return sessions.hasConnectedWorker(sourceNamespaceId);
  }

  public List<WorkerVerifiedCodecFamilies> verifiedVideoCodecFamiliesByWorker(
      UUID sourceNamespaceId) {
    return sessions.verifiedVideoCodecFamiliesByWorker(sourceNamespaceId);
  }

  public List<WorkerVideoCopySupport> videoCopySupportByWorker(UUID sourceNamespaceId) {
    return sessions.videoCopySupportByWorker(sourceNamespaceId);
  }

  public boolean deliversAudioRenditions(@NonNull UUID sourceNamespaceId) {
    return sessions.deliversAudioRenditions(sourceNamespaceId);
  }

  public EncoderInventory encoders(UUID sourceNamespaceId, @NonNull EncoderInventory.Scope scope) {
    return sessions.encoders(sourceNamespaceId, scope);
  }

  /** Whether a connected worker can read the source namespace and probe at the version. */
  public boolean hasProbeWorker(UUID sourceNamespaceId, int probeVersion) {
    return sessions.hasProbeWorker(sourceNamespaceId, probeVersion);
  }

  public int availableSlots(UUID sourceNamespaceId) {
    return sessions.availableSlots(sourceNamespaceId);
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  public int availableSlots(
      UUID sourceNamespaceId,
      @NonNull com.streamarr.transcode.v1.TranscodeDecision decision,
      @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    return sessions.availableSlots(sourceNamespaceId, decision, pinnedEncoder);
  }

  /**
   * Starts the server's shutdown. Spring publishes the event before it stops the schedulers whose
   * probe threads then stop waiting, so each probe that they cancel tells its worker that the
   * server is shutting down. A probe that reaches its timeout still carries the timeout reason.
   */
  @Override
  public void onApplicationEvent(ContextClosedEvent event) {
    sessions.beginShutdown();
  }

  @Override
  public synchronized void close() {
    sessions.close();
  }
}
