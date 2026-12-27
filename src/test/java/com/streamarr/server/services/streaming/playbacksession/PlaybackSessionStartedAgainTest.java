package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.copyLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecisionBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.ImageSubtitleTrack;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.exceptions.StreamSessionStartsLaterException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeStreamingService;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.events.watchprogress.StreamSessionTimelineReportedEvent;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.PlaybackDecision;
import com.streamarr.server.services.streaming.events.FetchedAudioTrackChangedEvent;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Playback session started again by a stream request")
class PlaybackSessionStartedAgainTest {
  private static final Duration RETENTION = Duration.ofHours(24);
  private static final Duration POSITION = Duration.ofSeconds(95);

  private final FakeStreamingService streams = new FakeStreamingService();
  private final MutableClock clock = new MutableClock();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final FakePlaybackAuthorityGate authorityGate = new FakePlaybackAuthorityGate();
  private final PlaybackSessionService service =
      PlaybackSessionService.builder()
          .eventPublisher(events)
          .streamingService(streams)
          .authorityGate(authorityGate)
          .executor(Runnable::run)
          .maximumFormatAttempts(2)
          .clock(clock)
          .build();
  private final PlaybackAuthority authority = defaultPlaybackAuthorityBuilder().build();
  private final AuthenticatedIdentity identity = identityFor(authority);
  private final UUID playbackSessionId = UUID.randomUUID();

  @Test
  @DisplayName(
      "Should play the stream session as the ready format attempt when a stream request starts the"
          + " playback session again")
  void
      shouldPlayTheStreamSessionAsTheReadyFormatAttemptWhenAStreamRequestStartsThePlaybackSessionAgain() {
    var encode = defaultLadderSessionBuilder().authority(authority).build();

    service.startAgain(startAgain(encode));

    var snapshot = snapshot();
    assertThat(streams.getAllSessions()).containsExactly(encode);
    assertThat(snapshot.currentFormatAttempt()).isEqualTo(new PlaybackFormatAttempt.Ready(encode));
    assertThat(snapshot.formatAttemptCount()).isEqualTo(1);
    assertThat(snapshot.requestedChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(snapshot.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(snapshot.offeredChoices()).containsExactly(VideoQuality.ORIGINAL, VideoQuality.AUTO);
    assertThat(snapshot.decisions())
        .singleElement()
        .extracting(PlaybackDecision::streamSessionId)
        .isEqualTo(encode.getStreamSessionId());
  }

  @Test
  @DisplayName(
      "Should publish one change whose listeners read the ready format attempt when a stream"
          + " request starts the playback session again")
  void
      shouldPublishOneChangeShowingTheReadyAttemptWhenAStreamRequestStartsThePlaybackSessionAgain() {
    var playing = copy(defaultProbeBuilder().build());
    var attemptsReadAtTheChange = new ArrayList<Optional<PlaybackFormatAttempt>>();
    events.whilePublishing(event -> {
      if (event instanceof PlaybackSessionChangedEvent(var id, _)) {
        attemptsReadAtTheChange.add(
            service.activity(id).map(PlaybackSessionActivity::currentFormatAttempt));
      }
    });

    service.startAgain(startAgain(playing));

    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class))
        .containsExactly(new PlaybackSessionChangedEvent(playbackSessionId));
    assertThat(attemptsReadAtTheChange)
        .containsExactly(Optional.of(new PlaybackFormatAttempt.Ready(playing)));
  }

