package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.STEREO;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.declaring;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.sessionWith;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.services.streaming.decision.VideoFormatConstraint;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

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

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = VideoFormatConstraint.class,
      names = {"COPY_OR_ENCODE", "ENCODE_ONLY"})
  @DisplayName(
      "Should start a finished resume without a free slot when the viewer resumes past the found"
          + " end")
  void shouldStartAFinishedResumeWithoutAFreeSlotWhenTheViewerResumesPastTheFoundEnd(
      VideoFormatConstraint constraint) {
    rig.transcodeExecutor().setAvailableSlots(0);
    rig.transcodeExecutor().setEncodeSlots(Map.of("h264", 0));

    var session =
        rig.createSession(
            statedLongerThanItsStreams(english("aac", STEREO))
                .videoFormatConstraint(constraint)
                .startPosition(Optional.of(FOUND_END.plusSeconds(5)))
                .foundMediaEnd(Optional.of(FOUND_END)));

    assertThat(session.isFinishedResume()).isTrue();
    assertThat(session.getMediaEnd()).isEqualTo(FOUND_END);
    assertThat(rig.transcodeExecutor().getStartedRequests()).isEmpty();
  }

  private static AudioSessionRig.SessionRequest.SessionRequestBuilder statedLongerThanItsStreams(
      StreamInfo.StreamInfoBuilder audio) {
    return sessionWith(audio.isDefault(true))
        .probe(defaultProbeBuilder().duration(STATED_DURATION))
        .declaration(declaring());
  }
}
