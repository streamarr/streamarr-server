package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.AudioSessionRig.STEREO;
import static com.streamarr.server.services.streaming.AudioSessionRig.declaring;
import static com.streamarr.server.services.streaming.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.AudioSessionRig.sessionWith;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.StreamInfo;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * ADR 0107: a copy found where every source stream ended, before the duration that the container
 * states. No later stream session ends past that found end.
 */
@Tag("UnitTest")
@DisplayName("Found Media End Tests")
class FoundMediaEndTest {

  private static final Duration STATED_DURATION = Duration.ofHours(2);
  private static final Duration FOUND_END = Duration.ofSeconds(120);
  private static final Duration AUDIO_END = Duration.ofSeconds(105);
  private static final Duration END_OF_THE_LAST_AUDIO_SEGMENT = Duration.ofSeconds(108);

  private final AudioSessionRig rig = new AudioSessionRig();

  @Test
  @DisplayName(
      "Should end at the end of the copied audio when the audio track ends before the found end")
  void shouldEndAtTheEndOfTheCopiedAudioWhenTheAudioTrackEndsBeforeTheFoundEnd() {
    var session =
        rig.createSession(
            statedLongerThanItsStreams(english("aac", STEREO).endTime(Optional.of(AUDIO_END)))
                .foundMediaEnd(Optional.of(FOUND_END)));

    assertThat(session.getTranscodeDecision().defaultTrackAudio().mode()).isEqualTo(AudioMode.COPY);
    assertThat(session.getMediaEnd()).isEqualTo(END_OF_THE_LAST_AUDIO_SEGMENT);
  }

  @Test
  @DisplayName("Should end at the found end when the fixed end lies past it")
  void shouldEndAtTheFoundEndWhenTheFixedEndLiesPastIt() {
    var session =
        rig.createSession(
            statedLongerThanItsStreams(english("aac", STEREO))
                .fixedMediaEnd(Optional.of(STATED_DURATION))
                .foundMediaEnd(Optional.of(FOUND_END)));

    assertThat(session.getMediaEnd()).isEqualTo(FOUND_END);
  }

  @Test
  @DisplayName("Should end at the found end when the stream session chooses no earlier end")
  void shouldEndAtTheFoundEndWhenTheStreamSessionChoosesNoEarlierEnd() {
    var session =
        rig.createSession(
            statedLongerThanItsStreams(english("aac", STEREO))
                .foundMediaEnd(Optional.of(FOUND_END)));

    assertThat(session.getMediaEnd()).isEqualTo(FOUND_END);
  }

  @Test
  @DisplayName("Should start a finished resume when the viewer resumes past the found end")
  void shouldStartAFinishedResumeWhenTheViewerResumesPastTheFoundEnd() {
    var session =
        rig.createSession(
            statedLongerThanItsStreams(english("aac", STEREO))
                .startPosition(Optional.of(FOUND_END.plusSeconds(5)))
                .foundMediaEnd(Optional.of(FOUND_END)));

    assertThat(session.isFinishedResume()).isTrue();
  }

  private static AudioSessionRig.SessionRequest.SessionRequestBuilder statedLongerThanItsStreams(
      StreamInfo.StreamInfoBuilder audio) {
    return sessionWith(audio.isDefault(true))
        .probe(defaultProbeBuilder().duration(STATED_DURATION))
        .declaration(declaring());
  }
}