  @Test
  @DisplayName(
      "Should show the media file, the owner and the ready format attempt in the activity when a"
          + " stream request starts the playback session again")
  void shouldShowThePlayedMediaFileAndOwnerInTheActivityWhenAStreamRequestStartsItAgain() {
    var playing = copy(defaultProbeBuilder().build());

    service.startAgain(startAgain(playing));

    var activity = service.activity(playbackSessionId).orElseThrow();
    assertThat(activity.mediaFileId()).isEqualTo(playing.getMediaFileId());
    assertThat(activity.authority()).isEqualTo(authority);
    assertThat(activity.currentFormatAttempt()).isEqualTo(new PlaybackFormatAttempt.Ready(playing));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sourcePlayedAsItIs")
  @DisplayName(
      "Should play the original choice when a stream request starts a copy or direct play again")
  void shouldPlayTheOriginalChoiceWhenAStreamRequestStartsACopyOrDirectPlayAgain(
      String delivery, StreamSession.StreamSessionBuilder session) {
    service.startAgain(
        StartPlaybackSessionAgainCommand.builder()
            .playbackSessionId(playbackSessionId)
            .identity(identity)
            .streamSession(session.authority(authority).build())
            .signedChoice(SignedChoice.of(VideoQuality.ORIGINAL))
            .build());

    var snapshot = snapshot();
    assertThat(snapshot.requestedChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(snapshot.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
  }

  static Stream<Arguments> sourcePlayedAsItIs() {
    return Stream.of(
        Arguments.of("copy", defaultSessionBuilder()),
        Arguments.of("direct play", directPlaySessionBuilder()));
  }

  @Test
  @DisplayName(
      "Should start nothing when this process already holds the playback session that a stream"
          + " request starts again")
  void shouldStartNothingWhenThisProcessAlreadyHoldsThePlaybackSession() {
    var first = copy(defaultProbeBuilder().build());
    service.startAgain(startAgain(first));

    service.startAgain(startAgain(copy(defaultProbeBuilder().build())));

    assertThat(streams.getAllSessions()).containsExactly(first);
    assertThat(snapshot().currentFormatAttempt()).isEqualTo(new PlaybackFormatAttempt.Ready(first));
  }

  @Test
  @DisplayName(
      "Should announce nothing for the stream session of a refused restart when this process"
          + " already holds the playback session")
  void shouldAnnounceNothingForTheStreamSessionOfARefusedRestartWhenItHoldsThePlaybackSession() {
    service.startAgain(startAgain(copy(defaultProbeBuilder().build())));
    var refused = copy(defaultProbeBuilder().build());
    service.startAgain(startAgain(refused));
    events.clear();

    service.onStreamSessionTimelineReported(
        new StreamSessionTimelineReportedEvent(refused.getRegistration()));

    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should answer the closed playback session when the client reports a format failure of a"
          + " playback session started again")
  void shouldAnswerTheClosedPlaybackSessionWhenTheClientReportsAFormatFailure() {
    var playing = copy(defaultProbeBuilder().build());
    service.startAgain(startAgain(playing));

    var answer =
        service.reportFormatFailure(
            ReportPlaybackFormatFailureCommand.builder()
                .playbackSessionId(playbackSessionId)
                .streamSessionId(playing.getStreamSessionId())
                .identity(identity)
                .reason(PlaybackFormatFailure.UNSUPPORTED_FORMAT)
                .build());

    assertThat(answer).isEmpty();
    assertThatThePlaybackSessionStillPlays(playing);
  }

  @Test
  @DisplayName(
      "Should answer the closed playback session when a subtitle switch would start a stream"
          + " session")
  void shouldAnswerTheClosedPlaybackSessionWhenASubtitleSwitchWouldStartAStreamSession() {
    var playing = copy(defaultProbeBuilder().build());
    service.startAgain(startAgain(playing));

    var answer = service.switchSubtitleTrack(subtitleSwitch(playing, OptionalInt.of(0)));

    assertThat(answer)
        .isEqualTo(Outcome.rejected(new SubtitleTrackSwitchRejection.PlaybackSessionClosed()));
    assertThatThePlaybackSessionStillPlays(playing);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("audioSwitchesThatStartAStreamSession")
  @DisplayName(
      "Should answer the closed playback session when an audio switch would start a stream session")
  void shouldAnswerTheClosedPlaybackSessionWhenAnAudioSwitchWouldStartAStreamSession(
      String playingSession, StreamSession.StreamSessionBuilder session) {
    var playing = session.authority(authority).mediaProbe(probeWithTwoAudioTracks()).build();
    service.startAgain(startAgain(playing));

    var answer = service.switchAudioTrack(audioSwitch(playing).audioTrackPosition(1).build());

    assertThat(answer)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.PlaybackSessionClosed()));
    assertThatThePlaybackSessionStillPlays(playing);
  }

  static Stream<Arguments> audioSwitchesThatStartAStreamSession() {
    return Stream.of(
        Arguments.of(
            "direct play of the first audio track",
            directPlaySessionBuilder().directPlayAudioTrackPosition(OptionalInt.of(0))),
        Arguments.of("HLS without the track as a rendition", hlsWithoutTheSecondAudioTrack()));
  }

  @Test
  @DisplayName(
      "Should answer the closed playback session when an audio switch names a track that ended at"
          + " the viewer's position")
  void shouldAnswerTheClosedPlaybackSessionWhenAnAudioSwitchNamesATrackThatEnded() {
    var playing =
        hlsWithoutTheSecondAudioTrack()
            .authority(authority)
            .mediaProbe(probeWithTwoAudioTracks())
            .build();
    service.startAgain(startAgain(playing));
    var endOfTheTrack = playing.getMediaProbe().duration();

    var answer =
        service.switchAudioTrack(
            audioSwitch(playing).audioTrackPosition(1).position(endOfTheTrack).build());

    assertThat(answer)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.PlaybackSessionClosed()));
    assertThatThePlaybackSessionStillPlays(playing);
  }

