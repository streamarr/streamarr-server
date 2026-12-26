package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.copySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecisionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamSessionFacts;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.fixtures.PlaybackSessionFixture;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.streaming.AudioFormat;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackDecision.TrackDelivery;
import com.streamarr.server.services.streaming.PlaybackDelivery;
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
import java.util.OptionalInt;
import java.util.OptionalLong;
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
  private static final TrackSwitchRequest.StartAnswer MAY_START =
      new TrackSwitchRequest.StartAnswer(Optional.empty());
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
  private static final ShortCopy LATE_END = new ShortCopy(20, Duration.ofSeconds(120), true);
  private static final int ENGLISH = 1;
  private static final int FRENCH = 2;
  private static final AudioDecision COPIED_AUDIO =
      AudioDecision.builder()
          .mode(AudioMode.COPY)
          .codec("ac3")
          .channels(2)
          .bitrate(192_000L)
          .sourceCodecString(Optional.of("ac-3"))
          .build();
  private static final MediaProbe ENGLISH_AND_SHORT_FRENCH =
      defaultProbeBuilder()
          .duration(Duration.ofSeconds(130))
          .streams(
              List.of(
                  audioStreamBuilder("ac3").index(ENGLISH).build(),
                  audioStreamBuilder("ac3")
                      .index(FRENCH)
                      .channels(OptionalInt.of(6))
                      .endTime(Optional.of(VIEWER_POSITION))
                      .build()))
          .build();
  private static final AudioFormat FRENCH_AC3 =
      new AudioFormat("ac3", OptionalInt.of(6), OptionalLong.empty());
  private static final TrackSwitchRequest.Audio REQUEST_FOR_FRENCH =
      TrackSwitchRequest.Audio.builder()
          .id(TrackSwitchId.random())
          .streamSessionId(PLAYING.streamSessionId())
          .selection(new SwitchPlaybackAudioTrackCommand.AtPosition(1))
          .position(VIEWER_POSITION)
          .lookedUp(List.of())
          .next(NEXT)
          .startAnswer(Optional.of(MAY_START))
          .build();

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
                new PlaybackSessionEvent.StreamSessionFindings(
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
  @DisplayName("Should answer the refusal when a failure returned the switch before it")
  void shouldAnswerTheRefusalWhenAFailureReturnedTheSwitchBeforeIt() {
    var request = aSwitchToEnglishSubtitles();
    var returned =
        starting()
            .after(startOf(anEncode(PLAYING)))
            .state()
            .after(request)
            .state()
            .after(aFailedCopyOn(NEXT, LATER))
            .state();

    var refused = returned.after(aRefusalOf(NEXT, newRegistration()));

    assertThat(refused.state().current().registration()).isEqualTo(LATER);
    assertThat(refused.state().failureOf(request.request().id()))
        .contains(new TrackSwitchError.StreamSessionRefused(NO_CAPACITY));
    assertThat(refused.step()).isEqualTo(Transition.endingQuietly(refused.state(), NEXT).step());
  }

  // The switch held back the failure of the copy that played, so its own refusal lets that recover.
  @Test
  @DisplayName(
      "Should answer a refused switch as playback does when a recovery plays the switch's track")
  void shouldAnswerARefusedSwitchAsPlaybackDoesWhenARecoveryPlaysTheSwitchsTrack() {
    var request = aSwitchToEnglishSubtitles();
    var id = request.request().id();
    var recovering =
        playing()
            .after(request)
            .state()
            .after(aFailedCopyOn(PLAYING, newRegistration()))
            .state()
            .after(aRefusalOf(NEXT, LATER))
            .state();
    var recovered = recovering.after(startOf(anEncode(LATER))).state();
    var invalid = new PlaybackSessionFailure.InvalidSpecification();
    var failure = new StreamSessionFailure.TranscodeFailedTerminally(LATER, invalid);

    var failed = recovered.after(aReportOf(failure, anEncode(LATER), newRegistration())).state();
    var closed = recovered.after(new PlaybackSessionEvent.Closed()).state();

    assertThat(recovered.current())
        .isInstanceOf(CurrentFormatAttempt.Ready.class)
        .extracting(CurrentFormatAttempt::registration)
        .isEqualTo(LATER);
    assertThat(recovering.failureOf(id)).isEmpty();
    assertThat(recovered.failureOf(id)).isEmpty();
    assertThat(failed.failureOf(id)).contains(new TrackSwitchError.PlaybackSessionFailed(invalid));
    assertThat(closed.failureOf(id)).contains(new TrackSwitchError.PlaybackSessionClosed());
  }

  // The client can close the playback session just before the end reaches its state.
  @Test
  @DisplayName("Should end nothing for a ServerAdmin when the playback session closed before")
  void shouldEndNothingForAServerAdminWhenThePlaybackSessionClosedBefore() {
    var closed = playing().after(new PlaybackSessionEvent.Closed()).state();

    assertThat(closed.after(new PlaybackSessionEvent.EndedByServerAdmin()))
        .isEqualTo(Transition.quiet(closed));
  }

  @Test
  @DisplayName("Should change nothing when the client reports a start beside what plays")
  void shouldChangeNothingWhenTheClientReportsAStartBesideWhatPlays() {
    var switching = switching();

    assertThat(switching.after(aClientReportOn(NEXT, LATER)))
        .isEqualTo(Transition.quiet(switching));
  }

  @Test
  @DisplayName(
      "Should exclude the hardware encoder when it failed before another failure of the same start")
  void shouldExcludeTheHardwareEncoderWhenItFailedBeforeAnotherFailureOfTheSameStart() {
    var encode = anEncode(PLAYING);
    var hardwareFailure = new StreamSessionFailure.RequestedVariantHardwareEncoderFailed(PLAYING);
    var emptyAudio =
        new StreamSessionFailure.CopiedStreamsWithoutSamples(PLAYING, Set.of(1), false);

    var next =
        starting()
            .after(aReportOf(hardwareFailure, encode, newRegistration()))
            .state()
            .after(aReportOf(emptyAudio, encode, NEXT))
            .state();

    assertThat(next.commandFor(NEXT))
        .hasValueSatisfying(command ->
            assertThat(command.excludedHardwareEncodeCodecFamilies()).containsExactly("h264"));
  }

  // The call of the switch can still ask for its command after the close.
  @Test
  @DisplayName(
      "Should exclude the hardware encoder of a replaced encode when it fails after a close")
  void shouldExcludeTheHardwareEncoderOfAReplacedEncodeWhenItFailsAfterAClose() {
    var hardwareFailure = new StreamSessionFailure.RequestedVariantHardwareEncoderFailed(PLAYING);
    var closed = closedWhileASwitchStartsAfter(anEncode(PLAYING));

    var later =
        closed.after(aReportOf(hardwareFailure, anEncode(PLAYING), newRegistration())).state();

    assertThat(closed.commandFor(LATER))
        .map(CreateStreamSessionCommand::excludedHardwareEncodeCodecFamilies)
        .contains(Set.of());
    assertThat(later.commandFor(LATER))
        .map(CreateStreamSessionCommand::excludedHardwareEncodeCodecFamilies)
        .contains(Set.of("h264"));
  }

  @Test
  @DisplayName("Should exclude a replaced encode when the client reports it after a close")
  void shouldExcludeAReplacedEncodeWhenTheClientReportsItAfterAClose() {
    var closed = closedWhileASwitchStartsAfter(anEncode(PLAYING));

    var later = closed.after(aClientReportOn(PLAYING, newRegistration())).state();

    assertThat(later.commandFor(LATER))
        .map(CreateStreamSessionCommand::excludedEncodeCodecFamilies)
        .contains(Set.of("h264"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("streamSessionsThatASwitchReplaces")
  @DisplayName("Should answer the refusal when a switch's stream session is refused after a close")
  void shouldAnswerTheRefusalWhenASwitchsStreamSessionIsRefusedAfterAClose(
      StreamSessionFacts playing) {
    var request = aSwitchToEnglishSubtitles();
    var closed =
        starting()
            .after(startOf(playing))
            .state()
            .after(request)
            .state()
            .after(new PlaybackSessionEvent.Closed())
            .state();

    var refused = closed.after(aRefusalOf(NEXT, newRegistration()));

    assertThat(refused.state().failureOf(request.request().id()))
        .contains(new TrackSwitchError.StreamSessionRefused(NO_CAPACITY));
    assertThat(refused.step()).isEqualTo(Transition.endingQuietly(refused.state(), NEXT).step());
  }

  @Test
  @DisplayName(
      "Should answer the failure when a switch's stream session beside what played fails to start"
          + " after a close")
  void shouldAnswerTheFailureWhenASwitchsStreamSessionFailsToStartAfterAClose() {
    var request = aSwitchToEnglishSubtitles();
    var closed = playing().after(request).state().after(new PlaybackSessionEvent.Closed()).state();

    var failed =
        closed.after(
            new StreamSessionNotStarted(NEXT, new NotStarted.FailedToStart(), newRegistration()));

    assertThat(failed.state().failureOf(request.request().id()))
        .contains(new TrackSwitchError.StreamSessionFailed());
    assertThat(failed.step()).isEqualTo(Transition.endingQuietly(failed.state(), NEXT).step());
  }

  static Stream<Named<StreamSessionFacts>> streamSessionsThatASwitchReplaces() {
    return Stream.of(
        Named.of("a copy, which plays on beside it", aCopy(PLAYING)),
        Named.of("an encode, which ended before it", anEncode(PLAYING)));
  }

  @Test
  @DisplayName("Should offer the source's qualities when the first start comes after its failure")
  void shouldOfferTheSourcesQualitiesWhenTheFirstStartComesAfterItsFailure() {
    var failure =
        new StreamSessionFailure.TranscodeFailedTerminally(
            PLAYING, new PlaybackSessionFailure.InvalidSpecification());
    var failed = starting().after(aReportOf(failure, aCopy(PLAYING), NEXT)).state();

    var started = failed.after(startOf(aCopy(PLAYING))).state();

    assertThat(failed.snapshot(SHOWN).offeredChoices()).isEmpty();
    assertThat(started.snapshot(SHOWN).offeredChoices()).isNotEmpty();
  }

  @Test
  @DisplayName("Should keep the hardware encoder when a replaced encode fails for another reason")
  void shouldKeepTheHardwareEncoderWhenAReplacedEncodeFailsForAnotherReason() {
    var encode = anEncode(PLAYING);
    var late =
        new StreamSessionFailure.TranscodeFailedTerminally(
            PLAYING, new PlaybackSessionFailure.InvalidSpecification());

    var next =
        starting()
            .after(startOf(encode))
            .state()
            .after(aSwitchToEnglishSubtitles())
            .state()
            .after(aReportOf(late, encode, LATER))
            .state();

    assertThat(next.commandFor(NEXT))
        .hasValueSatisfying(command -> {
          assertThat(command.excludedEncodeCodecFamilies()).containsExactly("h264");
          assertThat(command.excludedHardwareEncodeCodecFamilies()).isEmpty();
        });
  }

  // ADR 0044: a software continuation spends no format attempt, so it has none to give back.
  @Test
  @DisplayName(
      "Should end playback on the last format attempt when a continuation failed before it")
  void shouldEndPlaybackOnTheLastFormatAttemptWhenAContinuationFailedBeforeIt() {
    var last = newRegistration();
    var secondFormatAttempt =
        playing().after(aFailedCopyOn(PLAYING, NEXT)).state().after(startOf(aPqEncode(NEXT)));
    var hardwareFailure = new StreamSessionFailure.RequestedVariantHardwareEncoderFailed(NEXT);
    var playingTheLast =
        secondFormatAttempt
            .state()
            .after(aReportOf(hardwareFailure, aPqEncode(NEXT), LATER))
            .state()
            .after(aRefusalOf(LATER, last))
            .state()
            .after(startOf(anEncode(last)))
            .state();

    var ended = playingTheLast.after(aClientReportOn(last, newRegistration())).state();

    assertThat(playingTheLast.playing()).map(StreamSessionFacts::registration).contains(last);
    assertThat(ended.current())
        .isInstanceOfSatisfying(
            CurrentFormatAttempt.Failed.class,
            failed ->
                assertThat(failed.reason())
                    .isEqualTo(new PlaybackSessionFailure.AttemptsExhausted()));
  }

  // ADR 0106: a switch's stream session that fails as it starts changed no format.
  @Test
  @DisplayName(
      "Should still allow a copy when a switch's copy fails as it starts and another switch starts"
          + " beside it")
  void shouldStillAllowACopyWhenASwitchsCopyFailsAsItStartsAndAnotherSwitchStartsBesideIt() {
    var switchingAgain =
        switching()
            .after(startOf(aCopyWithEnglishSubtitles(NEXT)))
            .state()
            .after(aSwitchToTheSecondSubtitleTrackDuring(NEXT))
            .state();

    var holdingBack = switchingAgain.after(aFailedCopyOn(NEXT, newRegistration())).state();

    assertThat(holdingBack).isNotEqualTo(switchingAgain);
    assertThat(holdingBack.commandFor(LATER))
        .map(CreateStreamSessionCommand::videoFormatConstraint)
        .contains(VideoFormatConstraint.COPY_OR_ENCODE);
  }

  @Test
  @DisplayName("Should announce the normal end when the copy that plays reaches it")
  void shouldAnnounceTheNormalEndWhenTheCopyThatPlaysReachesIt() {
    var ended =
        playing()
            .after(
                new PlaybackSessionEvent.StreamSessionFindings(
                    Optional.of(EVERY_SOURCE_STREAM_ENDED), false))
            .state();

    assertThat(ended.after(new PlaybackSessionEvent.ShortCopyEndedNormally(PLAYING)))
        .isEqualTo(Transition.announcing(ended));
  }

  @Test
  @DisplayName("Should count as an access when the stream session of a track switch starts")
  void shouldCountAsAnAccessWhenTheStreamSessionOfATrackSwitchStarts() {
    var completed = switching().after(startOf(aCopyWithEnglishSubtitles(NEXT)));

    assertThat(completed.state().current().registration()).isEqualTo(NEXT);
    assertThat(completed.countsAsAccess()).isTrue();
  }

  @Test
  @DisplayName("Should count as an access when a switch names another stream session")
  void shouldCountAsAnAccessWhenASwitchNamesAnotherStreamSession() {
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
  @DisplayName("Should ask again where the copied audio ends when the question changed meanwhile")
  void shouldAskAgainWhereTheCopiedAudioEndsWhenTheQuestionChangedMeanwhile() {
    var playing = starting().after(startOf(aCopyOf(ENGLISH_AND_SHORT_FRENCH))).state();
    var first = lookUpIn(playing.after(asking(REQUEST_FOR_FRENCH)));
    var knowingAnEnd =
        playing.after(new PlaybackSessionEvent.StreamSessionFindings(Optional.of(LATE_END), false));

    var second =
        lookUpIn(
            knowingAnEnd
                .state()
                .after(asking(first.request().with(endedAtTheViewer(first.query())))));

    assertThat(second.query()).isNotEqualTo(first.query());
    assertThat(
            knowingAnEnd
                .state()
                .after(asking(second.request().with(endedAtTheViewer(second.query())))))
        .extracting(refused -> refused.state().failureOf(REQUEST_FOR_FRENCH.id()))
        .isEqualTo(Optional.of(new TrackSwitchError.AudioTrackEnded()));
  }

  // The answer depends on the encoders that the switch's stream session can still use.
  @Test
  @DisplayName("Should ask without the failed encoder where the copied audio ends when one failed")
  void shouldAskWithoutTheFailedEncoderWhereTheCopiedAudioEndsWhenOneFailed() {
    var failed = anEncodeWithAShortFrenchTrack(PLAYING);
    var hardwareFailure = new StreamSessionFailure.RequestedVariantHardwareEncoderFailed(PLAYING);
    var playing =
        starting()
            .after(startOf(failed))
            .state()
            .after(aReportOf(hardwareFailure, failed, NEXT))
            .state()
            .after(startOf(anEncodeWithAShortFrenchTrack(NEXT)))
            .state();
    var request =
        REQUEST_FOR_FRENCH.toBuilder().streamSessionId(NEXT.streamSessionId()).next(LATER).build();

    var query = lookUpIn(playing.after(asking(request))).query();

    assertThat(query.command().excludedHardwareEncodeCodecFamilies()).containsExactly("h264");
  }

  @Test
  @DisplayName("Should start the switch when both answers belong to an earlier question")
  void shouldStartTheSwitchWhenBothAnswersBelongToAnEarlierQuestion() {
    var playing = starting().after(startOf(aCopyOf(ENGLISH_AND_SHORT_FRENCH))).state();
    var earlier = lookUpIn(playing.after(asking(REQUEST_FOR_FRENCH))).query();
    var knowingAnEnd =
        playing.after(new PlaybackSessionEvent.StreamSessionFindings(Optional.of(LATE_END), false));
    var answered =
        REQUEST_FOR_FRENCH
            .with(endedAtTheViewer(earlier))
            .with(endedAtTheViewer(earlier))
            .with(MAY_START);

    var step = knowingAnEnd.state().after(asking(answered)).step();

    assertThat(step).isEqualTo(new NextStep.StartStreamSession(NEXT));
  }

  @Test
  @DisplayName("Should start on no chosen delivery when the viewer chose a copied audio rendition")
  void shouldStartOnNoChosenDeliveryWhenTheViewerChoseACopiedAudioRendition() {
    var playing = aCopyThatEncodes(ENGLISH, PLAYING);

    var command = commandAfterTheFailureOf(playing, choosingFrenchDuring(playing));

    assertThat(command.audioTrackPosition()).hasValue(1);
    assertThat(command.chosenRendition()).isEmpty();
    assertThat(command.fixedMediaEnd()).isEmpty();
  }

  // ADR 0043: an encoded rendition pads its playlist to the end of its group.
  @Test
  @DisplayName("Should keep the delivery and its end when the viewer chose an encoded rendition")
  void shouldKeepTheDeliveryAndItsEndWhenTheViewerChoseAnEncodedRendition() {
    var playing = aCopyThatEncodes(FRENCH, PLAYING);

    var command = commandAfterTheFailureOf(playing, choosingFrenchDuring(playing));

    assertThat(command.chosenRendition())
        .contains(new AudioRendition(FRENCH, AudioDecision.stereoAac()));
    assertThat(command.fixedMediaEnd()).contains(playing.mediaEnd());
  }

  @Test
  @DisplayName("Should keep no delivery when the replacement starts on another audio track")
  void shouldKeepNoDeliveryWhenTheReplacementStartsOnAnotherAudioTrack() {
    var onEnglish = aCopyThatEncodes(ENGLISH, NEXT);

    var command = commandAfterTheFailureOf(onEnglish, choosingFrenchBefore(onEnglish));

    assertThat(command.audioTrackPosition()).hasValue(1);
    assertThat(command.chosenRendition()).isEmpty();
  }

  @Test
  @DisplayName("Should change only the fetched stream session's decision when another one plays")
  void shouldChangeOnlyTheFetchedStreamSessionsDecisionWhenAnotherOnePlays() {
    var state = recoveredOnto(aCopyThatEncodes(ENGLISH, NEXT));
    var lastDecision = state.snapshot(SHOWN).decisions().getLast();

    var fetched = state.after(new PlaybackSessionEvent.AudioTrackFetched(PLAYING, FRENCH));

    assertThat(fetched.step()).isEqualTo(new NextStep.AnnounceChange());
    var decisions = fetched.state().snapshot(SHOWN).decisions();
    assertThat(decisions).hasSize(2);
    assertThat(decisions.getFirst().audio())
        .contains(new TrackDelivery<>(PlaybackDelivery.COPY, FRENCH_AC3, FRENCH_AC3));
    assertThat(decisions.getLast()).isEqualTo(lastDecision);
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
        new PlaybackSessionEvent.StreamSessionFindings(
            Optional.of(EVERY_SOURCE_STREAM_ENDED), true);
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

  // A switch replaced {@code encode} with a copy, and the next one starts beside that copy.
  private static PlaybackSessionState closedWhileASwitchStartsAfter(StreamSessionFacts encode) {
    return starting()
        .after(startOf(encode))
        .state()
        .after(aSwitchToEnglishSubtitles())
        .state()
        .after(startOf(aCopyWithEnglishSubtitles(NEXT)))
        .state()
        .after(aSwitchToTheSecondSubtitleTrackDuring(NEXT))
        .state()
        .after(new PlaybackSessionEvent.Closed())
        .state();
  }

  private static PlaybackSessionState choosingFrenchDuring(StreamSessionFacts playing) {
    var names = playing.audioRenditions().orElseThrow().audioGroupNames(playing.mediaProbe());
    var selection = new SwitchPlaybackAudioTrackCommand.Rendition(names.get(FRENCH).name());
    var request = REQUEST_FOR_FRENCH.toBuilder().selection(selection).build();
    return starting().after(startOf(playing)).state().after(asking(request)).state();
  }

  // The first copy failed after the viewer chose French, and {@code replacement} plays now.
  private static PlaybackSessionState choosingFrenchBefore(StreamSessionFacts replacement) {
    var playing = aCopyThatEncodes(ENGLISH, PLAYING);
    var failed = aFailedCopyOn(PLAYING, replacement.registration());
    return choosingFrenchDuring(playing).after(failed).state().after(startOf(replacement)).state();
  }

  // The first copy failed, and {@code replacement} plays now.
  private static PlaybackSessionState recoveredOnto(StreamSessionFacts replacement) {
    return starting()
        .after(startOf(aCopyThatEncodes(ENGLISH, PLAYING)))
        .state()
        .after(aFailedCopyOn(PLAYING, replacement.registration()))
        .state()
        .after(startOf(replacement))
        .state();
  }

  private static CreateStreamSessionCommand commandAfterTheFailureOf(
      StreamSessionFacts playing, PlaybackSessionState state) {
    var failure =
        new StreamSessionFailure.CopyFailed(
            playing.registration(), new PlaybackSessionFailure.OutputMismatch());
    return state.after(aReportOf(failure, playing, LATER)).state().commandFor(LATER).orElseThrow();
  }

  private static NextStep.LookUpCopiedAudioEnd lookUpIn(Transition transition) {
    if (transition.step() instanceof NextStep.LookUpCopiedAudioEnd lookUp) {
      return lookUp;
    }

    throw new AssertionError("The server looks nothing up: " + transition.step());
  }

  private static CopiedAudioEnd endedAtTheViewer(CopiedAudioEndQuery query) {
    return new CopiedAudioEnd(query, Optional.of(VIEWER_POSITION));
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

  private static PlaybackSessionEvent aClientReportOn(
      StreamSessionRegistration registration, StreamSessionRegistration next) {
    return new PlaybackSessionEvent.FormatErrorReported(
        registration.streamSessionId(), PlaybackFormatFailure.DECODE_ERROR, next);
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
    return aSwitchToSubtitles(0, named, NEXT);
  }

  private static TrackSwitchRequested aSwitchToTheSecondSubtitleTrackDuring(
      StreamSessionRegistration named) {
    return aSwitchToSubtitles(1, named, LATER);
  }

  private static TrackSwitchRequested aSwitchToSubtitles(
      int trackPosition, StreamSessionRegistration named, StreamSessionRegistration next) {
    var choice = new SubtitleTrackChoice.AtPosition(trackPosition);
    var request =
        TrackSwitchRequest.Subtitle.builder()
            .id(TrackSwitchId.random())
            .streamSessionId(named.streamSessionId())
            .track(new ChosenTrack.Subtitle(choice, VIEWER_POSITION))
            .next(next)
            .startAnswer(Optional.of(MAY_START))
            .build();
    return asking(request);
  }

  private static TrackSwitchRequested asking(TrackSwitchRequest request) {
    return new TrackSwitchRequested(request, SHOWN);
  }

  private static StreamSessionRegistration newRegistration() {
    return StreamSessionRegistration.forNewStreamSession();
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

  // It plays the first audio track, and a switch to the other one starts a stream session.
  private static SessionAudioDelivery onlyTheFirstTrackOf(MediaProbe probe) {
    var first = probe.audioStreamsInStreamOrder().getFirst().index();
    var other = probe.audioStreamsInStreamOrder().getLast().index();
    return SessionAudioDelivery.Renditions.builder()
        .defaultTrackStreamIndex(first)
        .renditions(List.of(new AudioRendition(first, AudioDecision.stereoAac())))
        .replacementAudioTrackStreamIndexes(List.of(other))
        .build();
  }

  private static StreamSessionFacts aCopyOf(MediaProbe probe) {
    var decision = copySessionBuilder(probe).build().getTranscodeDecision();
    return copySessionBuilder(probe)
        .registration(PLAYING)
        .transcodeDecision(decision.toBuilder().audioDelivery(onlyTheFirstTrackOf(probe)).build())
        .build()
        .facts();
  }

  // English is its default audio rendition. It copies the audio track that it does not encode.
  private static StreamSessionFacts aCopyThatEncodes(
      int encodedTrack, StreamSessionRegistration registration) {
    var decision = copySessionBuilder(ENGLISH_AND_SHORT_FRENCH).build().getTranscodeDecision();
    var renditions =
        Stream.of(ENGLISH, FRENCH)
            .map(track ->
                new AudioRendition(
                    track, track == encodedTrack ? AudioDecision.stereoAac() : COPIED_AUDIO))
            .toList();
    var audio =
        SessionAudioDelivery.Renditions.builder()
            .defaultTrackStreamIndex(ENGLISH)
            .renditions(renditions)
            .replacementAudioTrackStreamIndexes(List.of())
            .build();
    return copySessionBuilder(ENGLISH_AND_SHORT_FRENCH)
        .registration(registration)
        .transcodeDecision(decision.toBuilder().audioDelivery(audio).build())
        .build()
        .facts();
  }

  private static StreamSessionFacts anEncode(StreamSessionRegistration registration) {
    return anEncodeOf(registration, fullTranscodeDecision("h264"));
  }

  private static StreamSessionFacts aPqEncode(StreamSessionRegistration registration) {
    return anEncodeOf(
        registration,
        fullTranscodeDecisionBuilder("hevc")
            .videoEncodeFormat(EncodeFormat.hdr(VideoRange.PQ))
            .build());
  }

  private static StreamSessionFacts anEncodeWithAShortFrenchTrack(
      StreamSessionRegistration registration) {
    return defaultSessionBuilder()
        .registration(registration)
        .mediaProbe(ENGLISH_AND_SHORT_FRENCH)
        .transcodeDecision(
            fullTranscodeDecisionBuilder("h264")
                .audioDelivery(onlyTheFirstTrackOf(ENGLISH_AND_SHORT_FRENCH))
                .build())
        .build()
        .facts();
  }

  private static StreamSessionFacts anEncodeOf(
      StreamSessionRegistration registration, TranscodeDecision decision) {
    return defaultSessionBuilder()
        .registration(registration)
        .transcodeDecision(decision)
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
    var trackSwitch =
        OpenTrackSwitch.builder()
            .id(TrackSwitchId.random())
            .track(new ChosenTrack.Audio(1, VIEWER_POSITION))
            .earlierChoices(
                ViewerChoices.startingOn(
                    new SubtitleTrackChoice.LanguagePreferences(), Optional.empty()))
            .earlierEnds(KnownMediaEnds.none())
            .earlierFormatChange(Optional.empty())
            .earlierDecisions(FormatAttemptDecisions.ofTheFirstFormatAttempt())
            .replaced(replaced)
            .planned(planned(NEXT))
            .stage(OpenTrackSwitch.StartingBeside.starting())
            .build();
    return OpenTrackSwitches.none().opening(trackSwitch, pendingOn(replaced));
  }
}
