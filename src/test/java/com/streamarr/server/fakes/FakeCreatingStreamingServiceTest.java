package com.streamarr.server.fakes;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.StreamSession;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Fake Creating Streaming Service Tests")
class FakeCreatingStreamingServiceTest {

  private final FakeRuntimeStreamSessionRegistry registry = new FakeRuntimeStreamSessionRegistry();
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService(registry);
  private final StreamSession session = defaultSessionBuilder().build();
  private final UUID id = session.getStreamSessionId();

  @Test
  @DisplayName("Should fail the cleanup when the stream session starts just before its removal")
  void shouldFailTheCleanupWhenTheStreamSessionStartsJustBeforeItsRemoval() {
    streams.failNextDestroy(id);
    registry.beforeNextRemoval(() -> streams.startAgain(session));

    assertThatThrownBy(() -> streams.destroySession(session.getRegistration()))
        .hasMessage("Child cleanup failed");

    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep the failure for the next removal when the stream session leaves just before"
          + " this one")
  void shouldKeepTheFailureForTheNextRemovalWhenTheStreamSessionLeavesJustBeforeThisOne() {
    streams.addSession(session);
    streams.failNextDestroy(id);
    registry.beforeNextRemoval(() -> registry.remove(session.getRegistration()));

    assertThatCode(() -> streams.destroySession(session.getRegistration()))
        .doesNotThrowAnyException();

    streams.addSession(session);
    assertThatThrownBy(() -> streams.destroySession(session.getRegistration()))
        .hasMessage("Child cleanup failed");
  }
}
