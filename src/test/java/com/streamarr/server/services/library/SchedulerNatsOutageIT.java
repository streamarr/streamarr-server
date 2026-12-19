package com.streamarr.server.services.library;

import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.kagkarlsson.scheduler.event.AbstractSchedulerListener;
import com.streamarr.scheduler.v1.SchedulerWakeUp;
import com.streamarr.server.fakes.FakeFfprobeService;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.fixtures.ProxiedNatsServer;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.scheduler.ServerScheduler;
import com.streamarr.server.services.streaming.PlaybackProbeService;
import com.streamarr.server.services.streaming.ProbeWorkers;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.LibraryOperationDriver;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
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
@DisplayName("Scheduler checks during a NATS outage")
// The context reaches NATS through the test's own proxy, so it closes with the class.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SchedulerNatsOutageIT extends AbstractProbeSchedulerIntegrationTest {

  private static final ProxiedNatsServer NATS = ProxiedNatsServer.start();
  private static final Duration BOUND = Duration.ofSeconds(30);
  private static final String WAKE_UPS_RECEIVED = "streamarr.scheduler.wake_ups_received";

  @Autowired private NatsMessaging nats;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private PlaybackProbeService playbackProbes;
  @Autowired private LibraryOperationDriver libraryOperationDriver;

  @TestBean ProbeWorkers probeWorkers;

  static ProbeWorkers probeWorkers() {
    return _ -> true;
  }

  @DynamicPropertySource
  static void connectThroughAProxy(DynamicPropertyRegistry registry) {
    registry.add("nats.url", NATS::url);
  }

  @AfterAll
  static void stopNats() {
    NATS.close();
  }

  @BeforeEach
  void awaitNats() {
    await().atMost(BOUND).until(nats::isConnected);
  }

  @AfterEach
  void restoreNats() {
    NATS.restore();
  }

  @Test
  @DisplayName("Should check every scheduler about once per second while NATS is disconnected")
  void shouldCheckEverySchedulerAboutOncePerSecondWhileNatsIsDisconnected() {
    var before = outageChecks();
    var cut = System.nanoTime();

    NATS.cut();

    await()
        .atMost(BOUND)
        .until(() ->
            outageChecks().entrySet().stream()
                .allMatch(checks -> checks.getValue() >= before.get(checks.getKey()) + 3));
    var seconds = (long) Math.ceil((System.nanoTime() - cut) / 1e9);
    assertThat(outageChecks())
        .allSatisfy((scheduler, checks) ->
            assertThat(checks - before.get(scheduler)).isLessThanOrEqualTo(seconds + 1.0));
  }

  @Test
  @DisplayName(
      "Should finish a scan and a never-probed file's playback probe during a NATS outage, and"
          + " answer wake-ups again once NATS reconnects")
  void shouldFinishAScanAndAPlaybackProbeDuringANatsOutageAndAnswerWakeUpsOnceNatsReconnects()
      throws Exception {
    var files = createUnchangedFiles(2);
    startScheduler(
        probeExecution.toBuilder().producer(new FakeFfprobeService()).build(),
        new AbstractSchedulerListener() {});
    NATS.cut();
    await().atMost(BOUND).until(() -> !nats.isConnected());

    var probe = accepted(playbackProbes.read(files.getFirst().mediaFileId()));
    BoundedTask.runWithin(BOUND, () -> libraryOperationDriver.scanToEnd(libraryId()));

    assertThat(probe).isNotNull();
    assertPublished(files);
    NATS.restore();
    await().atMost(BOUND).until(nats::isConnected);
    awaitAnsweredWakeUp();
  }

  private void awaitAnsweredWakeUp() throws InterruptedException {
    var scheduler = ServerScheduler.LIBRARY_OPERATION.schedulerName();
    var received = wakeUpsReceived(scheduler);
    var wakeUp =
        SchedulerWakeUp.newBuilder()
            .setServerInstanceId(UUID.randomUUID().toString())
            .setScheduler(scheduler)
            .build();
    try (var otherProcess = NATS.server().connect()) {
      NatsTraffic.publishUntil(
          otherProcess,
          "streamarr.scheduler.wake." + scheduler,
          wakeUp.toByteArray(),
          () -> wakeUpsReceived(scheduler) > received);
    }
  }

  private Map<ServerScheduler, Double> outageChecks() {
    return Arrays.stream(ServerScheduler.values())
        .collect(
            Collectors.toMap(
                Function.identity(),
                scheduler ->
                    count(
                        meterRegistry
                            .find("streamarr.scheduler.checks")
                            .tags("scheduler", scheduler.schedulerName(), "cause", "outage")
                            .counter())));
  }

  private double wakeUpsReceived(String scheduler) {
    return count(meterRegistry.find(WAKE_UPS_RECEIVED).tag("scheduler", scheduler).counter());
  }

  private static double count(Counter counter) {
    return Optional.ofNullable(counter).map(Counter::count).orElse(0.0);
  }
}
