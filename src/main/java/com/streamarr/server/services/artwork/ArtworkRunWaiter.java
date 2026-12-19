package com.streamarr.server.services.artwork;

import com.streamarr.server.domain.media.ArtworkCompletionEvidence;
import com.streamarr.server.domain.media.ItemResult;
import com.streamarr.server.domain.media.PendingArtworkRequest;
import com.streamarr.server.properties.ArtworkRunProperties;
import com.streamarr.server.repositories.media.ArtworkRequestRepository;
import com.streamarr.server.repositories.media.ItemResultRepository;
import com.streamarr.server.services.concurrency.ResultWait;
import com.streamarr.server.services.concurrency.Sleeper;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

/**
 * Waits for recorded artwork results, because artwork steps run in db-scheduler and a result
 * recorded after a restart counts as well (ADR 0027). The end of an attempt only prompts a read.
 */
@Slf4j
@Service
@Builder
@RequiredArgsConstructor
public class ArtworkRunWaiter {

  private final ArtworkRequestRepository requests;
  private final ItemResultRepository itemResults;
  private final Sleeper sleeper;
  private final Clock clock;
  private final ArtworkRunProperties properties;
  private final ArtworkAttemptEnds attemptEnds;

  /**
   * Waits for a result carrying the operation's id for every image of its requests, earlier
   * executions' included. A failed result counts, since its retry continues in the background.
   */
  public ArtworkRunSummary awaitLibraryOperationResults(ArtworkRun run)
      throws InterruptedException {
    var libraryOperationId =
        run.libraryOperationId()
            .orElseThrow(() ->
                new IllegalArgumentException(
                    "Artwork run belongs to no library operation: " + run.description()));
    // The end of any primary attempt prompts one count of the operation's images.
    UnaryOperator<Set<UUID>> countAwaiting =
        pending ->
            requests.countPrimaryImagesAwaitingResultForLibraryOperation(libraryOperationId) > 0
                ? pending
                : Set.of();
    newWait(properties.resultCheckInterval())
        .pending(Set.of(libraryOperationId))
        .pendingKeyOf(_ -> libraryOperationId)
        .readAll(countAwaiting)
        .readNamed(countAwaiting)
        .build()
        .await();
    var counts =
        FinishedImageCounts.NONE
            .plusSkipped(run.keptImages())
            .plus(itemResults.countArtworkOutcomesForLibraryOperation(libraryOperationId));
    var elapsed =
        run.firstRequestedAt()
            .map(requestedAt -> Duration.between(requestedAt, clock.instant()))
            .orElse(Duration.ZERO);
    var summary =
        ArtworkRunSummary.builder()
            .description(run.description())
            .counts(counts)
            .elapsed(elapsed)
            .build();
    logCompleted(summary);
    return summary;
  }

  /**
   * Waits until each awaited image type has a result, reading ended attempts often because an
   * admitted task holds its admission meanwhile. A failed read returns false instead of failing the
   * task; the operation waits for the same artwork when its walk ends.
   */
  public boolean tryAwaitTaskResults(ArtworkRun taskRun) throws InterruptedException {
    try {
      awaitFinishedArtwork(taskRun, properties.taskResultCheckInterval());
      return true;
    } catch (DataAccessException failure) {
      log.warn(
          "Stopped waiting for one task's primary artwork in the {}, which waits for it at its end.",
          taskRun.description(),
          failure);
      return false;
    }
  }

  private void awaitFinishedArtwork(ArtworkRun run, Duration checkInterval)
      throws InterruptedException {
    var awaited = new HashMap<UUID, AwaitedArtwork>();
    run.awaited()
        .forEach(artwork ->
            awaited.merge(artwork.target().targetId(), artwork, ArtworkRunWaiter::merge));
    if (awaited.isEmpty()) {
      return;
    }

    newWait(checkInterval)
        .pending(awaited.keySet())
        .readAll(targetIds -> unfinished(awaited, targetIds))
        .readNamed(targetIds -> unfinished(awaited, targetIds))
        .build()
        .await();
  }

  private ResultWait.ResultWaitBuilder<UUID> newWait(Duration checkInterval) {
    return ResultWait.<UUID>builder()
        .events(attemptEnds.events())
        .clock(clock)
        .sleeper(sleeper)
        .checkInterval(checkInterval);
  }

  // Returns the given targets whose awaited artwork is not finished.
  private Set<UUID> unfinished(Map<UUID, AwaitedArtwork> awaited, Set<UUID> targetIds) {
    var unfinished = new HashSet<>(targetIds);
    var targets = targetIds.stream().map(targetId -> awaited.get(targetId).target()).toList();
    for (var evidence : requests.findCompletionEvidence(targets)) {
      var targetId = evidence.target().targetId();
      if (isFinished(evidence, awaited.get(targetId))) {
        unfinished.remove(targetId);
      }
    }

    return unfinished;
  }

  // Awaited artwork is finished when each awaited type has a result, or when no request remains.
  private static boolean isFinished(ArtworkCompletionEvidence evidence, AwaitedArtwork awaited) {
    if (evidence.pendingRequest().isEmpty()) {
      return true;
    }

    var pendingRequest = evidence.pendingRequest().get();
    var recordedTypes =
        evidence.artworkResults().stream()
            .filter(result -> result.artworkGeneration() >= awaited.generation())
            .filter(result -> countsForTheAwaitingRun(result, awaited, pendingRequest))
            .map(ItemResult::imageType)
            .collect(Collectors.toSet());
    return recordedTypes.containsAll(awaited.awaitedImageTypes());
  }

  // A run of a library operation counts only results saved for the operation, so a result that an
  // earlier operation left does not release a task's admission. When another operation takes the
  // request over, the results that follow carry that operation's id, and they count too.
  private static boolean countsForTheAwaitingRun(
      ItemResult result, AwaitedArtwork awaited, PendingArtworkRequest pendingRequest) {
    if (awaited.libraryOperationId().isEmpty()) {
      return true;
    }

    var resultOperation = result.libraryOperationId();
    return resultOperation.isPresent()
        && (resultOperation.equals(awaited.libraryOperationId())
            || resultOperation.equals(pendingRequest.libraryOperationId()));
  }

  private static AwaitedArtwork merge(AwaitedArtwork earlier, AwaitedArtwork later) {
    var awaitedImageTypes = new HashSet<>(earlier.awaitedImageTypes());
    awaitedImageTypes.addAll(later.awaitedImageTypes());
    return AwaitedArtwork.builder()
        .target(earlier.target())
        .generation(Math.max(earlier.generation(), later.generation()))
        .awaitedImageTypes(awaitedImageTypes)
        .libraryOperationId(later.libraryOperationId())
        .build();
  }

  private static void logCompleted(ArtworkRunSummary summary) {
    if (summary.counts().equals(FinishedImageCounts.NONE)) {
      return;
    }

    log.info(
        "Finished primary artwork for {} in {} seconds: {}.",
        summary.description(),
        summary.elapsed().toMillis() / 1000.0,
        summary.counts().describe());
  }
}
