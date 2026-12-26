package com.streamarr.server.services.streaming.activestream;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.MediaTimeRange;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.services.streaming.events.ActiveStreamSnapshotChangedEvent;
import com.streamarr.server.services.streaming.events.ProducedRangeMayHaveMovedEvent;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Active Stream Snapshots Tests")
class ActiveStreamSnapshotsTest {

  private static final Duration THREE_INTERVALS = Duration.ofSeconds(15);

  private final MutableClock clock = new MutableClock();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final ActiveStreamSnapshots snapshots = new ActiveStreamSnapshots(clock, events);
  private final UUID serverInstance = UUID.randomUUID();

  @Test
  @DisplayName(
      "Should list the active streams of every other server instance when their snapshots arrive")
  void shouldListTheActiveStreamsOfEveryOtherServerInstanceWhenTheirSnapshotsArrive() {
    var first = stream().build();
    var second = stream().build();

    snapshots.keep(serverInstance, List.of(first));
    snapshots.keep(UUID.randomUUID(), List.of(second));

    assertThat(snapshots.activeStreams()).containsExactlyInAnyOrder(first, second);
    assertThat(snapshots.activeStream(second.playbackSessionId())).contains(second);
  }

  @Test
  @DisplayName("Should replace a server instance's snapshot when a newer one arrives")
  void shouldReplaceAServerInstancesSnapshotWhenANewerOneArrives() {
    var playing = stream().build();
    var ended = stream().build();
    snapshots.keep(serverInstance, List.of(playing, ended));
    var moved = playing.toBuilder().timeline(timelineAt(90)).build();

    snapshots.keep(serverInstance, List.of(moved));

    assertThat(snapshots.activeStreams()).containsExactly(moved);
    assertThat(snapshots.activeStream(ended.playbackSessionId())).isEmpty();
  }

