package com.streamarr.server.services.streaming.activestream;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.ServerSettingsFixture.defaultServerSettings;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.instances.v1.ActiveStreamsSnapshotProto.ActiveStream;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.services.serversettings.ServerSettingsService;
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

  private final MutableClock clock = new MutableClock();
  private final ServerSettingsService settings = defaultServerSettings();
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

  private ActiveStream publishedStream() {
    assertThat(elsewhere.snapshot().getActiveStreamsList()).hasSize(1);
    return elsewhere.snapshot().getActiveStreams(0);
  }
}
