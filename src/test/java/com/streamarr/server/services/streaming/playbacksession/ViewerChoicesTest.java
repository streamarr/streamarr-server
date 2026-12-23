package com.streamarr.server.services.streaming.playbacksession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Viewer Choices Tests")
class ViewerChoicesTest {
  private static final Duration START = Duration.ofMinutes(5);
  private static final Duration SWITCH_POSITION = Duration.ofMinutes(12);
  private static final SubtitleTrackChoice ENGLISH = new SubtitleTrackChoice.AtPosition(0);
  private static final SubtitleTrackChoice FRENCH = new SubtitleTrackChoice.AtPosition(1);

  private final ViewerChoices starting = ViewerChoices.startingOn(ENGLISH, Optional.of(START));

  @Test
  @DisplayName("Should require all choices when creating playback without a confirmed rendition")
  void shouldRequireAllChoicesWhenCreatingPlaybackWithoutAConfirmedRendition() {
    var audio = OptionalInt.empty();
    var start = Optional.of(START);

    assertThatNullPointerException().isThrownBy(() -> new ViewerChoices(null, ENGLISH, start));
    assertThatNullPointerException().isThrownBy(() -> new ViewerChoices(audio, null, start));
    assertThatNullPointerException().isThrownBy(() -> new ViewerChoices(audio, ENGLISH, null));
  }

  @Test
  @DisplayName("Should keep a later copy when the rendition of that track fails")
  void shouldKeepALaterCopyWhenTheRenditionOfThatTrackFails() {
    var rendition = new AudioRendition(2, AudioDecision.stereoAac());
    var failed = new ChosenTrack.Audio(1, SWITCH_POSITION, Optional.of(rendition));
    var copy = starting.withAudioTrack(1, SWITCH_POSITION);

    assertThat(copy.withoutTheTrackOf(failed, starting)).isEmpty();
  }

  @Test
  @DisplayName("Should leave the audio track to the stream session when a playback session starts")
  void shouldLeaveTheAudioTrackToTheStreamSessionWhenAPlaybackSessionStarts() {
    assertThat(starting)
        .isEqualTo(new ViewerChoices(OptionalInt.empty(), ENGLISH, Optional.of(START)));
  }

  @Test
  @DisplayName(
      "Should start later format attempts at the switch position when the subtitle track switches")
  void shouldStartLaterFormatAttemptsAtTheSwitchPositionWhenTheSubtitleTrackSwitches() {
    var switched = starting.withAudioTrack(2).withSubtitleTrack(FRENCH, SWITCH_POSITION);

    assertThat(switched)
        .isEqualTo(new ViewerChoices(OptionalInt.of(2), FRENCH, Optional.of(SWITCH_POSITION)));
  }

  @Test
  @DisplayName(
      "Should start later format attempts at the switch position when the audio track switches")
  void shouldStartLaterFormatAttemptsAtTheSwitchPositionWhenTheAudioTrackSwitches() {
    var switched = starting.withAudioTrack(1, SWITCH_POSITION);

    assertThat(switched)
        .isEqualTo(new ViewerChoices(OptionalInt.of(1), ENGLISH, Optional.of(SWITCH_POSITION)));
  }

  @Test
  @DisplayName("Should keep the start position when the stream session already plays the subtitle")
  void shouldKeepTheStartPositionWhenTheStreamSessionAlreadyPlaysTheSubtitle() {
    var switched = starting.withSubtitleTrack(new SubtitleTrackChoice.Off());

    assertThat(switched)
        .isEqualTo(
            new ViewerChoices(
                OptionalInt.empty(), new SubtitleTrackChoice.Off(), Optional.of(START)));
  }

  @Test
  @DisplayName("Should keep the start position when the stream session already plays the audio")
  void shouldKeepTheStartPositionWhenTheStreamSessionAlreadyPlaysTheAudio() {
    var switched = starting.withAudioTrack(3);

    assertThat(switched)
        .isEqualTo(new ViewerChoices(OptionalInt.of(3), ENGLISH, Optional.of(START)));
  }

