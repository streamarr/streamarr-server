package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.services.streaming.PlaybackDecision;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Reportable Playback Tests")
class ReportablePlaybackTest {

  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final FakePlaybackAuthorityGate authorityGate = new FakePlaybackAuthorityGate();
  private final ArrayDeque<Runnable> pendingWork = new ArrayDeque<>();
  private final MutableClock clock = new MutableClock();
  private final PlaybackSessionService service =
      playbackServiceBuilder(streams)
          .authorityGate(authorityGate)
          .executor(pendingWork::add)
          .clock(clock)
          .build();
  private final StartPlaybackSessionCommand start =
      startPlaybackBuilder()
          .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
          .build();

  @Test
  @DisplayName("Should hold what the server decided when the viewer's playback session plays")
  void shouldHoldWhatTheServerDecidedWhenTheViewersPlaybackSessionPlays() {
    var playing = acceptedPlayback(service.start(start));

    var reportable = service.reportable(playbackRequest(playing, start), currentStreamOf(playing));

    assertThat(reportable)
        .contains(
            ReportablePlayback.builder()
                .mediaFileId(start.mediaFileId())
                .decided(
                    Optional.of(
                        DecidedPlayback.builder()
                            .requestedChoice(VideoQuality.ORIGINAL)
                            .playbackChoice(VideoQuality.ORIGINAL)
                            .formatChange(playing.formatChange())
                            .decisions(playing.decisions())
                            .build()))
                .capabilityDeclaration(Optional.of(start.capabilityDeclaration()))
                .build());
    assertThat(playing.decisions()).isNotEmpty();
  }

