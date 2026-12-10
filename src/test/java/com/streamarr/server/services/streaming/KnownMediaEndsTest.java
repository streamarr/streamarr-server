package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamSession;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Known Media Ends Tests")
class KnownMediaEndsTest {
  private static final Duration CHOSEN_END = Duration.ofSeconds(118);
  private static final Duration OTHER_CHOSEN_END = Duration.ofSeconds(121);
  private static final Duration FOUND_END = Duration.ofSeconds(96);
  private static final Duration EARLIER_FOUND_END = Duration.ofSeconds(90);
  private static final Duration EARLIER_CHOSEN_END = Duration.ofSeconds(84);
  private static final int ENGLISH = 0;
  private static final int FRENCH = 1;
  private static final MediaProbe ENGLISH_AND_FRENCH =
      defaultProbeBuilder()
          .duration(Duration.ofSeconds(130))
          .streams(
              List.of(
                  audioStreamBuilder("ac3").index(1).language(Optional.of("eng")).build(),
                  audioStreamBuilder("ac3").index(2).language(Optional.of("fre")).build()))
          .build();

  private static final KnownMediaEnds CHOSEN_ONLY =
      new KnownMediaEnds(Optional.of(CHOSEN_END), Optional.empty());
  private static final KnownMediaEnds BOTH =
      new KnownMediaEnds(Optional.of(CHOSEN_END), Optional.of(EARLIER_FOUND_END));

  @Test
  @DisplayName("Should know no end when a playback session starts")
  void shouldKnowNoEndWhenAPlaybackSessionStarts() {
    assertThat(KnownMediaEnds.none())
        .isEqualTo(new KnownMediaEnds(Optional.empty(), Optional.empty()));
  }

  @Test
  @DisplayName("Should fix the found end when the chosen end lies past it")
  void shouldFixTheFoundEndWhenTheChosenEndLiesPastIt() {
    assertThat(BOTH.fixedMediaEnd()).contains(EARLIER_FOUND_END);
  }

  @Test
  @DisplayName("Should fix the chosen end when it lies before the found end")
  void shouldFixTheChosenEndWhenItLiesBeforeTheFoundEnd() {
    var ends = new KnownMediaEnds(Optional.of(EARLIER_CHOSEN_END), Optional.of(FOUND_END));

    assertThat(ends.fixedMediaEnd()).contains(EARLIER_CHOSEN_END);
  }

  @Test
  @DisplayName("Should fix the chosen end when no end was found")
  void shouldFixTheChosenEndWhenNoEndWasFound() {
    assertThat(CHOSEN_ONLY.fixedMediaEnd()).contains(CHOSEN_END);
  }

  @Test
  @DisplayName("Should fix the found end when no end is chosen")
  void shouldFixTheFoundEndWhenNoEndIsChosen() {
    var ends = new KnownMediaEnds(Optional.empty(), Optional.of(FOUND_END));

    assertThat(ends.fixedMediaEnd()).contains(FOUND_END);
  }

  @Test
  @DisplayName("Should fix no end when no end is known")
  void shouldFixNoEndWhenNoEndIsKnown() {
    assertThat(KnownMediaEnds.none().fixedMediaEnd()).isEmpty();
  }

  @Test
  @DisplayName("Should take the end that a stream session fixed when it becomes current")
  void shouldTakeTheEndThatAStreamSessionFixedWhenItBecomesCurrent() {
    var current = sessionEndingAt(OTHER_CHOSEN_END);

    assertThat(BOTH.withTheChosenEndOf(current))
        .isEqualTo(
            new KnownMediaEnds(Optional.of(OTHER_CHOSEN_END), Optional.of(EARLIER_FOUND_END)));
  }

  @Test
  @DisplayName("Should take the end of a failed stream session when no end is chosen")
  void shouldTakeTheEndOfAFailedStreamSessionWhenNoEndIsChosen() {
    var failed = sessionEndingAt(OTHER_CHOSEN_END);

    assertThat(KnownMediaEnds.none().orTheChosenEndOf(failed))
        .isEqualTo(new KnownMediaEnds(Optional.of(OTHER_CHOSEN_END), Optional.empty()));
  }

  @Test
  @DisplayName("Should keep the chosen end when a failed stream session fixed another end")
  void shouldKeepTheChosenEndWhenAFailedStreamSessionFixedAnotherEnd() {
    var failed = sessionEndingAt(OTHER_CHOSEN_END);

    assertThat(CHOSEN_ONLY.orTheChosenEndOf(failed)).isEqualTo(CHOSEN_ONLY);
  }

