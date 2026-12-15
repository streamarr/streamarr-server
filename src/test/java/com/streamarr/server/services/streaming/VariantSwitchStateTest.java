package com.streamarr.server.services.streaming;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Variant Switch State Tests")
class VariantSwitchStateTest {

  private final UUID sessionId = UUID.randomUUID();

  @Test
  @DisplayName("Should keep the first arrival when another request continues the same switch")
  void shouldKeepTheFirstArrivalWhenAnotherRequestContinuesTheSameSwitch() {
    var first = request("1080p", 4, 10);
    var next = request("1080p", 5, 12);

    var start = VariantSwitchState.firstRequest(first);
    var continued = start.requested(next);

    assertThat(start.startsSwitch()).isTrue();
    assertThat(continued.startsSwitch()).isFalse();
    assertThat(continued.latestRequest()).isEqualTo(next);
    assertThat(continued.switchArrival()).isEqualTo(10);
    assertThat(continued.playingLabel()).isEmpty();
  }

  @Test
  @DisplayName("Should accept only deliveries from this switch when returning to a variant")
  void shouldAcceptOnlyDeliveriesFromThisSwitchWhenReturningToAVariant() {
    var low = request("480p", 2, 1);
    var abandoned = request("1080p", 3, 2);
    var back = request("480p", 3, 3);
    var current = request("1080p", 4, 4);
    var next = request("1080p", 5, 5);
    var playing = VariantSwitchState.firstRequest(low).delivered(low).orElseThrow();
    var returned = playing.requested(abandoned).requested(back).requested(current).requested(next);

    assertThat(returned.playingLabel()).contains("480p");
    assertThat(returned.delivered(abandoned)).isEmpty();
    assertThat(returned.delivered(request("720p", 5, 6))).isEmpty();

    var switched = returned.delivered(current).orElseThrow();
    assertThat(switched.playingLabel()).contains("1080p");
    assertThat(switched.latestRequest()).isEqualTo(next);
    assertThat(switched.delivered(current)).contains(switched);
  }

  private SegmentRequest request(String label, int index, long arrival) {
    return SegmentRequest.builder()
        .sessionId(sessionId)
        .variantLabel(label)
        .segmentName(label + "/segment" + index + ".m4s")
        .arrival(arrival)
        .build();
  }
}
