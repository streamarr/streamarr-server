package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.WORKER_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.v1.ProbeAttemptReportMetadata;
import com.streamarr.transcode.v1.ProbeAttemptResult;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VideoCodecFamily;
import com.streamarr.transcode.v1.VideoEncodeFeature;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import com.streamarr.transcode.v1.WorkerVerifiedVideoEncoder;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

final class LiveWorkerConnectionRegistryFixture {

  private LiveWorkerConnectionRegistryFixture() {}

  // Wait for contention while the test holds the gate. A future can show cancellation
  // before the thread cancelling it has entered its callback.
  static <T> FutureTask<T> startBlocked(FutureTask<T> task) {
    var caller = Thread.startVirtualThread(task);
    await()
        .atMost(5, TimeUnit.SECONDS)
        .untilAsserted(
            () -> assertThat(caller.getState()).isIn(Thread.State.BLOCKED, Thread.State.WAITING));
    return task;
  }

  static WorkerServices defaultRegistry() {
    return registryWaking(new HeldSegmentRequests(new SimpleMeterRegistry()));
  }

  static WorkerServices registryWaking(HeldSegmentRequests heldRequests) {
    return registry(WorkerSessionServerConfiguration.builder().build(), heldRequests);
  }

  static WorkerServices registryWith(WorkerSessionServerConfiguration configuration) {
    return registry(configuration, new HeldSegmentRequests(new SimpleMeterRegistry()));
  }

  static WorkerRegistration registration() {
    return registration(WORKER_ID, 1);
  }

  static WorkerRegistration registration(UUID workerId, int availableSlots) {
    return WorkerRegistration.newBuilder()
        .setWorker(
            WorkerIdentity.newBuilder()
                .setWorkerId(toProto(workerId))
                .setBootId(toProto(UUID.randomUUID())))
        .setCapabilities(
            WorkerCapabilities.newBuilder().addSourceNamespaceIds(toProto(SOURCE_NAMESPACE_ID)))
        .setAvailableSlots(availableSlots)
        .build();
  }

  static WorkerRegistration registration(UUID workerId, WorkerVerifiedVideoEncoder... encoders) {
    var registration = registration(workerId, 1).toBuilder();
    registration.getCapabilitiesBuilder().addAllVideoEncoders(List.of(encoders));
    return registration.build();
  }

  static WorkerVerifiedVideoEncoder svtAv1Encoder(List<VideoEncodeFeature> features) {
    return softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "libsvtav1").toBuilder()
        .setKeyframeVerified(true)
        .addAllEncodeFeatures(features)
        .build();
  }

  static StreamObserver<EstablishWorkerSessionResponse> collecting(
      List<EstablishWorkerSessionResponse> responses) {
    return new StreamObserver<>() {
      @Override
      public void onNext(EstablishWorkerSessionResponse value) {
        responses.add(value);
      }

      @Override
      public void onError(Throwable throwable) {
        throw new AssertionError("Replacement worker should remain connected", throwable);
      }

      @Override
      public void onCompleted() {
        throw new AssertionError("Replacement worker should remain connected");
      }
    };
  }

  // A job on a worker's software encoder asks for it, so the worker runs it whichever encoder it
  // prefers (ADR 0044).
  static VariantJob softwareEncoderAskedFor(VariantJob job) {
    var asked = job.toBuilder();
    asked.getDecisionBuilder().getVideoBuilder().setSoftwareEncoder(true);
    return asked.build();
  }

  /** The first message of a report call, before it names a probe attempt and a length. */
  static ProbeAttemptReportMetadata.Builder reportingSession(
      UUID workerSessionId, WorkerIdentity worker) {
    return ProbeAttemptReportMetadata.newBuilder()
        .setWorkerSessionId(toProto(workerSessionId))
        .setWorker(worker);
  }

  /** Sends a probe report that holds the result alone, as the other overload sends a report. */
  static ReportCall report(
      WorkerServices registry,
      ProbeAttemptReportMetadata.Builder session,
      ProbeAttemptResult result)
      throws Exception {
    return report(registry, session, ProbeAttemptReport.newBuilder().setResult(result).build());
  }

  /**
   * Sends the probe report to the registry as its worker does: in a report call of the worker that
   * the metadata names, for the probe attempt that the report's result names.
   */
  static ReportCall report(
      WorkerServices registry,
      ProbeAttemptReportMetadata.Builder session,
      ProbeAttemptReport report)
      throws Exception {
    var service = new WorkerSessionGrpcService(registry.routes(), new FakeSegmentStore());
    return ReportCall.open(service, fromProto(session.getWorker().getWorkerId()))
        .report(session.clone().setProbeAttemptId(report.getResult().getProbeAttemptId()), report);
  }

  /** Sends a probe report that holds the result alone, as the other overload sends a report. */
  static ReportCall report(
      InProcessListener listener,
      ProbeAttemptReportMetadata.Builder session,
      ProbeAttemptResult result)
      throws Exception {
    return report(listener, session, ProbeAttemptReport.newBuilder().setResult(result).build());
  }

  /**
   * Sends the probe report to the listener's service as its worker does: in a report call of the
   * worker that the metadata names, for the probe attempt that the report's result names.
   */
  static ReportCall report(
      InProcessListener listener,
      ProbeAttemptReportMetadata.Builder session,
      ProbeAttemptReport report)
      throws Exception {
    return ReportCall.open(listener.service(), fromProto(session.getWorker().getWorkerId()))
        .report(session.clone().setProbeAttemptId(report.getResult().getProbeAttemptId()), report);
  }

  static WorkerServices registryMeteredBy(MeterRegistry meterRegistry) {
    return WorkerServices.builder()
        .eventPublisher(new CapturingEventPublisher())
        .configuration(WorkerSessionServerConfiguration.builder().build())
        .meterRegistry(meterRegistry)
        .heldRequests(new HeldSegmentRequests(new SimpleMeterRegistry()))
        .build();
  }

  private static WorkerServices registry(
      WorkerSessionServerConfiguration configuration, HeldSegmentRequests heldRequests) {
    return WorkerServices.builder()
        .eventPublisher(new CapturingEventPublisher())
        .configuration(configuration)
        .meterRegistry(new SimpleMeterRegistry())
        .heldRequests(heldRequests)
        .build();
  }
}
