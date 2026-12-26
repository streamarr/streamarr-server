package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.events.watchprogress.StreamSessionTimelineReportedEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Job Attempt Description Listener Tests")
class JobAttemptDescriptionListenerTest {

  // The report's publisher still has a transaction open, which an exception would roll back.
  @Test
  @DisplayName("Should accept a report when the server's shutdown has closed the listener")
  void shouldAcceptAReportWhenTheServersShutdownHasClosedTheListener() {
    var streamSessions = new FakeRuntimeStreamSessionRegistry();
    var lifecycle =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(new FakeTranscodeExecutor())
            .segmentStore(new FakeSegmentStore())
            .properties(StreamingProperties.builder().build())
            .runtimeRegistry(streamSessions)
            .build()
            .lifecycle();
    var session = defaultLadderSessionBuilder().build();
    streamSessions.register(session);
    streamSessions.updatePlaybackState(session.getRegistration(), 60, PlaybackState.PLAYING);
    var listener = new JobAttemptDescriptionListener(lifecycle);
    listener.close();
    var report = new StreamSessionTimelineReportedEvent(session.getRegistration());

    assertThatCode(() -> listener.onStreamSessionTimelineReported(report))
        .doesNotThrowAnyException();
  }
}
