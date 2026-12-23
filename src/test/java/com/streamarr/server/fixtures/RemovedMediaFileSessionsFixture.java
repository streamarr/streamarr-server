package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;

import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.playbacksession.RemovedMediaFileSessions;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import lombok.experimental.UtilityClass;

@UtilityClass
public class RemovedMediaFileSessionsFixture {

  /** Ends the sessions held in these streams, with no media file stored. */
  public static RemovedMediaFileSessions.RemovedMediaFileSessionsBuilder
      removedMediaFileSessionsBuilder(StreamingService streams) {
    return RemovedMediaFileSessions.builder()
        .streamingService(streams)
        .playbackSessionService(playbackServiceBuilder(streams).build())
        .mediaFileRepository(new FakeMediaFileRepository())
        .containedFailures(new ContainedFailureMetrics(new SimpleMeterRegistry()));
  }
}
