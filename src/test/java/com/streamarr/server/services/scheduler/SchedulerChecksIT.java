package com.streamarr.server.services.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.google.protobuf.InvalidProtocolBufferException;
import com.streamarr.scheduler.v1.SchedulerWakeUp;
import com.streamarr.server.fakes.FakeTaskScheduler;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.Connection;
import io.nats.client.Subscription;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("IntegrationTest")
@DisplayName("Scheduler Checks Integration Tests")
class SchedulerChecksIT {

  private static final Duration BOUND = Duration.ofSeconds(10);

  private final MutableClock clock = new MutableClock();
  private final FakeTaskScheduler taskScheduler = new FakeTaskScheduler();
  private final ServerInstance serverInstance = new ServerInstance();
  private NatsMessaging nats;
  private SchedulerChecks checks;
  private Connection otherProcess;
  private Subscription wakeUps;

  @BeforeEach
  void connect() throws InterruptedException, TimeoutException {
    var server = NatsServerContainer.shared();
    nats = new NatsMessaging(new NatsProperties(server.url()));
    checks =
        SchedulerChecks.builder()
            .clock(clock)
            .taskScheduler(taskScheduler)
            .meterRegistry(new SimpleMeterRegistry())
            .serverInstance(serverInstance)
            .nats(Optional.of(nats))
            .build();
    nats.start();
    await().atMost(BOUND).until(nats::isConnected);
    otherProcess = server.connect();
    wakeUps = otherProcess.subscribe("streamarr.scheduler.wake.>");
    otherProcess.flush(BOUND);
  }

  @AfterEach
  void disconnect() throws InterruptedException {
    nats.stop();
    otherProcess.close();
  }

  @Test
  @DisplayName("Should send one wake-up when a shutdown releases two executions within one second")
  void shouldSendOneWakeUpWhenAShutdownReleasesTwoExecutionsWithinOneSecond() throws Exception {
    checks.released(ServerScheduler.PROBE);
    checks.released(ServerScheduler.PROBE);

    assertThat(wakeUpsBefore(ServerScheduler.LIBRARY_OPERATION))
        .containsExactly(ServerScheduler.PROBE.schedulerName());
    assertThat(taskScheduler.pendingTaskCount()).isZero();
  }

  @Test
  @DisplayName(
      "Should send no wake-up and set no timer when a shutdown releases an execution within a"
          + " second of the scheduler's last wake-up")
  void shouldSendNoWakeUpAndSetNoTimerWhenAShutdownReleasesWithinASecondOfTheLastWakeUp()
      throws Exception {
    checks.scheduled(ServerScheduler.PROBE, clock.instant());
    clock.advance(Duration.ofMillis(500));

    checks.released(ServerScheduler.PROBE);

    assertThat(wakeUpsBefore(ServerScheduler.LIBRARY_OPERATION))
        .containsExactly(ServerScheduler.PROBE.schedulerName());
    assertThat(taskScheduler.pendingTaskCount()).isZero();
  }

  // The same connection sends the marker last, and NATS keeps one connection's order.
  private List<String> wakeUpsBefore(ServerScheduler marker)
      throws InterruptedException, InvalidProtocolBufferException {
    checks.released(marker);
    var schedulers = new ArrayList<String>();
    while (true) {
      var message = wakeUps.nextMessage(BOUND);
      assertThat(message).as("A wake-up within %s", BOUND).isNotNull();
      var wakeUp = SchedulerWakeUp.parseFrom(message.getData());
      if (!wakeUp.getServerInstanceId().equals(serverInstance.id().toString())) {
        continue;
      }

      if (wakeUp.getScheduler().equals(marker.schedulerName())) {
        return schedulers;
      }

      schedulers.add(wakeUp.getScheduler());
    }
  }
}
