package com.streamarr.server.graphql.mutation.streaming;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.streaming.SwitchPlaybackAudioTrackCommand;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Audio Track Switch Input Tests")
class SwitchPlaybackAudioTrackInputTest {

  @Test
  @DisplayName("Should omit the rendition name when the input or command is rendered")
  void shouldOmitTheRenditionNameWhenTheInputOrCommandIsRendered() {
    var name = "synthetic-rendition-name";
    var input = SwitchPlaybackAudioTrackInput.builder().audioRenditionName(name);
    var command =
        SwitchPlaybackAudioTrackCommand.builder()
            .playbackSessionId(UUID.randomUUID())
            .streamSessionId(UUID.randomUUID())
            .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
            .position(Duration.ZERO)
            .audioRenditionName(name);

    assertThat(input.toString()).doesNotContain(name);
    assertThat(input.build().toString()).doesNotContain(name);
    assertThat(command.toString()).doesNotContain(name);
    assertThat(command.build().toString()).doesNotContain(name);
  }
}
