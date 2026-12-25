package com.streamarr.server.services.streaming.activestream;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.accountScopedBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.ServerSettingsFixture.defaultServerSettings;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.mintHandle;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.Message;
import com.streamarr.instances.v1.ActiveStreamsSnapshotProto.ActiveStreamsSnapshot;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** A subscriber sees each change of a playback session's state (ADR 0120). */
@Tag("UnitTest")
@DisplayName("Suspended Stream Upload Budget Use Tests")
class SuspendedStreamUploadBudgetUseTest {

  private static final long BOUND_SECONDS = 5;

  private final MutableClock clock = new MutableClock();
  private final ServerSettingsService settings = defaultServerSettings();
  private final StreamingServerInstance server = new StreamingServerInstance(settings, clock);

  @Test
  @DisplayName(
      "Should announce the playback session once when its stream session is suspended while the"
          + " upload budget is on")
  void shouldAnnounceThePlaybackSessionOnceWhenItsStreamSessionIsSuspended() {
    turnTheBudgetOn();
    var session = server.play5MegabitCopy();

    server.suspend(session);

    assertThat(announced()).containsExactly(session.getPlaybackSessionId());
    assertThat(server.uploadBudgetUseOf(session)).isEqualTo(UploadBudgetUse.SUSPENDED);
  }

  @Test
  @DisplayName(
      "Should announce the playback session once when its suspended stream session resumes while"
          + " the upload budget is on")
  void shouldAnnounceThePlaybackSessionOnceWhenItsSuspendedStreamSessionResumes() {
    turnTheBudgetOn();
    var session = server.play5MegabitCopy();
    server.suspend(session);
    server.playbackChanges().clear();

    server.resume(session);

    assertThat(announced()).containsExactly(session.getPlaybackSessionId());
    assertThat(server.uploadBudgetUseOf(session)).isEqualTo(UploadBudgetUse.COUNTED);
  }

  @Test
  @DisplayName(
      "Should announce nothing when a stream session over the local network is suspended and"
          + " resumes")
  void shouldAnnounceNothingWhenALocalNetworkStreamSessionIsSuspendedAndResumes() {
    turnTheBudgetOn();
    var session =
        server.play5MegabitCopy(startPlaybackBuilder().networkRoute(NetworkRoute.LOCAL_NETWORK));

    server.suspend(session);
    server.resume(session);

    assertThat(announced()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should announce nothing when a stream session is suspended and resumes while the upload"
          + " budget is off")
  void shouldAnnounceNothingWhenAStreamSessionIsSuspendedAndResumesWhileTheBudgetIsOff() {
    var session = server.play5MegabitCopy();

    server.suspend(session);
    server.resume(session);

    assertThat(announced()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should announce nothing when a stream session is suspended that the playback session no"
          + " longer plays")
  void shouldAnnounceNothingWhenAStreamSessionIsSuspendedThatIsNotTheCurrentOne() {
    turnTheBudgetOn();
    var current = server.play5MegabitCopy();
    var replaced =
        defaultSessionBuilder()
            .playbackSessionId(current.getPlaybackSessionId())
            .networkRoute(NetworkRoute.INTERNET)
            .build();
    replaced.setHandle(mintHandle(1L, TranscodeStatus.ACTIVE));
    server.keepBesideTheCurrentStreamSession(replaced);

    server.suspend(replaced);

    assertThat(replaced.isSuspended()).isTrue();
    assertThat(announced()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should stop counting another server instance's stream without its next interval when that"
          + " stream is suspended")
  void shouldStopCountingAnotherInstancesStreamWithoutItsNextIntervalWhenItIsSuspended()
      throws InterruptedException {
    // 80% of 10 Mb/s leaves 3 Mb/s beside the copy, room for 480p and 360p.
    turnTheBudgetOn();
    var here = new StreamingServerInstance(settings, clock);
    var encode = here.playEncode();
    var copy = server.play5MegabitCopy();
    here.receive(server.snapshot());
    assertThat(here.listedVariants(encode)).containsExactly("480p", "360p");
    var nats = new PublishedSnapshots();
    var bridge = bridgeOf(server, nats);
    server
        .playbackChanges()
        .whilePublishing(
            event -> bridge.onPlaybackSessionChanged((PlaybackSessionChangedEvent) event));

    server.suspend(copy);

    here.receive(nats.next());
    assertThat(here.listedVariants(encode)).containsExactly("480p", "1080p", "720p", "360p");
  }

  @Test
  @DisplayName(
      "Should count nothing and announce the playback session once when a stream session is"
          + " suspended after one of its variants failed")
  void shouldCountNothingAndAnnounceThePlaybackSessionWhenItIsSuspendedAfterAVariantFailed() {
    turnTheBudgetOn();
    var session = server.playEncode();
    server.exhaust(session, "360p");

    server.suspend(session);

    assertThat(server.uploadBudgetUseOf(session)).isEqualTo(UploadBudgetUse.SUSPENDED);
    assertThat(server.internetStreamsBitrate()).isZero();
    assertThat(announced()).containsExactly(session.getPlaybackSessionId());
  }

  @Test
  @DisplayName(
      "Should still count a stream session when its only variant failed and none waits for the"
          + " player to resume it")
  void shouldStillCountAStreamSessionWhenItsOnlyVariantFailed() {
    turnTheBudgetOn();
    var session = server.play5MegabitCopy();

    server.exhaust(session, StreamSession.defaultVariant());

    assertThat(server.uploadBudgetUseOf(session)).isEqualTo(UploadBudgetUse.COUNTED);
    assertThat(announced()).isEmpty();
  }

  private void turnTheBudgetOn() {
    settings.changeUploadBudget(accountScopedBuilder().build(), Optional.of(10));
  }

  private List<UUID> announced() {
    return server.playbackChanges().getEventsOfType(PlaybackSessionChangedEvent.class).stream()
        .map(PlaybackSessionChangedEvent::playbackSessionId)
        .toList();
  }

  private static ActiveStreamSnapshotBridge bridgeOf(
      StreamingServerInstance instance, NatsMessaging nats) {
    return ActiveStreamSnapshotBridge.builder()
        .nats(nats)
        .serverInstance(instance.identity())
        .activeStreams(instance.activeStreams())
        .snapshots(instance.snapshots())
        .build();
  }

  /** Keeps each published snapshot, without a NATS server. */
  private static final class PublishedSnapshots extends NatsMessaging {

    private final BlockingQueue<ActiveStreamsSnapshot> published = new LinkedBlockingQueue<>();

    private PublishedSnapshots() {
      super(new NatsProperties("nats://not-connected"));
    }

    @Override
    public <T extends Message> boolean publish(NatsSubject<T> subject, T message) {
      return published.add((ActiveStreamsSnapshot) message);
    }

    // The bridge publishes on a thread of its own.
    private ActiveStreamsSnapshot next() throws InterruptedException {
      var snapshot = published.poll(BOUND_SECONDS, TimeUnit.SECONDS);
      assertThat(snapshot).as("a snapshot within %d s", BOUND_SECONDS).isNotNull();
      return snapshot;
    }
  }
}
