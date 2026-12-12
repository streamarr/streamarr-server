package com.streamarr.server.domain.streaming;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Session Audio Delivery Tests")
class SessionAudioDeliveryTest {

  @Test
  @DisplayName(
      "Should refuse audio renditions when the renditions or the replacement audio tracks are"
          + " missing")
  void shouldRefuseAudioRenditionsWhenTheRenditionsOrTheReplacementAudioTracksAreMissing() {
    var withoutRenditions =
        SessionAudioDelivery.Renditions.builder()
            .defaultTrackStreamIndex(1)
            .replacementAudioTrackStreamIndexes(List.of());
    var withoutReplacementAudioTracks =
        SessionAudioDelivery.Renditions.builder()
            .defaultTrackStreamIndex(1)
            .renditions(List.of(new AudioRendition(1, AudioDecision.stereoAac())));

    assertThatNullPointerException()
        .isThrownBy(withoutRenditions::build)
        .withMessageContaining("renditions");
    assertThatNullPointerException()
        .isThrownBy(withoutReplacementAudioTracks::build)
        .withMessageContaining("replacementAudioTrackStreamIndexes");
  }

  @Test
  @DisplayName("Should refuse rendition lookup when the source or name is missing")
  void shouldRefuseRenditionLookupWhenTheSourceOrNameIsMissing() {
    var renditions =
        SessionAudioDelivery.Renditions.builder()
            .defaultTrackStreamIndex(1)
            .renditions(List.of(new AudioRendition(1, AudioDecision.stereoAac())))
            .replacementAudioTrackStreamIndexes(List.of())
            .build();

    assertThatNullPointerException()
        .isThrownBy(() -> renditions.audioGroupNames(null))
        .withMessageContaining("source");
    var source = defaultProbeBuilder().build();
    assertThatNullPointerException()
        .isThrownBy(() -> renditions.named(null, "French"))
        .withMessageContaining("source");
    assertThatNullPointerException()
        .isThrownBy(() -> renditions.named(source, null))
        .withMessageContaining("name");
  }

  @Test
  @DisplayName("Should refuse to list the replacement audio tracks when the source is missing")
  void shouldRefuseToListTheReplacementAudioTracksWhenTheSourceIsMissing() {
    var renditions =
        SessionAudioDelivery.Renditions.builder()
            .defaultTrackStreamIndex(1)
            .renditions(List.of(new AudioRendition(1, AudioDecision.stereoAac())))
            .replacementAudioTrackStreamIndexes(List.of(2))
            .build();

    assertThatNullPointerException()
        .isThrownBy(() -> renditions.replacementAudioTracks(null))
        .withMessageContaining("source");
  }
}
