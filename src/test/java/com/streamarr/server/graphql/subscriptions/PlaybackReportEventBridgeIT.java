package com.streamarr.server.graphql.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.playbackreport.v1.PlaybackReportEvent;
import com.streamarr.playbackreport.v1.PlaybackReportsChanged;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.graphql.dto.PlaybackReportsChange;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.playbackreport.events.PlaybackReportsChangeCommittedEvent;
import com.streamarr.server.services.playbackreport.events.PlaybackReportsChangedEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.Disposable;
import reactor.core.scheduler.Schedulers;

@Tag("IntegrationTest")
@DisplayName("Playback Report Event Bridge Integration Tests")
// The context stays connected to the shared NATS server, so it closes with the class.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PlaybackReportEventBridgeIT extends AbstractIntegrationTest {

  private static final String PLAYBACK_REPORT_EVENTS = "streamarr.playback_report.events";

  @Autowired private SubscriptionBroadcaster<PlaybackReportsChange> playbackReportChanges;
  @Autowired private ApplicationEventPublisher events;
  @Autowired private TransactionTemplate transactions;
  @Autowired private ServerInstance serverInstance;

  private final List<Disposable> recordings = new ArrayList<>();
  private SubscriptionBroadcaster<PlaybackReportsChange> otherPlaybackReportChanges;
  private NatsMessaging otherNats;
  private PlaybackReportEventBridge otherInstance;
  private Connection otherProcess;

  @DynamicPropertySource
  static void connectToNats(DynamicPropertyRegistry registry) {
    registry.add("nats.url", () -> NatsServerContainer.shared().url());
  }

  @BeforeEach
  void connectAnotherServerInstance() {
    var natsServer = NatsServerContainer.shared();
    otherPlaybackReportChanges =
        SubscriptionBroadcaster.<PlaybackReportsChange>builder()
            .field("playbackReportsChanged")
            .meterRegistry(new SimpleMeterRegistry())
            .deliveryScheduler(Schedulers.immediate())
            .operationBuffer(64)
            .build();
    otherNats = new NatsMessaging(new NatsProperties(natsServer.url()));
    otherInstance =
        new PlaybackReportEventBridge(
            otherNats,
            new ServerInstance(),
            new PlaybackReportEventListener(
                otherPlaybackReportChanges, new CapturingEventPublisher()));
    otherNats.start();
    otherProcess = natsServer.connect();
    awaitReceiving();
  }

  @AfterEach
  void releaseResources() throws InterruptedException {
    recordings.forEach(Disposable::dispose);
    otherNats.stop();
    otherProcess.close();
  }

  @Test
  @DisplayName(
      "Should send one message with every id once when one transaction changes several hundred"
          + " reports in several steps")
  void shouldSendOneMessageWithEveryIdOnceWhenOneTransactionChangesSeveralHundredReports()
      throws InterruptedException {
    var published =
        NatsTraffic.listen(otherProcess, PLAYBACK_REPORT_EVENTS, PlaybackReportEvent.parser());
    var first = ids(200);
    var second = ids(200);
    var last = UUID.randomUUID();

    transactions.executeWithoutResult(_ -> {
      events.publishEvent(new PlaybackReportsChangedEvent(first));
      events.publishEvent(new PlaybackReportsChangedEvent(second));
      events.publishEvent(new PlaybackReportsChangedEvent(first));
    });
    change(last);

    assertThat(published.through(playbackReportEvent(serverInstance.id(), List.of(last))))
        .filteredOn(event -> serverInstance.isSelf(event.getServerInstanceId()))
        .extracting(
            event -> List.copyOf(event.getPlaybackReportsChanged().getPlaybackReportIdsList()))
        .containsExactly(
            Stream.concat(first.stream(), second.stream()).map(UUID::toString).toList(),
            List.of(last.toString()));
  }

  @Test
  @DisplayName(
      "Should deliver a change on this instance once and another instance's change too when NATS"
          + " delivers both")
  void shouldDeliverAChangeOnThisInstanceOnceAndAnotherInstancesChangeWhenNatsDeliversBoth() {
    var local = recording(playbackReportChanges);
    var other = recording(otherPlaybackReportChanges);
    var here = UUID.randomUUID();
    var there = UUID.randomUUID();

    change(here);
    // NATS sends this instance its own change before the other instance's later one.
    assertThat(other.take()).isEqualTo(new PlaybackReportsChange(List.of(here)));
    otherInstance.onPlaybackReportsChangeCommitted(
        new PlaybackReportsChangeCommittedEvent(List.of(there)));

    assertThat(local.take()).isEqualTo(new PlaybackReportsChange(List.of(here)));
    assertThat(local.take()).isEqualTo(new PlaybackReportsChange(List.of(there)));
  }

  @Test
  @DisplayName("Should deliver the next change when another process publishes an unknown event")
  void shouldDeliverTheNextChangeWhenAnotherProcessPublishesAnUnknownEvent() {
    var received = recording(playbackReportChanges);
    var known = UUID.randomUUID();
    var unknown =
        PlaybackReportEvent.newBuilder()
            .setServerInstanceId(UUID.randomUUID().toString())
            .setUnknownFields(
                NatsTraffic.newerKindCarrying(
                    playbackReportEvent(UUID.randomUUID(), List.of(UUID.randomUUID()))))
            .build();

    otherProcess.publish(PLAYBACK_REPORT_EVENTS, unknown.toByteArray());
    otherProcess.publish(
        PLAYBACK_REPORT_EVENTS,
        playbackReportEvent(UUID.randomUUID(), List.of(known)).toByteArray());

    assertThat(received.take()).isEqualTo(new PlaybackReportsChange(List.of(known)));
  }

  // The probe repeats until both instances have it. The change that ends it comes after every
  // repeat, so no late repeat reaches a recording of a test.
  private void awaitReceiving() {
    var probe = playbackReportEvent(UUID.randomUUID(), List.of(UUID.randomUUID())).toByteArray();
    var end = UUID.randomUUID();
    var probed = List.of(recording(playbackReportChanges), recording(otherPlaybackReportChanges));
    NatsTraffic.publishUntil(
        otherProcess,
        PLAYBACK_REPORT_EVENTS,
        probe,
        () -> probed.stream().allMatch(RecordingSubscriber::hasValues));
    otherProcess.publish(
        PLAYBACK_REPORT_EVENTS, playbackReportEvent(UUID.randomUUID(), List.of(end)).toByteArray());
    probed.forEach(recording -> {
      while (!recording.take().playbackReportIds().contains(end)) {
        // A repeat of the probe.
      }

      recording.dispose();
    });
  }

  private void change(UUID playbackReportId) {
    transactions.executeWithoutResult(
        _ -> events.publishEvent(new PlaybackReportsChangedEvent(List.of(playbackReportId))));
  }

  private RecordingSubscriber<PlaybackReportsChange> recording(
      SubscriptionBroadcaster<PlaybackReportsChange> broadcaster) {
    var subscriber = new RecordingSubscriber<PlaybackReportsChange>(Long.MAX_VALUE);
    broadcaster.register().subscribe(subscriber);
    recordings.add(subscriber);
    return subscriber;
  }

  private static List<UUID> ids(int count) {
    return Stream.generate(UUID::randomUUID).limit(count).toList();
  }

  private static PlaybackReportEvent playbackReportEvent(
      UUID serverInstanceId, List<UUID> playbackReportIds) {
    return PlaybackReportEvent.newBuilder()
        .setServerInstanceId(serverInstanceId.toString())
        .setPlaybackReportsChanged(
            PlaybackReportsChanged.newBuilder()
                .addAllPlaybackReportIds(playbackReportIds.stream().map(UUID::toString).toList()))
        .build();
  }
}
