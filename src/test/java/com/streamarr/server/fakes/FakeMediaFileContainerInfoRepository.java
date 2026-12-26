package com.streamarr.server.fakes;

import com.streamarr.server.domain.media.LearnedStreamEnd;
import com.streamarr.server.domain.media.PersistedProbeOutcome;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.ChapterKnowledge;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePositionSource;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.KeyframesUnavailableReason;
import com.streamarr.server.domain.streaming.MeasuredStream;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamMeasurements;
import com.streamarr.server.domain.task.KeyframePacketScanPublication;
import com.streamarr.server.domain.task.ProbeAttemptFailure;
import com.streamarr.server.domain.task.ProbeInputs;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.domain.task.ProbeState;
import com.streamarr.server.fixtures.PersistedProbeFixture;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

public class FakeMediaFileContainerInfoRepository implements MediaFileContainerInfoRepository {

  private final Map<UUID, PersistedProbeOutcome> rows = new ConcurrentHashMap<>();
  private final Map<UUID, ProbeInputs> desiredInputs = new ConcurrentHashMap<>();
  private final Map<UUID, ProbeAttemptFailure> failures = new ConcurrentHashMap<>();
  private final Map<UUID, KeyframeKnowledge> keyframes = new ConcurrentHashMap<>();
  private final Map<UUID, ChapterKnowledge> chapters = new ConcurrentHashMap<>();
  private final Map<UUID, StoredMeasurement> measurements = new ConcurrentHashMap<>();
  private final List<ProbePublication> publications = new ArrayList<>();
  private final List<List<UUID>> chapterReads = new CopyOnWriteArrayList<>();
  private Optional<ProbeOutcome.Success> defaultProbe = Optional.empty();
  private final Set<UUID> deletedMediaFiles = ConcurrentHashMap.newKeySet();
  private final MediaFileRowLocks rowLocks = new MediaFileRowLocks();
  private final List<FakeLearnedStreamEndRepository> learnedStreamEnds =
      new CopyOnWriteArrayList<>();
  private volatile Optional<RuntimeException> probeStateReadFailure = Optional.empty();
  private volatile Runnable duringProbeStateReads = () -> {};

  /**
   * Stores each stream end that a published keyframe packet scan read in {@code learned}, as the
   * database stores it among the learned stream end times. Every repository given here receives the
   * ends, because the database keeps them in one table.
   */
  void storeScannedStreamEndsIn(FakeLearnedStreamEndRepository learned) {
    learnedStreamEnds.add(learned);
  }

  /** Fails every later read of probe states with {@code failure}, as a closed database does. */
  public void failProbeStateReadsWith(RuntimeException failure) {
    probeStateReadFailure = Optional.of(failure);
  }

  /** Runs {@code hook} in each read of probe states, after the read finds them. */
  public void runDuringProbeStateReads(Runnable hook) {
    duringProbeStateReads = hook;
  }

  /** Answers every media file id with this probe unless a row was stored for it. */
  public void setDefaultProbe(MediaProbe probe) {
    setDefaultOutcome(ProbeFixture.completeProbe(probe));
  }

  public void setDefaultOutcome(ProbeOutcome.Success outcome) {
    defaultProbe = Optional.of(outcome);
  }

  public void clear() {
    defaultProbe = Optional.empty();
    rows.clear();
    desiredInputs.clear();
    failures.clear();
    keyframes.clear();
    chapters.clear();
    measurements.clear();
    chapterReads.clear();
  }

  @Override
  public synchronized Optional<PersistedProbeOutcome> findByMediaFileId(UUID mediaFileId) {
    if (isDeleted(mediaFileId)) {
      return Optional.empty();
    }

    return Optional.ofNullable(rows.get(mediaFileId))
        .or(() ->
            defaultProbe.map(
                probe -> PersistedProbeFixture.storedOutcomeBuilder().outcome(probe).build()))
        .map(row -> withLatestKnowledge(mediaFileId, row));
  }

  // A packet scan replaces the keyframes and the measurement of an outcome after its publication.
  private PersistedProbeOutcome withLatestKnowledge(UUID mediaFileId, PersistedProbeOutcome row) {
    if (!(row.outcome() instanceof ProbeOutcome.Success success)) {
      return row;
    }

    var chapterKnowledge = storedChapters(mediaFileId).orElseGet(ChapterKnowledge.NotReported::new);
    return PersistedProbeOutcome.builder()
        .snapshot(row.snapshot())
        .probeVersion(row.probeVersion())
        .outcome(
            ProbeOutcome.Success.builder()
                .container(success.container().toBuilder().chapters(chapterKnowledge).build())
                .streams(
                    success.streams().stream()
                        .sorted(Comparator.comparingInt(StreamInfo::index))
                        .toList())
                .keyframes(findKeyframeKnowledge(mediaFileId).orElseThrow())
                .chosenVideoStream(success.chosenVideoStream())
                .streamTitlesOmitted(success.streamTitlesOmitted())
                .streamMeasurements(findStreamMeasurements(mediaFileId))
                .build())
        .build();
  }