  @Test
  @DisplayName("Should find the end when a copy ran short after every source stream ended")
  void shouldFindTheEndWhenACopyRanShortAfterEverySourceStreamEnded() {
    var replaced = copyThatRanShort(true);

    assertThat(CHOSEN_ONLY.withEndsFoundBy(replaced))
        .isEqualTo(new KnownMediaEnds(Optional.of(CHOSEN_END), Optional.of(FOUND_END)));
  }

  @Test
  @DisplayName("Should keep the earlier found end when a copy ran short while a stream had media")
  void shouldKeepTheEarlierFoundEndWhenACopyRanShortWhileAStreamHadMedia() {
    var replaced = copyThatRanShort(false);

    assertThat(BOTH.withEndsFoundBy(replaced)).isEqualTo(BOTH);
  }

  @Test
  @DisplayName(
      "Should keep the earlier found end when the replaced stream session did not run short")
  void shouldKeepTheEarlierFoundEndWhenTheReplacedStreamSessionDidNotRunShort() {
    var replaced = sessionEndingAt(OTHER_CHOSEN_END);

    assertThat(BOTH.withEndsFoundBy(replaced)).isEqualTo(BOTH);
  }

  @Test
  @DisplayName("Should find no end when the replaced stream session resumed past the media end")
  void shouldFindNoEndWhenTheReplacedStreamSessionResumedPastTheMediaEnd() {
    assertThat(CHOSEN_ONLY.withEndsFoundBy(finishedResume())).isEqualTo(CHOSEN_ONLY);
  }

  @Test
  @DisplayName("Should bound another audio track by the found end alone when the audio switches")
  void shouldBoundAnotherAudioTrackByTheFoundEndAloneWhenTheAudioSwitches() {
    assertThat(BOTH.forAnotherAudioTrack())
        .isEqualTo(
            new KnownMediaEnds(Optional.of(EARLIER_FOUND_END), Optional.of(EARLIER_FOUND_END)));
  }

  @Test
  @DisplayName("Should leave another audio track's end to its stream session when no end was found")
  void shouldLeaveAnotherAudioTracksEndToItsStreamSessionWhenNoEndWasFound() {
    assertThat(CHOSEN_ONLY.forAnotherAudioTrack()).isEqualTo(KnownMediaEnds.none());
  }

  @Test
  @DisplayName("Should keep the stream session's end when the rendition audio track is its own")
  void shouldKeepTheStreamSessionsEndWhenTheRenditionAudioTrackIsItsOwn() {
    var playing =
        defaultSessionBuilder()
            .mediaProbe(ENGLISH_AND_FRENCH)
            .fixedMediaEnd(Optional.of(OTHER_CHOSEN_END))
            .build();

    assertThat(BOTH.forTheRenditionAudioTrack(playing, ENGLISH))
        .isEqualTo(
            new KnownMediaEnds(Optional.of(OTHER_CHOSEN_END), Optional.of(EARLIER_FOUND_END)));
  }

  @Test
  @DisplayName(
      "Should leave the end to a later stream session when the rendition audio track is another")
  void shouldLeaveTheEndToALaterStreamSessionWhenTheRenditionAudioTrackIsAnother() {
    var playing =
        defaultSessionBuilder()
            .mediaProbe(ENGLISH_AND_FRENCH)
            .fixedMediaEnd(Optional.of(OTHER_CHOSEN_END))
            .build();

    assertThat(BOTH.forTheRenditionAudioTrack(playing, FRENCH))
        .isEqualTo(new KnownMediaEnds(Optional.empty(), Optional.of(EARLIER_FOUND_END)));
  }

  @Test
  @DisplayName(
      "Should keep the found end when a failed audio switch takes back the earlier chosen end")
  void shouldKeepTheFoundEndWhenAFailedAudioSwitchTakesBackTheEarlierChosenEnd() {
    var afterTheSwitch = new KnownMediaEnds(Optional.of(FOUND_END), Optional.of(FOUND_END));

    assertThat(afterTheSwitch.backToTheChosenEndOf(BOTH))
        .isEqualTo(new KnownMediaEnds(Optional.of(CHOSEN_END), Optional.of(FOUND_END)));
  }

  private static StreamSession sessionEndingAt(Duration end) {
    return defaultSessionBuilder().fixedMediaEnd(Optional.of(end)).build();
  }

  private static StreamSession finishedResume() {
    return defaultSessionBuilder()
        .fixedMediaEnd(Optional.of(OTHER_CHOSEN_END))
        .startPosition(OTHER_CHOSEN_END.plusSeconds(4))
        .build();
  }

  private static StreamSession copyThatRanShort(boolean everySourceStreamEnded) {
    var copy = defaultSessionBuilder().build();
    assertThat(copy.tryMarkShortCopy(new ShortCopy(47, FOUND_END, everySourceStreamEnded)))
        .isTrue();
    return copy;
  }
}
