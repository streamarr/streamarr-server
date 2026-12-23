package com.streamarr.server.graphql.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionActivity;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.support.AuthTestSupport;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

@Tag("IntegrationTest")
@DisplayName("Missed Library Removal Integration Tests")
@Import(PlaybackSubscriptionIT.StreamsWithoutAWorker.class)
@TestPropertySource(
    properties = {
      "streaming.removed-media-file-sweep.enabled=true",
      "streaming.reaper-interval-ms=100"
    })
// The context stays connected to the shared NATS server, so it closes with the class.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MissedLibraryRemovalIT extends AbstractIntegrationTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

  @Autowired private AuthTestSupport auth;
  @Autowired private LibraryRepository libraries;
  @Autowired private MediaFileRepository mediaFiles;
  @Autowired private PlaybackSessionService playbackSessions;
  @Autowired private FakeCreatingStreamingService streams;
  @Autowired private SimpleAsyncTaskScheduler scheduledTasks;
  private final List<AuthTestSupport.TestIdentity> identities = new ArrayList<>();
  private StoredMediaPlayback playback;

  @DynamicPropertySource
  static void connectToNats(DynamicPropertyRegistry registry) {
    registry.add("nats.url", () -> NatsServerContainer.shared().url());
  }

  @BeforeEach
  void preparePlayback() {
    scheduledTasks.start();
    playback =
        StoredMediaPlayback.builder()
            .libraries(libraries)
            .mediaFiles(mediaFiles)
            .playbackSessions(playbackSessions)
            .auth(auth)
            .build();
  }

  @AfterEach
  void releaseResources() {
    assertAll(
        "releasing what the test created",
        this::stopScheduledTasks,
        playback::close,
        () -> identities.forEach(auth::deleteIdentity));
  }

  private void stopScheduledTasks() throws InterruptedException {
    var stopped = new CountDownLatch(1);
    scheduledTasks.stop(stopped::countDown);
    assertThat(stopped.await(BOUND.toMillis(), TimeUnit.MILLISECONDS))
        .as("the running sweep finished")
        .isTrue();
  }

  @Test
  @DisplayName(
      "Should end only the removed library's playback at a later sweep when the removal message"
          + " never arrives")
  void shouldEndOnlyTheRemovedLibrarysPlaybackAtALaterSweepWhenTheRemovalMessageNeverArrives() {
    var viewer = auth.createIdentity();
    identities.add(viewer);
    var removedLibrary = playback.library();
    var removed = playback.startedPlayback(viewer, removedLibrary);
    var kept = playback.startedPlayback(viewer, playback.library());

    playback.deleteRows(removedLibrary);

    await()
        .atMost(BOUND)
        .untilAsserted(() -> {
          assertThat(openPlaybackSessionIds())
              .as("this server instance's open playback sessions")
              .doesNotContain(removed.playbackSessionId());
          assertThat(streamSessionIds())
              .as("this server instance's stream sessions")
              .doesNotContain(removed.streamSessionId());
        });
    assertThat(openPlaybackSessionIds())
        .as("this server instance's open playback sessions")
        .contains(kept.playbackSessionId());
    assertThat(streamSessionIds())
        .as("this server instance's stream sessions")
        .contains(kept.streamSessionId());
  }

  private List<UUID> openPlaybackSessionIds() {
    return playbackSessions.activity().stream()
        .map(PlaybackSessionActivity::playbackSessionId)
        .toList();
  }

  private List<UUID> streamSessionIds() {
    return streams.getAllSessions().stream().map(StreamSession::getStreamSessionId).toList();
  }
}
