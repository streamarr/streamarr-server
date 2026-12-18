package com.streamarr.server.services.library;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.Execution;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.streamarr.probe.v1.ProbeAttemptEnded;
import com.streamarr.probe.v1.ProbeEvent;
import com.streamarr.server.fakes.FakeFfprobeService;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.probe.ProbeAttemptEnds;
import com.streamarr.server.services.streaming.PlaybackProbeService;
import com.streamarr.server.services.streaming.ProbeWorkers;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;

@Tag("IntegrationTest")
@DisplayName("Probe Event Bridge Integration Tests")
// The context stays connected to the shared NATS server, so it closes with the class.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ProbeEventBridgeIT extends AbstractProbeSchedulerIntegrationTest {

  private static final String PROBE_EVENTS = "streamarr.probe.events";
  private static final int STORED_WIDTH = 1234;

  @Autowired private ProbeAttemptEnds attemptEnds;
  @Autowired private ServerInstance serverInstance;
  @Autowired private ProbeEventBridge bridge;
  @Autowired private PlaybackProbeService playbackProbes;
  @Autowired private MeterRegistry meterRegistry;

  @TestBean ProbeWorkers probeWorkers;

  static ProbeWorkers probeWorkers() {
    return _ -> true;
  }

  private final ProbeAttemptEnds otherAttemptEnds = new ProbeAttemptEnds(new SimpleMeterRegistry());
  private NatsMessaging otherNats;
  private ProbeEventBridge otherInstance;
  private Scheduler otherScheduler;
  private Connection otherProcess;

  @DynamicPropertySource
  static void connectToNats(DynamicPropertyRegistry registry) {
    registry.add("nats.url", () -> NatsServerContainer.shared().url());
  }

  @BeforeEach
  void connectAnotherServerInstance() {
    var natsServer = NatsServerContainer.shared();
    otherNats = new NatsMessaging(new NatsProperties(natsServer.url()));
    otherInstance =
        ProbeEventBridge.builder()
            .nats(otherNats)
            .serverInstance(new ServerInstance())
            .attemptEnds(otherAttemptEnds)
            .build();
    otherNats.start();
    otherProcess = natsServer.connect();
    awaitReceiving(attemptEnds);
    awaitReceiving(otherAttemptEnds);
  }

  @AfterEach
  void disconnectAnotherServerInstance() throws InterruptedException {
    if (otherScheduler != null) {
      otherScheduler.stop();
    }

    otherNats.stop();
    otherProcess.close();
  }

  @Test
  @DisplayName(
      "Should publish the end and end the local wait when a probe attempt ends on this server"
          + " instance")
  void shouldPublishTheEndAndEndTheLocalWaitWhenAProbeAttemptEndsOnThisServerInstance()
      throws Exception {
    var mediaFileId = requestUnchangedFiles(1).getFirst().mediaFileId();
    var published = NatsTraffic.listen(otherProcess, PROBE_EVENTS, ProbeEvent.parser());
    try (var localEnd = attemptEnds.next(mediaFileId)) {

      startScheduler(
          probeExecution.toBuilder().producer(new FakeFfprobeService()).build(),
          countingCompletions(new CountDownLatch(1)));

      assertThat(published.through(attemptEnded(serverInstance.id(), mediaFileId))).isNotEmpty();
      assertThat(localEnd.await(NatsTraffic.BOUND)).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should return the stored probe well before the wait limit when another server instance"
          + " probes the file that a playback request waits for")
  void shouldReturnTheStoredProbeWhenAnotherServerInstanceProbesTheFileAPlaybackRequestWaitsFor()
      throws Exception {
    var mediaFileId = createUnchangedFiles(1).getFirst().mediaFileId();
    var heldWorker = new CountDownLatch(1);
    var worker = new FakeFfprobeService();
    worker.setDefaultProbe(defaultProbeBuilder().width(STORED_WIDTH).build());
    worker.runDuringProbe(() -> awaitRelease(heldWorker));
    otherScheduler =
        probeSchedulerStarter().toBuilder()
            .applicationListeners(List.of())
            .build()
            .start(
                probeExecution.toBuilder().producer(worker).build(),
                otherInstance,
                Clock.systemUTC())
            .scheduler();
    var requestThread = new AtomicReference<Thread>();
    try (var playback =
        Executors.newSingleThreadExecutor(
            task -> {
              requestThread.set(new Thread(task));
              return requestThread.get();
            })) {
      var request = playback.submit(() -> playbackProbes.read(mediaFileId));
      // The request waits for the attempt's end only after it read no stored probe.
      await()
          .atMost(NatsTraffic.BOUND)
          .until(
              () ->
                  waitingRequests() == 1
                      && requestThread.get().getState() == Thread.State.TIMED_WAITING);

      heldWorker.countDown();

      var probe = accepted(request.get(NatsTraffic.BOUND.toSeconds(), TimeUnit.SECONDS));
      assertThat(probe.width()).isEqualTo(STORED_WIDTH);
    }
  }

  @Test
  @DisplayName("Should keep waiting when the message of an ended attempt is this instance's own")
  void shouldKeepWaitingWhenTheMessageOfAnEndedAttemptIsThisInstancesOwn()
      throws InterruptedException {
    var ownFileId = UUID.randomUUID();
    var laterFileId = UUID.randomUUID();
    try (var ownEnd = attemptEnds.next(ownFileId);
        var laterEnd = attemptEnds.next(laterFileId)) {

      otherProcess.publish(
          PROBE_EVENTS, attemptEnded(serverInstance.id(), ownFileId).toByteArray());
      otherProcess.publish(
          PROBE_EVENTS, attemptEnded(UUID.randomUUID(), laterFileId).toByteArray());

      assertThat(laterEnd.await(NatsTraffic.BOUND)).isTrue();
      assertThat(ownEnd.await(Duration.ZERO)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should end only the next attempt's waits when another instance publishes a kind of event"
          + " this instance does not know before it")
  void shouldEndOnlyTheNextAttemptsWaitsWhenAnUnknownKindOfEventComesBeforeIt()
      throws InterruptedException {
    var unknownKindFileId = UUID.randomUUID();
    var knownFileId = UUID.randomUUID();
    var otherInstanceId = UUID.randomUUID();
    try (var unknownKindEnd = attemptEnds.next(unknownKindFileId);
        var knownEnd = attemptEnds.next(knownFileId)) {

      otherProcess.publish(
          PROBE_EVENTS,
          ProbeEvent.newBuilder()
              .setServerInstanceId(otherInstanceId.toString())
              .setUnknownFields(
                  NatsTraffic.newerKindCarrying(
                      attemptEnded(otherInstanceId, unknownKindFileId).getProbeAttemptEnded()))
              .build()
              .toByteArray());
      otherProcess.publish(PROBE_EVENTS, attemptEnded(otherInstanceId, knownFileId).toByteArray());

      assertThat(knownEnd.await(NatsTraffic.BOUND)).isTrue();
      assertThat(unknownKindEnd.await(Duration.ZERO)).isFalse();
    }
  }

  @Test
  @DisplayName("Should publish nothing when the execution of another task completes")
  void shouldPublishNothingWhenTheExecutionOfAnotherTaskCompletes() throws InterruptedException {
    var published = NatsTraffic.listen(otherProcess, PROBE_EVENTS, ProbeEvent.parser());
    var probedFileId = UUID.randomUUID();

    bridge.onExecutionComplete(completed("keyframe-packet-scan", UUID.randomUUID()));
    bridge.onExecutionComplete(completed(MediaProbeTask.NAME, probedFileId));

    assertThat(published.through(attemptEnded(serverInstance.id(), probedFileId))).hasSize(1);
  }

  private void awaitReceiving(ProbeAttemptEnds receiving) {
    var probedFileId = UUID.randomUUID();
    var probe = attemptEnded(UUID.randomUUID(), probedFileId).toByteArray();
    try (var end = receiving.next(probedFileId)) {
      NatsTraffic.publishUntil(otherProcess, PROBE_EVENTS, probe, () -> end.await(Duration.ZERO));
    }
  }

  private double waitingRequests() {
    return meterRegistry.get("streamarr.playback.probe_waits").gauge().value();
  }

  private static void awaitRelease(CountDownLatch release) {
    try {
      assertThat(release.await(NatsTraffic.BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while the worker was held", e);
    }
  }

  private static ProbeEvent attemptEnded(UUID serverInstanceId, UUID mediaFileId) {
    return ProbeEvent.newBuilder()
        .setServerInstanceId(serverInstanceId.toString())
        .setProbeAttemptEnded(ProbeAttemptEnded.newBuilder().setMediaFileId(mediaFileId.toString()))
        .build();
  }

  private static ExecutionComplete completed(String taskName, UUID mediaFileId) {
    var execution =
        new Execution(
            Instant.EPOCH, new TaskInstance<>(taskName, mediaFileId.toString(), (Void) null));
    return ExecutionComplete.success(execution, Instant.EPOCH, Instant.EPOCH);
  }
}
