package com.streamarr.server.services.streaming.activestream;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.google.protobuf.Message;
import com.streamarr.instances.v1.ActiveStreamsSnapshotProto.ActiveStream;
import com.streamarr.instances.v1.ActiveStreamsSnapshotProto.ActiveStreamsSnapshot;
import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionRequest;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionAgainCommand;
import com.streamarr.server.support.BoundedTask;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * A snapshot looks at the disk for the segments of every stream that plays, and a disk can hang.
 */
@Tag("UnitTest")
@DisplayName("Active Stream Snapshot Bridge Tests")
class ActiveStreamSnapshotBridgeTest {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final String VARIANT = "480p";

  private final PlaybackAuthority authority = defaultPlaybackAuthorityBuilder().build();
  private final FakeTranscodeExecutor workers = new FakeTranscodeExecutor();
  private final HangingSegmentStore segments = new HangingSegmentStore();
  private final RecordingNats nats = new RecordingNats();
  private SegmentDeliveryCoordinator coordinator;
  private PlaybackSessionService playback;
  private ActiveStreamSnapshotBridge bridge;

  @BeforeEach
  void setUp() {
    var properties = StreamingProperties.builder().build();
    var registry = new FakeRuntimeStreamSessionRegistry();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(workers)
            .segmentStore(segments)
            .properties(properties)
            .runtimeRegistry(registry)
            .heldRequests(workers.heldSegmentRequests())
            .build();
    coordinator = rig.coordinator();
    var streaming =
        streamSessionServiceBuilder()
            .connectedWorkers(workers)
            .segmentStore(segments)
            .properties(properties)
            .runtimeRegistry(registry)
            .producerLifecycle(rig.lifecycle())
            .deliveryCoordinator(coordinator)
            .unservedSegments(rig.unservedSegments())
            .build();
    playback = playbackServiceBuilder(streaming).eventPublisher(this::tellTheBridge).build();
    var snapshots = new ActiveStreamSnapshots(new MutableClock(), this::tellTheBridge);
    bridge =
        ActiveStreamSnapshotBridge.builder()
            .nats(nats)
            .serverInstance(new ServerInstance())
            .activeStreams(
                ActiveStreamService.builder()
                    .playbackSessions(playback)
                    .snapshots(snapshots)
                    .jobAttemptControl(workers)
                    .producerLifecycle(rig.lifecycle())
                    .uploadBudget(UploadBudgetFixture.OFF)
                    .build())
            .snapshots(snapshots)
            .build();
  }

  @AfterEach
  void releaseTheDisk() {
    segments.release();
  }