  @Override
  public boolean publish(ProbePublication publication) {
    return rowLocks.holding(publication.mediaFileId(), () -> publishHoldingRowLock(publication));
  }

  private synchronized boolean publishHoldingRowLock(ProbePublication publication) {
    if (isDeleted(publication.mediaFileId())) {
      return false;
    }

    if (Optional.ofNullable(desiredInputs.get(publication.mediaFileId()))
        .filter(inputs ->
            !inputs.equals(new ProbeInputs(publication.snapshot(), publication.probeVersion())))
        .isPresent()) {
      return false;
    }

    var existing = Optional.ofNullable(rows.get(publication.mediaFileId()));
    if (existing
        .filter(row -> row.snapshot().equals(publication.snapshot()))
        .filter(row -> row.probeVersion() > publication.probeVersion())
        .isPresent()) {
      return false;
    }

    var keptPositions = existing.flatMap(row -> scannedPositionsToKeep(publication, row));
    publications.add(publication);
    failures.remove(publication.mediaFileId());
    write(publication, keptPositions);
    return true;
  }

  private void write(ProbePublication publication, Optional<KeyframeKnowledge> keptPositions) {
    rows.put(
        publication.mediaFileId(),
        PersistedProbeOutcome.builder()
            .snapshot(publication.snapshot())
            .probeVersion(publication.probeVersion())
            .outcome(publication.outcome())
            .build());
    keyframes.remove(publication.mediaFileId());
    chapters.remove(publication.mediaFileId());
    dropMeasurementUnlessSnapshotMatches(publication.mediaFileId(), publication.snapshot());
    if (publication.outcome() instanceof ProbeOutcome.Success success) {
      var stored = keptPositions.orElse(success.keyframes());
      keyframes.put(publication.mediaFileId(), stored);
      chapters.put(publication.mediaFileId(), success.container().chapters());
      success
          .streamMeasurements()
          .ifPresent(measured -> replaceMeasurement(publication, stored, measured));
    }
  }

  // PostgreSQL keeps a packet scan's positions when a later probe of the same snapshot requires a
  // packet scan again for the same chosen stream, on the current keyframe timeline.
  private Optional<KeyframeKnowledge> scannedPositionsToKeep(
      ProbePublication publication, PersistedProbeOutcome existing) {
    if (!(publication.outcome() instanceof ProbeOutcome.Success success)
        || !(success.keyframes() instanceof KeyframeKnowledge.PacketScanRequired(var reason))
        || success.chosenVideoStream().isEmpty()
        || !existing.snapshot().equals(publication.snapshot())
        || !ProbeVersion.isOnCurrentKeyframeTimeline(existing.probeVersion())) {
      return Optional.empty();
    }

    var chosenStreamIndex = success.chosenVideoStream().get().streamIndex();
    return Optional.ofNullable(keyframes.get(publication.mediaFileId()))
        .flatMap(KeyframeKnowledge::usablePositions)
        .filter(positions -> positions.source() == KeyframePositionSource.PACKET_SCAN)
        .filter(positions -> positions.streamIndex() == chosenStreamIndex)
        .map(positions ->
            new KeyframeKnowledge.PacketScanRequiredWithKeptPositions(reason, positions));
  }

  @Override
  public boolean publishKeyframePacketScan(KeyframePacketScanPublication publication) {
    return rowLocks.holding(
        publication.mediaFileId(), () -> publishKeyframePacketScanHoldingRowLock(publication));
  }

  private synchronized boolean publishKeyframePacketScanHoldingRowLock(
      KeyframePacketScanPublication publication) {
    var mediaFileId = publication.mediaFileId();
    if (!owesPacketScanFor(
        mediaFileId, new ProbeInputs(publication.snapshot(), publication.probeVersion()))) {
      return false;
    }

    keyframes.put(mediaFileId, publication.keyframes());
    learnedStreamEnds.forEach(learned -> storeScannedStreamEnds(learned, publication));
    publication
        .streamMeasurements()
        .flatMap(measured ->
            measurementFollowing(publication.snapshot(), publication.keyframes(), measured))
        .ifPresent(stored -> measurements.put(mediaFileId, stored));
    return true;
  }

