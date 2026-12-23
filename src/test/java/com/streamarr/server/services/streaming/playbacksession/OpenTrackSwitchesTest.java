package com.streamarr.server.services.streaming.playbacksession;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Open Track Switches Tests")
class OpenTrackSwitchesTest {
  private static final Duration VIEWER_POSITION = Duration.ofSeconds(95);

  private final OpenTrackSwitches switches = new OpenTrackSwitches();
  private final StreamSessionRegistration replaced =
      StreamSessionRegistration.forNewStreamSession();
  private final StreamSessionRegistration switchStream =
      StreamSessionRegistration.forNewStreamSession();
  private final StreamSessionRegistration returning =
      StreamSessionRegistration.forNewStreamSession();
  private final PlaybackFormatAttempt onTheReplaced = new PlaybackFormatAttempt.Pending(replaced);
  private final PlaybackFormatAttempt onTheSwitch = new PlaybackFormatAttempt.Pending(switchStream);
  private final PlaybackFormatAttempt onTheReturn = new PlaybackFormatAttempt.Pending(returning);
  private final StreamSessionRegistration continued =
      StreamSessionRegistration.forNewStreamSession();
  private final PlaybackFormatAttempt onTheContinuation =
      new PlaybackFormatAttempt.Pending(continued);

  @Test
  @DisplayName("Should find the switch whose stream session starts beside the current one")
  void shouldFindTheSwitchWhoseStreamSessionStartsBesideTheCurrentOne() {
    var beside = besideTheReplaced();

    switches.open(beside, onTheReplaced);

    assertThat(switches.beside()).contains(beside);
    assertThat(switches.besideOn(switchStream)).contains(beside);
    assertThat(switches.besideOn(replaced)).isEmpty();
    assertThat(switches.startingOn(switchStream)).isEmpty();
  }

  @Test
  @DisplayName("Should find the switch whose current stream session starts")
  void shouldFindTheSwitchWhoseCurrentStreamSessionStarts() {
    var starting = besideTheReplaced().completed();

    switches.open(starting, onTheSwitch);

    assertThat(switches.startingOn(switchStream)).contains(starting);
    assertThat(switches.beside()).isEmpty();
  }

  @Test
  @DisplayName("Should keep each switch whose call waits for its answer")
  void shouldKeepEachSwitchWhoseCallWaitsForItsAnswer() {
    var started = besideTheReplaced().completed().afterTheFirstMediaSegmentOf(switchStream);
    switches.open(started, onTheSwitch);

    switches.open(besideTheReplaced(), onTheSwitch);

    assertThat(switches.find(started.id())).contains(started);
  }

  @Test
  @DisplayName("Should forget an answered switch once its stream session stored its first segment")
  void shouldForgetAnAnsweredSwitchOnceItsStreamSessionStoredItsFirstSegment() {
    var starting = besideTheReplaced().completed();
    switches.open(starting, onTheSwitch);
    switches.answered(starting.id(), onTheSwitch);

    assertThat(switches.startingOn(switchStream)).isPresent();

    switches.storedFirstMediaSegment(switchStream, onTheSwitch);

    assertThat(switches.find(starting.id())).isEmpty();
  }

  @Test
  @DisplayName("Should keep an unanswered switch after its stream session stored its first segment")
  void shouldKeepAnUnansweredSwitchAfterItsStreamSessionStoredItsFirstSegment() {
    var starting = besideTheReplaced().completed();
    switches.open(starting, onTheSwitch);

    switches.storedFirstMediaSegment(switchStream, onTheSwitch);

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
    switches.open(starting, onTheSwitch);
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

    switches.continuedInSoftware(switchStream, continuation);
    switches.answered(starting.id(), onTheContinuation);

    assertThat(switches.startingOn(continued)).map(OpenTrackSwitch::id).contains(starting.id());

    switches.storedFirstMediaSegment(continued, onTheContinuation);

    assertThat(switches.find(starting.id())).isEmpty();
  }

  @Test
  @DisplayName("Should name the track of the switch whose return plays")
  void shouldNameTheTrackOfTheSwitchWhoseReturnPlays() {
    var returned = besideTheReplaced().completed().returnedTo(returning);

    switches.open(returned, onTheReturn);

    assertThat(switches.trackSwitchFailure(onTheReturn)).contains(SwitchedTrack.AUDIO);
    assertThat(switches.trackSwitchFailure(onTheReplaced)).isEmpty();
  }

  @Test
  @DisplayName("Should forget an answered return once another stream session plays")
  void shouldForgetAnAnsweredReturnOnceAnotherStreamSessionPlays() {
    var returned = besideTheReplaced().completed().returnedTo(returning);
    switches.open(returned, onTheReturn);
    switches.answered(returned.id(), onTheReturn);

    assertThat(switches.find(returned.id())).isPresent();

    switches.open(besideTheReplaced(), onTheReplaced);

    assertThat(switches.find(returned.id())).isEmpty();
  }

  @Test
  @DisplayName("Should change only the switch that it replaces")
  void shouldChangeOnlyTheSwitchThatItReplaces() {
    var starting = besideTheReplaced().completed();
    var beside = besideTheReplaced();
    switches.open(starting, onTheSwitch);
    switches.open(beside, onTheSwitch);

    switches.replace(beside.failedBeside());

    assertThat(switches.find(starting.id())).contains(starting);
    assertThat(switches.find(beside.id())).contains(beside.failedBeside());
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
        .replaced(replaced)
        .planned(
            PlannedStreamSession.builder()
                .registration(switchStream)
                .widestVideoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
                .softwareContinuation(Optional.empty())
                .playsWhenCopying(PlayingChoice.requested(VideoQuality.AUTO))
                .playsWhenEncoding(PlayingChoice.requested(VideoQuality.AUTO))
                .budgetUse(PlannedStreamSession.BudgetUse.SPENDS_NO_FORMAT_ATTEMPT)
                .build())
        .stage(
            OpenTrackSwitch.StartingBeside.builder()
                .replacedOutput(new FailedFormatAttempt.Copy())
                .heldBackFailure(Optional.empty())
                .streamSessionStatus(OpenTrackSwitch.StreamSessionStatus.STARTING)
                .build())
        .build();
  }
}
