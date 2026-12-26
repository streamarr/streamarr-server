package com.streamarr.server.services.streaming.streamsession;

import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fixtures.HelmChartWorker;
import com.streamarr.server.fixtures.WorkerContainerFixture;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import com.streamarr.server.services.streaming.remote.WorkerSessionServer;
import com.streamarr.server.services.streaming.remote.WorkerSessionServerConfiguration;
import com.streamarr.server.services.streaming.remote.WorkerSessions;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import org.springframework.context.ApplicationEventPublisher;

final class WorkerStreamingSmokeFixture implements AutoCloseable {
  private final UUID sourceNamespaceId = UUID.randomUUID();
  private final WorkerSessionServer server;
  private final WorkerSessions workerSessions;
  private final Path sourceRoot;
  private final LocalSegmentStore segmentStore;
  private volatile MediaSegmentPublicationListener uploadCredits;
  private WorkerContainerFixture worker;

  // The event publisher defaults to one that only captures, so no listener of the rig reacts.
  @Builder
  private WorkerStreamingSmokeFixture(
      Path sourceRoot,
      LocalSegmentStore segmentStore,
      String ffmpegScript,
      ApplicationEventPublisher eventPublisher) {
    this.sourceRoot = sourceRoot;
    this.segmentStore = segmentStore;
    var rigEvents = Optional.ofNullable(eventPublisher).orElseGet(CapturingEventPublisher::new);
    var configuration =
        WorkerSessionServerConfiguration.builder().address("127.0.0.1").port(0).build();
    server = new WorkerSessionServer(configuration);
    workerSessions =
        WorkerSessions.builder()
            .stillRegistered(_ -> true)
            .eventPublisher(event -> publish(event, rigEvents))
            .configuration(configuration)
            .listener(server)
            .segmentStore(segmentStore)
            .meterRegistry(new SimpleMeterRegistry())
            .build();
    worker = workerBuilder().availableSlots(3).ffmpegScript(ffmpegScript).build();
  }

  private WorkerContainerFixture.WorkerContainerFixtureBuilder workerBuilder() {
    return WorkerContainerFixture.builder()
        .server(server)
        .sourceNamespaceId(sourceNamespaceId)
        .sourceRoot(sourceRoot);
  }

  void start() throws Exception {
    workerSessions.start();
    worker.start();
  }

  /** Stops the worker and starts the Helm chart's worker in its place. */
  void replaceWorkerWith(HelmChartWorker helmChart) throws Exception {
    worker.close();
    await()
        .atMost(Duration.ofSeconds(30))
        .until(() -> workerSessions.availableSlots(sourceNamespaceId) == 0);
    worker = workerBuilder().helmChart(helmChart).build();
    worker.start();
  }

  // As the application does, credit each media segment that a worker's upload stores to the job
  // attempt that uploaded it. The relocation rule counts only that credited output, so a rig
  // without the credit relocates where the application waits.
  void creditUploadsTo(MediaSegmentPublicationListener publications) {
    uploadCredits = publications;
  }

  private void publish(Object event, ApplicationEventPublisher rigEvents) {
    var credits = uploadCredits;
    if (credits != null && event instanceof MediaSegmentPublishedEvent published) {
      credits.onMediaSegmentPublished(published);
    }

    rigEvents.publishEvent(event);
  }

  WorkerSessions workerSessions() {
    return workerSessions;
  }

  UUID sourceNamespaceId() {
    return sourceNamespaceId;
  }

  WorkerContainerFixture worker() {
    return worker;
  }

  void stopStreamSessionsAndClose(Collection<StreamSessionRegistration> registrations) {
    try {
      registrations.forEach(workerSessions::stopStreamSession);
    } finally {
      close();
    }
  }

  @Override
  public void close() {
    try {
      worker.close();
    } finally {
      closeSessionServerAndSegmentStore();
    }
  }

  private void closeSessionServerAndSegmentStore() {
    try {
      workerSessions.close();
    } finally {
      segmentStore.shutdown();
    }
  }
}