  @Test
  @DisplayName(
      "Should stop the job attempt and end the held request of an ended stream session when the"
          + " snapshot waits for the disk of another one")
  void shouldStopTheJobAttemptAndEndTheHeldRequestWhenTheSnapshotWaitsForTheDiskOfAnotherStream()
      throws Exception {
    var ended = playing();
    var other = playing();

    try (var held = heldRequestOf(ended)) {
      segments.hangAtTheNextLookFor(other);

      try (var ending = BoundedTask.start(() -> end(ended))) {
        segments.awaitTheHangingLook();
        ending.await(BOUND);
      }

      assertThat(held.await(BOUND)).isEqualTo(new SegmentDelivery.SessionEnded());
      assertThat(workers.isRunning(ended.getRegistration(), VARIANT)).isFalse();
      assertThat(workers.isRunning(other.getRegistration(), VARIANT)).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should publish the snapshot without the ended stream last when the stream ends while an"
          + " earlier snapshot waits for the disk")
  void shouldPublishTheLaterSnapshotLastWhenAStreamEndsWhileAnEarlierSnapshotWaitsForTheDisk()
      throws Exception {
    var ended = playing();
    var other = playing();
    awaitTheLastSnapshotOf(ended, other);
    segments.hangAtTheNextLookFor(other);

    try (var earlier = BoundedTask.start(() -> bridge.onInterval())) {
      segments.awaitTheHangingLook();
      end(ended);
      segments.release();
      earlier.await(BOUND);
    }

    awaitTheLastSnapshotOf(other);
    assertThat(nats.published.get(nats.published.size() - 2))
        .containsExactlyInAnyOrder(
            ended.getPlaybackSessionId().toString(), other.getPlaybackSessionId().toString());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("failures")
  @DisplayName("Should publish at a later interval when an earlier snapshot failed")
  void shouldPublishAtALaterIntervalWhenAnEarlierSnapshotFailed(Runnable failure) {
    var stream = playing();
    awaitTheLastSnapshotOf(stream);
    segments.failTheNextLookFor(stream, failure);
    bridge.onInterval();
    await().atMost(BOUND).until(segments::hasFailed);
    nats.published.clear();

    await()
        .atMost(BOUND)
        .untilAsserted(() -> {
          bridge.onInterval();
          assertThat(nats.published).contains(List.of(stream.getPlaybackSessionId().toString()));
        });
  }

  static Stream<Named<Runnable>> failures() {
    return Stream.of(
        Named.of(
            "the disk does not answer",
            () -> {
              throw new UncheckedIOException(new IOException("The disk does not answer"));
            }),
        Named.of(
            "an Error",
            () -> {
              throw new StackOverflowError("The look recurses");
            }));
  }

  private void awaitTheLastSnapshotOf(StreamSession... streams) {
    var expected =
        List.of(streams).stream().map(stream -> stream.getPlaybackSessionId().toString()).toList();
    await()
        .atMost(BOUND)
        .untilAsserted(() ->
            assertThat(nats.published)
                .last()
                .asInstanceOf(InstanceOfAssertFactories.list(String.class))
                .containsExactlyInAnyOrderElementsOf(expected));
  }

  // The player's request for the initialization segment starts the variant's job attempt.
  private StreamSession playing() {
    var session =
        defaultLadderSessionBuilder()
            .registration(StreamSessionRegistration.forNewStreamSession())
            .playbackSessionId(UUID.randomUUID())
            .authority(authority)
            .build();
    playback.startAgain(
        StartPlaybackSessionAgainCommand.builder()
            .playbackSessionId(session.getPlaybackSessionId())
            .identity(identityFor(authority))
            .streamSession(session)
            .build());
    var registration = session.getRegistration();
    var initializationSegment = VARIANT + "/init.mp4";
    segments.addSegment(registration, initializationSegment, new byte[] {1});
    coordinator.deliver(registration, VARIANT, initializationSegment);
    assertThat(workers.isRunning(registration, VARIANT)).isTrue();
    return session;
  }

  private BoundedTask<SegmentDelivery> heldRequestOf(StreamSession session) {
    var request =
        BoundedTask.start(() ->
            coordinator.deliver(session.getRegistration(), VARIANT, VARIANT + "/segment0.m4s"));
    await().atMost(BOUND).until(request::isAwaitingALatchWithDeadline);
    return request;
  }

  private void end(StreamSession session) {
    playback.close(
        new PlaybackSessionRequest(session.getPlaybackSessionId(), identityFor(authority)));
  }

  private void tellTheBridge(Object event) {
    if (event instanceof PlaybackSessionChangedEvent changed) {
      bridge.onPlaybackSessionChanged(changed);
    }
  }

  /** A look for a segment of one stream session waits, as it does for a disk that hangs. */
  private static final class HangingSegmentStore extends FakeSegmentStore {

    private final AtomicReference<StreamSessionRegistration> hangsFor = new AtomicReference<>();
    private final AtomicReference<StreamSessionRegistration> failsFor = new AtomicReference<>();
    private volatile Runnable failure = () -> {};
    private final CountDownLatch looking = new CountDownLatch(1);
    private final CountDownLatch mayGoOn = new CountDownLatch(1);

    private void hangAtTheNextLookFor(StreamSession session) {
      hangsFor.set(session.getRegistration());
    }

    private void failTheNextLookFor(StreamSession session, Runnable failure) {
      this.failure = failure;
      failsFor.set(session.getRegistration());
    }

    private boolean hasFailed() {
      return failsFor.get() == null;
    }

    private void awaitTheHangingLook() {
      awaitWithinBound(looking);
    }

    private void release() {
      mayGoOn.countDown();
    }

    @Override
    public boolean segmentExists(StreamSessionRegistration registration, String segmentName) {
      if (registration.equals(failsFor.get()) && failsFor.getAndSet(null) != null) {
        failure.run();
      }

      if (registration.equals(hangsFor.get()) && hangsFor.getAndSet(null) != null) {
        looking.countDown();
        awaitWithinBound(mayGoOn);
      }

      return super.segmentExists(registration, segmentName);
    }

    private static void awaitWithinBound(CountDownLatch latch) {
      try {
        assertThat(latch.await(2 * BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AssertionError("Interrupted at the race point", interrupted);
      }
    }
  }

  /** Keeps the playback session identifiers of each published snapshot, without a NATS server. */
  private static final class RecordingNats extends NatsMessaging {

    private final List<List<String>> published = new CopyOnWriteArrayList<>();

    private RecordingNats() {
      super(new NatsProperties("nats://not-connected"));
    }

    @Override
    public <T extends Message> boolean publish(NatsSubject<T> subject, T message) {
      if (message instanceof ActiveStreamsSnapshot snapshot) {
        published.add(
            snapshot.getActiveStreamsList().stream()
                .map(ActiveStream::getPlaybackSessionId)
                .toList());
      }

      return true;
    }
  }
}
