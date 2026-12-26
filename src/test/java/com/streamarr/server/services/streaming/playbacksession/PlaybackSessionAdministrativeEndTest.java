package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.StartPlaybackSessionRejection;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Playback Session Administrative End Tests")
class PlaybackSessionAdministrativeEndTest {

  private static final Duration RETENTION = Duration.ofHours(1);
  private static final PlaybackSessionFailure ENDED_BY_A_SERVER_ADMIN =
      new PlaybackSessionFailure.EndedByServerAdmin();

  private final MutableClock clock = new MutableClock();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final FakePlaybackAuthorityGate authority = new FakePlaybackAuthorityGate();
  private final PlaybackSessionService playback =
      playbackServiceBuilder(streams)
          .clock(clock)
          .eventPublisher(events)
          .authorityGate(authority)
          .build();
  private final StartPlaybackSessionCommand command = startPlaybackBuilder().build();

  @Test
  @DisplayName(
      "Should end every stream session and tell the viewer why when a ServerAdmin ends playback")
  void shouldEndEveryStreamSessionAndTellTheViewerWhyWhenAServerAdminEndsPlayback() {
    var started = acceptedPlayback(playback.start(command));

    playback.administrativelyEnd(started.playbackSessionId());

    assertThat(streams.getAllSessions()).isEmpty();
    assertThat(failureOf(started)).isEqualTo(ENDED_BY_A_SERVER_ADMIN);
  }

  // No stream request starts a playback session again while this process holds it.
  @Test
  @DisplayName("Should keep holding the playback session when a ServerAdmin ended what it plays")
  void shouldKeepHoldingThePlaybackSessionWhenAServerAdminEndedWhatItPlays() {
    var started = acceptedPlayback(playback.start(command));

    playback.administrativelyEnd(started.playbackSessionId());

    assertThat(playback.holds(started.playbackSessionId())).isTrue();
  }

