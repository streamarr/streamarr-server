package com.streamarr.server.services.streaming.activestream;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.accountScopedBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.ServerSettingsFixture.defaultServerSettings;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.instances.v1.ActiveStreamsSnapshotProto.ActiveStream;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Server instances share one upload budget through the snapshots of their active streams (ADR
 * 0120).
 */
@Tag("UnitTest")
@DisplayName("Upload Budget Across Server Instances Tests")
class UploadBudgetAcrossServerInstancesTest {

  private static final List<String> EVERY_VARIANT = List.of("480p", "1080p", "720p", "360p");

  private final MutableClock clock = new MutableClock();
  private final ServerSettingsService settings = defaultServerSettings();
  private final StreamingServerInstance here = new StreamingServerInstance(settings, clock);
  private final StreamingServerInstance elsewhere = new StreamingServerInstance(settings, clock);

  @Test
  @DisplayName(
      "Should publish the average bitrate of an active stream over the internet when the upload"
          + " budget is off")
  void shouldPublishTheAverageBitrateOfAnInternetStreamWhenTheUploadBudgetIsOff() {
    elsewhere.play5MegabitCopy();

    assertThat(publishedStream().getCountedBitrateBitsPerSecond()).isEqualTo(5_000_000);
  }

  @Test
  @DisplayName(
      "Should publish the highest average bitrate when a playback session has two stream sessions")
  void shouldPublishTheHighestAverageBitrateWhenAPlaybackSessionHasTwoStreamSessions() {
    var current = elsewhere.playEncode();
    elsewhere.keepBesideTheCurrentStreamSession(
        defaultSessionBuilder()
            .playbackSessionId(current.getPlaybackSessionId())
            .networkRoute(NetworkRoute.INTERNET)
            .build());

    assertThat(publishedStream().getCountedBitrateBitsPerSecond()).isEqualTo(5_000_000);
  }

  @Test
  @DisplayName(
      "Should publish the average bitrate of a playback session's running stream session when its"
          + " suspended one has a higher average")
  void shouldPublishTheRunningStreamSessionsAverageWhenTheSuspendedOneHasAHigherAverage() {
    var suspended = elsewhere.play5MegabitCopy();
    elsewhere.suspend(suspended);
    elsewhere.keepBesideTheCurrentStreamSession(
        defaultLadderSessionBuilder()
            .playbackSessionId(suspended.getPlaybackSessionId())
            .networkRoute(NetworkRoute.INTERNET)
            .build());

    // The first-listed 480p averages 1.5 Mb/s of video and 128 kb/s of audio.
    assertThat(publishedStream().getCountedBitrateBitsPerSecond()).isEqualTo(1_628_000);
  }

  @Test
  @DisplayName("Should publish no counted bitrate when the only stream session is suspended")
  void shouldPublishNoCountedBitrateWhenTheOnlyStreamSessionIsSuspended() {
    elsewhere.suspend(elsewhere.play5MegabitCopy());

    assertThat(publishedStream().hasCountedBitrateBitsPerSecond()).isFalse();
  }

  @Test
  @DisplayName(
      "Should publish no counted bitrate when the client reached the server over the local network")
  void shouldPublishNoCountedBitrateWhenTheClientUsesTheLocalNetwork() {
    elsewhere.play5MegabitCopy(startPlaybackBuilder().networkRoute(NetworkRoute.LOCAL_NETWORK));

    assertThat(publishedStream().hasCountedBitrateBitsPerSecond()).isFalse();
  }

  @Test
  @DisplayName(
      "Should leave out the variants that do not fit beside another server instance's stream when"
          + " that instance's snapshot arrives")
  void shouldLeaveOutTheVariantsThatDoNotFitBesideAnotherInstancesStreamWhenItsSnapshotArrives() {
    // 80% of 10 Mb/s leaves 3 Mb/s beside the copy, room for 480p and 360p.
    setInternetUploadMegabitsPerSecond(10);
    var session = here.playEncode();
    elsewhere.play5MegabitCopy();

    here.receive(elsewhere.snapshot());

    assertThat(here.listedVariants(session)).containsExactly("480p", "360p");
  }

  @Test
  @DisplayName(
      "Should count the streams of this server instance and of another one together when both play")
  void shouldCountTheStreamsOfThisInstanceAndOfAnotherOneTogetherWhenBothPlay() {
    // Either copy alone would leave 7.8 Mb/s of the 12.8 Mb/s share. Both leave 2.8 Mb/s.
    setInternetUploadMegabitsPerSecond(16);
    here.play5MegabitCopy();
    elsewhere.play5MegabitCopy();
    var session = here.playEncode();

    here.receive(elsewhere.snapshot());

    assertThat(here.listedVariants(session)).containsExactly("480p", "360p");
  }

  @Test
  @DisplayName(
      "Should count nothing for another server instance's stream when an older instance publishes no"
          + " counted bitrate")
  void shouldCountNothingForAnotherInstancesStreamWhenAnOlderInstancePublishesNoCountedBitrate() {
    setInternetUploadMegabitsPerSecond(10);
    var session = here.playEncode();
    elsewhere.play5MegabitCopy();
    var snapshot = elsewhere.snapshot().toBuilder();
    snapshot.getActiveStreamsBuilder(0).clearCountedBitrateBitsPerSecond();

    here.receive(snapshot.build());

    assertThat(here.listedVariants(session)).containsExactlyElementsOf(EVERY_VARIANT);
  }

