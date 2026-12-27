package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.playbackAuthorityFor;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Create Stream Session Command Tests")
class CreateStreamSessionCommandTest {

  @Test
  @DisplayName("Should refuse a decision when the source or worker evidence is missing")
  void shouldRefuseADecisionWhenTheSourceOrWorkerEvidenceIsMissing() {
    var command = createStreamSessionCommandBuilder(UUID.randomUUID(), UUID.randomUUID()).build();
    var source = defaultProbeBuilder().build();

    assertThatNullPointerException()
        .isThrownBy(() -> command.decisionFor(null, List.of()))
        .withMessageContaining("probe");
    assertThatNullPointerException()
        .isThrownBy(() -> command.decisionFor(source, null))
        .withMessageContaining("workers");
  }

  @Test
  @DisplayName("Should refuse a command when it carries no capability declaration")
  void shouldRefuseACommandWhenItCarriesNoCapabilityDeclaration() {
    var command =
        CreateStreamSessionCommand.builder()
            .networkRoute(NetworkRoute.INTERNET)
            .playbackSessionId(UUID.randomUUID())
            .registration(StreamSessionRegistration.forNewStreamSession())
            .mediaFileId(UUID.randomUUID())
            .identity(identityFor(playbackAuthorityFor(UUID.randomUUID())))
            .options(StreamingOptions.builder().quality(VideoQuality.AUTO).build());

    assertThatThrownBy(command::build)
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("capabilityDeclaration");
  }
}
