package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.endBySweep;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Playback Session Restart During Close Tests")
class PlaybackSessionRestartDuringCloseTest {

  private static final Duration RETENTION = Duration.ofHours(1);

  private final MutableClock clock = new MutableClock();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final FakePlaybackAuthorityGate authority = new FakePlaybackAuthorityGate();
  private final PlaybackSessionService service =
      playbackServiceBuilder(streams)
          .clock(clock)
          .eventPublisher(events)
          .authorityGate(authority)
          .build();
  private final StartPlaybackSessionCommand start = startPlaybackBuilder().build();

  @ParameterizedTest(name = "{0}")
  @MethodSource("closes")
  @DisplayName(
      "Should keep a restart from an earlier format when the playback session closes on its current"
          + " format")
  void shouldKeepARestartFromAnEarlierFormatWhenThePlaybackSessionClosesOnItsCurrentFormat(
      Close close) {
    var earlier = started();
    var current = playedAfterAFormatFailureOf(earlier);
    var startedAgain = sameSessionStartedAgain(earlier);
    streams.beforeNextDestroy(() -> playAgain(startedAgain));

    close.of(this, current);
    playAgain(startedAgain);

    assertThat(streams.getAllSessions()).containsExactly(startedAgain);
    assertThatThePlaybackSessionPlays(startedAgain);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("closes")
  @DisplayName("Should start playback again when an earlier close failed to end a stream session")
  void shouldStartPlaybackAgainWhenAnEarlierCloseFailedToEndAStreamSession(Close close) {
    var earlier = started();
    var current = playedAfterAFormatFailureOf(earlier);
    var startedAgain = sameSessionStartedAgain(earlier);
    streams.failNextDestroy(current.getStreamSessionId());

    assertThatThrownBy(() -> close.of(this, current)).hasMessage("Child cleanup failed");

    assertThat(streams.getAllSessions()).isEmpty();
    assertThat(service.holds(start.playbackSessionId())).isFalse();

    playAgain(startedAgain);

    assertThat(streams.getAllSessions()).containsExactly(startedAgain);
    assertThatThePlaybackSessionPlays(startedAgain);
  }

  @Test
  @DisplayName(
      "Should keep the restart playing when the first start is abandoned after a client stop")
  void shouldKeepTheRestartPlayingWhenTheFirstStartIsAbandonedAfterAClientStop() {
    var first = started();
    var startedAgain = sameSessionStartedAgain(first);
    service.close(request());
    playAgain(startedAgain);

    service.rollbackUnpublishedStart(start.playbackSessionId(), first.getRegistration());

    assertThatThePlaybackSessionPlays(startedAgain);
  }

  @Test
  @DisplayName(
      "Should answer the owner without a live authority check when the playback session is"
          + " closing")
  void shouldAnswerTheOwnerWithoutALiveAuthorityCheckWhenThePlaybackSessionIsClosing() {
    started();
    var answersWhileClosing = new ArrayList<Optional<PlaybackSessionSnapshot>>();
    streams.beforeNextDestroy(() -> {
      authority.cannotDecide();
      answersWhileClosing.add(service.access(request()));
    });

    service.close(request());

    assertThat(answersWhileClosing).containsExactly(Optional.empty());
  }

  @Test
  @DisplayName(
      "Should acknowledge a repeated client stop without a live authority check when the playback"
          + " session is closing")
  void shouldAcknowledgeARepeatedClientStopWithoutALiveAuthorityCheckWhenItIsClosing() {
    started();
    var repeatedStopReturned = new AtomicBoolean();
    streams.beforeNextDestroy(() -> {
      authority.cannotDecide();
      service.close(request());
      repeatedStopReturned.set(true);
    });

    service.close(request());

    assertThat(repeatedStopReturned).isTrue();
    assertThat(streams.getAllSessions()).isEmpty();
  }

  // A cleanup can hang, and a subscriber waits for this change.
  @ParameterizedTest(name = "{0}")
  @MethodSource("closes")
  @DisplayName(
      "Should publish the close once with its ID free when the cleanup of its stream sessions has"
          + " yet to begin")
  void shouldPublishTheCloseOnceWithItsIdFreeWhenTheCleanupHasYetToBegin(Close close) {
    var current = playedAfterAFormatFailureOf(started());
    var heldAtTheChange = new ArrayList<Boolean>();
    var changesAtTheCleanup = new ArrayList<Integer>();
    events.clear();
    events.whilePublishing(_ -> heldAtTheChange.add(service.holds(start.playbackSessionId())));
    streams.beforeNextDestroy(() -> changesAtTheCleanup.add(publishedChanges().size()));

    close.of(this, current);

    assertThat(publishedChanges())
        .containsExactly(new PlaybackSessionChangedEvent(start.playbackSessionId()));
    assertThat(heldAtTheChange).containsExactly(false);
    assertThat(changesAtTheCleanup).containsExactly(1);
  }

  @Test
  @DisplayName("Should end the stream session when the change of its closed playback session fails")
  void shouldEndTheStreamSessionWhenTheChangeOfItsClosedPlaybackSessionFails() {
    started();
    events.whilePublishing(_ -> {
      throw new IllegalStateException("The subscriptions are unavailable");
    });

    assertThatThrownBy(() -> service.close(request()))
        .hasMessage("The subscriptions are unavailable");

    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should end the stream session when the change of its closed playback session fails with an"
          + " error")
  void shouldEndTheStreamSessionWhenTheChangeOfItsClosedPlaybackSessionFailsWithAnError() {
    started();
    var request = request();
    events.whilePublishing(_ -> {
      throw new LinkageError("The subscriptions are unavailable");
    });

    assertThatThrownBy(() -> service.close(request)).isInstanceOf(LinkageError.class);

    assertThat(streams.getAllSessions()).isEmpty();
  }

  static Stream<Named<Close>> closes() {
    return Stream.of(
        Named.of("client stop", (test, _) -> test.service.close(test.request())),
        Named.of(
            "rolled-back start",
            (test, current) ->
                test.service.rollbackUnpublishedStart(
                    test.start.playbackSessionId(), current.getRegistration())),
        Named.of(
            "expired stream session",
            (test, current) -> endBySweep(test.streams, test.service, current)),
        Named.of(
            "expired playback session",
            (test, current) -> {
              current.setLastAccessedAt(test.clock.instant());
              test.clock.advance(RETENTION.plusMinutes(1));
              test.service.reapExpired(test.clock.instant(), RETENTION);
            }),
        Named.of(
            "removed media file",
            (test, _) -> test.service.closeMediaFiles(Set.of(test.start.mediaFileId()))));
  }

  private List<PlaybackSessionChangedEvent> publishedChanges() {
    return events.getEventsOfType(PlaybackSessionChangedEvent.class);
  }

  private StreamSession started() {
    service.start(start);
    return playing();
  }

  private StreamSession playedAfterAFormatFailureOf(StreamSession failed) {
    service.reportFormatFailure(
        ReportPlaybackFormatFailureCommand.builder()
            .playbackSessionId(start.playbackSessionId())
            .streamSessionId(failed.getStreamSessionId())
            .identity(start.identity())
            .reason(PlaybackFormatFailure.DECODE_ERROR)
            .build());
    var current = playing();
    assertThat(current.getStreamSessionId()).isNotEqualTo(failed.getStreamSessionId());
    return current;
  }

  private StreamSession playing() {
    var attempt = service.access(request()).orElseThrow().currentFormatAttempt();
    return ((PlaybackFormatAttempt.Ready) attempt).session();
  }

  private StreamSession sameSessionStartedAgain(StreamSession ended) {
    return defaultSessionBuilder()
        .registration(StreamSessionRegistration.forStartOf(ended.getStreamSessionId()))
        .playbackSessionId(start.playbackSessionId())
        .mediaFileId(start.mediaFileId())
        .authority(start.identity().playbackAuthority())
        .build();
  }

  // As a request whose URL carries signed decisions does: both sessions keep their identifiers.
  private void playAgain(StreamSession session) {
    service.startAgain(
        StartPlaybackSessionAgainCommand.builder()
            .playbackSessionId(start.playbackSessionId())
            .identity(start.identity())
            .streamSession(session)
            .build());
  }

  private void assertThatThePlaybackSessionPlays(StreamSession session) {
    assertThat(streams.findSession(session.getStreamSessionId())).containsSame(session);
    assertThat(service.access(request()))
        .map(PlaybackSessionSnapshot::currentFormatAttempt)
        .contains(new PlaybackFormatAttempt.Ready(session));
  }

  private PlaybackSessionRequest request() {
    return new PlaybackSessionRequest(start.playbackSessionId(), start.identity());
  }

  private interface Close {
    void of(PlaybackSessionRestartDuringCloseTest test, StreamSession current);
  }
}
