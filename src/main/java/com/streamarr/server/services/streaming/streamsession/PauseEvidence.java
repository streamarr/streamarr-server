package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.IntPredicate;

/**
 * What decides the pauses that one start of a stream session asks for or gets: its pending seeks,
 * the segments that its player requested and what its job attempts stored. The monitor of {@link
 * JobAttemptPauser} guards it.
 */
final class PauseEvidence {

  // Both by variant label.
  private final Map<String, PendingSeek> pendingSeeks = new HashMap<>();
  private final Map<String, VariantOutput> outputs = new HashMap<>();
  private OptionalInt highestRequestedSegment = OptionalInt.empty();
  private OptionalInt newestRequestedSegment = OptionalInt.empty();
  private Optional<Instant> latestSeek = Optional.empty();

  // The arrival names the request that started the seek. The target is the worker whose pauses the
  // seek holds, empty before the seek's first attempt runs and the earlier seek's worker until the
  // new one runs; then it is announced.
  record PendingSeek(long arrival, Optional<ExecutionTargetId> target, boolean announced) {

    private PendingSeek announcedOn(ExecutionTargetId running) {
      return new PendingSeek(arrival, Optional.of(running), true);
    }
  }

  // The job attempt that the variant started last, and the worker that its uploads came from.
  // Another attempt's upload, even a disconnected worker's late one, credits it nothing.
  record OwnOutput(UUID attemptId, int start, Optional<ExecutionTargetId> uploadedFrom) {

    private static OwnOutput atStart(TranscodeHandle handle) {
      return new OwnOutput(handle.attemptId(), handle.startSequenceNumber(), Optional.empty());
    }

    private OwnOutput uploadedFrom(ExecutionTargetId worker) {
      return new OwnOutput(attemptId, start, Optional.of(worker));
    }
  }

  // The segments that uploads of the variant's job attempts stored, its newest job attempt's apart
  // from all others. The newest is unknown while its first uploads come before its start is noted.
  private static final class VariantOutput {

    private final NavigableSet<Integer> storedByOthers = new TreeSet<>();
    private final Set<Integer> storedByNewest = new HashSet<>();
    private Optional<OwnOutput> newest = Optional.empty();

    private void start(TranscodeHandle handle) {
      storedByOthers.addAll(storedByNewest);
      storedByNewest.clear();
      newest = Optional.of(OwnOutput.atStart(handle));
    }

    private void store(MediaSegmentPublishedEvent published) {
      var own = newest.filter(output -> output.attemptId().equals(published.jobAttemptId()));
      if (own.isEmpty()) {
        storedByOthers.add(published.segmentIndex());
        return;
      }

      storedByNewest.add(published.segmentIndex());
      newest = own.map(output -> output.uploadedFrom(published.executionTarget()));
    }

    // Empty once the variant has started another job attempt.
    private Optional<OwnOutput> of(TranscodeHandle handle) {
      return newest.filter(output -> output.attemptId().equals(handle.attemptId()));
    }

    private boolean contains(int index) {
      return storedByNewest.contains(index) || storedByOthers.contains(index);
    }

    private IntPredicate ownSegments(OwnOutput own, IntPredicate hasStored) {
      var end = endOfOwn(own);
      IntPredicate storedBeforeTheEnd = index -> index < end && contains(index);
      return storedBeforeTheEnd.and(index -> index < own.start() || hasStored.test(index));
    }

    // The job attempt passes media that others stored right after its start. Past a gap, such
    // media ends what counts as its own, however late the server learns of it.
    private int endOfOwn(OwnOutput own) {
      var firstMissing = own.start() + 1;
      while (storedByOthers.contains(firstMissing)) {
        firstMissing++;
      }

      var nextStored = storedByOthers.higher(firstMissing);
      return nextStored == null ? Integer.MAX_VALUE : nextStored;
    }
  }

  void segmentRequested(int segmentIndex) {
    highestRequestedSegment =
        OptionalInt.of(Math.max(segmentIndex, highestRequestedSegment.orElse(segmentIndex)));
    newestRequestedSegment = OptionalInt.of(segmentIndex);
  }

