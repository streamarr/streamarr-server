package com.streamarr.server.services.streaming.decision;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Transcode Decision Request Tests")
class TranscodeDecisionRequestTest {

  private final TranscodeDecisionRequest request =
      TranscodeDecisionRequest.builder()
          .source(defaultProbeBuilder().build())
          .capabilityDeclaration(
              ClientCapabilityDeclarationFixture.defaultDeclarationBuilder().build())
          .encodableVideoCodecFamilies(Set.of("h264"))
          .build();

  @Test
  @DisplayName("Should refuse to bound a media end when no end was chosen")
  void shouldRefuseToBoundAMediaEndWhenNoEndWasChosen() {
    assertThatThrownBy(() -> request.noLaterThanTheFoundEnd(null))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("chosen");
  }

  @Test
  @DisplayName("Should refuse to say whether an encode may start when no codec family is named")
  void shouldRefuseToSayWhetherAnEncodeMayStartWhenNoCodecFamilyIsNamed() {
    assertThatThrownBy(() -> request.mayEncode(null, EncodeFormat.SDR_8_BIT))
        .isInstanceOf(NullPointerException.class);
  }

  @Test
  @DisplayName("Should refuse to say whether an encode may start when no format is named")
  void shouldRefuseToSayWhetherAnEncodeMayStartWhenNoFormatIsNamed() {
    assertThatThrownBy(() -> request.mayEncode("h264", null))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("format");
  }
}
