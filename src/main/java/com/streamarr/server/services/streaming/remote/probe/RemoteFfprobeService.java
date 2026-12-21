package com.streamarr.server.services.streaming.remote.probe;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;

import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.streaming.BitrateScanChunkOutcome;
import com.streamarr.server.domain.streaming.BitrateScanChunkRequest;
import com.streamarr.server.domain.streaming.ProbeExecutionRequest;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.ProbePriority;
import com.streamarr.server.exceptions.ProbeCancelledException;
import com.streamarr.server.exceptions.ProbeExecutionException;
import com.streamarr.server.exceptions.ProbeTimedOutException;
import com.streamarr.server.exceptions.ProbeWorkersBusyException;
import com.streamarr.server.services.streaming.probe.FfprobeService;
import com.streamarr.server.services.streaming.remote.ProbeDispatch;
import com.streamarr.server.services.streaming.remote.ProbeRefusal;
import com.streamarr.server.services.streaming.remote.WorkerSessions;
import com.streamarr.server.services.streaming.remote.protocol.RemoteMediaSourceMapper;
import com.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.v1.ProbeRequest;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

public final class RemoteFfprobeService implements FfprobeService {

  private final WorkerSessions sessions;
  private final UUID sourceNamespaceId;
  private final RemoteMediaSourceMapper sourceMapper;
  private final RemoteProbeResultMapper resultMapper = new RemoteProbeResultMapper();
  private final RemoteBitrateScanChunkMapper chunkMapper = new RemoteBitrateScanChunkMapper();

  public RemoteFfprobeService(WorkerSessions sessions, UUID sourceNamespaceId, Path sourceRoot) {
    this.sessions = sessions;
    this.sourceNamespaceId = sourceNamespaceId;
    this.sourceMapper = new RemoteMediaSourceMapper(sourceNamespaceId, sourceRoot);
  }

  @Override
  public ProbeOutcome probe(ProbeExecutionRequest request) {
    return dispatch(
        probeRequest(request).setPriority(priorityOf(request.priority())).build(),
        resultMapper::map);
  }

  /** Serves {@link com.streamarr.server.services.streaming.probe.ProbeWorkers}. */
  public boolean hasCompatibleWorker(int probeVersion) {
    return sessions.hasProbeWorker(sourceNamespaceId, probeVersion);
  }

  /**
   * Serves {@link com.streamarr.server.services.streaming.probe.KeyframePacketScanner}. A scan is
   * never a playback probe, so it always goes as a background probe.
   */
  public ProbeOutcome scanKeyframePackets(ProbeExecutionRequest request) {
    return dispatch(
        probeRequest(request)
            .setScanKeyframePackets(true)
            .setPriority(priorityOf(ProbePriority.BACKGROUND))
            .build(),
        resultMapper::map);
  }

  /** Serves {@link com.streamarr.server.services.streaming.probe.BitrateScanner}. */
  public BitrateScanChunkOutcome scanBitrateScanChunk(BitrateScanChunkRequest request) {
    var chunk = chunkMapper.chunk(request);
    return dispatch(
        probeRequest(request.sourcePath(), request.attemptId(), ProbeVersion.CURRENT)
            .setPriority(priorityOf(ProbePriority.BACKGROUND))
            .setBitrateScanChunk(chunk)
            .build(),
        report -> chunkMapper.map(chunk, report));
  }

  // The domain and the worker contract both name a probe's priority ProbePriority.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.streamarr.transcode.v1.ProbePriority priorityOf(ProbePriority priority) {
    return switch (priority) {
      case PLAYBACK -> com.streamarr.transcode.v1.ProbePriority.PROBE_PRIORITY_PLAYBACK;
      case BACKGROUND -> com.streamarr.transcode.v1.ProbePriority.PROBE_PRIORITY_BACKGROUND;
    };
  }

  private ProbeRequest.Builder probeRequest(ProbeExecutionRequest request) {
    return probeRequest(request.sourcePath(), request.attemptId(), request.probeVersion());
  }

  private ProbeRequest.Builder probeRequest(Path sourcePath, UUID attemptId, int probeVersion) {
    return ProbeRequest.newBuilder()
        .setProbeAttemptId(toProto(attemptId))
        .setProbeVersion(probeVersion)
        .setSource(sourceMapper.map(sourcePath));
  }

  private <T> T dispatch(ProbeRequest request, Function<ProbeAttemptReport, T> mapper) {
    var dispatch = sessions.dispatchProbe(request);
    var pending =
        switch (dispatch) {
          case ProbeDispatch.Dispatched(var result) -> result;
          case ProbeDispatch.Refused(var reason) -> throw refusal(reason);
        };
    try {
      return mapper.apply(pending.get());
    } catch (InterruptedException exception) {
      pending.cancel(true);
      Thread.currentThread().interrupt();
      throw new ProbeCancelledException("The server stopped waiting for the probe", exception);
    } catch (ExecutionException exception) {
      if (exception.getCause() instanceof ProbeExecutionException failure) {
        throw failure;
      }

      if (exception.getCause() instanceof TimeoutException) {
        throw new ProbeTimedOutException(exception);
      }

      throw new ProbeExecutionException(
          ItemFailureReason.TEMPORARY, "The worker returned no probe result", exception);
    }
  }

  private static RuntimeException refusal(ProbeRefusal reason) {
    return switch (reason) {
      // The probe waits for a worker without a failure, so it runs once a worker can take it.
      case WORKERS_BUSY, NO_COMPATIBLE_WORKER, NO_CONNECTED_WORKER ->
          new ProbeWorkersBusyException(reason.description());
      case INVALID_REQUEST, WORKER_UNREACHABLE, ATTEMPT_IN_PROGRESS ->
          new ProbeExecutionException(ItemFailureReason.TEMPORARY, reason.description());
    };
  }
}
