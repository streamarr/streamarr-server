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
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import lombok.Builder;
import lombok.Locked;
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
  private final SegmentStore segmentStore;
  private final HeldSegmentRequests heldSegmentRequests;
  private final LiveWorkerConnectionRegistry connections;
  private final WorkerPlacement placement;
  private final PlaybackControl control;
  private final JobAttempts jobs;
  private final WorkerProbes probes;
  private final SubtitleExtractionAttempts subtitles;
  private final WorkerSessionGrpcService.Routes routes;
  private final WorkerSessionServerRuntime runtime = new WorkerSessionServerRuntime(log);

  // Start and close take the server monitor first. Named dispatch takes only the read lock
  // through the membership check, so one slow worker cannot hold up another. Fairness keeps
  // new dispatches behind a queued close.
  @SuppressWarnings("java:S1068") // Lombok's @Locked.Read and @Locked.Write use this field by name.
  private final ReadWriteLock lifecycle = new ReentrantReadWriteLock(true);

  // Read without this monitor by the commands that must not wait for a dispatch that waits on a
  // worker connection.
  private volatile boolean started;

  @Builder
  public WorkerSessionServer(
      @NonNull WorkerSessionServerConfiguration configuration,
      @NonNull SegmentStore segmentStore,
      @NonNull MeterRegistry meterRegistry,
      @NonNull ApplicationEventPublisher eventPublisher) {
    this.configuration = configuration;
    heldSegmentRequests = new HeldSegmentRequests(meterRegistry);
    var services =
        WorkerServices.builder()
            .configuration(configuration)
            .meterRegistry(meterRegistry)
            .heldRequests(heldSegmentRequests)
            .eventPublisher(eventPublisher)
            .build();
    connections = services.connections;
    placement = services.placement;
    control = services.control;
    jobs = services.jobs;
    probes = services.probes;
    subtitles = services.subtitles;
    routes = services.routes();
    this.segmentStore = segmentStore;
  }

  @Locked.Write("lifecycle")
  public synchronized void start() throws IOException {
    if (started) {
      throw new IllegalStateException("Worker session server is already started");
    }

    var service = new WorkerSessionGrpcService(routes, segmentStore);
    try {
      startListener(
          NettyServerBuilder.forAddress(
                  new InetSocketAddress(configuration.address(), configuration.port()))
              .addService(
                  ServerInterceptors.intercept(service, new WorkerIdentityServerInterceptor())));

      started = true;
    } finally {
      if (!started) {
        close();
      }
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
    return heldSegmentRequests;
  }

  public synchronized int port() {
    return runtime.server().getPort();
  }

  public synchronized Optional<VariantDispatch> dispatch(
      VariantJob job, @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    requireStarted();
    return placement.dispatch(job, pinnedEncoder);
  }

  /**
   * Use fresh attempt IDs. Reuse on one session is ambiguous even after an answered report. Returns
   * a refusal if no worker accepts. The first report message ends the probe deadline. Cancelling
   * requests a stop. Grace expiry fences the session even if the write stalls.
   */
  public synchronized ProbeDispatch dispatchProbe(ProbeRequest request) {
    requireStarted();
    return probes.dispatchProbe(request);
  }

  /**
   * The most keyframe intervals, summed over its measured streams, that one probe report may hold.
   * The server states the same limit to each worker when it accepts the worker session.
   */
  public int measuredKeyframeIntervalLimit() {
    return configuration.probeReportLimits().measuredKeyframeIntervalLimit();
  }

  /**
   * The probe capacity of the connected workers that run probes of the version in the namespace. A
   * server that has not started has no connected worker. The read never waits for a dispatch or a
   * segment publication.
   */
  public ProbeCapacity probeCapacity(UUID sourceNamespaceId, int probeVersion) {
    return probes.probeCapacity(sourceNamespaceId, probeVersion);
  }

  /**
   * Sends the attempt to a worker that runs its version, holds its source namespace and has a free
   * unit, or answers empty. Its report goes to the target. The subtitle extraction timeout ends the
   * attempt without a report and tells its worker to cancel it.
   */
  Optional<SubtitleExtractionAttempts.Running> startSubtitleExtraction(
      SubtitleExtractionRequest request, SubtitleReportTarget target) {
    requireStarted();
    return subtitles.start(request, target);
  }

  /**
   * The subtitle extraction capacity of the connected workers that run the version in the
   * namespace. A server that has not started has no connected worker.
   */
  public SubtitleExtractionCapacity subtitleExtractionCapacity(
      UUID sourceNamespaceId, int subtitleExtractionVersion) {
    return subtitles.capacity(sourceNamespaceId, subtitleExtractionVersion);
  }

  @Locked.Read("lifecycle")
  public Optional<VariantDispatch> dispatchTo(
      ExecutionTargetId target,
      VariantJob job,
      @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    requireStarted();
    return placement.dispatchTo(target, job, pinnedEncoder);
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  public synchronized Set<ExecutionTargetId> eligibleWorkers(
      UUID sourceNamespaceId,
      @NonNull com.streamarr.transcode.v1.TranscodeDecision decision,
      @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    requireStarted();
    return placement.eligibleWorkers(sourceNamespaceId, decision, pinnedEncoder);
  }

  public synchronized boolean stopVariant(
      UUID streamSessionId, String variantLabel, UUID attemptId) {
    requireStarted();
    return control.stopVariant(streamSessionId, variantLabel, attemptId);
  }

  // Not under this monitor: a dispatch can hold it while it waits for a worker connection whose
  // publication holds that connection's monitor through file I/O, and a pause command must not
  // wait for either. The connection serializes its own sends.
  public void yieldToSeek(ExecutionTargetId target, Set<UUID> jobAttemptIds, Duration holdLimit) {
    requireStarted();
    control.yieldToSeek(target, jobAttemptIds, holdLimit);
  }

  // Not under this monitor, for the same reason as yieldToSeek.
  public void holdBack(ExecutionTargetId target, Map<UUID, Duration> releaseAfterByJobAttempt) {
    requireStarted();
    control.holdBack(target, releaseAfterByJobAttempt);
  }

  public synchronized void stopStreamSession(UUID streamSessionId) {
    requireStarted();
    control.stopStreamSession(streamSessionId);
  }

  public synchronized void destroyStreamSession(UUID streamSessionId) {
    requireStarted();
    control.destroyStreamSession(streamSessionId);
  }

  public synchronized boolean isRunning(UUID streamSessionId, String variantLabel) {
    requireStarted();
    return control.isRunning(streamSessionId, variantLabel);
  }

  public synchronized Optional<ExecutionTargetId> runningExecutionTarget(
      UUID streamSessionId, String variantLabel) {
    requireStarted();
    return control.runningExecutionTarget(streamSessionId, variantLabel);
  }

  public synchronized Optional<TranscodeFailure> terminalFailure(UUID streamSessionId) {
    requireStarted();
    return jobs.terminalFailure(streamSessionId);
  }

  public synchronized boolean hasHardwareEncoderFailed(UUID streamSessionId, String variantLabel) {
    requireStarted();
    return jobs.hasHardwareEncoderFailed(streamSessionId, variantLabel);
  }

  public synchronized Optional<ExecutionTargetId> refusedCopyStart(UUID jobAttemptId) {
    requireStarted();
    return jobs.refusedCopyStart(jobAttemptId);
  }

  public synchronized boolean hasConnectedWorker(UUID sourceNamespaceId) {
    requireStarted();
    return placement.hasConnectedWorker(sourceNamespaceId);
  }

  public synchronized List<WorkerVerifiedCodecFamilies> verifiedVideoCodecFamiliesByWorker(
      UUID sourceNamespaceId) {
    requireStarted();
    return placement.verifiedVideoCodecFamiliesByWorker(sourceNamespaceId);
  }

  public synchronized List<WorkerVideoCopySupport> videoCopySupportByWorker(
      UUID sourceNamespaceId) {
    requireStarted();
    return placement.videoCopySupportByWorker(sourceNamespaceId);
  }

  public synchronized boolean deliversAudioRenditions(@NonNull UUID sourceNamespaceId) {
    requireStarted();
    return placement.deliversAudioRenditions(sourceNamespaceId);
  }

  public synchronized EncoderInventory encoders(
      UUID sourceNamespaceId, @NonNull EncoderInventory.Scope scope) {
    requireStarted();
    return placement.encoders(sourceNamespaceId, scope);
  }

  /** Whether a connected worker can read the source namespace and probe at the version. */
  public synchronized boolean hasProbeWorker(UUID sourceNamespaceId, int probeVersion) {
    requireStarted();
    return probes.hasProbeWorker(sourceNamespaceId, probeVersion);
  }

  public synchronized int availableSlots(UUID sourceNamespaceId) {
    requireStarted();
    return placement.availableSlots(sourceNamespaceId);
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  public synchronized int availableSlots(
      UUID sourceNamespaceId,
      @NonNull com.streamarr.transcode.v1.TranscodeDecision decision,
      @NonNull Optional<WorkerVerifiedEncoder> pinnedEncoder) {
    requireStarted();
    return placement.availableSlots(sourceNamespaceId, decision, pinnedEncoder);
  }

  private void requireStarted() {
    if (!started) {
      throw new IllegalStateException("Worker session server is not started");
    }
  }

  /**
   * Starts the server's shutdown. Spring publishes the event before it stops the schedulers whose
   * probe threads then stop waiting, so each probe that they cancel tells its worker that the
   * server is shutting down. A probe that reaches its timeout still carries the timeout reason.
   */
  @Override
  public void onApplicationEvent(ContextClosedEvent event) {
    probes.beginShutdown();
  }

  @Override
  @Locked.Write("lifecycle")
  public synchronized void close() {
    runtime.close();
    connections.close();
    started = false;
  }
}
