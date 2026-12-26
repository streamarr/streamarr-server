package com.streamarr.server.services.streaming.playbacksession;

import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Track Switch Request Tests")
class TrackSwitchRequestTest {

  private static final TrackSwitchId ID = TrackSwitchId.random();
  private static final UUID PLAYING = UUID.randomUUID();
  private static final StreamSessionRegistration NEXT =
      StreamSessionRegistration.forNewStreamSession();
  private static final TrackSwitchRequest.StartAnswer NO_ANSWER = null;

  @Test
  @DisplayName("Should reject an audio request when a part of it is missing")
  void shouldRejectAudioRequestWhenPartOfItIsMissing() {
    var second = new SwitchPlaybackAudioTrackCommand.AtPosition(1);
    List<CopiedAudioEnd> none = List.of();
    Optional<TrackSwitchRequest.StartAnswer> notAsked = Optional.empty();
    var request =
        new TrackSwitchRequest.Audio(ID, PLAYING, second, Duration.ZERO, none, NEXT, notAsked);

    assertThatNullPointerException()
        .isThrownBy(() ->
            new TrackSwitchRequest.Audio(ID, PLAYING, second, Duration.ZERO, none, null, notAsked));
    assertThatNullPointerException()
        .isThrownBy(() ->
            new TrackSwitchRequest.Audio(ID, PLAYING, second, Duration.ZERO, none, NEXT, null));
    assertThatNullPointerException().isThrownBy(() -> request.with(NO_ANSWER));
  }

  @Test
  @DisplayName("Should reject a subtitle request when a part of it is missing")
  void shouldRejectSubtitleRequestWhenPartOfItIsMissing() {
    var off = new ChosenTrack.Subtitle(new SubtitleTrackChoice.Off(), Duration.ZERO);
    Optional<TrackSwitchRequest.StartAnswer> notAsked = Optional.empty();
    var request = new TrackSwitchRequest.Subtitle(ID, PLAYING, off, NEXT, notAsked);

    assertThatNullPointerException()
        .isThrownBy(() -> new TrackSwitchRequest.Subtitle(ID, PLAYING, off, null, notAsked));
    assertThatNullPointerException()
        .isThrownBy(() -> new TrackSwitchRequest.Subtitle(ID, PLAYING, off, NEXT, null));
    assertThatNullPointerException().isThrownBy(() -> request.with(NO_ANSWER));
  }
}
