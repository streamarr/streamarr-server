package com.streamarr.server.services.streaming;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Stream Request URL Tests")
class StreamRequestUrlTest {

  @Test
  @DisplayName("Should leave the signed decisions out when a stream request URL is rendered")
  void shouldLeaveTheSignedDecisionsOutWhenAStreamRequestUrlIsRendered() {
    var streamSessionId = UUID.randomUUID();
    var playbackSessionId = UUID.randomUUID().toString();

    var rendered =
        new StreamRequestUrl(
                streamSessionId, "signed-decisions-sentinel", Optional.of(playbackSessionId))
            .toString();

    assertThat(rendered)
        .doesNotContain("signed-decisions-sentinel")
        .contains(streamSessionId.toString(), playbackSessionId);
  }
}
