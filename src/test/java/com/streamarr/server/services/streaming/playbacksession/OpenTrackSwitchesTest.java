package com.streamarr.server.services.streaming.playbacksession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Open Track Switches Tests")
class OpenTrackSwitchesTest {
  private static final Duration VIEWER_POSITION = Duration.ofSeconds(95);

  private OpenTrackSwitches switches = OpenTrackSwitches.none();
  private final StreamSessionRegistration replaced =
      StreamSessionRegistration.forNewStreamSession();
  private final StreamSessionRegistration switchStream =
      StreamSessionRegistration.forNewStreamSession();
  private final StreamSessionRegistration returning =
      StreamSessionRegistration.forNewStreamSession();
  private final CurrentFormatAttempt onTheReplaced = pendingOn(replaced);
  private final CurrentFormatAttempt onTheSwitch = pendingOn(switchStream);
  private final CurrentFormatAttempt onTheReturn = pendingOn(returning);
  private final StreamSessionRegistration continued =
      StreamSessionRegistration.forNewStreamSession();
  private final CurrentFormatAttempt onTheContinuation = pendingOn(continued);

  @Test
  @DisplayName("Should find the switch whose stream session starts beside the current one")
  void shouldFindTheSwitchWhoseStreamSessionStartsBesideTheCurrentOne() {
    var beside = besideTheReplaced();

    switches = switches.opening(beside, onTheReplaced);

    assertThat(switches.beside()).contains(beside);
    assertThat(switches.besideOn(switchStream)).contains(beside);
    assertThat(switches.besideOn(replaced)).isEmpty();
    assertThat(switches.startingOn(switchStream)).isEmpty();
  }

  @Test
  @DisplayName("Should find the switch whose current stream session starts")
  void shouldFindTheSwitchWhoseCurrentStreamSessionStarts() {
    var starting = besideTheReplaced().completed();

    switches = switches.opening(starting, onTheSwitch);

    assertThat(switches.startingOn(switchStream)).contains(starting);
    assertThat(switches.beside()).isEmpty();
  }

  @Test
  @DisplayName("Should keep each switch whose call waits for its answer")
  void shouldKeepEachSwitchWhoseCallWaitsForItsAnswer() {
    var started = besideTheReplaced().completed().afterTheFirstMediaSegmentOf(switchStream);
    switches = switches.opening(started, onTheSwitch);

    switches = switches.opening(besideTheReplaced(), onTheSwitch);

    assertThat(switches.find(started.id())).contains(started);
  }

  @Test
  @DisplayName("Should forget an answered switch once its stream session stored its first segment")
  void shouldForgetAnAnsweredSwitchOnceItsStreamSessionStoredItsFirstSegment() {
    var starting = besideTheReplaced().completed();
    switches = switches.opening(starting, onTheSwitch);
    switches = switches.answered(starting.id(), onTheSwitch);

    assertThat(switches.startingOn(switchStream)).isPresent();

    switches = switches.afterTheFirstMediaSegmentOf(switchStream, onTheSwitch);

    assertThat(switches.find(starting.id())).isEmpty();
  }

