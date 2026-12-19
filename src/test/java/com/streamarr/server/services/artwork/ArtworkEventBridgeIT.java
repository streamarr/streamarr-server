package com.streamarr.server.services.artwork;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.services.artwork.events.ArtworkResultsStoredEvent;
import com.streamarr.server.services.concurrency.ResultWait;
import com.streamarr.server.services.concurrency.Sleeper;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("IntegrationTest")
@DisplayName("Artwork Event Bridge Integration Tests")
class ArtworkEventBridgeIT {

  private static final Duration BOUND = Duration.ofSeconds(10);

  @Test
  @DisplayName(
      "Should end a wait for a target's primary artwork on another server instance when the"
          + " target's results are stored")
  void
      shouldEndAWaitForATargetsPrimaryArtworkOnAnotherServerInstanceWhenTheTargetsResultsAreStored()
          throws Exception {
    var url = NatsServerContainer.shared().url();
    var publishingNats = new NatsMessaging(new NatsProperties(url));
    var receivingNats = new NatsMessaging(new NatsProperties(url));
    var publishing = bridge(publishingNats, new ArtworkAttemptEnds(new SimpleMeterRegistry()));
    var receivingReads = new SimpleMeterRegistry();
    var receivingEnds = new ArtworkAttemptEnds(receivingReads);
    bridge(receivingNats, receivingEnds);
    publishingNats.start();
    receivingNats.start();

    try {
      awaitReceiving(publishing, receivingEnds);
      var target = UUID.randomUUID();
      var stored = ConcurrentHashMap.<UUID>newKeySet();
      var fullReads = new Semaphore(0);
      try (var wait = waitForArtwork(receivingEnds, Set.of(target), stored, fullReads)) {
        assertThat(fullReads.tryAcquire(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
        var eventReadsBefore = reads(receivingReads, "event");
        var fullReadsBefore = reads(receivingReads, "full");
        stored.add(target);

        publishing.onResultsStored(new ArtworkResultsStoredEvent(target));

        assertThat(wait.await(BOUND)).isEmpty();
        assertThat(reads(receivingReads, "event") - eventReadsBefore).isOne();
        assertThat(reads(receivingReads, "full") - fullReadsBefore).isZero();
      }
    } finally {
      publishingNats.stop();
      receivingNats.stop();
    }
  }

  private static ArtworkEventBridge bridge(NatsMessaging nats, ArtworkAttemptEnds attemptEnds) {
    return ArtworkEventBridge.builder()
        .nats(nats)
        .serverInstance(new ServerInstance())
        .attemptEnds(attemptEnds)
        .build();
  }

  // The receiving instance subscribes on threads of its own, so nothing else tells when it
  // receives.
  private static void awaitReceiving(ArtworkEventBridge publishing, ArtworkAttemptEnds receiving)
      throws Exception {
    var probe = UUID.randomUUID();
    var stored = ConcurrentHashMap.<UUID>newKeySet();
    var fullReads = new Semaphore(0);
    try (var wait = waitForArtwork(receiving, Set.of(probe), stored, fullReads)) {
      assertThat(fullReads.tryAcquire(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
      stored.add(probe);
      NatsTraffic.publishUntil(
          () -> publishing.onResultsStored(new ArtworkResultsStoredEvent(probe)), wait::isDone);
      wait.await(BOUND);
    }
  }

  // The wait's clock stands still, so after its first read only an event or a wake prompts a read.
  private static BoundedTask<Set<UUID>> waitForArtwork(
      ArtworkAttemptEnds attemptEnds, Set<UUID> targetIds, Set<UUID> stored, Semaphore fullReads) {
    var wait =
        ResultWait.<UUID>builder()
            .events(attemptEnds.events())
            .clock(Clock.fixed(Instant.now(), ZoneOffset.UTC))
            .sleeper(Sleeper.parking())
            .checkInterval(Duration.ofHours(1))
            .pending(targetIds)
            .readAll(pending -> {
              var stillPending = withoutStored(pending, stored);
              fullReads.release();
              return stillPending;
            })
            .readNamed(named -> withoutStored(named, stored))
            .build();
    return BoundedTask.start(wait::await);
  }

  private static Set<UUID> withoutStored(Set<UUID> targetIds, Set<UUID> stored) {
    var pending = new HashSet<>(targetIds);
    pending.removeAll(stored);
    return pending;
  }

  private static double reads(MeterRegistry readCounts, String cause) {
    return readCounts
        .get("streamarr.library.operations.result_reads")
        .tag("waiter", "primary_artwork")
        .tag("cause", cause)
        .counter()
        .count();
  }
}
