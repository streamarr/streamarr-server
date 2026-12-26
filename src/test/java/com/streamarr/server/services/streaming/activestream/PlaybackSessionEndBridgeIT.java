package com.streamarr.server.services.streaming.activestream;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.services.streaming.activestream.ActiveStreamStates.streamElsewhere;
import static org.assertj.core.api.Assertions.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.STRING;
import static org.awaitility.Awaitility.await;

import com.streamarr.instances.v1.PlaybackSessionEndProto.PlaybackSessionEndRequested;
import com.streamarr.server.exceptions.ServerInstanceUnreachableException;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.fixtures.ProxiedNatsServer;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.support.LogCapture;
import java.time.Duration;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

@Tag("IntegrationTest")
@DisplayName("Playback Session End Bridge Integration Tests")
class PlaybackSessionEndBridgeIT {

  private static final String ENDS = "streamarr.instances.playback-ends";
  private static final Duration BOUND = Duration.ofSeconds(10);

  @Test
  @DisplayName("Should end the stream when another server instance plays it")
  void shouldEndTheStreamWhenAnotherServerInstancePlaysIt() {
    try (var asked = Instance.connectedTo(NatsServerContainer.shared().url());
        var playing = Instance.connectedTo(NatsServerContainer.shared().url())) {
      var stream = playing.play();
      var other = playing.play();

      // The playing instance subscribes on threads of its own, so an early end can miss it.
      NatsTraffic.publishUntil(() -> asked.end(stream), () -> playing.isEnded(stream));

      assertThat(playing.isEnded(other)).isFalse();
    }
  }

  @Test
  @DisplayName("Should skip its own message when NATS delivers it back")
  void shouldSkipItsOwnMessageWhenNatsDeliversItBack() throws InterruptedException {
    var server = NatsServerContainer.shared();
    try (var instance = Instance.connectedTo(server.url());
        var otherProcess = server.connect()) {
      var own = instance.play();
      var others = instance.play();

      // NATS delivers one connection's messages in order, so the other one arrives after its own.
      NatsTraffic.publishUntil(
          () -> {
            otherProcess.publish(ENDS, endOf(own, instance.serverInstance.id()));
            otherProcess.publish(ENDS, endOf(others, UUID.randomUUID()));
          },
          () -> instance.isEnded(others));

      assertThat(instance.isEnded(own)).isFalse();
    }
  }

  @Test
  @DisplayName("Should end the next stream when the cleanup of an earlier one hangs")
  void shouldEndTheNextStreamWhenTheCleanupOfAnEarlierOneHangs() throws InterruptedException {
    var server = NatsServerContainer.shared();
    var hangs = new CountDownLatch(1);
    var cleaned = new CountDownLatch(1);
    try (var instance = Instance.connectedTo(server.url());
        var otherProcess = server.connect()) {
      var hanging = instance.play();
      var next = instance.play();
      instance.streams.beforeNextEnd(() -> {
        hangs.countDown();
        awaitQuietly(cleaned);
      });
      NatsTraffic.publishUntil(
          otherProcess, ENDS, endOf(hanging, UUID.randomUUID()), () -> hangs.getCount() == 0);

      otherProcess.publish(ENDS, endOf(next, UUID.randomUUID()));

      await().atMost(BOUND).until(() -> instance.isEnded(next));
    } finally {
      cleaned.countDown();
    }
  }

  // Nobody waits for this end, so only the log can name what its cleanup left behind.
  @Test
  @DisplayName("Should log the playback session when the cleanup of its stream session fails")
  void shouldLogThePlaybackSessionWhenTheCleanupOfItsStreamSessionFails()
      throws InterruptedException {
    var server = NatsServerContainer.shared();
    try (var instance = Instance.connectedTo(server.url());
        var otherProcess = server.connect();
        var logs = LogCapture.forClass(PlaybackSessionEndBridge.class)) {
      var failing = instance.play();
      instance
          .streams
          .getAllSessions()
          .forEach(session -> instance.streams.failNextEnd(session.getStreamSessionId()));

      NatsTraffic.publishUntil(
          otherProcess, ENDS, endOf(failing, UUID.randomUUID()), () -> instance.isEnded(failing));

      // The end logs on a thread of its own while this one reads.
      await()
          .atMost(BOUND)
          .ignoreException(ConcurrentModificationException.class)
          .untilAsserted(() ->
              assertThat(logs.renderedEvents())
                  .singleElement(as(STRING))
                  .contains("The end of playback session " + failing)
                  .contains("Child cleanup failed"));
    }
  }

