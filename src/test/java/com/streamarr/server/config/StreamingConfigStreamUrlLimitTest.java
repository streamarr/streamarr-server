package com.streamarr.server.config;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.support.TokenTestSupport.tokenProperties;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.config.security.TokenCryptoConfig;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionActivity;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.signed.SignedDecisionsService;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.util.unit.DataSize;

@Tag("UnitTest")
@DisplayName("Streaming Config Stream URL Limit Tests")
class StreamingConfigStreamUrlLimitTest {

  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final ServerProperties serverProperties = new ServerProperties();
  private final AtomicReference<PlaybackSessionService> service = new AtomicReference<>();
  // What each change of a playback session showed while the service published it.
  private final List<Optional<PlaybackSessionActivity>> observedActivity = new ArrayList<>();

  @Test
  @DisplayName(
      "Should refuse the start before any listener sees it ready when the stream session's stream"
          + " URLs exceed the server's request header size limit")
  void
      shouldRefuseTheStartBeforeAnyListenerSeesItReadyWhenTheStreamSessionsStreamUrlsExceedTheServersRequestHeaderSizeLimit() {
    serverProperties.setMaxHttpRequestHeaderSize(DataSize.ofKilobytes(3));
    service.set(configuredService());

    var outcome = service.get().start(startPlaybackBuilder().build());

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.StreamUrlTooLong()));
    assertThat(service.get().activity()).isEmpty();
    assertThat(streams.getAllSessions()).isEmpty();
    assertThat(observedActivity)
        .noneSatisfy(activity ->
            assertThat(activity)
                .get()
                .extracting(PlaybackSessionActivity::currentFormatAttempt)
                .isInstanceOf(PlaybackFormatAttempt.Ready.class));
  }

  private PlaybackSessionService configuredService() {
    var crypto = new TokenCryptoConfig();
    var keys = crypto.tokenSigningKeys(tokenProperties());
    var properties = StreamingProperties.builder().build();
    return new StreamingConfig()
        .playbackSessionService(
            streams,
            new SignedDecisionsService(crypto.jwtEncoder(keys), keys, properties),
            serverProperties,
            new FakePlaybackAuthorityGate(),
            properties,
            event -> {
              if (event instanceof PlaybackSessionChangedEvent changed) {
                observedActivity.add(service.get().activity(changed.playbackSessionId()));
              }
            },
            (_, _) -> Optional.empty());
  }
}