  private static void storeScannedStreamEnds(
      FakeLearnedStreamEndRepository learned, KeyframePacketScanPublication publication) {
    for (var end : publication.streamEnds()) {
      learned.replace(
          LearnedStreamEnd.builder()
              .mediaFileId(publication.mediaFileId())
              .snapshot(publication.snapshot())
              .streamIndex(end.streamIndex())
              .endTime(end.endTime())
              .fromPacketScan(true)
              .build());
    }
  }

  @Override
  public boolean publishKeyframePacketScanFailure(UUID mediaFileId, ProbeInputs inputs) {
    return rowLocks.holding(
        mediaFileId, () -> publishKeyframePacketScanFailureHoldingRowLock(mediaFileId, inputs));
  }

  private synchronized boolean publishKeyframePacketScanFailureHoldingRowLock(
      UUID mediaFileId, ProbeInputs inputs) {
    if (!owesPacketScanFor(mediaFileId, inputs)) {
      return false;
    }

    // PostgreSQL stores kept positions as known keyframes when every owed packet scan failed.
    var stored =
        keyframes
            .get(mediaFileId)
            .usablePositions()
            .<KeyframeKnowledge>map(KeyframeKnowledge.Known::new)
            .orElse(
                new KeyframeKnowledge.Unavailable(KeyframesUnavailableReason.PACKET_SCAN_FAILED));
    keyframes.put(mediaFileId, stored);
    return true;
  }

  private boolean owesPacketScanFor(UUID mediaFileId, ProbeInputs inputs) {
    return lockPacketScanInputs(mediaFileId).equals(Optional.of(inputs));
  }

  @Override
  public synchronized Optional<ProbeInputs> lockPacketScanInputs(UUID mediaFileId) {
    if (!requiresPacketScan(keyframes.get(mediaFileId))) {
      return Optional.empty();
    }

    var row = rows.get(mediaFileId);
    return Optional.of(new ProbeInputs(row.snapshot(), row.probeVersion()));
  }

  private static boolean requiresPacketScan(KeyframeKnowledge stored) {
    return stored instanceof KeyframeKnowledge.PacketScanRequired
        || stored instanceof KeyframeKnowledge.PacketScanRequiredWithKeptPositions;
  }

  @Override
  public Optional<KeyframeKnowledge> findKeyframeKnowledge(UUID mediaFileId) {
    if (rows.containsKey(mediaFileId)) {
      return Optional.of(keyframes.getOrDefault(mediaFileId, new KeyframeKnowledge.NotReported()));
    }

    return defaultProbe.map(ProbeOutcome.Success::keyframes);
  }

  @Override
  public synchronized Optional<StreamMeasurements> findStreamMeasurements(UUID mediaFileId) {
    var row = rows.get(mediaFileId);
    if (row == null) {
      return defaultProbe.flatMap(ProbeOutcome.Success::streamMeasurements);
    }

    return Optional.ofNullable(measurements.get(mediaFileId))
        .filter(stored -> stored.snapshot().equals(row.snapshot()))
        .filter(stored ->
            Optional.ofNullable(keyframes.get(mediaFileId))
                .flatMap(KeyframeKnowledge::usablePositions)
                .map(FakeMediaFileContainerInfoRepository::positionsDigest)
                .equals(Optional.of(stored.positionsDigest())))
        .map(StoredMeasurement::measurements);
  }

  private void replaceMeasurement(
      ProbePublication publication, KeyframeKnowledge keyframes, StreamMeasurements measured) {
    measurements.remove(publication.mediaFileId());
    measurementFollowing(publication.snapshot(), keyframes, measured)
        .ifPresent(stored -> measurements.put(publication.mediaFileId(), stored));
  }

  // PostgreSQL stores a measurement only beside stored keyframe positions, and lists its streams by
  // stream index.
  private static Optional<StoredMeasurement> measurementFollowing(
      SourceFileSnapshot snapshot, KeyframeKnowledge keyframes, StreamMeasurements measured) {
    var positions = keyframes.usablePositions();
    if (positions.isEmpty()) {
      return Optional.empty();
    }

    var byStreamIndex =
        new StreamMeasurements(
            measured.source(),
            measured.streams().stream()
                .sorted(Comparator.comparingInt(MeasuredStream::streamIndex))
                .toList());
    return Optional.of(
        new StoredMeasurement(snapshot, positionsDigest(positions.get()), byStreamIndex));
  }

