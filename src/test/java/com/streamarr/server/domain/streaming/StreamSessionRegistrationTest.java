package com.streamarr.server.domain.streaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Stream Session Registration Tests")
class StreamSessionRegistrationTest {

  @Test
  @DisplayName("Should name no other stream session when a new stream session starts")
  void shouldNameNoOtherStreamSessionWhenANewStreamSessionStarts() {
    var registration = StreamSessionRegistration.forNewStreamSession();

    var other = StreamSessionRegistration.forNewStreamSession();

    assertThat(registration.streamSessionId()).isNotEqualTo(other.streamSessionId());
    assertThat(registration.id()).isNotEqualTo(other.id());
  }

  @Test
  @DisplayName("Should get an identifier of its own when a stream session starts")
  void shouldGetAnIdentifierOfItsOwnWhenAStreamSessionStarts() {
    var streamSessionId = UUID.randomUUID();

    var registration = StreamSessionRegistration.forStartOf(streamSessionId);

    assertThat(registration.streamSessionId()).isEqualTo(streamSessionId);
    assertThat(registration.id()).isNotEqualTo(streamSessionId);
  }

  @Test
  @DisplayName("Should differ from the earlier registration when a stream session starts again")
  void shouldDifferFromTheEarlierRegistrationWhenAStreamSessionStartsAgain() {
    var streamSessionId = UUID.randomUUID();
    var earlier = StreamSessionRegistration.forStartOf(streamSessionId);

    var restarted = StreamSessionRegistration.forStartOf(streamSessionId);

    assertThat(restarted).isNotEqualTo(earlier);
    assertThat(restarted.streamSessionId()).isEqualTo(earlier.streamSessionId());
  }

  @Test
  @DisplayName(
      "Should reject a registration when it takes the stream session's identifier as its own")
  void shouldRejectARegistrationWhenItTakesTheStreamSessionsIdentifierAsItsOwn() {
    var streamSessionId = UUID.randomUUID();

    assertThatIllegalArgumentException()
        .isThrownBy(() -> new StreamSessionRegistration(streamSessionId, streamSessionId));
  }

  @Test
  @DisplayName("Should print both identifiers when it appears in a message")
  void shouldPrintBothIdentifiersWhenItAppearsInAMessage() {
    var registration = StreamSessionRegistration.forStartOf(UUID.randomUUID());

    assertThat(registration)
        .asString()
        .contains(registration.streamSessionId().toString(), registration.id().toString());
  }
}
