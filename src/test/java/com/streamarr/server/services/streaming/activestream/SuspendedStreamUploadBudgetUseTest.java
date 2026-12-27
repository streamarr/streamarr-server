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
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import java.time.Duration;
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
  private final StreamingServerInstance elsewhere = new StreamingServerInstance(settings, clock);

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
      "Should count the stream session and announce its playback session once when the player plays"
          + " on from stored segments after a suspension")
  void shouldCountAndAnnounceOnceWhenThePlayerPlaysOnFromStoredSegments() {
    turnTheBudgetOn();
    var session = server.play5MegabitCopy();
    server.suspend(session);
    server.playbackChanges().clear();

    server.playStoredSegment(session, "segment0.m4s");
    server.playStoredSegment(session, "segment1.m4s");

    assertThat(announced()).containsExactly(session.getPlaybackSessionId());
    assertThat(server.uploadBudgetUseOf(session)).isEqualTo(UploadBudgetUse.COUNTED);
    assertThat(server.internetStreamsBitrate()).isEqualTo(5_000_000);
  }

  @Test
  @DisplayName(
      "Should count nothing and announce the playback session again when the player leaves after it"
          + " played on from stored segments")
  void shouldCountNothingAndAnnounceAgainWhenThePlayerLeavesAfterItPlayedStoredSegments() {
    turnTheBudgetOn();
    var session = server.play5MegabitCopy();
    server.suspend(session);
    server.playStoredSegment(session, "segment0.m4s");
    server.playbackChanges().clear();

    server.suspend(session);

    assertThat(announced()).containsExactly(session.getPlaybackSessionId());
    assertThat(server.uploadBudgetUseOf(session)).isEqualTo(UploadBudgetUse.SUSPENDED);
    assertThat(server.internetStreamsBitrate()).isZero();
  }

  @Test
  @DisplayName(
      "Should count the stream session again when the player requests a stored segment of an audio"
          + " rendition after a suspension")
  void shouldCountTheStreamSessionAgainWhenThePlayerRequestsAStoredAudioSegment() {
    turnTheBudgetOn();
    var session = server.play5MegabitCopy();
    server.suspend(session);

    server.playStoredAudioSegment(session);

    assertThat(server.uploadBudgetUseOf(session)).isEqualTo(UploadBudgetUse.COUNTED);
  }

  // An encode lists only labeled variants, so the request gets a 404.
  @Test
  @DisplayName(
      "Should still count nothing when a segment request names a variant that the suspended stream"
          + " session does not list")
  void shouldStillCountNothingWhenASegmentRequestNamesAVariantThatIsNotListed() {
    turnTheBudgetOn();
    var session = server.playEncode();
    server.suspend(session);
    server.playbackChanges().clear();

    server.requestMissingSegment(session);

    assertThat(server.uploadBudgetUseOf(session)).isEqualTo(UploadBudgetUse.SUSPENDED);
    assertThat(announced()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should still count nothing when the player of a suspended HLS stream session reports that it"
          + " plays")
  void shouldStillCountNothingWhenThePlayerOfASuspendedHlsStreamSessionReportsThatItPlays() {
    turnTheBudgetOn();
    var session = server.play5MegabitCopy();
    server.suspend(session);
    server.playbackChanges().clear();

    server.report(session, PlaybackState.PLAYING);

    assertThat(server.uploadBudgetUseOf(session)).isEqualTo(UploadBudgetUse.SUSPENDED);
    assertThat(announced()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should announce the playback session once when the player requests a missing segment before"
          + " a job attempt starts for it")
  void shouldAnnounceOnceWhenThePlayerRequestsAMissingSegmentBeforeAJobAttemptStarts() {
    turnTheBudgetOn();
    var session = server.play5MegabitCopy();
    server.suspend(session);
    server.playbackChanges().clear();

    server.requestMissingSegment(session);
    var useBeforeTheStart = server.uploadBudgetUseOf(session);
    server.resume(session);

    assertThat(useBeforeTheStart).isEqualTo(UploadBudgetUse.COUNTED);
    assertThat(announced()).containsExactly(session.getPlaybackSessionId());
  }

  @Test
  @DisplayName(
      "Should still count the stream session and announce nothing when no worker has a job slot"
          + " for its variant switch")
  void shouldStillCountTheStreamSessionWhenNoWorkerHasAJobSlotForItsVariantSwitch() {
    turnTheBudgetOn();
    var session = server.playEncode();

    server.switchWithoutAJobSlot(session, "480p", "360p");

    assertThat(server.uploadBudgetUseOf(session)).isEqualTo(UploadBudgetUse.COUNTED);
    assertThat(announced()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should leave out the variants over the budget when the player plays on from stored segments"
          + " after a suspension")
  void shouldLeaveOutTheVariantsOverTheBudgetWhenThePlayerPlaysOnFromStoredSegments() {
    // 80% of 8 Mb/s leaves 1.4 Mb/s beside the copy, room for 360p alone.
    settings.changeUploadBudget(accountScopedBuilder().build(), Optional.of(8));
    var session = server.playEncode();
    server.play5MegabitCopy();
    server.suspend(session);
    server.playStoredSegment(session, "480p", "segment0.m4s");

    assertThat(server.listedVariants(session)).containsExactly("360p");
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
  @DisplayName("Should announce nothing when a stream session is suspended while the budget is off")
  void shouldAnnounceNothingWhenAStreamSessionIsSuspendedWhileTheBudgetIsOff() {
    var session = server.play5MegabitCopy();

    server.suspend(session);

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

  @Test
  @DisplayName(
      "Should announce nothing when the server instance that a playback session left suspends its"
          + " copy")
  void shouldAnnounceNothingWhenTheInstanceThatAPlaybackSessionLeftSuspendsItsCopy() {
    turnTheBudgetOn();
    var moving = startPlaybackBuilder().playbackSessionId(UUID.randomUUID());
    var copy = server.play5MegabitCopy(moving);
    elsewhere.playEncode(moving);
    server.receive(elsewhere.snapshot());

    server.suspend(copy);

    assertThat(announced()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should announce nothing when the server instance that a playback session left suspends its"
          + " copy after the instance that it moved to")
  void shouldAnnounceNothingWhenTheInstanceThatAPlaybackSessionLeftSuspendsItsCopyLast() {
    turnTheBudgetOn();
    var moving = startPlaybackBuilder().playbackSessionId(UUID.randomUUID());
    var copy = server.play5MegabitCopy(moving);
    elsewhere.suspend(elsewhere.playEncode(moving));
    server.receive(elsewhere.snapshot());

    server.suspend(copy);

    assertThat(announced()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should announce a moved playback session when it resumes after the budget turned off while"
          + " both server instances held it suspended")
  void shouldAnnounceAMovedPlaybackSessionWhenItResumesAfterTheBudgetTurnedOff() {
    turnTheBudgetOn();
    var moving = startPlaybackBuilder().playbackSessionId(UUID.randomUUID());
    elsewhere.suspend(elsewhere.playEncode(moving));
    var playing = server.play5MegabitCopy(moving);
    server.suspend(playing);
    server.receive(elsewhere.snapshot());
    turnTheBudgetOff();
    server.announceASettingChange();
    server.playbackChanges().clear();

    server.resume(playing);

    assertThat(announced()).containsExactly(playing.getPlaybackSessionId());
    assertThat(server.uploadBudgetUseOf(playing)).isEqualTo(UploadBudgetUse.BUDGET_OFF);
  }

  @Test
  @DisplayName(
      "Should announce a moved playback session when the player plays on from stored segments after"
          + " the budget turned off while both server instances held it suspended")
  void shouldAnnounceAMovedPlaybackSessionWhenItPlaysStoredSegmentsAfterTheBudgetTurnedOff() {
    turnTheBudgetOn();
    var moving = startPlaybackBuilder().playbackSessionId(UUID.randomUUID());
    elsewhere.suspend(elsewhere.playEncode(moving));
    var playing = server.play5MegabitCopy(moving);
    server.suspend(playing);
    server.receive(elsewhere.snapshot());
    turnTheBudgetOff();
    server.announceASettingChange();
    server.playbackChanges().clear();

    server.playStoredSegment(playing, "segment0.m4s");

    assertThat(announced()).containsExactly(playing.getPlaybackSessionId());
    assertThat(server.uploadBudgetUseOf(playing)).isEqualTo(UploadBudgetUse.BUDGET_OFF);
  }

  @Test
  @DisplayName(
      "Should announce a moved playback session only where it plays when a ServerAdmin changes the"
          + " upload budget")
  void shouldAnnounceAMovedPlaybackSessionOnlyWhereItPlaysWhenTheUploadBudgetChanges() {
    var moving = startPlaybackBuilder().playbackSessionId(UUID.randomUUID());
    server.suspend(server.play5MegabitCopy(moving));
    var playing = elsewhere.playEncode(moving);
    server.receive(elsewhere.snapshot());
    elsewhere.receive(server.snapshot());

    server.announceASettingChange();
    elsewhere.announceASettingChange();

    assertThat(announced()).isEmpty();
    assertThat(announcedBy(elsewhere)).containsExactly(playing.getPlaybackSessionId());
  }

  @Test
  @DisplayName(
      "Should announce nothing for a moved playback session when the server instance that it moved"
          + " to suspended it too")
  void shouldAnnounceNothingForAMovedPlaybackSessionWhenItIsSuspendedWhereItMovedToToo() {
    var moving = startPlaybackBuilder().playbackSessionId(UUID.randomUUID());
    server.suspend(server.play5MegabitCopy(moving));
    elsewhere.suspend(elsewhere.playEncode(moving));
    server.receive(elsewhere.snapshot());

    server.announceASettingChange();

    assertThat(announced()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should announce the playback session when its stream session resumes here while another"
          + " server instance's snapshot carries it")
  void shouldAnnounceThePlaybackSessionWhenItResumesHereWhileAnotherSnapshotCarriesIt() {
    turnTheBudgetOn();
    var moving = startPlaybackBuilder().playbackSessionId(UUID.randomUUID());
    var session = server.play5MegabitCopy(moving);
    server.suspend(session);
    server.playbackChanges().clear();
    elsewhere.playEncode(moving);
    server.receive(elsewhere.snapshot());

    server.resume(session);

    assertThat(announced()).containsExactly(session.getPlaybackSessionId());
  }

  @Test
  @DisplayName(
      "Should announce a suspended playback session when the snapshot of the other server instance"
          + " that carried it expired")
  void shouldAnnounceASuspendedPlaybackSessionWhenTheOtherInstancesSnapshotExpired() {
    var moving = startPlaybackBuilder().playbackSessionId(UUID.randomUUID());
    var session = server.play5MegabitCopy(moving);
    server.suspend(session);
    elsewhere.playEncode(moving);
    server.receive(elsewhere.snapshot());
    clock.advance(Duration.ofSeconds(15));

    server.announceASettingChange();

    assertThat(announced()).containsExactly(session.getPlaybackSessionId());
  }

  private void turnTheBudgetOn() {
    settings.changeUploadBudget(accountScopedBuilder().build(), Optional.of(10));
  }

  private void turnTheBudgetOff() {
    settings.changeUploadBudget(accountScopedBuilder().build(), Optional.empty());
  }

  private List<UUID> announced() {
    return announcedBy(server);
  }

  private static List<UUID> announcedBy(StreamingServerInstance instance) {
    return instance.playbackChanges().getEventsOfType(PlaybackSessionChangedEvent.class).stream()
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
