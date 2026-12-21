package com.streamarr.server.graphql.mutation.streaming;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.streamarr.server.graphql.mutation.streaming.PlaybackSessionError.AudioRenditionNotFoundError;
import com.streamarr.server.graphql.mutation.streaming.SwitchPlaybackAudioTrackInput.AudioTrackSelection;
import com.streamarr.server.services.streaming.playbacksession.SwitchPlaybackAudioTrackCommand;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Audio Track Switch Input Tests")
class SwitchPlaybackAudioTrackInputTest {

  @Test
  @DisplayName("Should require a message and path when reporting an unknown rendition")
  void shouldRequireAMessageAndPathWhenReportingAnUnknownRendition() {
    assertThatNullPointerException()
        .isThrownBy(
            () -> new AudioRenditionNotFoundError(null, List.of("selection", "renditionName")));
    assertThatNullPointerException()
        .isThrownBy(() -> new AudioRenditionNotFoundError("Unknown rendition.", null));
  }

  @Test
  @DisplayName("Should omit the rendition name when the input or command is rendered")
  void shouldOmitTheRenditionNameWhenTheInputOrCommandIsRendered() {
    var name = "synthetic-rendition-name";
    var selection = new AudioTrackSelection(null, name);
    var input = SwitchPlaybackAudioTrackInput.builder().selection(selection);
    var command =
        SwitchPlaybackAudioTrackCommand.builder()
            .playbackSessionId(UUID.randomUUID())
            .streamSessionId(UUID.randomUUID())
            .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
            .position(Duration.ZERO)
            .audioRenditionName(name);

    assertThat(selection.toString()).doesNotContain(name);
    assertThat(input.toString()).doesNotContain(name);
    assertThat(input.build().toString()).doesNotContain(name);
    assertThat(command.toString()).doesNotContain(name);
    assertThat(command.build().toString()).doesNotContain(name);
  }
}
