package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.endBySweep;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecisionBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.services.mutation.Outcome;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The viewer stops while a playback session still ends an earlier stream session, and a stream
 * request starts that stream session again before the end is done. The restart keeps its identifier
 * (ADR 0119), so the end must name the start that it is for (ADR 0129).
 */
@Tag("UnitTest")
@DisplayName("Playback Session Restart While A Stream Session Ends Tests")
class PlaybackSessionRestartWhileAStreamSessionEndsTest {

  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final StartPlaybackSessionCommand start = startPlaybackBuilder().build();

  @Test
  @DisplayName(
      "Should keep the restart playing when the format attempt that failed before it ends after it")
  void shouldKeepTheRestartPlayingWhenTheFormatAttemptThatFailedBeforeItEndsAfterIt() {
    var service = playbackServiceBuilder(streams).build();
    var failed = startedOn(service);
    var restarted = nextStartOf(failed);
    streams.beforeNextDestroy(() -> stopAndPlayAgain(service, restarted));

    service.reportFormatFailure(formatFailureOf(failed));

    assertThatOnlyTheRestartPlays(service, restarted);
  }

  @Test
  @DisplayName(
      "Should keep the restart playing when the failed format attempt ends after it because no"
          + " other format attempt can start")
  void shouldKeepTheRestartPlayingWhenTheFailedFormatAttemptEndsBecauseNoOtherCanStart() {
    var service =
        playbackServiceBuilder(streams)
            .executor(_ -> {
              throw new RejectedExecutionException("The server is closing");
            })
            .build();
    var failed = startedOn(service);
    var restarted = nextStartOf(failed);
    streams.beforeNextDestroy(() -> stopAndPlayAgain(service, restarted));

    service.reportFormatFailure(formatFailureOf(failed));

    assertThatOnlyTheRestartPlays(service, restarted);
  }

  @Test
  @DisplayName(
      "Should keep the restart playing when the stream session that a track switch replaced ends"
          + " after it")
  void shouldKeepTheRestartPlayingWhenTheStreamSessionThatATrackSwitchReplacedEndsAfterIt() {
    streams.shapeSessions(PlaybackSessionRestartWhileAStreamSessionEndsTest::withASecondAudioTrack);
    var service = playbackServiceBuilder(streams).build();
    var replaced = startedOn(service);
    var restarted = nextStartOf(replaced);
    streams.beforeNextDestroy(() -> stopAndPlayAgain(service, restarted));

    service.switchAudioTrack(switchToTheSecondTrackOf(replaced));

    assertThatOnlyTheRestartPlays(service, restarted);
  }