  @Test
  @DisplayName(
      "Should say that the stream may play on when the connection to NATS is lost, and send nothing"
          + " later")
  void shouldSayThatTheStreamMayPlayOnWhenTheConnectionToNatsIsLostAndSendNothingLater()
      throws InterruptedException {
    try (var nats = ProxiedNatsServer.start();
        var asked = Instance.connectedTo(nats.url());
        var otherProcess = nats.server().connect()) {
      var lost = UUID.randomUUID();
      var later = UUID.randomUUID();
      asked.snapshots.keep(UUID.randomUUID(), List.of(streamElsewhere(lost)));
      var published = NatsTraffic.listen(otherProcess, ENDS, PlaybackSessionEndRequested.parser());
      nats.cut();
      await().atMost(BOUND).until(() -> !asked.nats.isConnected());

      assertThatThrownBy(() -> asked.end(lost))
          .isInstanceOf(ServerInstanceUnreachableException.class);
      nats.restore();
      await().atMost(Duration.ofSeconds(30)).until(asked.nats::isConnected);
      asked.end(later);

      var expected =
          PlaybackSessionEndRequested.newBuilder()
              .setServerInstanceId(asked.serverInstance.id().toString())
              .setPlaybackSessionId(later.toString())
              .build();
      assertThat(published.through(expected)).containsExactly(expected);
    }
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  private static byte[] endOf(UUID playbackSessionId, UUID serverInstanceId) {
    return PlaybackSessionEndRequested.newBuilder()
        .setServerInstanceId(serverInstanceId.toString())
        .setPlaybackSessionId(playbackSessionId.toString())
        .build()
        .toByteArray();
  }

  /** One server instance, as far as the end of a stream needs one. */
  private static final class Instance implements AutoCloseable {

    private final ServerInstance serverInstance = new ServerInstance();
    private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
    private final PlaybackSessionService playbackSessions = playbackServiceBuilder(streams).build();
    private final ActiveStreamSnapshots snapshots =
        new ActiveStreamSnapshots(new MutableClock(), _ -> {});
    private final FakeAuthorizationService authorization =
        new FakeAuthorizationService(identityFor(defaultPlaybackAuthorityBuilder().build()));
    private final NatsMessaging nats;
    private final ActiveStreamAdministrationService administration;

    private Instance(String url) {
      nats = new NatsMessaging(new NatsProperties(url));
      var bridges = new StaticListableBeanFactory();
      bridges.addBean(
          "playbackSessionEndBridge",
          new PlaybackSessionEndBridge(nats, serverInstance, playbackSessions));
      administration =
          new ActiveStreamAdministrationService(
              authorization,
              playbackSessions,
              snapshots,
              bridges.getBeanProvider(PlaybackSessionEndBridge.class));
    }

    private static Instance connectedTo(String url) {
      var instance = new Instance(url);
      instance.nats.start();
      await().atMost(Duration.ofSeconds(30)).until(instance.nats::isConnected);
      return instance;
    }

    private UUID play() {
      return acceptedPlayback(playbackSessions.start(startPlaybackBuilder().build()))
          .playbackSessionId();
    }

    private void end(UUID playbackSessionId) {
      administration.administrativelyEndPlaybackSession(
          authorization.currentIdentity(), playbackSessionId);
    }

    private boolean isEnded(UUID playbackSessionId) {
      return streams.getAllSessions().stream()
          .noneMatch(session -> playbackSessionId.equals(session.getPlaybackSessionId()));
    }

    @Override
    public void close() {
      nats.stop();
    }
  }
}
