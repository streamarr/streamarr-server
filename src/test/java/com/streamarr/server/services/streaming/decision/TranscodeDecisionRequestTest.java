package com.streamarr.server.services.streaming.decision;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Transcode Decision Request Tests")
class TranscodeDecisionRequestTest {

  @Test
  @DisplayName("Should refuse to bound a media end when no end was chosen")
  void shouldRefuseToBoundAMediaEndWhenNoEndWasChosen() {
    var request =
        TranscodeDecisionRequest.builder()
            .source(defaultProbeBuilder().build())
            .capabilityDeclaration(
                ClientCapabilityDeclarationFixture.defaultDeclarationBuilder().build())
            .encodableVideoCodecFamilies(Set.of("h264"))
            .build();

    assertThatThrownBy(() -> request.noLaterThanTheFoundEnd(null))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("chosen");
  }
}
