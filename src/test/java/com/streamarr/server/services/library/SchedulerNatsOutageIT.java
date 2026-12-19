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
import java.util.Optional;
import java.util.UUID;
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
  // Ticks a second apart reach three checks within three seconds; ticks 5 s apart would not.
  private static final Duration THREE_TICKS_AND_SLACK = Duration.ofSeconds(6);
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
  @DisplayName(
      "Should check the probe scheduler about once per second when NATS is disconnected and the"
          + " scheduler polls only once an hour")
  void shouldCheckTheProbeSchedulerAboutOncePerSecondWhenNatsIsDisconnectedAndItPollsHourly() {
    startScheduler(probeExecution, Duration.ofHours(1));
    NATS.cut();
    await().atMost(BOUND).until(() -> !nats.isConnected());
    var before = outageChecks();
    var started = System.nanoTime();

    await().atMost(THREE_TICKS_AND_SLACK).until(() -> outageChecks() >= before + 3);

    var seconds = (long) Math.ceil((System.nanoTime() - started) / 1e9);
    assertThat(outageChecks() - before).isLessThanOrEqualTo(seconds + 1.0);
  }

  @Test
  @DisplayName(
      "Should finish a scan and a never-probed file's playback probe, and answer wake-ups after NATS"
          + " reconnects, when NATS drops for a while")
  void shouldFinishAScanAndAPlaybackProbeAndAnswerWakeUpsAfterwardsWhenNatsDropsForAWhile()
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

  // Counted where the scheduler queries PostgreSQL for due work.
  private double outageChecks() {
    return count(
        meterRegistry
            .find("streamarr.scheduler.checks")
            .tags("scheduler", ServerScheduler.PROBE.schedulerName(), "cause", "outage")
            .counter());
  }

  private double wakeUpsReceived(String scheduler) {
    return count(meterRegistry.find(WAKE_UPS_RECEIVED).tag("scheduler", scheduler).counter());
  }

  private static double count(Counter counter) {
    return Optional.ofNullable(counter).map(Counter::count).orElse(0.0);
  }
}
