package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.Registrations.reg;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.SegmentRequest;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Variant Switch State Tests")
class VariantSwitchStateTest {

  private final StreamSessionRegistration registration = reg(UUID.randomUUID());

  @Test
  @DisplayName(
      "Should complete the switch with its first request's delivery when another request continues the switch")
  void shouldCompleteTheSwitchWithItsFirstRequestsDeliveryWhenAnotherRequestContinuesTheSwitch() {
    var first =
        request().variantLabel("1080p").segmentName("1080p/segment4.m4s").arrival(10).build();
    var next =
        request().variantLabel("1080p").segmentName("1080p/segment5.m4s").arrival(12).build();

    var continued = VariantSwitchState.firstRequest(first).requested(next);

    assertThat(continued.startsSwitch()).isFalse();
    assertThat(continued.latestRequest()).isEqualTo(next);
    assertThat(continued.delivered(first).flatMap(VariantSwitchState::playingLabel))
        .contains("1080p");
  }

  @Test
  @DisplayName("Should accept only deliveries from this switch when returning to a variant")
  void shouldAcceptOnlyDeliveriesFromThisSwitchWhenReturningToAVariant() {
    var low = request().variantLabel("480p").segmentName("480p/segment2.m4s").arrival(1).build();
    var abandoned =
        request().variantLabel("1080p").segmentName("1080p/segment3.m4s").arrival(2).build();
    var back = request().variantLabel("480p").segmentName("480p/segment3.m4s").arrival(3).build();
    var current =
        request().variantLabel("1080p").segmentName("1080p/segment4.m4s").arrival(4).build();
    var next = request().variantLabel("1080p").segmentName("1080p/segment5.m4s").arrival(5).build();
    var playing = VariantSwitchState.firstRequest(low).delivered(low).orElseThrow();
    var returned = playing.requested(abandoned).requested(back).requested(current).requested(next);

    assertThat(returned.playingLabel()).contains("480p");
    assertThat(returned.delivered(abandoned)).isEmpty();
    var other = request().variantLabel("720p").segmentName("720p/segment5.m4s").arrival(6).build();
    assertThat(returned.delivered(other)).isEmpty();

    var switched = returned.delivered(current).orElseThrow();
    assertThat(switched.playingLabel()).contains("1080p");
    assertThat(switched.latestRequest()).isEqualTo(next);
    assertThat(switched.delivered(current)).contains(switched);
  }

  private SegmentRequest.SegmentRequestBuilder request() {
    return SegmentRequest.builder().registration(registration);
  }
}