  @Test
  @DisplayName(
      "Should keep what each format attempt played when an encode replaces a copy that failed")
  void shouldKeepWhatEachFormatAttemptPlayedWhenAnEncodeReplacesACopyThatFailed() {
    var copy = acceptedPlayback(service.start(start));
    var request = playbackRequest(copy, start);
    failTheFormatOf(copy);
    var whileTheEncodeStarts = decided(request, copy);
    pendingWork.poll().run();
    var encode = service.access(request).orElseThrow();

    var ofTheCopy = decided(request, copy);
    var ofTheEncode = decided(request, encode);

    assertThat(whileTheEncodeStarts.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(whileTheEncodeStarts.decisions()).hasSize(1);
    assertThat(ofTheCopy.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(ofTheCopy.formatChange()).isEmpty();
    assertThat(ofTheEncode.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(ofTheEncode.formatChange()).contains(PlaybackFormatChange.COPY_FAILED);
    assertThat(ofTheCopy.decisions())
        .isEqualTo(ofTheEncode.decisions())
        .extracting(PlaybackDecision::formatAttempt)
        .containsExactly(1, 2);
  }

  @Test
  @DisplayName("Should hold what played last when every format attempt failed")
  void shouldHoldWhatPlayedLastWhenEveryFormatAttemptFailed() {
    var copy = acceptedPlayback(service.start(start));
    var request = playbackRequest(copy, start);
    failTheFormatOf(copy);
    pendingWork.poll().run();
    var encode = service.access(request).orElseThrow();
    failTheFormatOf(encode);
    var failed = service.access(request).orElseThrow();

    var reportable = service.reportable(request, currentStreamOf(encode));

    assertThat(failed.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Failed.class);
    assertThat(reportable)
        .flatMap(ReportablePlayback::decided)
        .map(DecidedPlayback::playbackChoice)
        .contains(VideoQuality.AUTO);
  }

  @Test
  @DisplayName("Should hold no declaration when a stream request started the session again")
  void shouldHoldNoDeclarationWhenAStreamRequestStartedTheSessionAgain() {
    var authority = defaultPlaybackAuthorityBuilder().build();
    var playing = defaultSessionBuilder().authority(authority).build();
    var playbackSessionId = UUID.randomUUID();
    service.startAgain(
        StartPlaybackSessionAgainCommand.builder()
            .playbackSessionId(playbackSessionId)
            .identity(identityFor(authority))
            .streamSession(playing)
            .build());

    var reportable =
        service
            .reportable(
                PlaybackSessionRequest.builder()
                    .playbackSessionId(playbackSessionId)
                    .identity(identityFor(authority))
                    .build(),
                playing.getStreamSessionId())
            .orElseThrow();

    assertThat(reportable.capabilityDeclaration()).isEmpty();
    assertThat(reportable.mediaFileId()).isEqualTo(playing.getMediaFileId());
    var decided = reportable.decided().orElseThrow();
    assertThat(decided.requestedChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(decided.decisions())
        .extracting(PlaybackDecision::streamSessionId)
        .containsExactly(playing.getStreamSessionId());
  }

  @Test
  @DisplayName("Should hold no decision when no format attempt started the stream session")
  void shouldHoldNoDecisionWhenNoFormatAttemptStartedTheStreamSession() {
    var playing = acceptedPlayback(service.start(start));
    var request = playbackRequest(playing, start);
    failTheFormatOf(playing);
    var pending = currentStreamOf(service.access(request).orElseThrow());

    assertThat(service.reportable(request, UUID.randomUUID()).orElseThrow().decided()).isEmpty();
    assertThat(service.reportable(request, pending).orElseThrow().decided()).isEmpty();
  }

  @Test
  @DisplayName("Should read as missing when another viewer asks or the session closed")
  void shouldReadAsMissingWhenAnotherViewerAsksOrTheSessionClosed() {
    var playing = acceptedPlayback(service.start(start));
    var request = playbackRequest(playing, start);
    var otherViewer =
        PlaybackSessionRequest.builder()
            .playbackSessionId(playing.playbackSessionId())
            .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
            .build();

    assertThat(service.reportable(otherViewer, currentStreamOf(playing))).isEmpty();

    service.close(request);

    assertThat(service.reportable(request, currentStreamOf(playing))).isEmpty();
  }

  @Test
  @DisplayName("Should refuse when the viewer may not play any more")
  void shouldRefuseWhenTheViewerMayNotPlayAnyMore() {
    var playing = acceptedPlayback(service.start(start));
    var request = playbackRequest(playing, start);
    var streamSessionId = currentStreamOf(playing);
    authorityGate.deny();

    assertThatThrownBy(() -> service.reportable(request, streamSessionId))
        .isInstanceOf(AuthenticationRequiredException.class);
  }

  @Test
  @DisplayName("Should keep the playback session open when the viewer shares a report")
  void shouldKeepThePlaybackSessionOpenWhenTheViewerSharesAReport() {
    var playing = acceptedPlayback(service.start(start));
    var request = playbackRequest(playing, start);
    failTheFormatOf(playing);
    clock.advance(Duration.ofMinutes(50));
    service.reportable(request, currentStreamOf(playing));
    clock.advance(Duration.ofMinutes(50));

    service.reapExpired(clock.instant(), Duration.ofHours(1));

    assertThat(service.holds(playing.playbackSessionId())).isTrue();
  }

  private void failTheFormatOf(PlaybackSessionSnapshot playing) {
    service.reportFormatFailure(
        ReportPlaybackFormatFailureCommand.builder()
            .playbackSessionId(playing.playbackSessionId())
            .streamSessionId(currentStreamOf(playing))
            .identity(start.identity())
            .reason(PlaybackFormatFailure.UNSUPPORTED_FORMAT)
            .build());
  }

  private DecidedPlayback decided(PlaybackSessionRequest request, PlaybackSessionSnapshot playing) {
    return service
        .reportable(request, currentStreamOf(playing))
        .flatMap(ReportablePlayback::decided)
        .orElseThrow();
  }

  private static UUID currentStreamOf(PlaybackSessionSnapshot playing) {
    return playing.currentFormatAttempt().streamSessionId();
  }
}
