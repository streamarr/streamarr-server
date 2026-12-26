package com.streamarr.server.fixtures;

import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakeSessionProgressRepository;
import com.streamarr.server.fakes.FakeWatchHistoryRepository;
import com.streamarr.server.properties.WatchProgressProperties;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.services.watchprogress.SessionProgressService;

public final class SessionProgressServiceFixture {

  private SessionProgressServiceFixture() {}

  /** Takes timeline reports for the stream sessions of a test that observes no watch progress. */
  public static SessionProgressService timelineReportsFor(
      RuntimeStreamSessionRegistry registry, ProducerLifecycleService lifecycle) {
    return timelineReportsFor(registry, lifecycle, new FakeSessionProgressRepository());
  }

  /** Server instances that share a database share {@code storedProgress}. */
  public static SessionProgressService timelineReportsFor(
      RuntimeStreamSessionRegistry registry,
      ProducerLifecycleService lifecycle,
      FakeSessionProgressRepository storedProgress) {
    return new SessionProgressService(
        registry,
        lifecycle,
        storedProgress,
        new FakeWatchHistoryRepository(),
        new FakeMediaFileRepository(),
        WatchProgressProperties.builder()
            .minPlayedPercent(5.0)
            .maxPlayedPercent(90.0)
            .maxRemainingSeconds(300)
            .build(),
        new CapturingEventPublisher());
  }
}