  // PostgreSQL's digest covers the chosen stream, its time base and the times, not their source.
  private static List<Object> positionsDigest(KeyframePositions positions) {
    return List.of(
        positions.streamIndex(),
        positions.timeBaseNumerator(),
        positions.timeBaseDenominator(),
        positions.keyframes());
  }

  private void dropMeasurementUnlessSnapshotMatches(UUID mediaFileId, SourceFileSnapshot snapshot) {
    measurements.computeIfPresent(
        mediaFileId, (_, stored) -> stored.snapshot().equals(snapshot) ? stored : null);
  }

  private record StoredMeasurement(
      SourceFileSnapshot snapshot, List<Object> positionsDigest, StreamMeasurements measurements) {}

  @Override
  public synchronized Map<UUID, ChapterKnowledge> findChapterKnowledge(
      Collection<UUID> mediaFileIds) {
    chapterReads.add(List.copyOf(mediaFileIds));
    var knowledge = new HashMap<UUID, ChapterKnowledge>();
    for (var mediaFileId : mediaFileIds) {
      storedChapters(mediaFileId).ifPresent(stored -> knowledge.put(mediaFileId, stored));
    }

    return knowledge;
  }

  private Optional<ChapterKnowledge> storedChapters(UUID mediaFileId) {
    if (isDeleted(mediaFileId)) {
      return Optional.empty();
    }

    if (rows.containsKey(mediaFileId)) {
      return Optional.of(chapters.getOrDefault(mediaFileId, new ChapterKnowledge.NotReported()));
    }

    return defaultProbe.map(probe -> probe.container().chapters());
  }

  @Override
  public boolean trySaveProbeRequest(UUID mediaFileId, ProbeInputs inputs) {
    return rowLocks.holding(
        mediaFileId, () -> trySaveProbeRequestHoldingRowLock(mediaFileId, inputs));
  }

  private synchronized boolean trySaveProbeRequestHoldingRowLock(
      UUID mediaFileId, ProbeInputs inputs) {
    if (isDeleted(mediaFileId)) {
      return false;
    }

    if (!inputs.equals(desiredInputs.put(mediaFileId, inputs))) {
      failures.remove(mediaFileId);
    }

    invalidateOutcomeUnlessSnapshotMatches(mediaFileId, inputs.snapshot());
    dropMeasurementUnlessSnapshotMatches(mediaFileId, inputs.snapshot());
    return true;
  }

  @Override
  public boolean trySaveProbeFailure(
      UUID mediaFileId, ProbeInputs inputs, ProbeAttemptFailure failure) {
    return rowLocks.holding(
        mediaFileId, () -> trySaveProbeFailureHoldingRowLock(mediaFileId, inputs, failure));
  }

  private synchronized boolean trySaveProbeFailureHoldingRowLock(
      UUID mediaFileId, ProbeInputs inputs, ProbeAttemptFailure failure) {
    if (isDeleted(mediaFileId)) {
      return false;
    }

    if (!inputs.equals(desiredInputs.get(mediaFileId))) {
      return false;
    }

    failures.put(mediaFileId, keptToTheMicrosecond(failure));
    return true;
  }

  // PostgreSQL keeps a timestamp to the nearest microsecond.
  private static ProbeAttemptFailure keptToTheMicrosecond(ProbeAttemptFailure failure) {
    return ProbeAttemptFailure.builder()
        .reason(failure.reason())
        .detail(failure.detail())
        .failedAt(failure.failedAt().plusNanos(500).truncatedTo(ChronoUnit.MICROS))
        .build();
  }

  @Override
  public synchronized List<ProbeState> findProbeStates(Collection<UUID> mediaFileIds) {
    if (probeStateReadFailure.isPresent()) {
      throw probeStateReadFailure.get();
    }

    var states =
        mediaFileIds.stream()
            .filter(mediaFileId -> !isDeleted(mediaFileId))
            .map(mediaFileId ->
                ProbeState.builder()
                    .mediaFileId(mediaFileId)
                    .requested(Optional.ofNullable(desiredInputs.get(mediaFileId)))
                    .stored(Optional.ofNullable(rows.get(mediaFileId)).map(this::stored))
                    .failure(Optional.ofNullable(failures.get(mediaFileId)))
                    .build())
            .toList();
    duringProbeStateReads.run();
    return states;
  }

  private boolean isDeleted(UUID mediaFileId) {
    return deletedMediaFiles.contains(mediaFileId);
  }

  private ProbeState.Stored stored(PersistedProbeOutcome row) {
    var error =
        switch (row.outcome()) {
          case ProbeOutcome.Failure(var reason) -> Optional.of(reason);
          case ProbeOutcome.Success _ -> Optional.<ProbeError>empty();
        };
    return new ProbeState.Stored(new ProbeInputs(row.snapshot(), row.probeVersion()), error);
  }

