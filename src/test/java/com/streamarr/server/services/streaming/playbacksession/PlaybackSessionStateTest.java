package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.StreamSessionFixture.copySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fixtures.PlaybackSessionFixture;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.playbacksession.PlannedStreamSession.BudgetUse;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionEvent.NotStarted;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionEvent.StreamSessionNotStarted;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionEvent.StreamSessionStarted;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionEvent.TrackSwitchRequested;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionEvent.WorkerReportedFailure;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionState.PlaybackSessionStateBuilder;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionState.Status;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Playback Session State Tests")
class PlaybackSessionStateTest {
  private static final PlayingChoice AUTO = PlayingChoice.requested(VideoQuality.AUTO);
  private static final AuthenticatedIdentity VIEWER =
      identityFor(defaultPlaybackAuthorityBuilder().build());
  private static final StreamSessionRegistration PLAYING =
      StreamSessionRegistration.forNewStreamSession();
  private static final StreamSessionRegistration NEXT =
      StreamSessionRegistration.forNewStreamSession();
  private static final StreamSessionRegistration LATER =
      StreamSessionRegistration.forNewStreamSession();
  private static final CreateStreamSessionRejection NO_CAPACITY =
      new CreateStreamSessionRejection.TranscodeCapacityUnavailable();
  // What readers get for the format attempt that plays.
  private static final PlaybackFormatAttempt SHOWN =
      new PlaybackFormatAttempt.Ready(
          copySessionBuilder(defaultProbeBuilder().build()).registration(PLAYING).build());
  private static final ShortCopy EVERY_SOURCE_STREAM_ENDED =
      new ShortCopy(4, Duration.ofSeconds(24), true);
  private static final Duration VIEWER_POSITION = Duration.ofSeconds(95);
  private static final StreamSessionSubtitles ENGLISH_SUBTITLES =
      StreamSessionSubtitles.of(
          UUID.randomUUID(),
          List.of(
              SubtitleRendition.builder()
                  .trackNumber(0)
                  .name(new RenditionName("English", Set.of()))
                  .languageTag(Optional.empty())
                  .build()));

  @ParameterizedTest(name = "{0}")
  @MethodSource("statesThatNoPlaybackSessionReaches")
  @DisplayName("Should refuse the state when no playback session can reach it")
  void shouldRefuseTheStateWhenNoPlaybackSessionCanReachIt(PlaybackSessionStateBuilder state) {
    assertThatIllegalArgumentException().isThrownBy(state::build);
  }

  static Stream<Named<PlaybackSessionStateBuilder>> statesThatNoPlaybackSessionReaches() {
    return Stream.of(
        Named.of(
            "a started one waits for a stream request",
            playing().toBuilder().status(Status.WAITS_FOR_ITS_STREAM_SESSION)),
        Named.of(
            "one started again plans a stream session",
            startedAgain().toBuilder().current(pendingOn(PLAYING))),
        Named.of(
            "a close leaves the current stream session running",
            playing().toBuilder().streamSessions(Set.of(NEXT))),
        Named.of(
            "the stream session that plays is retired",
            playing().toBuilder().retired(Map.of(PLAYING, aRetiredCopy()))),
        Named.of(
            "a switch starts beside a stream session that does not play",
            playing().toBuilder().trackSwitches(aSwitchBeside(NEXT))),
        Named.of(
            "a switch starts beside a pending format attempt",
            playing().toBuilder()
                .current(pendingOn(PLAYING))
                .trackSwitches(aSwitchBeside(PLAYING))));
  }

  @Test
  @DisplayName("Should retire the stream session that played when another format attempt follows")
  void shouldRetireTheStreamSessionThatPlayedWhenAnotherFormatAttemptFollows() {
    var next = playing().after(aFailedCopyOn(PLAYING, NEXT)).state();

    assertThat(next.current()).isInstanceOf(CurrentFormatAttempt.Pending.class);
    assertThat(next.current().registration()).isEqualTo(NEXT);
    assertThat(next.retired()).isEqualTo(Map.of(PLAYING, aRetiredCopy()));
    assertThat(next.followed()).containsExactly(NEXT);
    assertThat(next.followedForAFailure()).containsExactly(PLAYING);
    assertThat(next.streamSessions()).containsExactlyInAnyOrder(PLAYING, NEXT);
  }

  @Test
  @DisplayName("Should retire no stream session when the one that played ended normally")
  void shouldRetireNoStreamSessionWhenTheOneThatPlayedEndedNormally() {
    var ended =
        switching()
            .after(
                new PlaybackSessionEvent.StreamSessionsFound(
                    Optional.of(EVERY_SOURCE_STREAM_ENDED), false))
            .state();

    var next = ended.after(startOf(aCopyWithEnglishSubtitles(NEXT))).state();

    assertThat(next.current().registration()).isEqualTo(NEXT);
    assertThat(next.retired()).isEmpty();
  }

