package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.HlsStreamingServiceFixture.hlsStreamingServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeStreamingService;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The streaming service and the fakes that stand in for it end an idle stream session alike. */
@Tag("UnitTest")
@DisplayName("Idle Session End Tests")
class IdleSessionEndTest {

  private final StreamSession ended = defaultSessionBuilder().build();
  private final StreamSession startedAgain =
      defaultSessionBuilder().sessionId(ended.getSessionId()).build();

  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("causesInEachImplementation")
  @DisplayName(
      "Should refuse to start the stream session again when its playback session has yet to close")
  void shouldRefuseToStartTheStreamSessionAgainWhenItsPlaybackSessionHasYetToClose(
      Implementation implementation, Cause cause) {
    var service = implementation.holding(ended);
    var startedWhileClosing = new AtomicBoolean();

    cause.end(
        service,
        ended.getSessionId(),
        _ -> startedWhileClosing.set(service.startAgain(startedAgain)));

    assertThat(startedWhileClosing).isFalse();
    assertThat(service.startAgain(startedAgain)).isTrue();
  }

  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("causesInEachImplementation")
  @DisplayName("Should start the stream session again when closing its playback session failed")
  void shouldStartTheStreamSessionAgainWhenClosingItsPlaybackSessionFailed(
      Implementation implementation, Cause cause) {
    var service = implementation.holding(ended);
    var failure = new IllegalStateException("The playback session failed to close");

    assertThatThrownBy(() ->
            cause.end(
                service,
                ended.getSessionId(),
                _ -> {
                  throw failure;
                }))
        .isSameAs(failure);

    assertThat(service.startAgain(startedAgain)).isTrue();
  }

  static Stream<Arguments> causesInEachImplementation() {
    return Stream.of(Implementation.values())
        .flatMap(implementation ->
            Stream.of(Cause.values()).map(cause -> Arguments.of(implementation, cause)));
  }

  @RequiredArgsConstructor
  enum Implementation {
    STREAMING_SERVICE(IdleSessionEndTest::streamingService),
    FAKE(FakeStreamingService::new),
    CREATING_FAKE(FakeCreatingStreamingService::new);

    private final Function<FakeRuntimeStreamSessionRegistry, StreamingService> on;

    private StreamingService holding(StreamSession session) {
      var registry = new FakeRuntimeStreamSessionRegistry();
      registry.save(session);
      return on.apply(registry);
    }
  }

  @RequiredArgsConstructor
  enum Cause {
    RETENTION(StreamingService::endSessionIfLastAccessedBefore),
    DISK_PRESSURE(StreamingService::evictSessionIfLastAccessedBefore);

    private final ConditionalEnd conditionalEnd;

    private void end(
        StreamingService service,
        UUID sessionId,
        Consumer<StreamSession> closeOwningPlaybackSession) {
      assertThat(conditionalEnd.end(service, sessionId, Instant.MAX, closeOwningPlaybackSession))
          .isTrue();
    }
  }

  private interface ConditionalEnd {
    boolean end(
        StreamingService service,
        UUID sessionId,
        Instant cutoff,
        Consumer<StreamSession> closeOwningPlaybackSession);
  }

  private static StreamingService streamingService(FakeRuntimeStreamSessionRegistry registry) {
    var executor = new FakeTranscodeExecutor();
    var segmentStore = new FakeSegmentStore();
    var properties =
        StreamingProperties.builder().targetSegmentDuration(Duration.ofSeconds(6)).build();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(executor)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(registry)
            .build();
    return hlsStreamingServiceBuilder()
        .transcodeExecutor(executor)
        .segmentStore(segmentStore)
        .properties(properties)
        .runtimeRegistry(registry)
        .producerLifecycle(rig.lifecycle())
        .deliveryCoordinator(rig.coordinator())
        .unservedSegments(rig.unservedSegments())
        .build();
  }
}