  @Test
  @DisplayName(
      "Should cancel the track switch and play the restart when a sweep ends the stream session"
          + " that the switch replaces")
  void shouldCancelTheTrackSwitchAndPlayTheRestartWhenASweepEndsTheStreamSessionItReplaces() {
    streams.shapeSessions(PlaybackSessionRestartWhileAStreamSessionEndsTest::withASecondAudioTrack);
    var service = playbackServiceBuilder(streams).build();
    var replaced = startedOn(service);
    var restarted = nextStartOf(replaced);
    streams.whileNextSessionStarts(() -> {
      streams.beforeNextDestroy(() -> playAgain(service, restarted));
      endBySweep(streams, service, replaced);
    });

    var answer = service.switchAudioTrack(switchToTheSecondTrackOf(replaced));

    assertThat(answer)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.PlaybackSessionClosed()));
    assertThatOnlyTheRestartPlays(service, restarted);
  }

  // A stream session that starts for a switch can go idle before the switch completes.
  @Test
  @DisplayName(
      "Should refuse the track switch and keep the earlier track playing when a sweep ends the"
          + " stream session that the switch starts")
  void shouldRefuseTheTrackSwitchAndKeepTheEarlierTrackWhenASweepEndsTheStreamSessionItStarts() {
    streams.shapeSessions(PlaybackSessionRestartWhileAStreamSessionEndsTest::withASecondAudioTrack);
    var service = playbackServiceBuilder(streams).build();
    var earlier = startedOn(service);
    streams.whileNextSessionStarts(() -> endBySweep(streams, service, theOneBeside(earlier)));

    var answer = service.switchAudioTrack(switchToTheSecondTrackOf(earlier));

    assertThat(answer)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionFailed()));
    assertThat(streams.getAllSessions()).containsExactly(earlier);
    assertThat(playing(service)).isSameAs(earlier);
  }

  @Test
  @DisplayName(
      "Should close the playback session when a sweep ends the stream session that a completed"
          + " track switch started")
  void shouldCloseThePlaybackSessionWhenASweepEndsTheStreamSessionOfACompletedTrackSwitch() {
    streams.shapeSessions(PlaybackSessionRestartWhileAStreamSessionEndsTest::withASecondAudioTrack);
    var service = playbackServiceBuilder(streams).build();
    var earlier = startedOn(service);
    service.switchAudioTrack(switchToTheSecondTrackOf(earlier));

    endBySweep(streams, service, playing(service));

    assertThat(streams.getAllSessions()).isEmpty();
    assertThat(service.holds(start.playbackSessionId())).isFalse();
  }

  private StreamSession theOneBeside(StreamSession earlier) {
    return streams.getAllSessions().stream()
        .filter(session -> session != earlier)
        .findFirst()
        .orElseThrow();
  }

  private StreamSession startedOn(PlaybackSessionService service) {
    service.start(start);
    return playing(service);
  }

  private StreamSession nextStartOf(StreamSession ended) {
    return defaultSessionBuilder()
        .registration(StreamSessionRegistration.forStartOf(ended.getStreamSessionId()))
        .playbackSessionId(start.playbackSessionId())
        .mediaFileId(start.mediaFileId())
        .authority(start.identity().playbackAuthority())
        .build();
  }

  private void stopAndPlayAgain(PlaybackSessionService service, StreamSession restarted) {
    service.close(request());
    playAgain(service, restarted);
  }

  private void playAgain(PlaybackSessionService service, StreamSession restarted) {
    service.startAgain(
        StartPlaybackSessionAgainCommand.builder()
            .playbackSessionId(start.playbackSessionId())
            .identity(start.identity())
            .streamSession(restarted)
            .build());
    assertThat(playing(service)).isSameAs(restarted);
  }

  private void assertThatOnlyTheRestartPlays(
      PlaybackSessionService service, StreamSession restarted) {
    assertThat(streams.getAllSessions()).containsExactly(restarted);
    assertThat(playing(service)).isSameAs(restarted);
  }

  private StreamSession playing(PlaybackSessionService service) {
    var attempt = service.access(request()).orElseThrow().currentFormatAttempt();
    return ((PlaybackFormatAttempt.Ready) attempt).session();
  }

  private PlaybackSessionRequest request() {
    return new PlaybackSessionRequest(start.playbackSessionId(), start.identity());
  }

  private ReportPlaybackFormatFailureCommand formatFailureOf(StreamSession failed) {
    return ReportPlaybackFormatFailureCommand.builder()
        .playbackSessionId(start.playbackSessionId())
        .streamSessionId(failed.getStreamSessionId())
        .identity(start.identity())
        .reason(PlaybackFormatFailure.DECODE_ERROR)
        .build();
  }

  private SwitchPlaybackAudioTrackCommand switchToTheSecondTrackOf(StreamSession played) {
    return SwitchPlaybackAudioTrackCommand.builder()
        .playbackSessionId(start.playbackSessionId())
        .streamSessionId(played.getStreamSessionId())
        .identity(start.identity())
        .audioTrackPosition(1)
        .position(Duration.ofSeconds(30))
        .build();
  }

  private static StreamSession.StreamSessionBuilder withASecondAudioTrack(
      StreamSession.StreamSessionBuilder session) {
    return session
        .mediaProbe(probeWithTwoAudioTracks())
        .transcodeDecision(
            remuxDecisionBuilder().audioDelivery(theSecondTrackAsAReplacement()).build());
  }

  private static MediaProbe probeWithTwoAudioTracks() {
    return defaultProbeBuilder()
        .streams(
            List.of(
                audioStreamBuilder("aac").index(1).language(Optional.of("eng")).build(),
                audioStreamBuilder("aac").index(2).language(Optional.of("fra")).build()))
        .build();
  }

  private static SessionAudioDelivery theSecondTrackAsAReplacement() {
    return SessionAudioDelivery.Renditions.builder()
        .defaultTrackStreamIndex(1)
        .renditions(List.of(new AudioRendition(1, remuxDecisionBuilder().build().audioDecision())))
        .replacementAudioTrackStreamIndexes(List.of(2))
        .build();
  }
}
