package com.streamarr.server.services.streaming.delivery;

import static com.streamarr.server.fixtures.Registrations.reg;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.services.streaming.events.RequestedVariantChangedEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Audio Rendition Wake Listener Tests")
class AudioRenditionWakeListenerTest {

  private static final Duration NO_WAIT = Duration.ZERO;
  private static final Duration BOUNDED_WAIT = Duration.ofSeconds(5);

  private final HeldSegmentRequests heldRequests =
      new HeldSegmentRequests(new SimpleMeterRegistry());
  private final AudioRenditionWakeListener listener = new AudioRenditionWakeListener(heldRequests);
  private final UUID sessionId = UUID.randomUUID();

  @Test
  @DisplayName(
      "Should wake every audio rendition request of the stream session, and no video request or"
          + " other stream session's request, when the session's requested variant changes")
  void shouldWakeOnlyTheStreamSessionsAudioRenditionRequestsWhenItsRequestedVariantChanges()
      throws Exception {
    var firstTrack = heldRequests.nextAudioRenditionWake(reg(sessionId), 1);
    var secondTrack = heldRequests.nextAudioRenditionWake(reg(sessionId), 2);
    var video = heldRequests.nextWake(reg(sessionId), "720p");
    var otherSession = heldRequests.nextAudioRenditionWake(reg(UUID.randomUUID()), 2);

    listener.onRequestedVariantChanged(new RequestedVariantChangedEvent(reg(sessionId)));

    assertThat(firstTrack.await(BOUNDED_WAIT)).isTrue();
    assertThat(secondTrack.await(BOUNDED_WAIT)).isTrue();
    assertThat(video.await(NO_WAIT)).isFalse();
    assertThat(otherSession.await(NO_WAIT)).isFalse();
  }

  @Test
  @DisplayName(
      "Should reject missing held requests or a missing event when the audio rendition wake"
          + " listener is used")
  void shouldRejectMissingHeldRequestsOrAMissingEventWhenTheListenerIsUsed() {
    assertThatThrownBy(() -> new AudioRenditionWakeListener(null))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("heldRequests");
    assertThatThrownBy(() -> listener.onRequestedVariantChanged(null))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("event");
  }
}
