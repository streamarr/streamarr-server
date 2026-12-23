package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.variantJob;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.GatedDispatchObserver;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.WorkerRegistration;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Another stream session's dispatch, stopped inside the send of its start. It holds the monitor of
 * the worker sessions until its release. Its worker reads a source that no other worker reads.
 */
final class GatedDispatch implements AutoCloseable {

  private static final Duration BOUND = Duration.ofSeconds(5);

  private final GatedDispatchObserver gate;
  private final BoundedTask<Optional<JobDispatch.Dispatched>> dispatch;

  private GatedDispatch(
      GatedDispatchObserver gate, BoundedTask<Optional<JobDispatch.Dispatched>> dispatch) {
    this.gate = gate;
    this.dispatch = dispatch;
  }

  /** Starts the dispatch and returns once it is sending. */
  static GatedDispatch sending(InProcessListener listener) {
    var sourceNamespaceId = UUID.randomUUID();
    var gate = new GatedDispatchObserver();
    ReportingWorker.connect(listener, workerOf(sourceNamespaceId), gate);
    var job = registered(jobIn(sourceNamespaceId));
    var dispatch = BoundedTask.start(() -> listener.sessions().dispatch(job, Optional.empty()));
    try {
      assertThat(gate.dispatchReached.await(BOUND.toSeconds(), TimeUnit.SECONDS))
          .as("the dispatch is sending its start")
          .isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted before the dispatch was sending", e);
    }

    return new GatedDispatch(gate, dispatch);
  }

  boolean isSending() {
    return !dispatch.isDone();
  }

  /** Lets the dispatch finish and checks that its worker took the job. */
  void release() throws Exception {
    gate.dispatchRelease.countDown();
    assertThat(dispatch.await(BOUND)).isPresent();
  }

  @Override
  public void close() {
    gate.dispatchRelease.countDown();
    dispatch.close();
  }

  private static WorkerRegistration workerOf(UUID sourceNamespaceId) {
    var registration = registration(UUID.randomUUID(), 1).toBuilder();
    registration
        .getCapabilitiesBuilder()
        .clearSourceNamespaceIds()
        .addSourceNamespaceIds(toProto(sourceNamespaceId));
    return registration.build();
  }

  private static VariantJob jobIn(UUID sourceNamespaceId) {
    var job = variantJob().toBuilder();
    job.getSourceBuilder().setSourceNamespaceId(toProto(sourceNamespaceId));
    return job.build();
  }
}
