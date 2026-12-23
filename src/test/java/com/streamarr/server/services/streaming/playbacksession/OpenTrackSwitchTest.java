package com.streamarr.server.services.streaming.playbacksession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Open Track Switch Tests")
class OpenTrackSwitchTest {
  private static final Duration VIEWER_POSITION = Duration.ofSeconds(95);
  private static final PlayingChoice ORIGINAL = PlayingChoice.requested(VideoQuality.ORIGINAL);
  private static final SubtitleTrackChoice ENGLISH = new SubtitleTrackChoice.AtPosition(0);
  private static final SubtitleTrackChoice FRENCH = new SubtitleTrackChoice.AtPosition(1);
  private static final ViewerChoices EARLIER =
      new ViewerChoices(OptionalInt.of(0), ENGLISH, Optional.empty());
  private static final KnownMediaEnds EARLIER_ENDS =
      new KnownMediaEnds(Optional.of(Duration.ofSeconds(118)), Optional.empty());
  private static final KnownMediaEnds LATER_ENDS =
      new KnownMediaEnds(Optional.of(Duration.ofSeconds(121)), Optional.of(Duration.ofSeconds(98)));
  private static final StreamSessionRegistration RETURN =
      StreamSessionRegistration.forNewStreamSession();
  private static final StreamSessionRegistration CONTINUATION =
      StreamSessionRegistration.forNewStreamSession();
  private static final StreamSessionRegistration RECOVERY =
      StreamSessionRegistration.forNewStreamSession();
  private static final TrackSwitchError.Refusal NO_CAPACITY =
      new TrackSwitchError.StreamSessionRefused(
          new CreateStreamSessionRejection.TranscodeCapacityUnavailable());
  private static final StreamSessionFailure REPLACED_COPY_FAILED =
      new StreamSessionFailure.CopyFailed(
          StreamSessionRegistration.forNewStreamSession(),
          new PlaybackSessionFailure.OutputMismatch());

  private final StreamSessionRegistration replaced =
      StreamSessionRegistration.forNewStreamSession();
  private final StreamSessionRegistration switchStream =
      StreamSessionRegistration.forNewStreamSession();

  @Test
  @DisplayName("Should hold back a failure of the replaced stream session when it starts beside it")
  void shouldHoldBackAFailureOfTheReplacedStreamSessionWhenItStartsBesideIt() {
    var held = besideTheReplacedCopy().holdingBack(REPLACED_COPY_FAILED);

    assertThat(held.beside().flatMap(OpenTrackSwitch.StartingBeside::heldBackFailure))
        .contains(REPLACED_COPY_FAILED);
  }

  @Test
  @DisplayName(
      "Should keep the first failure of the replaced stream session when the stream session fails"
          + " again")
  void shouldKeepTheFirstFailureOfTheReplacedStreamSessionWhenTheStreamSessionFailsAgain() {
    var invalidSpecification =
        new StreamSessionFailure.TranscodeFailedTerminally(
            replaced, new PlaybackSessionFailure.InvalidSpecification());

    var held =
        besideTheReplacedCopy().holdingBack(invalidSpecification).holdingBack(REPLACED_COPY_FAILED);

    assertThat(held.beside().flatMap(OpenTrackSwitch.StartingBeside::heldBackFailure))
        .contains(invalidSpecification);
  }

  @Test
  @DisplayName("Should hold back nothing when its stream session is current")
  void shouldHoldBackNothingWhenItsStreamSessionIsCurrent() {
    var starting = starting();

    assertThat(starting.holdingBack(REPLACED_COPY_FAILED)).isEqualTo(starting);
  }

  @Test
  @DisplayName(
      "Should keep its stream session failed when a worker fails it beside the replaced one")
  void shouldKeepItsStreamSessionFailedWhenAWorkerFailsItBesideTheReplacedOne() {
    var failed = besideTheReplacedCopy().failedBeside();
    var starting = starting();

    assertThat(failed.beside()).hasValueSatisfying(beside -> assertThat(beside.failed()).isTrue());
    assertThat(starting.failedBeside()).isEqualTo(starting);
  }

