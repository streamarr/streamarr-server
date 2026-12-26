package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackReportFixture.decidedPlaybackBuilder;
import static com.streamarr.server.fixtures.PlaybackReportFixture.videoCopyDecisionBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.InvalidProtocolBufferException;
import com.streamarr.playback.v1.DecidedPlaybackProto;
import com.streamarr.server.domain.streaming.VideoQuality;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Decided Playback Messages Tests")
class DecidedPlaybackMessagesTest {

  @ParameterizedTest
  @EnumSource(PlaybackFormatChange.class)
  @DisplayName("Should read back every value when a format change is stored")
  void shouldReadBackEveryValueWhenAFormatChangeIsStored(PlaybackFormatChange change)
      throws InvalidProtocolBufferException {
    var decided =
        DecidedPlayback.builder()
            .requestedChoice(VideoQuality.ORIGINAL)
            .playbackChoice(VideoQuality.AUTO)
            .formatChange(Optional.of(change))
            .decisions(
                List.of(
                    videoCopyDecisionBuilder().build(),
                    videoCopyDecisionBuilder().formatAttempt(2).build()))
            .build();

    assertThat(stored(decided)).isEqualTo(decided);
  }

  @ParameterizedTest
  @EnumSource(VideoQuality.class)
  @DisplayName("Should read back the playback choice when no format change is stored")
  void shouldReadBackThePlaybackChoiceWhenNoFormatChangeIsStored(VideoQuality choice)
      throws InvalidProtocolBufferException {
    var decided = decidedPlaybackBuilder().requestedChoice(choice).playbackChoice(choice).build();

    assertThat(stored(decided)).isEqualTo(decided);
  }

  private static DecidedPlayback stored(DecidedPlayback decided)
      throws InvalidProtocolBufferException {
    var bytes = DecidedPlaybackMessages.toMessage(decided).toByteArray();
    return DecidedPlaybackMessages.fromMessage(
        DecidedPlaybackProto.DecidedPlayback.parseFrom(bytes));
  }
}