  @Test
  @DisplayName("Should tell the viewer before the stream session ends when a ServerAdmin ends it")
  void shouldTellTheViewerBeforeTheStreamSessionEndsWhenAServerAdminEndsIt() {
    var started = acceptedPlayback(playback.start(command));
    var readAtTheChange = new ArrayList<PlaybackFormatAttempt>();
    var liveAtTheChange = new ArrayList<Integer>();
    events.whilePublishing(event -> {
      if (event instanceof PlaybackSessionChangedEvent) {
        readAtTheChange.add(current(started).currentFormatAttempt());
        liveAtTheChange.add(streams.getActiveSessionCount());
      }
    });

    playback.administrativelyEnd(started.playbackSessionId());

    assertThat(readAtTheChange)
        .singleElement()
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            failed -> assertThat(failed.reason()).isEqualTo(ENDED_BY_A_SERVER_ADMIN));
    assertThat(liveAtTheChange).containsExactly(1);
  }

  @Test
  @DisplayName("Should end the stream session when telling the viewer fails")
  void shouldEndTheStreamSessionWhenTellingTheViewerFails() {
    var started = acceptedPlayback(playback.start(command));
    var playbackSessionId = started.playbackSessionId();
    var failure = new IllegalStateException("The listener failed");
    events.whilePublishing(_ -> {
      throw failure;
    });

    assertThatThrownBy(() -> playback.administrativelyEnd(playbackSessionId)).isSameAs(failure);

    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should end nothing when no playback session has the ID")
  void shouldEndNothingWhenNoPlaybackSessionHasTheId() {
    acceptedPlayback(playback.start(command));
    events.clear();

    playback.administrativelyEnd(UUID.randomUUID());

    assertThat(streams.getAllSessions()).hasSize(1);
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName("Should change nothing when a ServerAdmin already ended the playback")
  void shouldChangeNothingWhenAServerAdminAlreadyEndedThePlayback() {
    var started = acceptedPlayback(playback.start(command));
    playback.administrativelyEnd(started.playbackSessionId());
    events.clear();

    playback.administrativelyEnd(started.playbackSessionId());

    assertThat(failureOf(started)).isEqualTo(ENDED_BY_A_SERVER_ADMIN);
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName("Should keep the first reason when playback failed before a ServerAdmin ends it")
  void shouldKeepTheFirstReasonWhenPlaybackFailedBeforeAServerAdminEndsIt() {
    var started = acceptedPlayback(playback.start(command));
    playback.onTerminalTranscodeFailure(anInvalidSpecificationOf(streamOf(started)));

    playback.administrativelyEnd(started.playbackSessionId());

    assertThat(failureOf(started)).isEqualTo(new PlaybackSessionFailure.InvalidSpecification());
  }

  @Test
  @DisplayName("Should end nothing when the viewer closed the playback session")
  void shouldEndNothingWhenTheViewerClosedThePlaybackSession() {
    var started = acceptedPlayback(playback.start(command));
    playback.close(playbackRequest(started, command));

    playback.administrativelyEnd(started.playbackSessionId());

    assertThat(playback.holds(started.playbackSessionId())).isFalse();
  }

  // The reaper closes the playback session in one step and lets go of it in a later one.
  @Test
  @DisplayName("Should not answer that it held the playback session when that is already closing")
  void shouldNotAnswerThatItHeldThePlaybackSessionWhenThatIsAlreadyClosing() {
    var started = acceptedPlayback(playback.start(command));
    var session = streamOf(started);
    playback.closeOf(session.getRegistration()).inOneStepWith(() -> Optional.of(session));

    var heldHere = playback.administrativelyEnd(started.playbackSessionId());

    assertThat(heldHere).isFalse();
  }

  @Test
  @DisplayName("Should end the first stream session when a ServerAdmin ends playback as it starts")
  void shouldEndTheFirstStreamSessionWhenAServerAdminEndsPlaybackAsItStarts() {
    streams.shapeSessionsByCommand((creation, session) -> {
      playback.administrativelyEnd(creation.playbackSessionId());
      return session;
    });

    var started = acceptedPlayback(playback.start(command));

    assertThat(streams.getAllSessions()).isEmpty();
    assertThat(started.currentFormatAttempt())
        .isEqualTo(
            new PlaybackFormatAttempt.Failed(
                started.currentFormatAttempt().registration(), ENDED_BY_A_SERVER_ADMIN));
  }

  @Test
  @DisplayName(
      "Should end both stream sessions and fail the switch when a ServerAdmin ends playback while"
          + " a track switch starts beside it")
  void shouldEndBothStreamSessionsAndFailTheSwitchWhenATrackSwitchStartsBesideIt() {
    var started = acceptedPlayback(playback.start(command));
    streams.shapeSessionsByCommand((creation, session) -> {
      playback.administrativelyEnd(creation.playbackSessionId());
      return session.subtitles(englishText());
    });
    var answer =
        playback.switchSubtitleTrack(
            SwitchPlaybackSubtitleTrackCommand.builder()
                .playbackSessionId(started.playbackSessionId())
                .streamSessionId(streamOf(started).getStreamSessionId())
                .identity(command.identity())
                .subtitleTrackPosition(OptionalInt.of(0))
                .position(Duration.ofSeconds(95))
                .build());

    assertThat(answer)
        .isEqualTo(
            Outcome.rejected(
                new SubtitleTrackSwitchRejection.PlaybackSessionFailed(ENDED_BY_A_SERVER_ADMIN)));
    assertThat(streams.getAllSessions()).isEmpty();
    assertThat(failureOf(started)).isEqualTo(ENDED_BY_A_SERVER_ADMIN);
  }

  @Test
  @DisplayName(
      "Should end the stream session when a ServerAdmin ends playback while a stream request"
          + " starts it again")
  void shouldEndTheStreamSessionWhenAServerAdminEndsPlaybackWhileItStartsAgain() {
    var session = defaultSessionBuilder().build();
    var playbackSessionId = session.getPlaybackSessionId();
    streams.whileStartingAgain(() -> playback.administrativelyEnd(playbackSessionId));

    playback.startAgain(restartOf(session));

    assertThat(streams.getAllSessions()).isEmpty();
    assertThat(playback.held(playbackSessionId))
        .hasValueSatisfying(held ->
            assertThat(held.snapshot().currentFormatAttempt())
                .isEqualTo(
                    new PlaybackFormatAttempt.Failed(
                        session.getRegistration(), ENDED_BY_A_SERVER_ADMIN)));
  }

  @Test
  @DisplayName("Should start no format attempt when a worker reports a failure after the end")
  void shouldStartNoFormatAttemptWhenAWorkerReportsAFailureAfterTheEnd() {
    var started = acceptedPlayback(playback.start(command));
    playback.administrativelyEnd(started.playbackSessionId());

    playback.onVideoCopyOutputMismatch(anOutputMismatchOf(streamOf(started)));

    assertThat(streams.getAllSessions()).isEmpty();
    assertThat(failureOf(started)).isEqualTo(ENDED_BY_A_SERVER_ADMIN);
  }

  static Stream<Named<Consumer<FakePlaybackAuthorityGate>>> authorityChecksWithoutAnAnswer() {
    return Stream.of(
        Named.of("the check is unavailable", FakePlaybackAuthorityGate::cannotDecide),
        Named.of(
            "the check fails",
            gate -> gate.failWith(new IllegalStateException("The check failed"))));
  }

  @ParameterizedTest
  @MethodSource("authorityChecksWithoutAnAnswer")
  @DisplayName(
      "Should keep the reason when a worker reports a failure after the end and the server cannot"
          + " check the viewer's authority")
  void shouldKeepTheReasonWhenAWorkerReportsAFailureAndTheServerCannotCheckAuthority(
      Consumer<FakePlaybackAuthorityGate> check) {
    var started = acceptedPlayback(playback.start(command));
    playback.administrativelyEnd(started.playbackSessionId());
    check.accept(authority);

    playback.onVideoCopyOutputMismatch(anOutputMismatchOf(streamOf(started)));

    authority.allow();
    assertThat(playback.holds(started.playbackSessionId())).isTrue();
    assertThat(failureOf(started)).isEqualTo(ENDED_BY_A_SERVER_ADMIN);
  }

  @Test
  @DisplayName(
      "Should keep the reason when the reaper removes the idle stream session at the same moment")
  void shouldKeepTheReasonWhenTheReaperRemovesTheIdleStreamSessionAtTheSameMoment() {
    var started = acceptedPlayback(playback.start(command));
    var registration = streamOf(started).getRegistration();
    var closeOfTheReaper = playback.closeOf(registration);
    events.whilePublishing(
        _ -> streams.evictSessionIfLastAccessedBefore(registration, Instant.MAX, closeOfTheReaper));

    playback.administrativelyEnd(started.playbackSessionId());

    assertThat(streams.getAllSessions()).isEmpty();
    assertThat(playback.holds(started.playbackSessionId())).isTrue();
    assertThat(failureOf(started)).isEqualTo(ENDED_BY_A_SERVER_ADMIN);
  }

  // The client got no stream URL, so nothing can start it again.
  @Test
  @DisplayName(
      "Should leave nothing behind when a start fails after a ServerAdmin ended the playback")
  void shouldLeaveNothingBehindWhenAStartFailsAfterAServerAdminEndedThePlayback() {
    var failure = new IllegalStateException("Signing failed");
    var failing =
        playbackServiceBuilder(streams)
            .streamUrlLimit(_ -> {
              throw failure;
            })
            .build();
    streams.shapeSessionsByCommand((creation, session) -> {
      failing.administrativelyEnd(creation.playbackSessionId());
      return session;
    });

    assertThatThrownBy(() -> failing.start(command)).isSameAs(failure);

    assertThat(streams.getAllSessions()).isEmpty();
    assertThat(failing.holds(command.playbackSessionId())).isFalse();
  }

  @Test
  @DisplayName(
      "Should leave nothing behind when a start is refused after a ServerAdmin ended the playback")
  void shouldLeaveNothingBehindWhenAStartIsRefusedAfterAServerAdminEndedThePlayback() {
    streams.shapeSessionsByCommand((creation, session) -> {
      playback.administrativelyEnd(creation.playbackSessionId());
      return session;
    });
    var refusal = new CreateStreamSessionRejection.TranscodeCapacityUnavailable();
    streams.rejectNextCreation(refusal);

    var outcome = playback.start(command);

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(List.<StartPlaybackSessionRejection>of(refusal)));
    assertThat(streams.getAllSessions()).isEmpty();
    assertThat(playback.holds(command.playbackSessionId())).isFalse();
  }

  @Test
  @DisplayName("Should let go of the playback session when its viewer closes it after the end")
  void shouldLetGoOfThePlaybackSessionWhenItsViewerClosesItAfterTheEnd() {
    var started = acceptedPlayback(playback.start(command));
    playback.administrativelyEnd(started.playbackSessionId());

    playback.close(playbackRequest(started, command));

    assertThat(playback.holds(started.playbackSessionId())).isFalse();
  }

  // The player of a long film can go without any request that reaches the playback session itself.
  @Test
  @DisplayName(
      "Should keep the reason for the whole retention time when a ServerAdmin ends playback")
  void shouldKeepTheReasonForTheWholeRetentionTimeWhenAServerAdminEndsPlayback() {
    var started = acceptedPlayback(playback.start(command));
    clock.advance(RETENTION.multipliedBy(2));
    playback.administrativelyEnd(started.playbackSessionId());

    clock.advance(RETENTION);
    playback.reapExpired(clock.instant(), RETENTION);
    assertThat(playback.holds(started.playbackSessionId())).isTrue();

    clock.advance(Duration.ofSeconds(1));
    playback.reapExpired(clock.instant(), RETENTION);
    assertThat(playback.holds(started.playbackSessionId())).isFalse();
  }

  private PlaybackSessionSnapshot current(PlaybackSessionSnapshot started) {
    return playback.observe(playbackRequest(started, command)).orElseThrow();
  }

  private PlaybackSessionFailure failureOf(PlaybackSessionSnapshot started) {
    var attempt = current(started).currentFormatAttempt();
    assertThat(attempt).isInstanceOf(PlaybackFormatAttempt.Failed.class);
    return ((PlaybackFormatAttempt.Failed) attempt).reason();
  }

  private static StreamSession streamOf(PlaybackSessionSnapshot playing) {
    return ((PlaybackFormatAttempt.Ready) playing.currentFormatAttempt()).session();
  }

  private static StartPlaybackSessionAgainCommand restartOf(StreamSession session) {
    return StartPlaybackSessionAgainCommand.builder()
        .playbackSessionId(session.getPlaybackSessionId())
        .identity(StreamSessionFixture.identityFor(session.getAuthority()))
        .streamSession(session)
        .build();
  }

  // A stream that still plays starts another format attempt after this failure.
  private static VideoCopyOutputMismatchEvent anOutputMismatchOf(StreamSession session) {
    return new VideoCopyOutputMismatchEvent(
        session.getRegistration(), UUID.randomUUID(), StreamSession.defaultVariant());
  }

  private static TerminalTranscodeFailureEvent anInvalidSpecificationOf(StreamSession session) {
    return new TerminalTranscodeFailureEvent(
        session.getRegistration(),
        UUID.randomUUID(),
        StreamSession.defaultVariant(),
        TranscodeFailure.INVALID_SPECIFICATION);
  }

  private static StreamSessionSubtitles englishText() {
    return StreamSessionSubtitles.of(
        UUID.randomUUID(),
        List.of(
            SubtitleRendition.builder()
                .trackNumber(0)
                .name(new RenditionName("English", Set.of()))
                .languageTag(Optional.empty())
                .build()));
  }
}