  @Test
  @DisplayName("Should stop listing a snapshot when it sees no update for three intervals")
  void shouldStopListingASnapshotWhenItSeesNoUpdateForThreeIntervals() {
    var stream = stream().build();
    snapshots.keep(serverInstance, List.of(stream));

    clock.advance(THREE_INTERVALS.minusMillis(1));
    assertThat(snapshots.activeStreams()).containsExactly(stream);

    clock.advance(Duration.ofMillis(1));
    assertThat(snapshots.activeStreams()).isEmpty();
    assertThat(snapshots.activeStream(stream.playbackSessionId())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep a snapshot for three more intervals when the server instance repeats it")
  void shouldKeepASnapshotForThreeMoreIntervalsWhenTheServerInstanceRepeatsIt() {
    var stream = stream().build();
    snapshots.keep(serverInstance, List.of(stream));
    clock.advance(THREE_INTERVALS.minusSeconds(1));

    snapshots.keep(serverInstance, List.of(stream));
    clock.advance(THREE_INTERVALS.minusSeconds(1));

    assertThat(snapshots.activeStreams()).containsExactly(stream);
  }

  @Test
  @DisplayName(
      "Should announce each stream that started, changed or ended, and no other, when a snapshot"
          + " arrives")
  void shouldAnnounceEachStreamThatStartedChangedOrEndedAndNoOtherWhenASnapshotArrives() {
    var unchanged = stream().build();
    var changing = stream().build();
    var ending = stream().build();
    snapshots.keep(serverInstance, List.of(unchanged, changing, ending));
    events.clear();
    var started = stream().build();

    snapshots.keep(
        serverInstance,
        List.of(unchanged, changing.toBuilder().timeline(timelineAt(90)).build(), started));

    assertThat(events.getEventsOfType(ActiveStreamSnapshotChangedEvent.class))
        .extracting(ActiveStreamSnapshotChangedEvent::playbackSessionId)
        .containsExactlyInAnyOrder(
            changing.playbackSessionId(), ending.playbackSessionId(), started.playbackSessionId());
    assertThat(events.getEventsOfType(ProducedRangeMayHaveMovedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should announce that the produced range may have moved when only a stream's produced range"
          + " changed")
  void shouldAnnounceThatTheProducedRangeMayHaveMovedWhenOnlyAStreamsProducedRangeChanged() {
    var stream = stream().producedRange(rangeOf(0, 30)).build();
    snapshots.keep(serverInstance, List.of(stream));
    events.clear();

    snapshots.keep(
        serverInstance, List.of(stream.toBuilder().producedRange(rangeOf(0, 36)).build()));

    assertThat(events.getEventsOfType(ProducedRangeMayHaveMovedEvent.class))
        .extracting(ProducedRangeMayHaveMovedEvent::playbackSessionId)
        .containsExactly(stream.playbackSessionId());
    assertThat(events.getEventsOfType(ActiveStreamSnapshotChangedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should announce nothing when only the bitrate that a stream counts against the upload budget"
          + " changed")
  void shouldAnnounceNothingWhenOnlyTheBitrateThatAStreamCountsAgainstTheUploadBudgetChanged() {
    var stream = stream().countedBitrate(OptionalLong.of(5_000_000)).build();
    snapshots.keep(serverInstance, List.of(stream));
    events.clear();
    var switched = stream.toBuilder().countedBitrate(OptionalLong.of(925_000)).build();

    snapshots.keep(serverInstance, List.of(switched));

    assertThat(events.getEventsOfType(Object.class)).isEmpty();
    assertThat(snapshots.activeStreams()).containsExactly(switched);
  }

  @Test
  @DisplayName(
      "Should announce only that the produced range may have moved when a stream's counted bitrate"
          + " changed with its produced range")
  void shouldAnnounceOnlyAMovedProducedRangeWhenAStreamsCountedBitrateChangedWithIt() {
    var stream =
        stream().producedRange(rangeOf(0, 30)).countedBitrate(OptionalLong.of(5_000_000)).build();
    snapshots.keep(serverInstance, List.of(stream));
    events.clear();

    snapshots.keep(
        serverInstance,
        List.of(
            stream.toBuilder()
                .producedRange(rangeOf(0, 36))
                .countedBitrate(OptionalLong.empty())
                .build()));

    assertThat(events.getEventsOfType(Object.class))
        .containsExactly(new ProducedRangeMayHaveMovedEvent(stream.playbackSessionId()));
  }

  @Test
  @DisplayName("Should announce the end of each stream when the sweep drops its expired snapshot")
  void shouldAnnounceTheEndOfEachStreamWhenTheSweepDropsItsExpiredSnapshot() {
    var first = stream().build();
    var second = stream().build();
    snapshots.keep(serverInstance, List.of(first, second));
    snapshots.dropExpired();
    assertThat(snapshots.activeStreams()).hasSize(2);
    events.clear();
    clock.advance(THREE_INTERVALS);

    snapshots.dropExpired();
    snapshots.dropExpired();

    assertThat(events.getEventsOfType(ActiveStreamSnapshotChangedEvent.class))
        .extracting(ActiveStreamSnapshotChangedEvent::playbackSessionId)
        .containsExactlyInAnyOrder(first.playbackSessionId(), second.playbackSessionId());
  }

  @Test
  @DisplayName(
      "Should announce each stream as started when its server instance returns after the sweep"
          + " dropped its snapshot")
  void shouldAnnounceEachStreamAsStartedWhenItsServerInstanceReturnsAfterTheSweep() {
    var stream = stream().build();
    snapshots.keep(serverInstance, List.of(stream));
    clock.advance(THREE_INTERVALS);
    snapshots.dropExpired();
    events.clear();

    snapshots.keep(serverInstance, List.of(stream));

    assertThat(events.getEventsOfType(ActiveStreamSnapshotChangedEvent.class))
        .extracting(ActiveStreamSnapshotChangedEvent::playbackSessionId)
        .containsExactly(stream.playbackSessionId());
    assertThat(snapshots.activeStreams()).containsExactly(stream);
  }

  @Test
  @DisplayName(
      "Should announce each stream again when its server instance returns after its snapshot"
          + " expired and before the sweep")
  void shouldAnnounceEachStreamAgainWhenItsServerInstanceReturnsBeforeTheSweep() {
    var returning = stream().build();
    var ended = stream().build();
    snapshots.keep(serverInstance, List.of(returning, ended));
    clock.advance(THREE_INTERVALS);
    events.clear();

    snapshots.keep(serverInstance, List.of(returning));

    assertThat(events.getEventsOfType(ActiveStreamSnapshotChangedEvent.class))
        .extracting(ActiveStreamSnapshotChangedEvent::playbackSessionId)
        .containsExactlyInAnyOrder(returning.playbackSessionId(), ended.playbackSessionId());
    assertThat(snapshots.activeStreams()).containsExactly(returning);
  }

  private static ActiveStreamState.ActiveStreamStateBuilder stream() {
    return ActiveStreamState.builder()
        .playbackSessionId(UUID.randomUUID())
        .accountId(UUID.randomUUID())
        .profileId(UUID.randomUUID())
        .authSessionId(UUID.randomUUID())
        .mediaFileId(UUID.randomUUID())
        .timeline(timelineAt(30))
        .decision(Optional.empty())
        .producedRange(Optional.empty())
        .workers(List.of("worker-session-1"))
        .countedBitrate(OptionalLong.of(5_000_000));
  }

  private static Optional<ActiveStream.Timeline> timelineAt(int positionSeconds) {
    return Optional.of(new ActiveStream.Timeline(positionSeconds, PlaybackState.PLAYING));
  }

  private static Optional<MediaTimeRange> rangeOf(int startSeconds, int endSeconds) {
    return Optional.of(
        new MediaTimeRange(Duration.ofSeconds(startSeconds), Duration.ofSeconds(endSeconds)));
  }
}