  @Test
  @DisplayName("Should keep an unanswered switch after its stream session stored its first segment")
  void shouldKeepAnUnansweredSwitchAfterItsStreamSessionStoredItsFirstSegment() {
    var starting = besideTheReplaced().completed();
    switches = switches.opening(starting, onTheSwitch);

    switches = switches.afterTheFirstMediaSegmentOf(switchStream, onTheSwitch);

    assertThat(switches.find(starting.id()))
        .map(OpenTrackSwitch::stage)
        .contains(new OpenTrackSwitch.Started());
    assertThat(switches.startingOn(switchStream)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep an answered switch until its first segment when its stream session continued"
          + " in software")
  void shouldKeepAnAnsweredSwitchUntilItsFirstSegmentWhenItsStreamSessionContinuedInSoftware() {
    var starting = besideTheReplaced().completed();
    switches = switches.opening(starting, onTheSwitch);
    var continuation =
        PlannedStreamSession.builder()
            .registration(continued)
            .widestVideoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
            .softwareContinuation(
                Optional.of(new SoftwareContinuation("h264", EncodeFormat.SDR_8_BIT)))
            .playsWhenCopying(PlayingChoice.requested(VideoQuality.AUTO))
            .playsWhenEncoding(PlayingChoice.requested(VideoQuality.AUTO))
            .budgetUse(PlannedStreamSession.BudgetUse.SPENDS_NO_FORMAT_ATTEMPT)
            .build();

    switches = switches.continuedInSoftware(switchStream, continuation);
    switches = switches.answered(starting.id(), onTheContinuation);

    assertThat(switches.startingOn(continued)).map(OpenTrackSwitch::id).contains(starting.id());

    switches = switches.afterTheFirstMediaSegmentOf(continued, onTheContinuation);

    assertThat(switches.find(starting.id())).isEmpty();
  }

  @Test
  @DisplayName("Should name the track of the switch whose return plays")
  void shouldNameTheTrackOfTheSwitchWhoseReturnPlays() {
    var returned = besideTheReplaced().completed().returnedTo(returning);

    switches = switches.opening(returned, onTheReturn);

    assertThat(switches.trackSwitchFailure(onTheReturn)).contains(SwitchedTrack.AUDIO);
    assertThat(switches.trackSwitchFailure(onTheReplaced)).isEmpty();
  }

  @Test
  @DisplayName("Should forget an answered return once another stream session plays")
  void shouldForgetAnAnsweredReturnOnceAnotherStreamSessionPlays() {
    var returned = besideTheReplaced().completed().returnedTo(returning);
    switches = switches.opening(returned, onTheReturn);
    switches = switches.answered(returned.id(), onTheReturn);

    assertThat(switches.find(returned.id())).isPresent();

    switches = switches.opening(besideTheReplaced(), onTheReplaced);

    assertThat(switches.find(returned.id())).isEmpty();
  }

  @Test
  @DisplayName("Should change only the switch that it replaces")
  void shouldChangeOnlyTheSwitchThatItReplaces() {
    var starting = besideTheReplaced().completed();
    var beside = besideTheReplaced();
    switches = switches.opening(starting, onTheSwitch);
    switches = switches.opening(beside, onTheSwitch);

    switches = switches.replacing(beside.failedBeside());

    assertThat(switches.find(starting.id())).contains(starting);
    assertThat(switches.find(beside.id())).contains(beside.failedBeside());
  }

  @Test
  @DisplayName("Should answer a switch as playback does when a recovery took its place")
  void shouldAnswerASwitchAsPlaybackDoesWhenARecoveryTookItsPlace() {
    var starting = besideTheReplaced().completed();
    var abandoned = besideTheReplaced().abandoned(new TrackSwitchError.StreamSessionFailed());
    switches = switches.opening(starting, onTheSwitch);
    switches = switches.opening(abandoned, onTheSwitch);
    var closed = Optional.<TrackSwitchError>of(new TrackSwitchError.PlaybackSessionClosed());

    switches = switches.without(abandoned.id());

    assertThat(switches.find(abandoned.id())).isEmpty();
    assertThat(switches.failureOf(abandoned.id(), onTheSwitch, Optional.empty())).isEmpty();
    assertThat(switches.failureOf(abandoned.id(), onTheSwitch, closed)).isEqualTo(closed);
    assertThat(switches.find(starting.id())).contains(starting);
  }

  @Test
  @DisplayName(
      "Should forget why it refused a switch at once only when the call of that switch read it")
  void shouldForgetWhyItRefusedASwitchAtOnceOnlyWhenTheCallOfThatSwitchReadIt() {
    var refused = TrackSwitchId.random();
    var failure = new TrackSwitchError.AudioTrackEnded();
    switches = switches.refusingAtOnce(refused, failure);
    var starting = besideTheReplaced().completed();

    switches = switches.opening(starting, onTheSwitch);
    switches = switches.answered(starting.id(), onTheSwitch);

    assertThat(switches.refusedAtOnce()).containsExactly(Map.entry(refused, failure));

    switches = switches.answered(refused, onTheSwitch);

    assertThat(switches.refusedAtOnce()).isEmpty();
    assertThat(switches.find(starting.id())).isPresent();
  }

  @Test
  @DisplayName("Should refuse a second switch when one starts beside the current stream session")
  void shouldRefuseASecondSwitchWhenOneStartsBesideTheCurrentStreamSession() {
    var oneBeside = switches.opening(besideTheReplaced(), onTheReplaced);
    var another = besideTheReplaced();

    assertThatIllegalArgumentException()
        .isThrownBy(() -> oneBeside.opening(another, onTheReplaced));
  }

  private static CurrentFormatAttempt pendingOn(StreamSessionRegistration registration) {
    return CurrentFormatAttempt.Pending.of(planned(registration), Optional.empty());
  }

  private OpenTrackSwitch besideTheReplaced() {
    return OpenTrackSwitch.builder()
        .id(TrackSwitchId.random())
        .track(new ChosenTrack.Audio(1, VIEWER_POSITION))
        .earlierChoices(
            new ViewerChoices(
                OptionalInt.of(0), new SubtitleTrackChoice.LanguagePreferences(), Optional.empty()))
        .earlierEnds(KnownMediaEnds.none())
        .earlierFormatChange(Optional.empty())
        .earlierDecisions(FormatAttemptDecisions.ofTheFirstFormatAttempt())
        .replaced(replaced)
        .planned(planned(switchStream))
        .stage(OpenTrackSwitch.StartingBeside.starting())
        .build();
  }

  private static PlannedStreamSession planned(StreamSessionRegistration registration) {
    return PlannedStreamSession.builder()
        .registration(registration)
        .widestVideoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
        .softwareContinuation(Optional.empty())
        .playsWhenCopying(PlayingChoice.requested(VideoQuality.AUTO))
        .playsWhenEncoding(PlayingChoice.requested(VideoQuality.AUTO))
        .budgetUse(PlannedStreamSession.BudgetUse.SPENDS_NO_FORMAT_ATTEMPT)
        .build();
  }
}
