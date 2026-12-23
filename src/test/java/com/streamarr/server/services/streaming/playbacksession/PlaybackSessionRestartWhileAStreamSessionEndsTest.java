package com.streamarr.server.services.streaming.playbacksession;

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
    streams.shapeSessions(session ->
        session
            .mediaProbe(probeWithTwoAudioTracks())
            .transcodeDecision(
                remuxDecisionBuilder().audioDelivery(theSecondTrackAsAReplacement()).build()));
    var service = playbackServiceBuilder(streams).build();
    var replaced = startedOn(service);
    var restarted = nextStartOf(replaced);
    streams.beforeNextDestroy(() -> stopAndPlayAgain(service, restarted));

    service.switchAudioTrack(
        SwitchPlaybackAudioTrackCommand.builder()
            .playbackSessionId(start.playbackSessionId())
            .streamSessionId(replaced.getSessionId())
            .identity(start.identity())
            .audioTrackPosition(1)
            .position(Duration.ofSeconds(30))
            .build());

    assertThatOnlyTheRestartPlays(service, restarted);
  }

  private StreamSession startedOn(PlaybackSessionService service) {
    service.start(start);
    return playing(service);
  }

  private StreamSession nextStartOf(StreamSession ended) {
    return defaultSessionBuilder()
        .registration(StreamSessionRegistration.forStartOf(ended.getSessionId()))
        .playbackSessionId(start.playbackSessionId())
        .mediaFileId(start.mediaFileId())
        .authority(start.identity().playbackAuthority())
        .build();
  }

  private void stopAndPlayAgain(PlaybackSessionService service, StreamSession restarted) {
    service.close(request());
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
        .streamSessionId(failed.getSessionId())
        .identity(start.identity())
        .reason(PlaybackFormatFailure.DECODE_ERROR)
        .build();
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