  @Override
  public void withdrawProbeRequest(UUID mediaFileId) {
    rowLocks.holding(
        mediaFileId,
        () -> {
          synchronized (this) {
            desiredInputs.remove(mediaFileId);
            failures.remove(mediaFileId);
          }

          return null;
        });
  }

  @Override
  public Optional<ProbeInputs> lockProbeInputs(UUID mediaFileId) {
    return rowLocks.holding(mediaFileId, () -> requestedInputs(mediaFileId));
  }

  private synchronized Optional<ProbeInputs> requestedInputs(UUID mediaFileId) {
    return Optional.ofNullable(desiredInputs.get(mediaFileId));
  }

  private void invalidateOutcomeUnlessSnapshotMatches(
      UUID mediaFileId, SourceFileSnapshot snapshot) {
    Optional.ofNullable(rows.get(mediaFileId))
        .filter(row -> !row.snapshot().equals(snapshot))
        .ifPresent(_ -> {
          rows.remove(mediaFileId);
          keyframes.remove(mediaFileId);
          chapters.remove(mediaFileId);
        });
  }

  public synchronized void store(UUID mediaFileId, PersistedProbeOutcome outcome) {
    write(
        ProbePublication.builder()
            .mediaFileId(mediaFileId)
            .snapshot(outcome.snapshot())
            .probeVersion(outcome.probeVersion())
            .outcome(outcome.outcome())
            .build(),
        Optional.empty());
  }

  /** Waits until {@code count} writes for the media file wait for another's open writes. */
  public void awaitBlockedWrites(UUID mediaFileId, int count, Duration bound)
      throws InterruptedException {
    rowLocks.awaitWaiting(mediaFileId, count, bound);
  }

  /**
   * Runs writes for one media file as one transaction: other writers for the file wait until they
   * finish, and the file's probe state is restored when they throw.
   */
  public void rollBackOnFailure(UUID mediaFileId, Runnable writes) {
    rowLocks.holding(
        mediaFileId,
        () -> {
          runRollingBack(mediaFileId, writes);
          return null;
        });
  }

  private void runRollingBack(UUID mediaFileId, Runnable writes) {
    Optional<ProbeInputs> requested;
    Optional<ProbeAttemptFailure> failure;
    Optional<PersistedProbeOutcome> row;
    Optional<KeyframeKnowledge> knowledge;
    Optional<ChapterKnowledge> chapterKnowledge;
    Optional<StoredMeasurement> measurement;
    synchronized (this) {
      requested = Optional.ofNullable(desiredInputs.get(mediaFileId));
      failure = Optional.ofNullable(failures.get(mediaFileId));
      row = Optional.ofNullable(rows.get(mediaFileId));
      knowledge = Optional.ofNullable(keyframes.get(mediaFileId));
      chapterKnowledge = Optional.ofNullable(chapters.get(mediaFileId));
      measurement = Optional.ofNullable(measurements.get(mediaFileId));
    }

    try {
      writes.run();
    } catch (RuntimeException rejected) {
      synchronized (this) {
        restore(desiredInputs, mediaFileId, requested);
        restore(failures, mediaFileId, failure);
        restore(rows, mediaFileId, row);
        restore(keyframes, mediaFileId, knowledge);
        restore(chapters, mediaFileId, chapterKnowledge);
        restore(measurements, mediaFileId, measurement);
      }

      throw rejected;
    }
  }

  private static <T> void restore(Map<UUID, T> values, UUID mediaFileId, Optional<T> value) {
    value.ifPresentOrElse(
        earlier -> values.put(mediaFileId, earlier), () -> values.remove(mediaFileId));
  }

  /**
   * Deletes the media file as the database would: its outcome, requested inputs and failure go with
   * it, and later writes for it are rejected.
   */
  public void deleteMediaFile(UUID mediaFileId) {
    rowLocks.holding(
        mediaFileId,
        () -> {
          synchronized (this) {
            deletedMediaFiles.add(mediaFileId);
            rows.remove(mediaFileId);
            keyframes.remove(mediaFileId);
            chapters.remove(mediaFileId);
            desiredInputs.remove(mediaFileId);
            failures.remove(mediaFileId);
          }

          return null;
        });
  }

  public synchronized List<ProbePublication> publications() {
    return List.copyOf(publications);
  }

  /** The media file ids of each chapter read, one list per read. */
  public List<List<UUID>> chapterReads() {
    return List.copyOf(chapterReads);
  }
}