  @Test
  @DisplayName(
      "Should remember its failed hardware encoder only when it starts beside the replaced one")
  void shouldRememberItsFailedHardwareEncoderOnlyWhenItStartsBesideTheReplacedOne() {
    var failed = besideTheReplacedCopy().withAFailedHardwareEncoder();
    var starting = starting();

    assertThat(failed.beside())
        .hasValueSatisfying(beside -> assertThat(beside.hardwareEncoderFailed()).isTrue());
    assertThat(starting.withAFailedHardwareEncoder()).isEqualTo(starting);
  }

  @Test
  @DisplayName(
      "Should keep its stream session failed when that stream session stores its first segment"
          + " afterwards")
  void shouldKeepItsStreamSessionFailedWhenThatStreamSessionStoresItsFirstSegmentAfterwards() {
    var failed = besideTheReplacedCopy().failedBeside();

    var afterTheSegment = failed.afterTheFirstMediaSegmentOf(switchStream);

    assertThat(afterTheSegment.beside())
        .hasValueSatisfying(beside -> assertThat(beside.failed()).isTrue());
  }

  @Test
  @DisplayName("Should never complete when a worker failed its stream session")
  void shouldNeverCompleteWhenAWorkerFailedItsStreamSession() {
    var failed = besideTheReplacedCopy().failedBeside();

    assertThat(failed.completed()).isEqualTo(failed);
  }

  @Test
  @DisplayName("Should start on its stream session when it completes before its first segment")
  void shouldStartOnItsStreamSessionWhenItCompletesBeforeItsFirstSegment() {
    var completed = besideTheReplacedCopy().completed();

    assertThat(completed.stage()).isEqualTo(new OpenTrackSwitch.Starting());
    assertThat(completed.startsOn(switchStream)).isTrue();
  }

  @Test
  @DisplayName("Should have started when its stream session stored its first segment beside")
  void shouldHaveStartedWhenItsStreamSessionStoredItsFirstSegmentBeside() {
    var completed = besideTheReplacedCopy().afterTheFirstMediaSegmentOf(switchStream).completed();

    assertThat(completed.stage()).isEqualTo(new OpenTrackSwitch.Started());
    assertThat(completed.startsOn(switchStream)).isFalse();
  }

  @Test
  @DisplayName("Should have started when its current stream session stores its first segment")
  void shouldHaveStartedWhenItsCurrentStreamSessionStoresItsFirstSegment() {
    var starting = starting();

    assertThat(starting.afterTheFirstMediaSegmentOf(replaced)).isEqualTo(starting);
    assertThat(starting.afterTheFirstMediaSegmentOf(switchStream).stage())
        .isEqualTo(new OpenTrackSwitch.Started());
  }

  @Test
  @DisplayName(
      "Should start on the software continuation when its stream session continues in software"
          + " before its first segment")
  void shouldStartOnTheSoftwareContinuationWhenItsStreamSessionContinuesBeforeItsFirstSegment() {
    var continued = starting().afterTheSoftwareContinuationOf(switchStream, continuation());

    assertThat(continued.stage()).isEqualTo(new OpenTrackSwitch.Starting());
    assertThat(continued.startsOn(CONTINUATION)).isTrue();
    assertThat(continued.startsOn(switchStream)).isFalse();
    assertThat(continued.afterTheFirstMediaSegmentOf(CONTINUATION).stage())
        .isEqualTo(new OpenTrackSwitch.Started());
  }

  @Test
  @DisplayName("Should keep its stream session when another stream session continues in software")
  void shouldKeepItsStreamSessionWhenAnotherStreamSessionContinuesInSoftware() {
    var starting = starting();

    assertThat(starting.afterTheSoftwareContinuationOf(replaced, continuation()))
        .isEqualTo(starting);
  }

  @ParameterizedTest
  @MethodSource("stagesOutsideItsStart")
  @DisplayName(
      "Should keep its stream session when that one continues in software outside the switch's"
          + " start")
  void shouldKeepItsStreamSessionWhenThatOneContinuesInSoftwareOutsideTheSwitchsStart(
      OpenTrackSwitch.Stage stage) {
    var trackSwitch = audioSwitch().stage(stage).build();

    assertThat(trackSwitch.afterTheSoftwareContinuationOf(switchStream, continuation()))
        .isEqualTo(trackSwitch);
  }

