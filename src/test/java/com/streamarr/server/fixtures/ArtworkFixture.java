package com.streamarr.server.fixtures;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import com.streamarr.server.fakes.FakeArtworkRequestRepository;
import com.streamarr.server.fakes.FakeArtworkScheduling;
import com.streamarr.server.fakes.FakeImageRepository;
import com.streamarr.server.fakes.FakeItemResultRepository;
import com.streamarr.server.fakes.FakeTmdbHttpService;
import com.streamarr.server.properties.ArtworkRunProperties;
import com.streamarr.server.properties.ImageProperties;
import com.streamarr.server.services.artwork.ArtworkAttemptEnds;
import com.streamarr.server.services.artwork.ArtworkProgressReporter;
import com.streamarr.server.services.artwork.ArtworkRequestService;
import com.streamarr.server.services.artwork.ArtworkRun;
import com.streamarr.server.services.artwork.ArtworkRunSummary;
import com.streamarr.server.services.artwork.ArtworkRunWaiter;
import com.streamarr.server.services.artwork.ArtworkStepsRunner;
import com.streamarr.server.services.artwork.ImageService;
import com.streamarr.server.services.artwork.events.ArtworkResultsStoredEvent;
import com.streamarr.server.services.concurrency.CpuPermits;
import com.streamarr.server.services.concurrency.Sleeper;
import com.streamarr.server.services.metadata.ImageVariantService;
import com.streamarr.server.services.metadata.TmdbImageDownloader;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.FileSystem;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.Builder;
import org.springframework.context.ApplicationEventPublisher;

/**
 * Artwork services wired over in-memory fakes: requests, results and images in fakes that keep the
 * database's generation guards, and scheduled steps that run on the calling thread.
 */
public record ArtworkFixture(
    ArtworkRequestService artworkRequestService,
    ArtworkRunWaiter artworkRunWaiter,
    ArtworkStepsRunner stepsRunner,
    ArtworkProgressReporter progressReporter,
    FakeArtworkScheduling scheduling,
    FakeArtworkRequestRepository requests,
    FakeItemResultRepository itemResults,
    FakeImageRepository imageRepository,
    FileSystem fileSystem) {

  private static final Duration CHECK_INTERVAL = Duration.ofMillis(10);

  /**
   * Unset collaborators default to empty fakes, a downloader with no image, the system clock, a
   * sleeper that checks recorded results again without waiting in real time, and a publisher that
   * tells the waits about stored results.
   */
  @Builder
  private static ArtworkFixture create(
      FakeImageRepository imageRepository,
      TmdbImageDownloader imageDownloader,
      Clock clock,
      FileSystem fileSystem,
      FakeItemResultRepository itemResults,
      Sleeper sleeper,
      ArtworkAttemptEnds attemptEnds,
      ApplicationEventPublisher eventPublisher) {
    var images = Objects.requireNonNullElseGet(imageRepository, FakeImageRepository::new);
    var downloader = Objects.requireNonNullElseGet(imageDownloader, FakeTmdbHttpService::new);
    var artworkClock = Objects.requireNonNullElseGet(clock, Clock::systemUTC);
    var imageFileSystem =
        Objects.requireNonNullElseGet(fileSystem, () -> Jimfs.newFileSystem(Configuration.unix()));
    var results = Objects.requireNonNullElseGet(itemResults, FakeItemResultRepository::new);
    var ends =
        Objects.requireNonNullElseGet(
            attemptEnds, () -> new ArtworkAttemptEnds(new SimpleMeterRegistry()));
    var resultSleeper = Objects.requireNonNullElse(sleeper, ArtworkFixture::yieldUntilInterrupted);
    if (attemptEnds == null) {
      resultSleeper = readingAllAtEachCheck(resultSleeper, ends);
    }

    var publisher = Objects.requireNonNullElse(eventPublisher, storedResultsTo(ends));

    results.stampStoredResultsWith(artworkClock);
    var requests = new FakeArtworkRequestRepository(results);
    images.checkArtworkGenerationsWith(requests::isPendingGeneration);
    var imageService =
        new ImageService(
            images,
            new ImageVariantService(),
            new ImageProperties("/data/images"),
            imageFileSystem,
            results,
            publisher,
            new SimpleMeterRegistry());
    var stepsRunner =
        ArtworkStepsRunner.builder()
            .requests(requests)
            .itemResults(results)
            .imageService(imageService)
            .imageDownloader(downloader)
            .cpuPermits(new CpuPermits(Runtime.getRuntime().availableProcessors()))
            .clock(artworkClock)
            .eventPublisher(publisher)
            .build();
    var scheduling = new FakeArtworkScheduling();
    scheduling.runStepsWith(stepsRunner, requests, artworkClock);
    return new ArtworkFixture(
        new ArtworkRequestService(requests, scheduling, imageService, artworkClock),
        ArtworkRunWaiter.builder()
            .requests(requests)
            .itemResults(results)
            .sleeper(resultSleeper)
            .clock(artworkClock)
            .properties(ArtworkRunProperties.builder().resultCheckInterval(CHECK_INTERVAL).build())
            .attemptEnds(ends)
            .build(),
        stepsRunner,
        new ArtworkProgressReporter(requests, results, artworkClock),
        scheduling,
        requests,
        results,
        images,
        imageFileSystem);
  }

  /**
   * Closes the library operation's run and waits at most five seconds for the operation's recorded
   * results, as a scan does after its last request.
   */
  public ArtworkRunSummary closeAndAwait(ArtworkRun run) {
    run.close();
    var wait =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                return artworkRunWaiter.awaitLibraryOperationResults(run);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CompletionException(e);
              }
            },
            Executors.newVirtualThreadPerTaskExecutor());
    try {
      return wait.get(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    } catch (ExecutionException | TimeoutException e) {
      wait.cancel(true);
      throw new IllegalStateException("Artwork run did not finish: " + run.description(), e);
    }
  }

  // Tests also record results without attempts, so unless a test passes its own attempt ends, each
  // check wakes the waits to read all pending artwork.
  private static Sleeper readingAllAtEachCheck(Sleeper sleeper, ArtworkAttemptEnds attemptEnds) {
    return duration -> {
      sleeper.sleep(duration);
      attemptEnds.events().wakeAll();
    };
  }

  // As Spring delivers the event to the waits' listener in the application.
  private static ApplicationEventPublisher storedResultsTo(ArtworkAttemptEnds attemptEnds) {
    return event -> {
      if (event instanceof ArtworkResultsStoredEvent stored) {
        attemptEnds.onResultsStored(stored);
      }
    };
  }

  private static void yieldUntilInterrupted(Duration ignored) throws InterruptedException {
    if (Thread.interrupted()) {
      throw new InterruptedException();
    }

    Thread.yield();
  }
}
