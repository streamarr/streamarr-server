package com.streamarr.server.services.streaming.remote.probe;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.serverConfigurationBuilder;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.streaming.BitrateScanChunkRequest;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.ProbeExecutionRequest;
import com.streamarr.server.domain.streaming.ProbePriority;
import com.streamarr.server.domain.streaming.StreamMeasurements;
import com.streamarr.server.exceptions.ProbeCancelledException;
import com.streamarr.server.exceptions.ProbeTimedOutException;
import com.streamarr.server.exceptions.ProbeWorkersBusyException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fixtures.LoopbackProbeWorker;
import com.streamarr.server.services.streaming.remote.ProbeRefusal;
import com.streamarr.server.services.streaming.remote.WorkerSessionServer;
import com.streamarr.server.services.streaming.remote.WorkerSessionServerConfiguration;
import com.streamarr.server.services.streaming.remote.WorkerSessions;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.CancelProbeCommand;
import com.streamarr.transcode.v1.ProbeCancelReason;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.support.GenericApplicationContext;

@Tag("UnitTest")
@DisplayName("Remote Ffprobe Service Tests")
class RemoteFfprobeServiceTest {

  private static final Duration BOUND = Duration.ofSeconds(5);
  // The server starts the timeout only after it sends the start command, and the test worker never
  // answers, so the probe always ends at the timeout. Only the moment it fires varies.
  private static final Duration ELAPSED_TIMEOUT = Duration.ofNanos(1);

  @TempDir Path tempDir;

  @ParameterizedTest
  @ValueSource(
      strings = {".", "../outside.mkv", "nested/../../outside.mkv", "../movies-extra/film.mkv"})
  @DisplayName("Should reject probing when the source is not a file within its namespace")
  void shouldRejectProbingWhenSourceIsNotFileWithinItsNamespace(String relativePath) {
    var sourceRoot = tempDir.resolve("movies");
    var configuration = serverConfigurationBuilder().build();
    var server = new WorkerSessionServer(configuration);
    try (var sessions =
        WorkerSessions.builder()
            .stillRegistered(_ -> true)
            .eventPublisher(new CapturingEventPublisher())
            .configuration(configuration)
            .listener(server)
            .segmentStore(new FakeSegmentStore())
            .meterRegistry(new SimpleMeterRegistry())
            .build()) {
      var service = new RemoteFfprobeService(sessions, SOURCE_NAMESPACE_ID, sourceRoot);
      var request =
          ProbeExecutionRequest.builder()
              .attemptId(UUID.randomUUID())
              .probeVersion(ProbeVersion.CURRENT)
              .sourcePath(sourceRoot.resolve(relativePath))
              .priority(ProbePriority.BACKGROUND)
              .build();

      assertThatThrownBy(() -> service.probe(request))
          .isExactlyInstanceOf(TranscodeException.class)
          .hasMessage("Media source is outside the configured source namespace");
    }
  }

  @ParameterizedTest
  @EnumSource(ProbePriority.class)
  @DisplayName("Should defer the probe without a failure when no worker is connected")
  void shouldDeferTheProbeWithoutAFailureWhenNoWorkerIsConnected(ProbePriority priority)
      throws IOException {
    var sourceRoot = Files.createDirectories(tempDir.resolve("movies"));
    var configuration = serverConfigurationBuilder().build();
    var server = new WorkerSessionServer(configuration);
    try (var sessions =
        WorkerSessions.builder()
            .stillRegistered(_ -> true)
            .eventPublisher(new CapturingEventPublisher())
            .configuration(configuration)
            .listener(server)
            .segmentStore(new FakeSegmentStore())
            .meterRegistry(new SimpleMeterRegistry())
            .build()) {
      sessions.start();
      var service = new RemoteFfprobeService(sessions, SOURCE_NAMESPACE_ID, sourceRoot);
      var request =
          ProbeExecutionRequest.builder()
              .attemptId(UUID.randomUUID())
              .probeVersion(ProbeVersion.CURRENT)
              .sourcePath(Files.createFile(sourceRoot.resolve("film.mkv")))
              .priority(priority)
              .build();

      assertThatThrownBy(() -> service.probe(request))
          .isExactlyInstanceOf(ProbeWorkersBusyException.class)
          .hasMessage(ProbeRefusal.NO_CONNECTED_WORKER.description());
    }
  }