  @Test
  @DisplayName("Should keep every track when later format attempts start at another position")
  void shouldKeepEveryTrackWhenLaterFormatAttemptsStartAtAnotherPosition() {
    var moved = starting.withAudioTrack(1).startingAt(SWITCH_POSITION);

    assertThat(moved)
        .isEqualTo(new ViewerChoices(OptionalInt.of(1), ENGLISH, Optional.of(SWITCH_POSITION)));
  }

  @Test
  @DisplayName("Should keep every track when playback moved from the start position")
  void shouldKeepEveryTrackWhenPlaybackMovedFromTheStartPosition() {
    var moved = starting.withAudioTrack(1).withoutStartPosition();

    assertThat(moved).isEqualTo(new ViewerChoices(OptionalInt.of(1), ENGLISH, Optional.empty()));
  }

  @Test
  @DisplayName("Should put back the earlier audio track when an audio switch fails")
  void shouldPutBackTheEarlierAudioTrackWhenAnAudioSwitchFails() {
    var earlier = starting.withAudioTrack(1);
    var track = new ChosenTrack.Audio(2, SWITCH_POSITION);
    var switched = earlier.withAudioTrack(track.trackPosition(), track.position());

    assertThat(switched.withoutTheTrackOf(track, earlier))
        .contains(new ViewerChoices(OptionalInt.of(1), ENGLISH, Optional.of(SWITCH_POSITION)));
  }

  @Test
  @DisplayName("Should put back the earlier subtitle choice when a subtitle switch fails")
  void shouldPutBackTheEarlierSubtitleChoiceWhenASubtitleSwitchFails() {
    var track = new ChosenTrack.Subtitle(FRENCH, SWITCH_POSITION);
    var switched = starting.withSubtitleTrack(track.choice(), track.position());

    assertThat(switched.withoutTheTrackOf(track, starting))
        .contains(new ViewerChoices(OptionalInt.empty(), ENGLISH, Optional.of(SWITCH_POSITION)));
  }

  @Test
  @DisplayName(
      "Should keep the audio track that the viewer chose since when a subtitle switch fails")
  void shouldKeepTheAudioTrackThatTheViewerChoseSinceWhenASubtitleSwitchFails() {
    var track = new ChosenTrack.Subtitle(FRENCH, SWITCH_POSITION);
    var switched = starting.withSubtitleTrack(track.choice(), track.position()).withAudioTrack(4);

    assertThat(switched.withoutTheTrackOf(track, starting))
        .contains(new ViewerChoices(OptionalInt.of(4), ENGLISH, Optional.of(SWITCH_POSITION)));
  }

  @Test
  @DisplayName(
      "Should keep the subtitle choice that the viewer made since when an audio switch fails")
  void shouldKeepTheSubtitleChoiceThatTheViewerMadeSinceWhenAnAudioSwitchFails() {
    var track = new ChosenTrack.Audio(2, SWITCH_POSITION);
    var switched =
        starting.withAudioTrack(track.trackPosition(), track.position()).withSubtitleTrack(FRENCH);

    assertThat(switched.withoutTheTrackOf(track, starting))
        .contains(new ViewerChoices(OptionalInt.empty(), FRENCH, Optional.of(SWITCH_POSITION)));
  }

  @Test
  @DisplayName("Should change nothing when the viewer chose another audio track since the switch")
  void shouldChangeNothingWhenTheViewerChoseAnotherAudioTrackSinceTheSwitch() {
    var track = new ChosenTrack.Audio(2, SWITCH_POSITION);
    var chosenAgain =
        starting.withAudioTrack(track.trackPosition(), track.position()).withAudioTrack(3);

    assertThat(chosenAgain.withoutTheTrackOf(track, starting)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should change nothing when the viewer made another subtitle choice since the switch")
  void shouldChangeNothingWhenTheViewerMadeAnotherSubtitleChoiceSinceTheSwitch() {
    var track = new ChosenTrack.Subtitle(FRENCH, SWITCH_POSITION);
    var chosenAgain =
        starting
            .withSubtitleTrack(track.choice(), track.position())
            .withSubtitleTrack(new SubtitleTrackChoice.Off());

    assertThat(chosenAgain.withoutTheTrackOf(track, starting)).isEmpty();
  }
}