  @Test
  @DisplayName(
      "Should switch the audio rendition without a stream session when the source of a playback"
          + " session started again holds no image subtitle track")
  void shouldSwitchTheAudioRenditionWhenTheSourceHoldsNoImageSubtitleTrack() {
    var playing = renditionsOf(probeWithTwoAudioTracks());
    service.startAgain(startAgain(playing));

    var answer =
        service.switchAudioTrack(audioSwitch(playing).audioRenditionName("French").build());

    assertThat(answer).isInstanceOf(Outcome.Accepted.class);
    assertThat(snapshot().chosenAudioTrackPosition()).hasValue(1);
    assertThat(streams.getAllSessions()).containsExactly(playing);
  }

  @Test
  @DisplayName(
      "Should answer the closed playback session when an audio rendition switch finds an image"
          + " subtitle track in the source")
  void shouldAnswerTheClosedPlaybackSessionWhenAnAudioSwitchFindsAnImageSubtitleTrack() {
    var playing = renditionsOf(probeWithAForcedFrenchPgsTrack());
    service.startAgain(startAgain(playing));

    var answer =
        service.switchAudioTrack(audioSwitch(playing).audioRenditionName("French").build());

    assertThat(answer)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.PlaybackSessionClosed()));
    assertThat(snapshot().imageSubtitleTracks())
        .singleElement()
        .extracting(ImageSubtitleTrack::position)
        .isEqualTo(0);
    assertThatThePlaybackSessionStillPlays(playing);
  }

  @Test
  @DisplayName(
      "Should answer the closed playback session when a subtitle switch finds an image subtitle"
          + " track in the source")
  void shouldAnswerTheClosedPlaybackSessionWhenASubtitleSwitchFindsAnImageSubtitleTrack() {
    var playing = renditionsOf(probeWithAForcedFrenchPgsTrack());
    service.startAgain(startAgain(playing));

    var answer = service.switchSubtitleTrack(subtitleSwitch(playing, OptionalInt.empty()));

    assertThat(answer)
        .isEqualTo(Outcome.rejected(new SubtitleTrackSwitchRejection.PlaybackSessionClosed()));
    assertThatThePlaybackSessionStillPlays(playing);
  }

  @Test
  @DisplayName(
      "Should leave the stream session playing when a worker failure would start another format"
          + " attempt")
  void shouldLeaveTheStreamSessionPlayingWhenAWorkerFailureWouldStartAnotherFormatAttempt() {
    var playing = copy(defaultProbeBuilder().build());
    service.startAgain(startAgain(playing));
    events.clear();

    service.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(playing.getRegistration(), UUID.randomUUID(), "default"));

    assertThatThePlaybackSessionStillPlays(playing);
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should end playback and hold the playback session until the reaper when a stream session"
          + " started again fails terminally")
  void shouldEndPlaybackAndHoldThePlaybackSessionWhenAStreamSessionStartedAgainFailsTerminally() {
    var playing = copy(defaultProbeBuilder().build());
    service.startAgain(startAgain(playing));

    service.onTerminalTranscodeFailure(
        TerminalTranscodeFailureEvent.builder()
            .registration(playing.getRegistration())
            .jobAttemptId(UUID.randomUUID())
            .variantLabel("default")
            .failure(TranscodeFailure.OUTPUT_MISMATCH)
            .build());

    assertThat(snapshot().currentFormatAttempt())
        .isEqualTo(
            new PlaybackFormatAttempt.Failed(
                playing.getRegistration(), new PlaybackSessionFailure.OutputMismatch()));
    assertThat(streams.getAllSessions()).isEmpty();
    assertThat(service.holds(playbackSessionId)).isTrue();

    clock.advance(RETENTION.plusSeconds(1));
    service.reapExpired(clock.instant(), RETENTION);

    assertThat(service.holds(playbackSessionId)).isFalse();
  }

  // Nothing can replace the stream session without the declaration (ADR 0119), and the lower
  // variant's failure says nothing about the copy.
  @Test
  @DisplayName(
      "Should keep the copy playing when a lower variant of a stream session started again fails"
          + " terminally")
  void shouldKeepTheCopyPlayingWhenALowerVariantOfAStreamSessionStartedAgainFailsTerminally() {
    var playing = copyLadderSessionBuilder().authority(authority).build();
    service.startAgain(startAgain(playing));

    service.onTerminalTranscodeFailure(
        TerminalTranscodeFailureEvent.builder()
            .registration(playing.getRegistration())
            .jobAttemptId(UUID.randomUUID())
            .variantLabel(playing.getVariants().getFirst().label())
            .failure(TranscodeFailure.OUTPUT_MISMATCH)
            .build());

    assertThatThePlaybackSessionStillPlays(playing);
  }

  @Test
  @DisplayName(
      "Should keep playing when a terminal failure of an ended start arrives after the stream"
          + " session started again")
  void shouldKeepPlayingWhenATerminalFailureOfAnEndedStartArrivesAfterItStartedAgain() {
    var ended = copy(defaultProbeBuilder().build());
    service.startAgain(startAgain(ended));
    service.close(new PlaybackSessionRequest(playbackSessionId, identity));
    var playing = nextStartOf(ended);
    service.startAgain(startAgain(playing));

    service.onTerminalTranscodeFailure(
        TerminalTranscodeFailureEvent.builder()
            .registration(ended.getRegistration())
            .jobAttemptId(UUID.randomUUID())
            .variantLabel("default")
            .failure(TranscodeFailure.OUTPUT_MISMATCH)
            .build());

    assertThat(snapshot().currentFormatAttempt())
        .isEqualTo(new PlaybackFormatAttempt.Ready(playing));
    assertThat(streams.getAllSessions()).containsExactly(playing);
  }

  @Test
  @DisplayName(
      "Should count no access for the restart when the stream session starts again while the server"
          + " handles a failure of the ended start")
  void shouldCountNoAccessForTheRestartWhenItStartsAgainWhileAnEarlierFailureIsHandled() {
    var ended = copy(defaultProbeBuilder().build());
    service.startAgain(startAgain(ended));
    var playing = nextStartOf(ended);
    var lastAccess = clock.instant();
    playing.setLastAccessedAt(lastAccess);
    authorityGate.afterNextAnswer(() -> {
      service.close(new PlaybackSessionRequest(playbackSessionId, identity));
      service.startAgain(startAgain(playing));
    });

    service.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(ended.getRegistration(), UUID.randomUUID(), "default"));

    assertThat(snapshot().currentFormatAttempt())
        .isEqualTo(new PlaybackFormatAttempt.Ready(playing));
    assertThat(playing.getLastAccessedAt()).isEqualTo(lastAccess);
  }

  @Test
  @DisplayName(
      "Should keep the shown audio track when the ended start reports a fetched audio track after"
          + " the stream session started again")
  void shouldKeepTheShownAudioTrackWhenTheEndedStartReportsAFetchedTrackAfterItStartedAgain() {
    var ended = renditionsOf(probeWithAFrenchTrackOfAnotherFormat());
    service.startAgain(startAgain(ended));
    service.close(new PlaybackSessionRequest(playbackSessionId, identity));
    var playing = nextStartOf(ended);
    service.startAgain(startAgain(playing));
    var shown = snapshot().decisions();
    events.clear();

    service.onFetchedAudioTrackChanged(
        new FetchedAudioTrackChangedEvent(ended.getRegistration(), 2));

    assertThat(snapshot().decisions()).isEqualTo(shown);
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should end the playback session and its stream session when the client closes a playback"
          + " session started again")
  void shouldEndThePlaybackSessionAndItsStreamSessionWhenTheClientClosesIt() {
    var playing = copy(defaultProbeBuilder().build());
    service.startAgain(startAgain(playing));

    service.close(new PlaybackSessionRequest(playbackSessionId, identity));

    assertThat(service.holds(playbackSessionId)).isFalse();
    assertThat(streams.getEndedIds()).containsExactly(playing.getStreamSessionId());
  }

  @Test
  @DisplayName("Should forget the playback session when its stream session fails to start again")
  void shouldForgetThePlaybackSessionWhenItsStreamSessionFailsToStartAgain() {
    var command = startAgain(copy(defaultProbeBuilder().build()));
    var failure = new IllegalStateException("The worker refused the session");
    streams.failStartAgain(failure);

    assertThatThrownBy(() -> service.startAgain(command)).isSameAs(failure);

    assertThat(service.holds(playbackSessionId)).isFalse();
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should forget the playback session quietly and keep the earlier stream session when this"
          + " process still holds its stream session ID")
  void shouldForgetThePlaybackSessionQuietlyWhenThisProcessStillHoldsItsStreamSessionId() {
    var earlier = copy(defaultProbeBuilder().build());
    streams.addSession(earlier);
    var replayed =
        defaultSessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(earlier.getStreamSessionId()))
            .build();

    service.startAgain(startAgain(replayed));

    assertThat(service.holds(playbackSessionId)).isFalse();
    assertThat(streams.getAllSessions()).singleElement().isSameAs(earlier);
    assertThat(streams.getEndedIds()).isEmpty();
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should show no activity while the start is refused, and publish no change after it, when"
          + " this process still holds its stream session ID")
  void shouldShowNoActivityWhileTheStartIsRefusedWhenThisProcessStillHoldsItsStreamSessionId() {
    var earlier = copy(defaultProbeBuilder().build());
    streams.addSession(earlier);
    var replayed =
        defaultSessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(earlier.getStreamSessionId()))
            .build();
    var reads = new ArrayList<Optional<PlaybackSessionActivity>>();
    var ownsOpenSession = new ArrayList<Boolean>();
    streams.whileStartingAgain(() -> {
      reads.add(service.activity(playbackSessionId));
      reads.add(service.activity().stream().findFirst());
      ownsOpenSession.add(
          service.ownsOpenSession(new PlaybackSessionRequest(playbackSessionId, identity)));
    });

    service.startAgain(startAgain(replayed));

    assertThat(reads).containsExactly(Optional.empty(), Optional.empty());
    assertThat(ownsOpenSession).containsExactly(true);
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should leave no stream session when the client stops the playback session before its stream"
          + " session registers again")
  void
      shouldLeaveNoStreamSessionWhenTheClientStopsThePlaybackSessionBeforeItsStreamSessionRegistersAgain() {
    var playing = copy(defaultProbeBuilder().build());
    streams.whileStartingAgain(
        () -> service.close(new PlaybackSessionRequest(playbackSessionId, identity)));

    service.startAgain(startAgain(playing));

    assertThat(service.holds(playbackSessionId)).isFalse();
    assertThat(streams.getAllSessions()).isEmpty();
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class))
        .containsExactly(new PlaybackSessionChangedEvent(playbackSessionId));
  }

  @Test
  @DisplayName(
      "Should start the stream session later and leave nothing behind when the server shuts down"
          + " before it registers again")
  void shouldStartItLaterAndLeaveNothingBehindWhenTheServerShutsDownBeforeItRegistersAgain() {
    var refused = copy(defaultProbeBuilder().build());
    var command = startAgain(refused);
    streams.whileStartingAgain(service::closeAll);

    assertThatThrownBy(() -> service.startAgain(command))
        .isInstanceOf(StreamSessionStartsLaterException.class);

    service.onStreamSessionTimelineReported(
        new StreamSessionTimelineReportedEvent(refused.getRegistration()));
    assertThat(service.holds(playbackSessionId)).isFalse();
    assertThat(streams.getAllSessions()).isEmpty();
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class))
        .containsExactly(new PlaybackSessionChangedEvent(playbackSessionId));
  }

  @Test
  @DisplayName(
      "Should start the stream session later and name the failure when its start fails during a"
          + " shutdown")
  void shouldStartTheStreamSessionLaterAndNameTheFailureWhenItsStartFailsDuringAShutdown() {
    var command = startAgain(copy(defaultProbeBuilder().build()));
    var failure = new IllegalStateException("The segment folder is gone");
    streams.whileStartingAgain(() -> {
      service.closeAll();
      throw failure;
    });

    assertThatThrownBy(() -> service.startAgain(command))
        .isInstanceOf(StreamSessionStartsLaterException.class)
        .hasCause(failure);
  }

  @Test
  @DisplayName("Should start the stream session later when the playback session service has closed")
  void shouldStartTheStreamSessionLaterWhenThePlaybackSessionServiceHasClosed() {
    var command = startAgain(copy(defaultProbeBuilder().build()));
    service.closeAll();

    assertThatThrownBy(() -> service.startAgain(command))
        .isInstanceOf(StreamSessionStartsLaterException.class);

    assertThat(service.holds(playbackSessionId)).isFalse();
    assertThat(streams.getAllSessions()).isEmpty();
  }

  private void assertThatThePlaybackSessionStillPlays(StreamSession playing) {
    assertThat(service.holds(playbackSessionId)).isTrue();
    assertThat(snapshot().currentFormatAttempt())
        .isEqualTo(new PlaybackFormatAttempt.Ready(playing));
    assertThat(streams.getAllSessions()).containsExactly(playing);
    assertThat(streams.getEndedIds()).isEmpty();
  }

  private PlaybackSessionSnapshot snapshot() {
    return service.access(new PlaybackSessionRequest(playbackSessionId, identity)).orElseThrow();
  }

  private StartPlaybackSessionAgainCommand startAgain(StreamSession session) {
    return StartPlaybackSessionAgainCommand.builder()
        .playbackSessionId(playbackSessionId)
        .identity(identity)
        .streamSession(session)
        .build();
  }

  private StreamSession copy(MediaProbe probe) {
    return defaultSessionBuilder().authority(authority).mediaProbe(probe).build();
  }

  private StreamSession nextStartOf(StreamSession ended) {
    return defaultSessionBuilder()
        .registration(StreamSessionRegistration.forStartOf(ended.getStreamSessionId()))
        .authority(authority)
        .mediaProbe(ended.getMediaProbe())
        .transcodeDecision(ended.getTranscodeDecision())
        .build();
  }

  // Each track is copied as a rendition, so the player switches between them itself.
  private StreamSession renditionsOf(MediaProbe probe) {
    var copied = remuxDecisionBuilder().build().audioDecision();
    var renditions =
        SessionAudioDelivery.Renditions.builder()
            .defaultTrackStreamIndex(1)
            .renditions(
                IntStream.of(1, 2).mapToObj(index -> new AudioRendition(index, copied)).toList())
            .replacementAudioTrackStreamIndexes(List.of())
            .build();
    return defaultSessionBuilder()
        .authority(authority)
        .mediaProbe(probe)
        .transcodeDecision(remuxDecisionBuilder().audioDelivery(renditions).build())
        .build();
  }

  private static StreamSession.StreamSessionBuilder hlsWithoutTheSecondAudioTrack() {
    return defaultSessionBuilder()
        .transcodeDecision(
            remuxDecisionBuilder().audioDelivery(aReplacementAudioTrackBeside(1, 2)).build());
  }

  // The default track is copied in a rendition, and the other track plays only as the default
  // track of a stream session that replaces this one (ADR 0043).
  private static SessionAudioDelivery aReplacementAudioTrackBeside(
      int defaultStreamIndex, int replacementStreamIndex) {
    return SessionAudioDelivery.Renditions.builder()
        .defaultTrackStreamIndex(defaultStreamIndex)
        .renditions(
            List.of(
                new AudioRendition(
                    defaultStreamIndex, remuxDecisionBuilder().build().audioDecision())))
        .replacementAudioTrackStreamIndexes(List.of(replacementStreamIndex))
        .build();
  }

  private SwitchPlaybackAudioTrackCommand.SwitchPlaybackAudioTrackCommandBuilder audioSwitch(
      StreamSession playing) {
    return SwitchPlaybackAudioTrackCommand.builder()
        .playbackSessionId(playbackSessionId)
        .streamSessionId(playing.getStreamSessionId())
        .identity(identity)
        .position(POSITION);
  }

  private SwitchPlaybackSubtitleTrackCommand subtitleSwitch(
      StreamSession playing, OptionalInt subtitleTrackPosition) {
    return SwitchPlaybackSubtitleTrackCommand.builder()
        .playbackSessionId(playbackSessionId)
        .streamSessionId(playing.getStreamSessionId())
        .identity(identity)
        .subtitleTrackPosition(subtitleTrackPosition)
        .position(POSITION)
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

  // The playback details show the format of the fetched track.
  private static MediaProbe probeWithAFrenchTrackOfAnotherFormat() {
    return defaultProbeBuilder()
        .streams(
            List.of(
                audioStreamBuilder("aac").index(1).language(Optional.of("eng")).build(),
                audioStreamBuilder("ac3").index(2).language(Optional.of("fra")).build()))
        .build();
  }

  private static MediaProbe probeWithAForcedFrenchPgsTrack() {
    var forcedFrenchPgs =
        StreamInfo.builder()
            .index(3)
            .codecType("subtitle")
            .codec(Optional.of("hdmv_pgs_subtitle"))
            .language(Optional.of("fra"))
            .forcedDisposition(true)
            .build();
    return probeWithTwoAudioTracks().toBuilder()
        .streams(
            Stream.concat(probeWithTwoAudioTracks().streams().stream(), Stream.of(forcedFrenchPgs))
                .toList())
        .build();
  }
}
