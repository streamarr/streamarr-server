package com.streamarr.server.services.artwork;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.kagkarlsson.scheduler.task.Execution;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.streamarr.server.domain.media.ArtworkTarget;
import com.streamarr.server.domain.media.ImageEntityType;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.ProxiedNatsServer;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.services.concurrency.ResultWait;
import com.streamarr.server.services.concurrency.Sleeper;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("IntegrationTest")
@DisplayName("Artwork Event Bridge Integration Tests")
class ArtworkEventBridgeIT {

  // Below the 30 s between checks of all pending artwork, so only an event or a wake ends a wait.
  private static final Duration BOUND = Duration.ofSeconds(10);
  private static final Duration CONNECT_BOUND = Duration.ofSeconds(30);

  @Test
  @DisplayName(
      "Should end a wait for a target's primary artwork on another server instance when an attempt"
          + " at the target's steps ends")
  void shouldEndAWaitForATargetsPrimaryArtworkOnAnotherServerInstanceWhenAnAttemptEnds()
      throws Exception {
    var url = NatsServerContainer.shared().url();
    var publishingNats = new NatsMessaging(new NatsProperties(url));
    var receivingNats = new NatsMessaging(new NatsProperties(url));
    var publishing = bridge(publishingNats, new ArtworkAttemptEnds(new SimpleMeterRegistry()));
    var receivingEnds = new ArtworkAttemptEnds(new SimpleMeterRegistry());
    bridge(receivingNats, receivingEnds);
    publishingNats.start();
    receivingNats.start();
    var target = new ArtworkTarget(UUID.randomUUID(), ImageEntityType.MOVIE);
    var recorded = new AtomicBoolean();

    try (var wait = waitForArtwork(receivingEnds, target.targetId(), recorded)) {
      recorded.set(true);
      // The other instance subscribes on threads of its own, so the attempt ends until one arrives.
      await()
          .atMost(BOUND)
          .until(() -> {
            publishing.onExecutionComplete(attemptEnded(target));
            return wait.isDone();
          });

      assertThat(wait.await(BOUND)).isEmpty();
    } finally {
      publishingNats.stop();
      receivingNats.stop();
    }
  }

  @Test
  @DisplayName(
      "Should read all pending artwork once when the connection to NATS is restored while a wait"
          + " waits")
  void shouldReadAllPendingArtworkOnceWhenTheConnectionToNatsIsRestoredWhileAWaitWaits()
      throws Exception {
    try (var nats = ProxiedNatsServer.start()) {
      var messaging = new NatsMessaging(new NatsProperties(nats.url()));
      var attemptEnds = new ArtworkAttemptEnds(new SimpleMeterRegistry());
      bridge(messaging, attemptEnds);
      messaging.start();
      await().atMost(CONNECT_BOUND).until(messaging::isConnected);
      var recorded = new AtomicBoolean();

      try (var wait = waitForArtwork(attemptEnds, UUID.randomUUID(), recorded)) {
        await().atMost(BOUND).until(wait::isWaiting);
        nats.cut();
        await().atMost(CONNECT_BOUND).until(() -> !messaging.isConnected());
        recorded.set(true);
        nats.restore();

        assertThat(wait.await(CONNECT_BOUND)).isEmpty();
      } finally {
        messaging.stop();
      }
    }
  }

  private static ArtworkEventBridge bridge(NatsMessaging nats, ArtworkAttemptEnds attemptEnds) {
    return ArtworkEventBridge.builder()
        .nats(nats)
        .serverInstance(new ServerInstance())
        .attemptEnds(attemptEnds)
        .build();
  }

  // A wait that checks again only when an event names the target or a wake prompts a full read.
  private static BoundedTask<Set<UUID>> waitForArtwork(
      ArtworkAttemptEnds attemptEnds, UUID targetId, AtomicBoolean recorded) {
    UnaryOperator<Set<UUID>> read = targetIds -> recorded.get() ? Set.of() : targetIds;
    var wait =
        ResultWait.<UUID>builder()
            .events(attemptEnds.events())
            .clock(Clock.systemUTC())
            .sleeper(Sleeper.parking())
            .checkInterval(Duration.ofHours(1))
            .pending(Set.of(targetId))
            .readAll(read)
            .readNamed(read)
            .build();
    return BoundedTask.start(wait::await);
  }

  private static ExecutionComplete attemptEnded(ArtworkTarget target) {
    var now = Instant.now();
    var execution =
        new Execution(
            now,
            new TaskInstance<>(
                "primary-artwork-steps", ArtworkStepsTask.instanceId(target), target),
            true,
            "artwork-event-bridge-it",
            null,
            null,
            0,
            now,
            1L);
    return ExecutionComplete.success(execution, now, now);
  }
}