  @ParameterizedTest
  @EnumSource(ProbePriority.class)
  @DisplayName(
      "Should tell the worker that the probe timed out when the probe reaches the probe timeout")
  void shouldTellWorkerProbeTimedOutWhenProbeReachesProbeTimeout(ProbePriority priority)
      throws Exception {
    var configuration = serverConfigurationBuilder().probeTimeout(ELAPSED_TIMEOUT).build();
    var server = new WorkerSessionServer(configuration);
    try (var sessions = sessions(server, configuration)) {
      sessions.start();
      try (var worker = worker(server, sessions)) {
        var service = new RemoteFfprobeService(sessions, SOURCE_NAMESPACE_ID, sourceRoot());
        var request = request(priority);

        try (var probe = BoundedTask.start(() -> service.probe(request))) {
          assertThat(worker.nextResponse().hasStartProbe()).isTrue();

          assertThatThrownBy(() -> probe.await(BOUND))
              .isInstanceOfSatisfying(
                  ProbeTimedOutException.class,
                  failure -> assertThat(failure.reason()).isEqualTo(ItemFailureReason.TEMPORARY));
          assertThat(withoutTarget(worker.nextResponse().getCancelProbe()))
              .isEqualTo(cancel(request, ProbeCancelReason.PROBE_CANCEL_REASON_TIMEOUT));
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should tell the worker that the scan timed out when a keyframe packet scan reaches the scan timeout")
  void shouldTellWorkerScanTimedOutWhenKeyframePacketScanReachesScanTimeout() throws Exception {
    var configuration = serverConfigurationBuilder().keyframeScanTimeout(ELAPSED_TIMEOUT).build();
    var server = new WorkerSessionServer(configuration);
    try (var sessions = sessions(server, configuration)) {
      sessions.start();
      try (var worker = worker(server, sessions)) {
        var service = new RemoteFfprobeService(sessions, SOURCE_NAMESPACE_ID, sourceRoot());
        var request = request(ProbePriority.BACKGROUND);

        try (var scan = BoundedTask.start(() -> service.scanKeyframePackets(request))) {
          assertThat(worker.nextResponse().getStartProbe().getRequest().getScanKeyframePackets())
              .isTrue();

          assertThatThrownBy(() -> scan.await(BOUND)).isInstanceOf(ProbeTimedOutException.class);
          assertThat(withoutTarget(worker.nextResponse().getCancelProbe()))
              .isEqualTo(cancel(request, ProbeCancelReason.PROBE_CANCEL_REASON_TIMEOUT));
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should tell the worker that the chunk timed out when a bitrate scan chunk reaches the chunk"
          + " timeout")
  void shouldTellWorkerChunkTimedOutWhenBitrateScanChunkReachesChunkTimeout() throws Exception {
    var configuration =
        serverConfigurationBuilder()
            .keyframeScanTimeout(Duration.ofHours(1))
            .bitrateScanChunkTimeout(ELAPSED_TIMEOUT)
            .build();
    var server = new WorkerSessionServer(configuration);
    try (var sessions = sessions(server, configuration)) {
      sessions.start();
      try (var worker =
          LoopbackProbeWorker.builder()
              .sessions(sessions)
              .port(server.port())
              .probeVersion(ProbeVersion.CURRENT)
              .backgroundProbeCapacity(1)
              .measurementVersion(StreamMeasurements.CURRENT_VERSION)
              .build()) {
        var service = new RemoteFfprobeService(sessions, SOURCE_NAMESPACE_ID, sourceRoot());
        var chunk =
            BitrateScanChunkRequest.builder()
                .sourcePath(Files.createFile(sourceRoot().resolve("film.mkv")))
                .attemptId(UUID.randomUUID())
                .measurementVersion(StreamMeasurements.CURRENT_VERSION)
                .measuredStreamIndexes(List.of(0))
                .timeBaseNumerator(1)
                .timeBaseDenominator(90_000)
                .keyframes(List.of(new KeyframePosition(0, 0)))
                .end(Optional.empty())
                .firstChunk(true)
                .build();

        try (var scan = BoundedTask.start(() -> service.scanBitrateScanChunk(chunk))) {
          assertThat(worker.nextResponse().getStartProbe().getRequest().hasBitrateScanChunk())
              .isTrue();

          assertThatThrownBy(() -> scan.await(BOUND)).isInstanceOf(ProbeTimedOutException.class);
          assertThat(withoutTarget(worker.nextResponse().getCancelProbe()))
              .isEqualTo(
                  CancelProbeCommand.newBuilder()
                      .setProbeAttemptId(toProto(chunk.attemptId()))
                      .setReason(ProbeCancelReason.PROBE_CANCEL_REASON_TIMEOUT)
                      .build());
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should tell the worker another reason when the server stops waiting for a probe while running")
  void shouldTellWorkerAnotherReasonWhenServerStopsWaitingForProbeWhileRunning() throws Exception {
    var configuration = serverConfigurationBuilder().build();
    var server = new WorkerSessionServer(configuration);
    try (var sessions = sessions(server, configuration)) {
      sessions.start();
      try (var worker = worker(server, sessions)) {
        var service = new RemoteFfprobeService(sessions, SOURCE_NAMESPACE_ID, sourceRoot());
        var request = request(ProbePriority.BACKGROUND);

        try (var probe = BoundedTask.start(() -> service.probe(request))) {
          assertThat(worker.nextResponse().hasStartProbe()).isTrue();

          probe.interrupt();

          assertThatThrownBy(() -> probe.await(BOUND)).isInstanceOf(ProbeCancelledException.class);
          assertThat(withoutTarget(worker.nextResponse().getCancelProbe()))
              .isEqualTo(cancel(request, ProbeCancelReason.PROBE_CANCEL_REASON_OTHER));
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should tell the worker that the server is shutting down when the application stops a probe during shutdown")
  void shouldTellWorkerServerIsShuttingDownWhenApplicationStopsProbeDuringShutdown()
      throws Exception {
    var configuration = serverConfigurationBuilder().build();
    var server = new WorkerSessionServer(configuration);
    try (var sessions = sessions(server, configuration)) {
      sessions.start();
      try (var worker = worker(server, sessions)) {
        var service = new RemoteFfprobeService(sessions, SOURCE_NAMESPACE_ID, sourceRoot());
        var request = request(ProbePriority.BACKGROUND);

        try (var probe = BoundedTask.start(() -> service.probe(request))) {
          assertThat(worker.nextResponse().hasStartProbe()).isTrue();
          var stopping = new ProbeStoppedAtShutdown(probe, worker);

          try (var context = new GenericApplicationContext()) {
            context.registerBean("workerSessions", WorkerSessions.class, () -> sessions);
            context.registerBean(
                ProbeStoppedAtShutdown.class,
                () -> stopping,
                definition -> definition.setDependsOn("workerSessions"));
            context.refresh();
          }

          assertThatThrownBy(() -> probe.await(BOUND)).isInstanceOf(ProbeCancelledException.class);
          assertThat(
                  withoutTarget(
                      stopping.commandSentAtShutdown().get(BOUND.toNanos(), TimeUnit.NANOSECONDS)))
              .isEqualTo(cancel(request, ProbeCancelReason.PROBE_CANCEL_REASON_SERVER_SHUTDOWN));
        }
      }
    }
  }

  /**
   * Stops a probe as a stopping scheduler does. The context destroys this bean before the worker
   * sessions that it depends on, so the probe stops while the worker's session is still open.
   */
  private record ProbeStoppedAtShutdown(
      BoundedTask<?> probe,
      LoopbackProbeWorker worker,
      CompletableFuture<CancelProbeCommand> commandSentAtShutdown)
      implements AutoCloseable {

    private ProbeStoppedAtShutdown(BoundedTask<?> probe, LoopbackProbeWorker worker) {
      this(probe, worker, new CompletableFuture<>());
    }

    @Override
    public void close() throws InterruptedException {
      probe.interrupt();
      commandSentAtShutdown.complete(worker.nextResponse().getCancelProbe());
    }
  }

  private static WorkerSessions sessions(
      WorkerSessionServer server, WorkerSessionServerConfiguration configuration) {
    return WorkerSessions.builder()
        .stillRegistered(_ -> true)
        .eventPublisher(new CapturingEventPublisher())
        .configuration(configuration)
        .listener(server)
        .segmentStore(new FakeSegmentStore())
        .meterRegistry(new SimpleMeterRegistry())
        .build();
  }

  private static LoopbackProbeWorker worker(WorkerSessionServer server, WorkerSessions sessions)
      throws Exception {
    return LoopbackProbeWorker.builder()
        .sessions(sessions)
        .port(server.port())
        .probeVersion(ProbeVersion.CURRENT)
        .backgroundProbeCapacity(1)
        .build();
  }

  private Path sourceRoot() throws IOException {
    return Files.createDirectories(tempDir.resolve("movies"));
  }

  private ProbeExecutionRequest request(ProbePriority priority) throws IOException {
    return ProbeExecutionRequest.builder()
        .attemptId(UUID.randomUUID())
        .probeVersion(ProbeVersion.CURRENT)
        .sourcePath(Files.createFile(sourceRoot().resolve("film.mkv")))
        .priority(priority)
        .build();
  }

  // The worker's boot identity is random, so the command is compared without its target.
  private static CancelProbeCommand cancel(
      ProbeExecutionRequest request, ProbeCancelReason reason) {
    return CancelProbeCommand.newBuilder()
        .setProbeAttemptId(toProto(request.attemptId()))
        .setReason(reason)
        .build();
  }

  private static CancelProbeCommand withoutTarget(CancelProbeCommand command) {
    return command.toBuilder().clearTarget().build();
  }
}
