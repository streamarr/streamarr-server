package com.streamarr.server.services.streaming.activestream;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.instances.v1.ActiveStreamsSnapshotProto;
import com.streamarr.instances.v1.ActiveStreamsSnapshotProto.ActiveStreamsSnapshot;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.streaming.events.ActiveStreamSnapshotChangedEvent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import io.nats.client.Connection;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("IntegrationTest")
@DisplayName("Active Stream Snapshot Bridge Integration Tests")
class ActiveStreamSnapshotBridgeIT {

  private static final String SNAPSHOTS = "streamarr.instances.snapshots";
  private static final Duration THREE_INTERVALS = Duration.ofSeconds(15);

  private final FakeRuntimeStreamSessionRegistry registry = new FakeRuntimeStreamSessionRegistry();
  private final FakeTranscodeExecutor executor = new FakeTranscodeExecutor();
  private final PlaybackSessionService playbackSessions =
      playbackServiceBuilder(new FakeCreatingStreamingService(registry)).build();
  private final MutableClock clock = new MutableClock();
  private final BlockingQueue<UUID> announced = new LinkedBlockingQueue<>();
  private final ActiveStreamSnapshots snapshots =
      new ActiveStreamSnapshots(
          clock,
          event -> {
            if (event instanceof ActiveStreamSnapshotChangedEvent(var playbackSessionId)) {
              announced.add(playbackSessionId);
            }
          });
  private final ActiveStreamService activeStreams =
      ActiveStreamService.builder()
          .playbackSessions(playbackSessions)
          .snapshots(snapshots)
          .jobAttemptControl(executor)
          .producerLifecycle(
              StreamingRigFixture.streamingRigBuilder()
                  .transcodeExecutor(executor)
                  .segmentStore(new FakeSegmentStore())
                  .properties(StreamingProperties.builder().build())
                  .runtimeRegistry(registry)
                  .build()
                  .lifecycle())
          .uploadBudget(UploadBudgetFixture.OFF)
          .build();
  private final ServerInstance serverInstance = new ServerInstance();
  private final UUID otherInstance = UUID.randomUUID();
  private NatsMessaging nats;
  private ActiveStreamSnapshotBridge bridge;
  private Connection otherProcess;

  @BeforeEach
  void connectServerInstance() {
    var server = NatsServerContainer.shared();
    nats = new NatsMessaging(new NatsProperties(server.url()));
    bridge =
        ActiveStreamSnapshotBridge.builder()
            .nats(nats)
            .serverInstance(serverInstance)
            .activeStreams(activeStreams)
            .snapshots(snapshots)
            .build();
    nats.start();
    otherProcess = server.connect();
  }

  @AfterEach
  void disconnectServerInstance() throws InterruptedException {
    nats.stop();
    otherProcess.close();
  }

  @Test
  @DisplayName(
      "Should publish this server instance's snapshot and end the streams of another instance's"
          + " expired snapshot when an interval passes")
  void shouldPublishThisInstancesSnapshotAndEndTheStreamsOfAnExpiredSnapshotWhenAnIntervalPasses()
      throws InterruptedException {
    var local = acceptedPlayback(playbackSessions.start(startPlaybackBuilder().build()));
    var playing = remoteStream();
    var later = remoteStream();
    NatsTraffic.publishUntil(
        otherProcess,
        SNAPSHOTS,
        snapshotOf(List.of(playing)).toByteArray(),
        () -> snapshots.activeStream(playing.playbackSessionId()).isPresent());
    // NATS delivers one connection's messages in order, so no copy of the first snapshot follows.
    otherProcess.publish(SNAPSHOTS, snapshotOf(List.of(playing, later)).toByteArray());
    drainAnnouncementsThrough(later.playbackSessionId());
    var published = NatsTraffic.listen(otherProcess, SNAPSHOTS, ActiveStreamsSnapshot.parser());
    clock.advance(THREE_INTERVALS);

    bridge.onInterval();

    var expected =
        ActiveStreamSnapshotMessages.snapshotOf(
            serverInstance.id(), activeStreams.localActiveStreams());
    assertThat(expected.getActiveStreamsList())
        .extracting(ActiveStreamsSnapshotProto.ActiveStream::getPlaybackSessionId)
        .containsExactly(local.playbackSessionId().toString());
    assertThat(published.through(expected)).containsExactly(expected);
    assertThat(announced)
        .containsExactlyInAnyOrder(playing.playbackSessionId(), later.playbackSessionId());
    assertThat(snapshots.activeStreams()).isEmpty();
  }

  private ActiveStreamsSnapshot snapshotOf(List<ActiveStreamState> streams) {
    return ActiveStreamSnapshotMessages.snapshotOf(otherInstance, streams);
  }

  private static ActiveStreamState remoteStream() {
    return ActiveStreamState.builder()
        .playbackSessionId(UUID.randomUUID())
        .accountId(UUID.randomUUID())
        .profileId(UUID.randomUUID())
        .authSessionId(UUID.randomUUID())
        .mediaFileId(UUID.randomUUID())
        .timeline(Optional.of(new ActiveStream.Timeline(12, PlaybackState.PLAYING)))
        .decision(Optional.empty())
        .producedRange(Optional.empty())
        .workers(List.of("worker-session-2"))
        .countedBitrate(OptionalLong.empty())
        .build();
  }

  private void drainAnnouncementsThrough(UUID expected) throws InterruptedException {
    var deadline = System.nanoTime() + NatsTraffic.BOUND.toNanos();
    UUID next = null;
    while (!expected.equals(next)) {
      next = announced.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
      assertThat(next).as("%s announced within %s", expected, NatsTraffic.BOUND).isNotNull();
    }
  }
}