  @Test
  @DisplayName("Should complete only from beside the replaced stream session")
  void shouldCompleteOnlyFromBesideTheReplacedStreamSession() {
    var returned = starting().returnedTo(RETURN);

    assertThat(returned.completed()).isEqualTo(returned);
  }

  @Test
  @DisplayName("Should end with its own failure when a failure that it held back recovers nothing")
  void shouldEndWithItsOwnFailureWhenAFailureThatItHeldBackRecoversNothing() {
    var trackNotServed = new TrackSwitchError.TrackNotServed();

    var ended = besideTheReplacedCopy().holdingBack(REPLACED_COPY_FAILED).abandoned(trackNotServed);

    assertThat(ended.stage()).isEqualTo(new OpenTrackSwitch.Abandoned(trackNotServed));
  }

  @Test
  @DisplayName("Should give way to the recovery when the failure that it held back recovers")
  void shouldGiveWayToTheRecoveryWhenTheFailureThatItHeldBackRecovers() {
    var ended =
        besideTheReplacedCopy()
            .holdingBack(REPLACED_COPY_FAILED)
            .abandoned(new TrackSwitchError.TrackNotServed())
            .gaveWayToTheRecovery();

    assertThat(ended.stage()).isEqualTo(new OpenTrackSwitch.GaveWayToTheRecovery());
  }

  @Test
  @DisplayName("Should name its return while the return is the current format attempt")
  void shouldNameItsReturnWhileTheReturnIsTheCurrentFormatAttempt() {
    var returned = starting().returnedTo(RETURN);

    assertThat(returned.namesItsReturnDuring(pendingOn(RETURN))).isTrue();
    assertThat(returned.namesItsReturnDuring(ready(RETURN))).isTrue();
    assertThat(
            returned.namesItsReturnDuring(
                new CurrentFormatAttempt.Failed(
                    RETURN, new PlaybackSessionFailure.InvalidSpecification(), ORIGINAL)))
        .isFalse();
    assertThat(returned.namesItsReturnDuring(pendingOn(replaced))).isFalse();
  }

