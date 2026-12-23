package com.streamarr.server.services.library;

import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.fakes.FakeFfprobeService;
import com.streamarr.server.fixtures.ProxiedNatsServer;
import com.streamarr.server.services.streaming.probe.PlaybackProbeService;
import com.streamarr.server.services.streaming.probe.ProbeWorkers;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.LibraryOperationDriver;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;

@Tag("IntegrationTest")
@DisplayName("Scheduled work during a NATS outage")
// Every scheduler checks once an hour, so only the checks of the server instance that stores the
// work can run it within a test.
@TestPropertySource(properties = "scheduler.polling-interval=1h")
// The context reaches NATS through the test's own proxy, so it closes with the class.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SchedulerNatsOutageIT extends AbstractProbeSchedulerIntegrationTest {

  private static final ProxiedNatsServer NATS = ProxiedNatsServer.start();
  private static final Duration BOUND = Duration.ofSeconds(30);
  private static final Duration HOURLY = Duration.ofHours(1);

  @Autowired private PlaybackProbeService playbackProbes;
  @Autowired private LibraryOperationDriver libraryOperationDriver;

  @TestBean ProbeWorkers probeWorkers;

  static ProbeWorkers probeWorkers() {
    return _ -> true;
  }

  @DynamicPropertySource
  static void connectThroughAProxy(DynamicPropertyRegistry registry) {
    registry.add("nats.url", NATS::url);
  }

  @AfterAll
  static void stopNats() {
    NATS.close();
  }

  @AfterEach
  void restoreNats() {
    NATS.restore();
  }

  @Test
  @DisplayName(
      "Should finish a scan and probe its files when NATS is down and every scheduler checks only"
          + " once an hour")
  void shouldFinishAScanAndProbeItsFilesWhenNatsIsDownAndEverySchedulerChecksHourly()
      throws Exception {
    var files = createUnchangedFiles(2);
    startScheduler(probeExecution.toBuilder().producer(new FakeFfprobeService()).build(), HOURLY);
    NATS.cut();

    BoundedTask.runWithin(BOUND, () -> libraryOperationDriver.scanToEnd(libraryId()));

    assertPublished(files);
  }

  @Test
  @DisplayName(
      "Should return a never-probed file's playback probe when NATS is down and the probe"
          + " scheduler checks only once an hour")
  void shouldReturnANeverProbedFilesPlaybackProbeWhenNatsIsDownAndTheProbeSchedulerChecksHourly()
      throws Exception {
    var files = createUnchangedFiles(1);
    startScheduler(probeExecution.toBuilder().producer(new FakeFfprobeService()).build(), HOURLY);
    NATS.cut();

    var probe = accepted(playbackProbes.read(files.getFirst().mediaFileId()));

    assertThat(probe).isNotNull();
    assertPublished(files);
  }
}
