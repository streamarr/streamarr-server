package com.streamarr.server.graphql.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.graphql.dto.PlaybackReportsChange;
import com.streamarr.server.graphql.dto.PlaybackReportsChangeDetails;
import com.streamarr.server.services.playbackreport.events.PlaybackReportsChangeCommittedEvent;
import com.streamarr.server.services.playbackreport.events.PlaybackReportsChangedEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.scheduler.Schedulers;

@Tag("UnitTest")
@DisplayName("Playback Report Event Listener Tests")
class PlaybackReportEventListenerTest {

  private final SubscriptionBroadcaster<PlaybackReportsChange> broadcaster =
      SubscriptionBroadcaster.<PlaybackReportsChange>builder()
          .field("playbackReportsChanged")
          .meterRegistry(new SimpleMeterRegistry())
          .deliveryScheduler(Schedulers.immediate())
          .operationBuffer(4)
          .build();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final PlaybackReportEventListener listener =
      new PlaybackReportEventListener(broadcaster, events);

  @Test
  @DisplayName("Should announce no change when no transaction stores it")
  void shouldAnnounceNoChangeWhenNoTransactionStoresIt() {
    listener.onPlaybackReportsChanged(new PlaybackReportsChangedEvent(List.of(UUID.randomUUID())));

    assertThat(events.getEventsOfType(PlaybackReportsChangeCommittedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName("Should deliver the reports to every open list when a change is committed")
  void shouldDeliverTheReportsToEveryOpenListWhenAChangeIsCommitted() {
    var reports = List.of(UUID.randomUUID(), UUID.randomUUID());
    var first = new CopyOnWriteArrayList<PlaybackReportsChange>();
    var second = new CopyOnWriteArrayList<PlaybackReportsChange>();
    broadcaster.register().subscribe(first::add);
    broadcaster.register().subscribe(second::add);

    listener.onPlaybackReportsChangeCommitted(new PlaybackReportsChangeCommittedEvent(reports));

    assertThat(first).containsExactly(new PlaybackReportsChange(reports));
    assertThat(second).containsExactly(new PlaybackReportsChange(reports));
  }

  @ParameterizedTest(name = "{argumentSetName}")
  @MethodSource("incompleteChanges")
  @DisplayName("Should refuse the change when it lacks its reports or its reader")
  void shouldRefuseTheChangeWhenItLacksItsReportsOrItsReader(
      ThrowingCallable change, String missing) {
    assertThatNullPointerException().isThrownBy(change).withMessageContaining(missing);
  }

  static Stream<Arguments> incompleteChanges() {
    var reader = AuthenticatedIdentityFixture.accountScopedBuilder().build();
    var reports = List.of(UUID.randomUUID());
    return Stream.of(
        incomplete(
            "a change in a transaction",
            () -> new PlaybackReportsChangedEvent(null),
            "playbackReportIds"),
        incomplete(
            "a committed change",
            () -> new PlaybackReportsChangeCommittedEvent(null),
            "playbackReportIds"),
        incomplete(
            "a change for every operation",
            () -> new PlaybackReportsChange(null),
            "playbackReportIds"),
        incomplete(
            "a change for one operation without its reports",
            () -> new PlaybackReportsChangeDetails(reader, null),
            "playbackReportIds"),
        incomplete(
            "a change for one operation without its reader",
            () -> new PlaybackReportsChangeDetails(null, reports),
            "reader"));
  }

  private static Arguments incomplete(String name, ThrowingCallable change, String missing) {
    return Arguments.argumentSet(name, change, missing);
  }
}