  @Test
  @DisplayName("Should keep naming its return when the streaming service refuses it afterwards")
  void shouldKeepNamingItsReturnWhenTheStreamingServiceRefusesItAfterwards() {
    var refused = starting().returnedTo(RETURN).refused(NO_CAPACITY);

    assertThat(refused.stage())
        .isEqualTo(new OpenTrackSwitch.Refused(NO_CAPACITY, Optional.of(RETURN)));
    assertThat(refused.namesItsReturnDuring(pendingOn(RETURN))).isTrue();
    assertThat(refused.staysAfterItsAnswer(pendingOn(RETURN))).isTrue();
    assertThat(starting().refused(NO_CAPACITY).returnRegistration()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("stagesBeforeAndAfterTheRecoveryOfTheReturn")
  @DisplayName(
      "Should name the recovery of its return as its return when the recovery plays another track")
  void shouldNameTheRecoveryOfItsReturnAsItsReturnWhenTheRecoveryPlaysAnotherTrack(
      OpenTrackSwitch.Stage stage, OpenTrackSwitch.Stage recoveredStage) {
    var returned = audioSwitch().stage(stage).build();
    var theDefaultAudioTrack = new ViewerChoices(OptionalInt.empty(), FRENCH, Optional.empty());

    var recovered = returned.afterTheRecoveryOf(RETURN, RECOVERY, theDefaultAudioTrack);

    assertThat(recovered.stage()).isEqualTo(recoveredStage);
    assertThat(recovered.namesItsReturnDuring(ready(RECOVERY))).isTrue();
  }

  @ParameterizedTest
  @MethodSource("stagesThatNameTheReturn")
  @DisplayName("Should keep its return when a recovery replaces another stream session")
  void shouldKeepItsReturnWhenARecoveryReplacesAnotherStreamSession(OpenTrackSwitch.Stage stage) {
    var returned = audioSwitch().stage(stage).build();

    assertThat(returned.afterTheRecoveryOf(replaced, RECOVERY, EARLIER)).isEqualTo(returned);
  }

  @Test
  @DisplayName("Should keep its return when the recovery of its return plays the switch's track")
  void shouldKeepItsReturnWhenTheRecoveryOfItsReturnPlaysTheSwitchsTrack() {
    var returned = starting().returnedTo(RETURN);
    var choosingTheTrackAgain = EARLIER.withAudioTrack(1, VIEWER_POSITION);

    assertThat(returned.afterTheRecoveryOf(RETURN, RECOVERY, choosingTheTrackAgain))
        .isEqualTo(returned);
  }

  @ParameterizedTest
  @MethodSource("stagesWithoutAReturn")
  @DisplayName("Should keep its stage when a recovery follows and it names no return")
  void shouldKeepItsStageWhenARecoveryFollowsAndItNamesNoReturn(OpenTrackSwitch.Stage stage) {
    var trackSwitch = audioSwitch().stage(stage).build();

    assertThat(trackSwitch.afterTheRecoveryOf(RETURN, RECOVERY, EARLIER)).isEqualTo(trackSwitch);
  }

  @Test
  @DisplayName("Should stay after its answer while its stream session starts")
  void shouldStayAfterItsAnswerWhileItsStreamSessionStarts() {
    var onTheSwitch = pendingOn(switchStream);

    assertThat(besideTheReplacedCopy().staysAfterItsAnswer(onTheSwitch)).isTrue();
    assertThat(starting().staysAfterItsAnswer(onTheSwitch)).isTrue();
    assertThat(starting().staysAfterItsAnswer(pendingOn(RETURN))).isFalse();
    assertThat(
            starting().afterTheFirstMediaSegmentOf(switchStream).staysAfterItsAnswer(onTheSwitch))
        .isFalse();
  }

  @Test
  @DisplayName("Should stay after its answer while its return is the current format attempt")
  void shouldStayAfterItsAnswerWhileItsReturnIsTheCurrentFormatAttempt() {
    var returned = starting().returnedTo(RETURN);

    assertThat(returned.staysAfterItsAnswer(pendingOn(RETURN))).isTrue();
    assertThat(returned.staysAfterItsAnswer(pendingOn(switchStream))).isFalse();
  }

  @Test
  @DisplayName("Should leave after its answer when it ended beside the replaced stream session")
  void shouldLeaveAfterItsAnswerWhenItEndedBesideTheReplacedStreamSession() {
    var onTheReplaced = pendingOn(replaced);
    var failure = new TrackSwitchError.StreamSessionFailed();

    assertThat(besideTheReplacedCopy().abandoned(failure).staysAfterItsAnswer(onTheReplaced))
        .isFalse();
    assertThat(
            besideTheReplacedCopy()
                .holdingBack(REPLACED_COPY_FAILED)
                .abandoned(failure)
                .gaveWayToTheRecovery()
                .staysAfterItsAnswer(onTheReplaced))
        .isFalse();
  }

  @Test
  @DisplayName("Should return the earlier choice of its track while the viewer still chooses it")
  void shouldReturnTheEarlierChoiceOfItsTrackWhileTheViewerStillChoosesIt() {
    var subtitleSwitch =
        starting().toBuilder().track(new ChosenTrack.Subtitle(FRENCH, VIEWER_POSITION)).build();
    var choosing = EARLIER.withAudioTrack(1).withSubtitleTrack(FRENCH, VIEWER_POSITION);

    assertThat(subtitleSwitch.earlierChoicesInPlaceOf(choosing))
        .contains(new ViewerChoices(OptionalInt.of(1), ENGLISH, Optional.of(VIEWER_POSITION)));
    assertThat(
            subtitleSwitch.earlierChoicesInPlaceOf(
                choosing.withSubtitleTrack(new SubtitleTrackChoice.Off())))
        .isEmpty();
  }

  @Test
  @DisplayName("Should take back the chosen end of the earlier track only for an audio switch")
  void shouldTakeBackTheChosenEndOfTheEarlierTrackOnlyForAnAudioSwitch() {
    var subtitleSwitch =
        starting().toBuilder().track(new ChosenTrack.Subtitle(FRENCH, VIEWER_POSITION)).build();

    assertThat(starting().earlierEndsInPlaceOf(LATER_ENDS))
        .isEqualTo(new KnownMediaEnds(EARLIER_ENDS.chosenEnd(), LATER_ENDS.foundEnd()));
    assertThat(subtitleSwitch.earlierEndsInPlaceOf(LATER_ENDS)).isEqualTo(LATER_ENDS);
  }

  @Test
  @DisplayName("Should name the track that it switches")
  void shouldNameTheTrackThatItSwitches() {
    var subtitleSwitch =
        starting().toBuilder().track(new ChosenTrack.Subtitle(FRENCH, VIEWER_POSITION)).build();

    assertThat(starting().switchedTrack()).isEqualTo(SwitchedTrack.AUDIO);
    assertThat(subtitleSwitch.switchedTrack()).isEqualTo(SwitchedTrack.SUBTITLE);
  }

  @ParameterizedTest
  @MethodSource("stagesThatWhatPlaysAnswers")
  @DisplayName("Should wait on what plays when it starts or started and its call has no answer")
  void shouldWaitOnWhatPlaysWhenItStartsOrStartedAndItsCallHasNoAnswer(
      OpenTrackSwitch.Stage stage) {
    var trackSwitch = audioSwitch().stage(stage).build();

    assertThat(trackSwitch.waitsOnWhatPlays()).isTrue();
    assertThat(trackSwitch.answeredByItsCall().waitsOnWhatPlays()).isFalse();
  }

  @ParameterizedTest
  @MethodSource("stagesThatWhatPlaysDoesNotAnswer")
  @DisplayName("Should not wait on what plays when that never answers it")
  void shouldNotWaitOnWhatPlaysWhenThatNeverAnswersIt(OpenTrackSwitch.Stage stage) {
    var trackSwitch = audioSwitch().stage(stage).build();

    assertThat(trackSwitch.waitsOnWhatPlays()).isFalse();
  }

  @ParameterizedTest
  @MethodSource("stagesAfterItsStreamSessionStarted")
  @DisplayName("Should keep its stage when its stream session stores a segment after it started")
  void shouldKeepItsStageWhenItsStreamSessionStoresASegmentAfterItStarted(
      OpenTrackSwitch.Stage stage) {
    var trackSwitch = audioSwitch().stage(stage).build();

    assertThat(trackSwitch.afterTheFirstMediaSegmentOf(switchStream)).isEqualTo(trackSwitch);
  }

  @ParameterizedTest
  @MethodSource("stagesWithoutAReturn")
  @DisplayName("Should name no return when it did not return to the earlier track")
  void shouldNameNoReturnWhenItDidNotReturnToTheEarlierTrack(OpenTrackSwitch.Stage stage) {
    var trackSwitch = audioSwitch().stage(stage).build();

    assertThat(trackSwitch.returnRegistration()).isEmpty();
    assertThat(trackSwitch.namesItsReturnDuring(pendingOn(RETURN))).isFalse();
  }

  private static Stream<OpenTrackSwitch.Stage> stagesThatWhatPlaysAnswers() {
    return Stream.of(new OpenTrackSwitch.Starting(), new OpenTrackSwitch.Started());
  }

  private static Stream<OpenTrackSwitch.Stage> stagesThatWhatPlaysDoesNotAnswer() {
    return Stream.of(
        besideACopy(),
        new OpenTrackSwitch.Returned(RETURN),
        new OpenTrackSwitch.Refused(NO_CAPACITY, Optional.empty()),
        new OpenTrackSwitch.Abandoned(new TrackSwitchError.TrackNotServed()),
        new OpenTrackSwitch.GaveWayToTheRecovery());
  }

  private static Stream<OpenTrackSwitch.Stage> stagesAfterItsStreamSessionStarted() {
    return Stream.of(
        new OpenTrackSwitch.Started(),
        new OpenTrackSwitch.Returned(RETURN),
        new OpenTrackSwitch.Refused(NO_CAPACITY, Optional.of(RETURN)),
        new OpenTrackSwitch.Abandoned(new TrackSwitchError.TrackNotServed()),
        new OpenTrackSwitch.GaveWayToTheRecovery());
  }

  private static Stream<OpenTrackSwitch.Stage> stagesOutsideItsStart() {
    return Stream.concat(Stream.of(besideACopy()), stagesAfterItsStreamSessionStarted());
  }

  private static Stream<Arguments> stagesBeforeAndAfterTheRecoveryOfTheReturn() {
    return Stream.of(
        Arguments.of(new OpenTrackSwitch.Returned(RETURN), new OpenTrackSwitch.Returned(RECOVERY)),
        Arguments.of(
            new OpenTrackSwitch.Refused(NO_CAPACITY, Optional.of(RETURN)),
            new OpenTrackSwitch.Refused(NO_CAPACITY, Optional.of(RECOVERY))));
  }

  private static Stream<OpenTrackSwitch.Stage> stagesThatNameTheReturn() {
    return Stream.of(
        new OpenTrackSwitch.Returned(RETURN),
        new OpenTrackSwitch.Refused(NO_CAPACITY, Optional.of(RETURN)));
  }

  private static Stream<OpenTrackSwitch.Stage> stagesWithoutAReturn() {
    return Stream.of(
        besideACopy(),
        new OpenTrackSwitch.Starting(),
        new OpenTrackSwitch.Started(),
        new OpenTrackSwitch.Refused(NO_CAPACITY, Optional.empty()),
        new OpenTrackSwitch.Abandoned(new TrackSwitchError.TrackNotServed()),
        new OpenTrackSwitch.GaveWayToTheRecovery());
  }

  @Test
  @DisplayName("Should require the delivery choice when recording an admitted rendition")
  void shouldRequireTheDeliveryChoiceWhenRecordingAnAdmittedRendition() {
    var change = besideTheReplacedCopy();
    assertThatNullPointerException()
        .isThrownBy(() -> change.withAdmittedRendition(null))
        .withMessageContaining("encoded");
  }

  private OpenTrackSwitch besideTheReplacedCopy() {
    return audioSwitch().stage(besideACopy()).build();
  }

  private static OpenTrackSwitch.StartingBeside besideACopy() {
    return OpenTrackSwitch.StartingBeside.builder()
        .replacedOutput(new FailedFormatAttempt.Copy())
        .heldBackFailure(Optional.empty())
        .streamSessionStatus(OpenTrackSwitch.StreamSessionStatus.STARTING)
        .build();
  }

  private OpenTrackSwitch starting() {
    return audioSwitch().stage(new OpenTrackSwitch.Starting()).build();
  }

  private OpenTrackSwitch.OpenTrackSwitchBuilder audioSwitch() {
    return OpenTrackSwitch.builder()
        .id(TrackSwitchId.random())
        .track(new ChosenTrack.Audio(1, VIEWER_POSITION))
        .earlierChoices(EARLIER)
        .earlierEnds(EARLIER_ENDS)
        .earlierFormatChange(Optional.empty())
        .earlierDecisions(FormatAttemptDecisions.ofTheFirstFormatAttempt())
        .replaced(replaced)
        .planned(planned(switchStream));
  }

  private static PlannedStreamSession planned(StreamSessionRegistration registration) {
    return PlannedStreamSession.builder()
        .registration(registration)
        .widestVideoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
        .softwareContinuation(Optional.empty())
        .playsWhenCopying(ORIGINAL)
        .playsWhenEncoding(ORIGINAL)
        .budgetUse(PlannedStreamSession.BudgetUse.SPENDS_NO_FORMAT_ATTEMPT)
        .build();
  }

  private static PlannedStreamSession continuation() {
    return PlannedStreamSession.builder()
        .registration(CONTINUATION)
        .widestVideoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
        .softwareContinuation(Optional.of(new SoftwareContinuation("h264", EncodeFormat.SDR_8_BIT)))
        .playsWhenCopying(PlayingChoice.requested(VideoQuality.AUTO))
        .playsWhenEncoding(PlayingChoice.requested(VideoQuality.AUTO))
        .budgetUse(PlannedStreamSession.BudgetUse.SPENDS_NO_FORMAT_ATTEMPT)
        .build();
  }

  private static CurrentFormatAttempt pendingOn(StreamSessionRegistration registration) {
    return CurrentFormatAttempt.Pending.of(planned(registration), Optional.empty());
  }

  private static CurrentFormatAttempt ready(StreamSessionRegistration registration) {
    var session = StreamSessionFixture.defaultSessionBuilder().registration(registration).build();
    return CurrentFormatAttempt.Ready.playing(session.facts(), planned(registration));
  }
}