  void seekStarted(SegmentRequest starting, Instant now) {
    var segmentIndex = SegmentNames.indexOf(starting.segmentName()).orElseThrow();
    // A video request, noted before its relocation, places the viewer until the next one. When a
    // newer request was noted first, an older request relocates, so every position since stays.
    var position = segmentIndex;
    if (newestRequestedSegment.orElse(segmentIndex) != segmentIndex) {
      position = Math.max(position, highestRequestedSegment.orElse(position));
    }

    highestRequestedSegment = OptionalInt.of(position);
    latestSeek = Optional.of(now);
    var variantLabel = starting.variantLabel();
    var earlierWorker = pendingSeek(variantLabel).flatMap(PendingSeek::target);
    pendingSeeks.put(variantLabel, new PendingSeek(starting.arrival(), earlierWorker, false));
  }

  void jobAttemptStarted(String variantLabel, TranscodeHandle handle) {
    output(variantLabel).start(handle);
  }

  void segmentStored(MediaSegmentPublishedEvent published) {
    output(published.variantLabel()).store(published);
  }

  private VariantOutput output(String variantLabel) {
    return outputs.computeIfAbsent(variantLabel, _ -> new VariantOutput());
  }

  /**
   * The segment that places the viewer: the highest requested one. A seek resets it, unless a newer
   * request was noted before the seek.
   */
  OptionalInt highestRequestedSegment() {
    return highestRequestedSegment;
  }

  Optional<Instant> latestSeek() {
    return latestSeek;
  }

  Optional<PendingSeek> pendingSeek(String variantLabel) {
    return Optional.ofNullable(pendingSeeks.get(variantLabel));
  }

  void announceSeek(String variantLabel, ExecutionTargetId running) {
    pendingSeeks.computeIfPresent(variantLabel, (_, seek) -> seek.announcedOn(running));
  }

  void endSeek(String variantLabel) {
    pendingSeeks.remove(variantLabel);
  }

  /** Ends the seek that the request started, and answers the workers whose pauses it held. */
  List<ExecutionTargetId> endSeekOf(SegmentRequest request) {
    var ended =
        pendingSeeks.values().stream().filter(seek -> seek.arrival() == request.arrival()).toList();
    pendingSeeks.values().removeAll(ended);
    return targetsOf(ended);
  }

  /** The workers whose pauses the pending seeks hold. */
  List<ExecutionTargetId> seekTargets() {
    return targetsOf(pendingSeeks.values());
  }

  private static List<ExecutionTargetId> targetsOf(Collection<PendingSeek> seeks) {
    return seeks.stream().flatMap(seek -> seek.target().stream()).distinct().toList();
  }

  boolean hasSeekOn(ExecutionTargetId target) {
    return pendingSeeks.keySet().stream().anyMatch(label -> hasSeekOn(target, label));
  }

  boolean hasSeekOn(ExecutionTargetId target, String variantLabel) {
    return pendingSeek(variantLabel)
        .flatMap(PendingSeek::target)
        .filter(target::equals)
        .isPresent();
  }

  /** Empty before the start of the handle's job attempt is noted and once another has started. */
  Optional<OwnOutput> ownOutput(String variantLabel, TranscodeHandle handle) {
    return outputOf(variantLabel).flatMap(output -> output.of(handle));
  }

  /**
   * The stored media that the job attempt's own uploads published, and all before its start. Media
   * that it found stored, or that another job attempt's upload stored, counts once its own upload
   * publishes it again. The owner of the job attempt says which segments it has stored.
   */
  IntPredicate ownSegments(String variantLabel, TranscodeHandle handle, IntPredicate hasStored) {
    return outputOf(variantLabel)
        .flatMap(output -> output.of(handle).map(own -> output.ownSegments(own, hasStored)))
        .orElse(_ -> false);
  }

  /** Whether an upload of any of the variant's job attempts stored the segment. */
  boolean isStored(String variantLabel, int index) {
    return outputOf(variantLabel).filter(output -> output.contains(index)).isPresent();
  }

  private Optional<VariantOutput> outputOf(String variantLabel) {
    return Optional.ofNullable(outputs.get(variantLabel));
  }
}
