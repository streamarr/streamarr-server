package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.withActiveVariantHandles;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.ViewerStatusSource;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.events.watchprogress.StreamSessionTimelineReportedEvent;
import com.streamarr.server.services.streaming.events.JobAttemptEndedEvent;
import com.streamarr.server.services.streaming.events.JobAttemptProgressedEvent;
import com.streamarr.server.services.streaming.events.JobAttemptStartConfirmedEvent;
import com.streamarr.server.support.BoundedTask;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Viewer Status Listener Tests")
class ViewerStatusListenerTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

  private final FakeRuntimeStreamSessionRegistry streamSessions =
      new FakeRuntimeStreamSessionRegistry();
  private final UnansweringWorker worker = new UnansweringWorker();
  private final ProducerLifecycleService lifecycle =
      StreamingRigFixture.streamingRigBuilder()
          .transcodeExecutor(worker)
          .segmentStore(new FakeSegmentStore())
          .properties(StreamingProperties.builder().build())
          .runtimeRegistry(streamSessions)
          .build()
          .lifecycle();

  // The caller can hold a transaction or carry the next report of a worker.
  @ParameterizedTest(name = "{0}")
  @MethodSource("news")
  @DisplayName(
      "Should let the caller go on when a worker's connection holds up the viewer's status")
  void shouldLetTheCallerGoOnWhenAWorkersConnectionHoldsUpTheViewerStatus(
      BiConsumer<ViewerStatusListener, StreamSessionRegistration> news) throws Exception {
    var session = playing();
    try (var listener = new ViewerStatusListener(lifecycle)) {
      BoundedTask.runWithin(BOUND, () -> news.accept(listener, session.getRegistration()));

      assertThat(worker.awaitViewerStatus()).as("the listener sends the viewer's status").isTrue();
    }
  }

  private static List<Named<BiConsumer<ViewerStatusListener, StreamSessionRegistration>>> news() {
    return List.of(
        Named.of(
            "the player reported a position",
            (listener, registration) ->
                listener.onStreamSessionTimelineReported(
                    new StreamSessionTimelineReportedEvent(registration))),
        Named.of(
            "a job attempt started",
            (listener, registration) ->
                listener.onJobAttemptStartConfirmed(
                    JobAttemptStartConfirmedEvent.builder()
                        .registration(registration)
                        .jobAttemptId(UUID.randomUUID())
                        .variantLabel("480p")
                        .build())),
        Named.of(
            "a job attempt advanced",
            (listener, registration) ->
                listener.onJobAttemptProgressed(
                    JobAttemptProgressedEvent.builder()
                        .registration(registration)
                        .jobAttemptId(UUID.randomUUID())
                        .variantLabel("480p")
                        .build())),
        Named.of(
            "a job attempt ended",
            (listener, registration) ->
                listener.onJobAttemptEnded(new JobAttemptEndedEvent(registration))));
  }

  // The report's publisher still has a transaction open, which an exception would roll back.
  @Test
  @DisplayName("Should accept a report when the server's shutdown has closed the listener")
  void shouldAcceptAReportWhenTheServersShutdownHasClosedTheListener() {
    var listener = new ViewerStatusListener(lifecycle);
    listener.close();
    var report = new StreamSessionTimelineReportedEvent(playing().getRegistration());

    assertThatCode(() -> listener.onStreamSessionTimelineReported(report))
        .doesNotThrowAnyException();
  }

  private StreamSession playing() {
    var session = withActiveVariantHandles(defaultLadderSessionBuilder().build());
    streamSessions.register(session);
    streamSessions.updatePlaybackState(session.getRegistration(), 60, PlaybackState.PLAYING);
    return session;
  }

  /** A worker whose connection takes the first viewer status and never finishes sending it. */
  private static final class UnansweringWorker extends FakeTranscodeExecutor {

    private final CountDownLatch sending = new CountDownLatch(1);
    private final CountDownLatch sent = new CountDownLatch(1);

    @Override
    public void sendViewerStatus(UUID jobAttemptId, ViewerStatusSource source) {
      sending.countDown();
      try {
        sent.await();
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }

    /** Whether the server has begun to send a viewer's status within the bound. */
    private boolean awaitViewerStatus() throws InterruptedException {
      return sending.await(BOUND.toSeconds(), TimeUnit.SECONDS);
    }
  }
}