  @Test
  @DisplayName("Should retire no stream session when the replaced format attempt never started")
  void shouldRetireNoStreamSessionWhenTheReplacedFormatAttemptNeverStarted() {
    var next = starting().after(aFailedCopyOn(PLAYING, NEXT)).state();

    assertThat(next.retired()).isEmpty();
    assertThat(next.followed()).containsExactly(NEXT);
  }

  @Test
  @DisplayName("Should count as an access when the stream session of a track switch starts")
  void shouldCountAsAnAccessWhenTheStreamSessionOfATrackSwitchStarts() {
    var completed = switching().after(startOf(aCopyWithEnglishSubtitles(NEXT)));

    assertThat(completed.state().current().registration()).isEqualTo(NEXT);
    assertThat(completed.countsAsAccess()).isTrue();
  }

  @Test
  @DisplayName("Should count as an access when a switch names a replaced stream session")
  void shouldCountAsAnAccessWhenASwitchNamesAReplacedStreamSession() {
    var playing = playing();
    var request = aSwitchDuring(LATER);

    var refused = playing.after(request);

    assertThat(refused.state().failureOf(request.request().id()))
        .contains(new TrackSwitchError.StreamSessionReplaced(playing.snapshot(SHOWN)));
    assertThat(refused.countsAsAccess()).isTrue();
  }

  @Test
  @DisplayName("Should count no access when the streaming service refuses a format attempt")
  void shouldCountNoAccessWhenTheStreamingServiceRefusesAFormatAttempt() {
    var ended = starting().after(aRefusalOf(PLAYING, NEXT));

    assertThat(ended.state().current()).isInstanceOf(CurrentFormatAttempt.Failed.class);
    assertThat(ended.countsAsAccess()).isFalse();
  }

  @Test
  @DisplayName("Should follow both stream sessions when a switch starts beside the playing one")
  void shouldFollowBothStreamSessionsWhenASwitchStartsBesideThePlayingOne() {
    assertThat(switching().followed()).containsExactlyInAnyOrder(PLAYING, NEXT);
  }

  @Test
  @DisplayName("Should follow only the late failures when playback failed")
  void shouldFollowOnlyTheLateFailuresWhenPlaybackFailed() {
    var failure =
        new StreamSessionFailure.TranscodeFailedTerminally(
            PLAYING, new PlaybackSessionFailure.InvalidSpecification());

    var failed = playing().after(aReportOf(failure, aCopy(PLAYING), NEXT)).state();

    assertThat(failed.current()).isInstanceOf(CurrentFormatAttempt.Failed.class);
    assertThat(failed.followed()).isEmpty();
    assertThat(failed.followedForAFailure()).containsExactly(PLAYING);
  }

  @Test
  @DisplayName("Should follow no stream session when the playback session closed")
  void shouldFollowNoStreamSessionWhenThePlaybackSessionClosed() {
    var recovering = playing().after(aFailedCopyOn(PLAYING, NEXT)).state();

    var closed = recovering.after(new PlaybackSessionEvent.Closed()).state();

    assertThat(closed.followed()).isEmpty();
    assertThat(closed.followedForAFailure()).isEmpty();
    assertThat(closed.streamSessions()).containsExactlyInAnyOrder(PLAYING, NEXT);
  }

  // Every call into the playback session brings these findings.
  @Test
  @DisplayName("Should stay the same state when its stream sessions found nothing new")
  void shouldStayTheSameStateWhenItsStreamSessionsFoundNothingNew() {
    var findings =
        new PlaybackSessionEvent.StreamSessionsFound(Optional.of(EVERY_SOURCE_STREAM_ENDED), true);
    var knowing = playing().after(findings).state();

    assertThat(knowing.after(findings).state()).isSameAs(knowing);
  }

  @Test
  @DisplayName("Should change nothing when it starts again while it already shows its activity")
  void shouldChangeNothingWhenItStartsAgainWhileItAlreadyShowsItsActivity() {
    var showing = startedAgain().after(new PlaybackSessionEvent.StartedAgain()).state();

    var after = showing.after(new PlaybackSessionEvent.StartedAgain());

    assertThat(after).isEqualTo(Transition.quiet(showing));
  }

  // The switch's answer then says why its stream session did not start.
  @Test
  @DisplayName(
      "Should give a switch beside what plays its command when the playback session closed")
  void shouldGiveASwitchBesideWhatPlaysItsCommandWhenThePlaybackSessionClosed() {
    var closed = switching().after(new PlaybackSessionEvent.Closed()).state();

    assertThat(closed.commandFor(NEXT))
        .map(CreateStreamSessionCommand::registration)
        .contains(NEXT);
  }

  // The viewer switches to a subtitle track that the copy does not serve.
  private static PlaybackSessionState switching() {
    return playing().after(aSwitchToEnglishSubtitles()).state();
  }

  private static PlaybackSessionState playing() {
    return starting().after(startOf(aCopy(PLAYING))).state();
  }

