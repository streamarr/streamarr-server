package com.streamarr.server.fixtures;

import com.streamarr.server.fakes.CapturingKeyframePacketScanRequests;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeProbeTaskRequests;
import com.streamarr.server.properties.LibraryScanProperties;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.concurrency.Sleeper;
import com.streamarr.server.services.library.FileDiscoveryRuns;
import com.streamarr.server.services.library.MediaFileProbeTaskScheduler;
import com.streamarr.server.services.library.ProbeRuns;
import com.streamarr.server.services.library.ScanProbesWaiting;
import com.streamarr.server.services.probe.PersistedProbeReader;
import com.streamarr.server.services.probe.ProbeAttemptEnds;
import com.streamarr.server.services.streaming.probe.ProbeCapacity;
import com.streamarr.server.services.validation.IgnoredFileValidator;
import com.streamarr.server.services.validation.VideoExtensionValidator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.FileSystem;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import lombok.Builder;
import lombok.NonNull;

public final class FileDiscoveryRunsFixture {

  private static final Duration CHECK_INTERVAL = Duration.ofMillis(10);

  private FileDiscoveryRunsFixture() {}

  /**
   * Unless a test sets a sleeper, probe results are checked again without waiting in real time: a
   * check yields to other virtual threads, and a cancelled wait stops at its next check. The clock
   * defaults to the system clock.
   */
  @Builder(builderMethodName = "fileDiscoveryRunsBuilder")
  private static FileDiscoveryRuns fileDiscoveryRuns(
      @NonNull ArtworkFixture artwork,
      @NonNull MediaFileRepository mediaFiles,
      @NonNull FakeMediaFileContainerInfoRepository outcomes,
      @NonNull FakeProbeTaskRequests probeTaskRequests,
      @NonNull FileSystem fileSystem,
      Sleeper sleeper,
      Clock clock,
      ProbeAttemptEnds attemptEnds) {
    var probeSleeper = sleeper;
    if (probeSleeper == null) {
      probeSleeper = FileDiscoveryRunsFixture::yieldUntilInterrupted;
    }

    var probeClock = clock;
    if (probeClock == null) {
      probeClock = Clock.systemUTC();
    }

    var ends =
        Objects.requireNonNullElseGet(
            attemptEnds, () -> new ProbeAttemptEnds(new SimpleMeterRegistry()));

    return FileDiscoveryRuns.builder()
        .ignoredFiles(new IgnoredFileValidator(new LibraryScanProperties(null, null, null)))
        .videoExtensions(new VideoExtensionValidator())
        .artworkRequestService(artwork.artworkRequestService())
        .artworkRunWaiter(artwork.artworkRunWaiter())
        .probeRuns(
            ProbeRuns.builder()
                .scheduler(
                    MediaFileProbeTaskScheduler.builder()
                        .mediaFileRepository(mediaFiles)
                        .reader(new PersistedProbeReader(outcomes))
                        .probeTaskRequests(probeTaskRequests)
                        .packetScans(new CapturingKeyframePacketScanRequests())
                        .fileSystem(fileSystem)
                        .build())
                .outcomes(outcomes)
                .sleeper(readingAllAtEachCheck(probeSleeper, ends))
                .clock(probeClock)
                .properties(new ProbeSchedulingProperties(null, CHECK_INTERVAL, null))
                .capacitySource(() -> ProbeCapacity.builder().build())
                .scanProbesWaiting(new ScanProbesWaiting(new SimpleMeterRegistry()))
                .attemptEnds(ends)
                .build())
        .mediaFiles(mediaFiles)
        .build();
  }

  // The fakes store results without ending attempts, so each check wakes the scans' waits to read
  // all pending probes.
  private static Sleeper readingAllAtEachCheck(Sleeper sleeper, ProbeAttemptEnds attemptEnds) {
    return duration -> {
      sleeper.sleep(duration);
      attemptEnds.forScans().wakeAll();
    };
  }

  private static void yieldUntilInterrupted(Duration ignored) throws InterruptedException {
    if (Thread.interrupted()) {
      throw new InterruptedException();
    }

    Thread.yield();
  }
}