  @Test
  @DisplayName(
      "Should leave a playback session's own stream out of its upload budget when another server"
          + " instance's snapshot still carries it")
  void shouldLeaveAPlaybackSessionsOwnStreamOutWhenAnotherInstancesSnapshotStillCarriesIt() {
    // The playback session moved here. 80% of 8 Mb/s holds every variant alone, and 360p beside the
    // copy that the other instance last published.
    setInternetUploadMegabitsPerSecond(8);
    var moving = startPlaybackBuilder().playbackSessionId(UUID.randomUUID());
    elsewhere.play5MegabitCopy(moving);
    var session = here.playEncode(moving);

    here.receive(elsewhere.snapshot());

    assertThat(here.listedVariants(session)).containsExactlyElementsOf(EVERY_VARIANT);
  }

  @Test
  @DisplayName(
      "Should count a playback session as this server instance sees it when another instance's"
          + " snapshot still carries it at a higher bitrate")
  void shouldCountAPlaybackSessionAsThisInstanceSeesItWhenAnotherSnapshotStillCarriesItHigher() {
    // The 480p that the moved playback session plays here leaves 6.4 Mb/s of the 8 Mb/s share. The
    // copy that the other instance last published would leave 3 Mb/s, and both 1.4 Mb/s.
    setInternetUploadMegabitsPerSecond(10);
    var moving = startPlaybackBuilder().playbackSessionId(UUID.randomUUID());
    elsewhere.play5MegabitCopy(moving);
    here.playEncode(moving);
    var session = here.playEncode();

    here.receive(elsewhere.snapshot());

    assertThat(here.listedVariants(session)).containsExactlyElementsOf(EVERY_VARIANT);
  }

  @Test
  @DisplayName(
      "Should count a playback session as another server instance plays it when this one suspended"
          + " the copy that it left here")
  void shouldCountAPlaybackSessionAsAnotherInstancePlaysItWhenItsCopyHereIsSuspended() {
    // 80% of 10 Mb/s leaves 3 Mb/s beside the copy that plays elsewhere, room for 480p and 360p.
    setInternetUploadMegabitsPerSecond(10);
    var moving = startPlaybackBuilder().playbackSessionId(UUID.randomUUID());
    elsewhere.play5MegabitCopy(moving);
    here.suspend(here.playEncode(moving));
    var session = here.playEncode();

    here.receive(elsewhere.snapshot());

    assertThat(here.listedVariants(session)).containsExactly("480p", "360p");
  }

  @Test
  @DisplayName(
      "Should count a playback session once, at the higher bitrate, when the snapshots of two other"
          + " server instances carry it")
  void shouldCountAPlaybackSessionOnceAtTheHigherBitrateWhenTwoOtherSnapshotsCarryIt() {
    // Each snapshot carries another one of the two playback sessions at the higher bitrate. At 5
    // Mb/s each they leave 2.8 Mb/s of the 12.8 Mb/s share. Either snapshot alone would leave 6.2
    // Mb/s, room for every variant, and both together less than nothing.
    setInternetUploadMegabitsPerSecond(16);
    var third = new StreamingServerInstance(settings, clock);
    var first = startPlaybackBuilder().playbackSessionId(UUID.randomUUID());
    var second = startPlaybackBuilder().playbackSessionId(UUID.randomUUID());
    elsewhere.play5MegabitCopy(first);
    elsewhere.playEncode(second);
    third.playEncode(first);
    third.play5MegabitCopy(second);
    var session = here.playEncode();

    here.receive(elsewhere.snapshot());
    here.receive(third.snapshot());

    assertThat(here.listedVariants(session)).containsExactly("480p", "360p");
  }

  @Test
  @DisplayName(
      "Should count nothing for another server instance's stream when its snapshot sees no update"
          + " for three intervals")
  void shouldCountNothingForAnotherInstancesStreamWhenItsSnapshotSeesNoUpdateForThreeIntervals() {
    setInternetUploadMegabitsPerSecond(10);
    var session = here.playEncode();
    elsewhere.play5MegabitCopy();
    here.receive(elsewhere.snapshot());

    clock.advance(Duration.ofSeconds(15));

    assertThat(here.listedVariants(session)).containsExactlyElementsOf(EVERY_VARIANT);
  }

  @Test
  @DisplayName(
      "Should report only this server instance's streams in its gauges when another instance's"
          + " snapshot arrives")
  void shouldReportOnlyThisInstancesStreamsInItsGaugesWhenAnotherInstancesSnapshotArrives() {
    here.play5MegabitCopy();
    elsewhere.play5MegabitCopy();

    here.receive(elsewhere.snapshot());

    assertThat(here.internetStreamsBitrate()).isEqualTo(5_000_000);
    assertThat(here.activeInternetStreams()).isOne();
  }

  private ActiveStream publishedStream() {
    assertThat(elsewhere.snapshot().getActiveStreamsList()).hasSize(1);
    return elsewhere.snapshot().getActiveStreams(0);
  }

  private void setInternetUploadMegabitsPerSecond(int megabitsPerSecond) {
    var outcome =
        settings.changeUploadBudget(accountScopedBuilder().build(), Optional.of(megabitsPerSecond));
    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
  }
}