  private static PlaybackSessionState starting() {
    var command = PlaybackSessionFixture.startPlaybackBuilder().identity(VIEWER).build();
    return PlaybackSessionState.startingBuilder()
        .first(planned(PLAYING))
        .viewerChoices(
            ViewerChoices.startingOn(
                new SubtitleTrackChoice.LanguagePreferences(), Optional.empty()))
        .origin(originBuilder().command(Optional.of(command)).build())
        .recoveryPolicy(new FormatRecoveryPolicy(3))
        .build();
  }

  private static PlaybackSessionState startedAgain() {
    return PlaybackSessionState.startedAgainOn(
        aCopy(PLAYING),
        originBuilder().command(Optional.empty()).build(),
        new FormatRecoveryPolicy(3));
  }

  private static PlaybackSessionOrigin.PlaybackSessionOriginBuilder originBuilder() {
    return PlaybackSessionOrigin.builder()
        .playbackSessionId(UUID.randomUUID())
        .identity(VIEWER)
        .mediaFileId(UUID.randomUUID())
        .requestedChoice(VideoQuality.AUTO)
        .firstStreamSession(PLAYING);
  }

  private static StreamSessionStarted startOf(StreamSessionFacts streamSession) {
    return new StreamSessionStarted(streamSession, true, LATER);
  }

  private static StreamSessionNotStarted aRefusalOf(
      StreamSessionRegistration registration, StreamSessionRegistration next) {
    return new StreamSessionNotStarted(registration, new NotStarted.Refused(NO_CAPACITY), next);
  }

  private static WorkerReportedFailure aFailedCopyOn(
      StreamSessionRegistration registration, StreamSessionRegistration next) {
    var failure =
        new StreamSessionFailure.CopyFailed(
            registration, new PlaybackSessionFailure.OutputMismatch());
    return aReportOf(failure, aCopy(registration), next);
  }

  private static WorkerReportedFailure aReportOf(
      StreamSessionFailure failure, StreamSessionFacts failed, StreamSessionRegistration next) {
    var reported =
        ReportedStreamSession.builder()
            .streamSession(Optional.of(failed))
            .endedNormally(false)
            .build();
    return new WorkerReportedFailure(failure, reported, next);
  }

  private static TrackSwitchRequested aSwitchToEnglishSubtitles() {
    return aSwitchDuring(PLAYING);
  }

  private static TrackSwitchRequested aSwitchDuring(StreamSessionRegistration named) {
    var request =
        TrackSwitchRequest.Subtitle.builder()
            .id(TrackSwitchId.random())
            .streamSessionId(named.streamSessionId())
            .track(new ChosenTrack.Subtitle(new SubtitleTrackChoice.AtPosition(0), VIEWER_POSITION))
            .next(NEXT)
            .build();
    return new TrackSwitchRequested(request, SHOWN);
  }

  private static CurrentFormatAttempt pendingOn(StreamSessionRegistration registration) {
    return CurrentFormatAttempt.Pending.of(planned(registration), Optional.empty());
  }

  private static StreamSessionFacts aCopy(StreamSessionRegistration registration) {
    return copySessionBuilder(defaultProbeBuilder().build())
        .registration(registration)
        .build()
        .facts();
  }

  private static StreamSessionFacts aCopyWithEnglishSubtitles(
      StreamSessionRegistration registration) {
    return copySessionBuilder(defaultProbeBuilder().build())
        .registration(registration)
        .subtitles(ENGLISH_SUBTITLES)
        .build()
        .facts();
  }

  private static PlannedStreamSession planned(StreamSessionRegistration registration) {
    return PlannedStreamSession.builder()
        .registration(registration)
        .widestVideoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
        .softwareContinuation(Optional.empty())
        .playsWhenCopying(AUTO)
        .playsWhenEncoding(AUTO)
        .budgetUse(BudgetUse.SPENDS_NO_FORMAT_ATTEMPT)
        .build();
  }

  private static RetiredStreamSession aRetiredCopy() {
    return RetiredStreamSession.builder()
        .output(new FailedFormatAttempt.Copy())
        .playing(AUTO)
        .build();
  }

  private static OpenTrackSwitches aSwitchBeside(StreamSessionRegistration replaced) {
    var beside =
        OpenTrackSwitch.StartingBeside.builder()
            .replacedOutput(new FailedFormatAttempt.Copy())
            .heldBackFailure(Optional.empty())
            .streamSessionStatus(OpenTrackSwitch.StreamSessionStatus.STARTING)
            .build();
    var trackSwitch =
        OpenTrackSwitch.builder()
            .id(TrackSwitchId.random())
            .track(new ChosenTrack.Audio(1, VIEWER_POSITION))
            .earlierChoices(
                ViewerChoices.startingOn(
                    new SubtitleTrackChoice.LanguagePreferences(), Optional.empty()))
            .earlierEnds(KnownMediaEnds.none())
            .earlierFormatChange(Optional.empty())
            .replaced(replaced)
            .planned(planned(NEXT))
            .stage(beside)
            .build();
    return OpenTrackSwitches.none().opening(trackSwitch, pendingOn(replaced));
  }
}
