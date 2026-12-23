package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.StreamSessionFixture.copySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fixtures.PlaybackSessionFixture;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.playbacksession.PlannedStreamSession.BudgetUse;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionState.PlaybackSessionStateBuilder;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionState.Status;
import java.time.Duration;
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
  private static final ShortCopy EVERY_SOURCE_STREAM_ENDED =
      new ShortCopy(4, Duration.ofSeconds(24), true);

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
    var next = playing().withStreamSession(NEXT).followedBy(pendingOn(NEXT));

    assertThat(next.current()).isEqualTo(pendingOn(NEXT));
    assertThat(next.retired()).isEqualTo(Map.of(PLAYING, aRetiredCopy()));
    assertThat(next.followed()).containsExactly(NEXT);
    assertThat(next.followedForAFailure()).containsExactly(PLAYING);
    assertThat(next.streamSessions()).containsExactlyInAnyOrder(PLAYING, NEXT);
  }

  @Test
  @DisplayName("Should retire no stream session when the one that played ended normally")
  void shouldRetireNoStreamSessionWhenTheOneThatPlayedEndedNormally() {
    var ended = playing().with(readyOn(PLAYING).knowing(Optional.of(EVERY_SOURCE_STREAM_ENDED)));

    var next = ended.withStreamSession(NEXT).followedBy(pendingOn(NEXT));

    assertThat(next.retired()).isEmpty();
  }

  @Test
  @DisplayName("Should follow the late failures of a start when another format attempt replaced it")
  void shouldFollowTheLateFailuresOfAStartWhenAnotherFormatAttemptReplacedIt() {
    var next =
        playing().with(pendingOn(PLAYING)).withStreamSession(NEXT).followedBy(pendingOn(NEXT));

    assertThat(next.followed()).containsExactly(NEXT);
    assertThat(next.followedForAFailure()).containsExactly(PLAYING);
  }

  @Test
  @DisplayName(
      "Should learn nothing when the client reports a replaced start that no worker reported")
  void shouldLearnNothingWhenTheClientReportsAReplacedStartThatNoWorkerReported() {
    var next =
        playing().with(pendingOn(PLAYING)).withStreamSession(NEXT).followedBy(pendingOn(NEXT));
    var report =
        new StreamSessionFailure.ClientReportedFormatError(
            PLAYING, PlaybackFormatFailure.DECODE_ERROR);

    var after = next.recoveringOrHoldingBack(report, Optional.empty(), LATER);

    assertThat(after).isEqualTo(next);
  }

  // The client never played it, so its report says nothing about the format.
  @Test
  @DisplayName(
      "Should learn nothing when the client reports a replaced start whose stream session started")
  void shouldLearnNothingWhenTheClientReportsAReplacedStartWhoseStreamSessionStarted() {
    var replaced =
        playing()
            .with(pendingOn(PLAYING))
            .withStreamSession(NEXT)
            .followedBy(pendingOn(NEXT))
            .afterTheStartOf(aCopy(PLAYING), LATER);
    var report =
        new StreamSessionFailure.ClientReportedFormatError(
            PLAYING, PlaybackFormatFailure.DECODE_ERROR);

    var after = replaced.recoveringOrHoldingBack(report, Optional.empty(), LATER);

    assertThat(after).isEqualTo(replaced);
  }

  // ADR 0106: a switch's stream session that fails before its first media segment changed no
  // format, also when the streaming service refused it.
  @Test
  @DisplayName("Should learn nothing when a worker fails the refused start of a track switch")
  void shouldLearnNothingWhenAWorkerFailsTheRefusedStartOfATrackSwitch() {
    var trackSwitch = switchTo(PLAYING).stage(new OpenTrackSwitch.Starting()).build();
    var starting =
        playing()
            .with(pendingOn(PLAYING))
            .with(OpenTrackSwitches.none().opening(trackSwitch, pendingOn(PLAYING)));
    var refused =
        starting.refusing(
            trackSwitch, new ReplacementFailure.StreamSessionRefused(NO_CAPACITY), NEXT);
    var failure =
        new StreamSessionFailure.TranscodeFailedTerminally(
            PLAYING, new PlaybackSessionFailure.InvalidSpecification());

    var after =
        refused.recoveringOrHoldingBack(
            failure,
            Optional.of(new FailedFormatAttempt.Encode("h264", EncodeFormat.SDR_8_BIT)),
            LATER);

    assertThat(after).isEqualTo(refused);
  }

  @Test
  @DisplayName("Should follow both stream sessions when a switch starts beside the playing one")
  void shouldFollowBothStreamSessionsWhenASwitchStartsBesideThePlayingOne() {
    var switching = playing().withStreamSession(NEXT).with(aSwitchBeside(PLAYING));

    assertThat(switching.followed()).containsExactlyInAnyOrder(PLAYING, NEXT);
  }

  @Test
  @DisplayName("Should follow only the late failures when playback failed")
  void shouldFollowOnlyTheLateFailuresWhenPlaybackFailed() {
    var failed = playing().followedBy(failedOn(PLAYING));

    assertThat(failed.followed()).isEmpty();
    assertThat(failed.followedForAFailure()).containsExactly(PLAYING);
  }

  @Test
  @DisplayName("Should follow no stream session when the playback session closed")
  void shouldFollowNoStreamSessionWhenThePlaybackSessionClosed() {
    var closed =
        playing().withStreamSession(NEXT).followedBy(pendingOn(NEXT)).toBuilder()
            .status(Status.CLOSED)
            .build();

    assertThat(closed.followed()).isEmpty();
    assertThat(closed.followedForAFailure()).isEmpty();
    assertThat(closed.streamSessions()).containsExactlyInAnyOrder(PLAYING, NEXT);
  }

  private static PlaybackSessionState playing() {
    var command = PlaybackSessionFixture.startPlaybackBuilder().identity(VIEWER).build();
    return PlaybackSessionState.startingBuilder()
        .first(planned(PLAYING))
        .viewerChoices(
            ViewerChoices.startingOn(
                new SubtitleTrackChoice.LanguagePreferences(), Optional.empty()))
        .origin(originBuilder().command(Optional.of(command)).build())
        .recoveryPolicy(new FormatRecoveryPolicy(3))
        .build()
        .with(readyOn(PLAYING));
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

  private static CurrentFormatAttempt.Ready readyOn(StreamSessionRegistration registration) {
    return CurrentFormatAttempt.Ready.playing(aCopy(registration), planned(registration));
  }

  private static CurrentFormatAttempt pendingOn(StreamSessionRegistration registration) {
    return CurrentFormatAttempt.Pending.of(planned(registration), Optional.empty());
  }

  private static CurrentFormatAttempt failedOn(StreamSessionRegistration registration) {
    return new CurrentFormatAttempt.Failed(
        registration, new PlaybackSessionFailure.InvalidSpecification(), AUTO);
  }

  private static StreamSessionFacts aCopy(StreamSessionRegistration registration) {
    return copySessionBuilder(defaultProbeBuilder().build())
        .registration(registration)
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
        .output(Optional.of(new FailedFormatAttempt.Copy()))
        .playing(AUTO)
        .formerRole(RetiredStreamSession.FormerRole.PLAYED)
        .build();
  }

  private static OpenTrackSwitches aSwitchBeside(StreamSessionRegistration replaced) {
    var beside =
        OpenTrackSwitch.StartingBeside.builder()
            .replacedOutput(new FailedFormatAttempt.Copy())
            .heldBackFailure(Optional.empty())
            .streamSessionStatus(OpenTrackSwitch.StreamSessionStatus.STARTING)
            .build();
    var trackSwitch = switchTo(NEXT).replaced(replaced).stage(beside).build();
    return OpenTrackSwitches.none().opening(trackSwitch, pendingOn(replaced));
  }

  private static OpenTrackSwitch.OpenTrackSwitchBuilder switchTo(
      StreamSessionRegistration registration) {
    return OpenTrackSwitch.builder()
        .id(TrackSwitchId.random())
        .track(new ChosenTrack.Audio(1, Duration.ofSeconds(95)))
        .earlierChoices(
            ViewerChoices.startingOn(
                new SubtitleTrackChoice.LanguagePreferences(), Optional.empty()))
        .earlierEnds(KnownMediaEnds.none())
        .earlierFormatChange(Optional.empty())
        .replaced(StreamSessionRegistration.forNewStreamSession())
        .planned(planned(registration));
  }
}
