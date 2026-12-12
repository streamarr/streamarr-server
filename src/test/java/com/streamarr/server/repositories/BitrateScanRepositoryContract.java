package com.streamarr.server.repositories;

import static com.streamarr.server.fixtures.BitrateScanChunkFixture.SURROUND;
import static com.streamarr.server.fixtures.BitrateScanChunkFixture.chunk;
import static com.streamarr.server.fixtures.BitrateScanChunkFixture.flacChunk;
import static com.streamarr.server.fixtures.BitrateScanChunkFixture.flacStream;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.streamarr.server.domain.streaming.FlacMeasurement;
import com.streamarr.server.domain.streaming.FlacOutput;
import com.streamarr.server.domain.streaming.KeyframeIntervalCounts;
import com.streamarr.server.domain.streaming.MeasuredStream;
import com.streamarr.server.domain.streaming.StreamMeasurementSource;
import com.streamarr.server.domain.streaming.StreamMeasurementUnavailableReason;
import com.streamarr.server.domain.streaming.StreamMeasurements;
import com.streamarr.server.domain.task.BitrateScanChunkPublication;
import com.streamarr.server.domain.task.BitrateScanKey;
import com.streamarr.server.domain.task.StoredBitrateScanChunk;
import com.streamarr.server.domain.task.StreamMeasurementPublication;
import com.streamarr.server.repositories.media.BitrateScanRepository;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The bitrate scan rules that every {@link BitrateScanRepository} keeps (ADR 0054), so the fake
 * that unit tests use behaves as the PostgreSQL repository does.
 */
public interface BitrateScanRepositoryContract {

  BitrateScanRepository repository();

  /** Creates a media file whose stored outcome needs a bitrate scan, and returns the scan's key. */
  StoredScan createFileNeedingScan();

  /** Replaces the file's stored outcome with one whose keyframe positions differ. */
  BitrateScanKey storeOtherKeyframePositions(UUID mediaFileId);

  /** A media file and the key of its bitrate scan. */
  record StoredScan(UUID mediaFileId, BitrateScanKey key) {}

  @Test
  @DisplayName("Should keep each FLAC output separate from packets when a scan resumes")
  default void shouldKeepEachFlacOutputSeparateFromPacketsWhenAScanResumes() {
    var packet = createFileNeedingScan();
    var flac = flacScan(packet);
    var chunk = flacChunk(0, flacStream(0).build());

    assertThat(repository().storeChunk(publication(flac, chunk))).isTrue();
    assertThat(repository().findChunks(packet.mediaFileId(), packet.key())).isEmpty();
    assertThat(repository().findChunks(flac.mediaFileId(), flac.key())).containsExactly(chunk);
  }

  @Test
  @DisplayName("Should keep FLAC and packet measurements independent when each gets a result")
  default void shouldKeepFlacAndPacketMeasurementsIndependentWhenEachGetsAResult() {
    var packet = createFileNeedingScan();
    var flac = flacScan(packet);
    var id = packet.mediaFileId();
    var measured = measuredFlac();

    assertThat(repository().findFlacMeasurement(id, flac.key())).isEmpty();
    assertThat(repository().publishFlacMeasurement(id, flac.key(), measured)).isTrue();
    assertThat(repository().findBitrateScanInputs(id)).isPresent();
    assertThat(repository().publishMeasurement(measurementOf(packet))).isTrue();
    assertThat(repository().findFlacMeasurement(id, flac.key())).contains(measured);
    assertThat(repository().findFlacMeasurement(id, packet.key())).isEmpty();
    assertThat(
            repository()
                .publishFlacMeasurement(
                    id, flac.key(), FlacMeasurement.Unavailable.FAILED_ATTEMPTS))
        .isTrue();
    assertThat(repository().findFlacMeasurement(id, flac.key()))
        .contains(FlacMeasurement.Unavailable.FAILED_ATTEMPTS);
    assertThat(repository().findBitrateScanInputs(id)).isEmpty();
  }

  @Test
  @DisplayName("Should replace the missing rate mark when the requested outputs can be measured")
  default void shouldReplaceTheMissingRateMarkWhenTheRequestedOutputsCanBeMeasured() {
    var scan = flacScan(createFileNeedingScan());
    var id = scan.mediaFileId();
    assertThat(
            repository()
                .publishFlacMeasurement(
                    id, scan.key(), FlacMeasurement.Unavailable.INVALID_SAMPLE_RATE))
        .isTrue();
    assertThat(repository().findFlacMeasurement(id, scan.key()))
        .contains(FlacMeasurement.Unavailable.INVALID_SAMPLE_RATE);

    assertThat(repository().publishFlacMeasurement(id, scan.key(), measuredFlac())).isTrue();
    assertThat(repository().findFlacMeasurement(id, scan.key())).contains(measuredFlac());
  }

  @Test
  @DisplayName("Should discard a stale FLAC result when the keyframe positions change")
  default void shouldDiscardAStaleFlacResultWhenTheKeyframePositionsChange() {
    var scan = flacScan(createFileNeedingScan());
    var id = scan.mediaFileId();
    assertThat(repository().publishFlacMeasurement(id, scan.key(), measuredFlac())).isTrue();

    var current = flacScan(new StoredScan(id, storeOtherKeyframePositions(id)));
    assertThat(repository().findFlacMeasurement(id, scan.key())).isEmpty();
    assertThat(repository().publishFlacMeasurement(id, current.key(), measuredFlac())).isTrue();
    assertThat(
            repository()
                .publishFlacMeasurement(
                    id, scan.key(), FlacMeasurement.Unavailable.FAILED_ATTEMPTS))
        .isFalse();
    assertThat(repository().findFlacMeasurement(id, current.key())).contains(measuredFlac());
  }

  @Test
  @DisplayName(
      "Should preserve the current result when FLAC publication names the wrong version or coverage")
  default void shouldPreserveTheCurrentResultWhenFlacPublicationNamesTheWrongVersionOrCoverage() {
    var packet = createFileNeedingScan();
    var flac = flacScan(packet);
    var id = packet.mediaFileId();
    assertThat(repository().publishFlacMeasurement(id, flac.key(), measuredFlac())).isTrue();

    assertThat(
            repository()
                .publishFlacMeasurement(
                    id, packet.key(), FlacMeasurement.Unavailable.FAILED_ATTEMPTS))
        .isFalse();
    assertThat(
            repository()
                .publishFlacMeasurement(
                    id, flac.key(), measuredFlac(flacFrames().streamIndex(3).build())))
        .isFalse();
    var shortStream =
        flacFrames()
            .keyframeIntervalBytes(KeyframeIntervalCounts.of(240_000))
            .keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(40))
            .build();
    assertThat(repository().publishFlacMeasurement(id, flac.key(), measuredFlac(shortStream)))
        .isFalse();

    assertThat(repository().findFlacMeasurement(id, flac.key())).contains(measuredFlac());
  }

  static FlacMeasurement.Measured measuredFlac() {
    return measuredFlac(flacFrames().build());
  }

  private static FlacMeasurement.Measured measuredFlac(MeasuredStream frames) {
    return new FlacMeasurement.Measured(List.of(new FlacMeasurement.Track(SURROUND, frames)));
  }

  static MeasuredStream.MeasuredStreamBuilder flacFrames() {
    return MeasuredStream.builder()
        .streamIndex(1)
        .measuredBytes(240_000)
        .packetCount(40)
        .timeBaseNumerator(1)
        .timeBaseDenominator(48_000)
        .measuredDuration(96_000)
        .keyframeIntervalBytes(KeyframeIntervalCounts.of(110_000, 130_000))
        .keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(20, 20));
  }

  @Test
  @DisplayName("Should reject a chunk when its outputs belong to another measurement version")
  default void shouldRejectAChunkWhenItsOutputsBelongToAnotherMeasurementVersion() {
    var packet = createFileNeedingScan();
    var flac = flacScan(packet);

    assertThat(repository().storeChunk(publication(flac, flacChunk(0)))).isFalse();
    assertThat(repository().storeChunk(publication(flac, chunk(0, 1)))).isFalse();
    assertThat(repository().storeChunk(publication(packet, flacChunk(1, flacStream(1).build()))))
        .isFalse();
    assertThat(repository().findChunks(packet.mediaFileId(), packet.key())).isEmpty();
    assertThat(repository().findChunks(flac.mediaFileId(), flac.key())).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("unusableTracks")
  @DisplayName(
      "Should refuse FLAC publication when any measured track has unusable counts or timing")
  default void shouldRefuseFlacPublicationWhenAnyMeasuredTrackHasUnusableCountsOrTiming(
      String ignoredName, MeasuredStream stream) {
    var scan = flacScan(createFileNeedingScan());

    assertThat(
            repository()
                .publishFlacMeasurement(scan.mediaFileId(), scan.key(), measuredFlac(stream)))
        .isFalse();
    assertThat(repository().findFlacMeasurement(scan.mediaFileId(), scan.key())).isEmpty();
  }

  static Stream<Arguments> unusableTracks() {
    return Stream.of(
        arguments("wrong time unit", flacFrames().timeBaseNumerator(2).build()),
        arguments("wrong rate", flacFrames().timeBaseDenominator(44_100).build()),
        arguments("no duration", flacFrames().measuredDuration(0).build()),
        arguments("no frames", flacFrames().packetCount(0).build()),
        arguments("no payload", flacFrames().measuredBytes(0).build()),
        arguments("wrong payload total", flacFrames().measuredBytes(240_001).build()),
        arguments("wrong frame total", flacFrames().packetCount(41).build()),
        arguments(
            "one frame cannot hold the payload",
            flacFrames().keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(1, 39)).build()),
        arguments(
            "frames without bytes",
            flacFrames().keyframeIntervalBytes(KeyframeIntervalCounts.of(0, 240_000)).build()),
        arguments(
            "bytes without frames",
            flacFrames().keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(0, 40)).build()));
  }

  @Test
  @DisplayName("Should keep the FLAC measurement when a packet copy changes the packets")
  default void shouldKeepTheFlacMeasurementWhenAPacketCopyChangesThePackets() {
    var packet = createFileNeedingScan();
    var scan = flacScan(packet);
    var id = scan.mediaFileId();
    assertThat(repository().publishFlacMeasurement(id, scan.key(), measuredFlac())).isTrue();

    assertThat(
            repository()
                .markMeasurementUnavailable(
                    id, packet.key(), StreamMeasurementUnavailableReason.COPY_CHANGES_PACKETS))
        .isTrue();

    assertThat(repository().findFlacMeasurement(id, scan.key())).contains(measuredFlac());
    assertThat(repository().findBitrateScanInputs(id)).isEmpty();
  }

  static StoredScan flacScan(StoredScan scan) {
    var key = scan.key();
    return new StoredScan(
        scan.mediaFileId(),
        new BitrateScanKey(
            key.snapshot(), key.keyframePositionsDigest(), FlacOutput.MEASUREMENT_VERSION));
  }

  @Test
  @DisplayName("Should read the stored chunks in interval order when the key's chunks are stored")
  default void shouldReadTheStoredChunksInIntervalOrderWhenTheKeysChunksAreStored() {
    var scan = createFileNeedingScan();

    assertThat(repository().storeChunk(publication(scan, chunk(2, 2)))).isTrue();
    assertThat(repository().storeChunk(publication(scan, chunk(0, 2)))).isTrue();

    assertThat(repository().findChunks(scan.mediaFileId(), scan.key()))
        .containsExactly(chunk(0, 2), chunk(2, 2));
  }

  @Test
  @DisplayName("Should keep the first chunk when a chunk from the same interval is stored again")
  default void shouldKeepTheFirstChunkWhenAChunkFromTheSameIntervalIsStoredAgain() {
    var scan = createFileNeedingScan();
    repository().storeChunk(publication(scan, chunk(0, 2)));

    assertThat(repository().storeChunk(publication(scan, chunk(0, 1)))).isFalse();

    assertThat(repository().findChunks(scan.mediaFileId(), scan.key()))
        .containsExactly(chunk(0, 2));
  }

  @Test
  @DisplayName("Should store no chunk when the stored outcome no longer holds the chunk's key")
  default void shouldStoreNoChunkWhenTheStoredOutcomeNoLongerHoldsTheChunksKey() {
    var scan = createFileNeedingScan();
    var current = storeOtherKeyframePositions(scan.mediaFileId());

    assertThat(repository().storeChunk(publication(scan, chunk(0, 2)))).isFalse();

    assertThat(repository().findChunks(scan.mediaFileId(), scan.key())).isEmpty();
    assertThat(repository().findChunks(scan.mediaFileId(), current)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should delete only the chunks of another measurement version when the chunks of the key"
          + " remain")
  default void shouldDeleteOnlyTheChunksOfAnotherMeasurementVersionWhenTheKeysChunksRemain() {
    var scan = createFileNeedingScan();
    var otherVersion = otherMeasurementVersion(scan);
    repository().storeChunk(publication(scan, chunk(0, 2)));
    repository().storeChunk(publication(otherVersion, chunk(2, 2)));

    repository().deleteChunksNotFollowing(scan.mediaFileId(), scan.key());

    assertThat(repository().findChunks(scan.mediaFileId(), otherVersion.key())).isEmpty();
    assertThat(repository().findChunks(scan.mediaFileId(), scan.key()))
        .containsExactly(chunk(0, 2));
  }

  @Test
  @DisplayName(
      "Should delete the stored chunks when the stored outcome's keyframe positions change")
  default void shouldDeleteTheStoredChunksWhenTheStoredOutcomesKeyframePositionsChange() {
    var scan = createFileNeedingScan();
    repository().storeChunk(publication(scan, chunk(0, 2)));

    var current =
        new StoredScan(scan.mediaFileId(), storeOtherKeyframePositions(scan.mediaFileId()));

    assertThat(repository().findChunks(scan.mediaFileId(), scan.key())).isEmpty();
    assertThat(repository().storeChunk(publication(current, chunk(0, 1))))
        .as("The new positions' first chunk takes the interval")
        .isTrue();
  }

  @Test
  @DisplayName("Should delete every chunk of the file when its chunks are deleted")
  default void shouldDeleteEveryChunkOfTheFileWhenItsChunksAreDeleted() {
    var scan = createFileNeedingScan();
    repository().storeChunk(publication(scan, chunk(0, 2)));

    repository().deleteChunks(scan.mediaFileId());

    assertThat(repository().findChunks(scan.mediaFileId(), scan.key())).isEmpty();
  }

  @Test
  @DisplayName("Should need no scan when the scan publishes the measurement of its key")
  default void shouldNeedNoScanWhenTheScanPublishesTheMeasurementOfItsKey() {
    var scan = createFileNeedingScan();
    assertThat(repository().findBitrateScanInputs(scan.mediaFileId()))
        .hasValueSatisfying(inputs -> assertThat(inputs.key()).isEqualTo(scan.key()));

    assertThat(repository().publishMeasurement(measurementOf(scan))).isTrue();

    assertThat(repository().findBitrateScanInputs(scan.mediaFileId())).isEmpty();
  }

  @Test
  @DisplayName("Should need a scan of the new key when the stored outcome changes after a scan")
  default void shouldNeedAScanOfTheNewKeyWhenTheStoredOutcomeChangesAfterAScan() {
    var scan = createFileNeedingScan();
    repository().publishMeasurement(measurementOf(scan));

    var current = storeOtherKeyframePositions(scan.mediaFileId());

    assertThat(repository().findBitrateScanInputs(scan.mediaFileId()))
        .hasValueSatisfying(inputs -> assertThat(inputs.key()).isEqualTo(current));
  }

  @Test
  @DisplayName("Should need no scan when the scan marks the measurement of its key unavailable")
  default void shouldNeedNoScanWhenTheScanMarksTheMeasurementOfItsKeyUnavailable() {
    var scan = createFileNeedingScan();

    assertThat(
            repository()
                .markMeasurementUnavailable(
                    scan.mediaFileId(),
                    scan.key(),
                    StreamMeasurementUnavailableReason.COPY_CHANGES_PACKETS))
        .isTrue();

    assertThat(repository().findBitrateScanInputs(scan.mediaFileId())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should store neither a measurement nor a mark when the stored outcome no longer holds the"
          + " key")
  default void shouldStoreNeitherAMeasurementNorAMarkWhenTheStoredOutcomeNoLongerHoldsTheKey() {
    var scan = createFileNeedingScan();
    var current = storeOtherKeyframePositions(scan.mediaFileId());

    assertThat(repository().publishMeasurement(measurementOf(scan))).isFalse();
    assertThat(
            repository()
                .markMeasurementUnavailable(
                    scan.mediaFileId(),
                    scan.key(),
                    StreamMeasurementUnavailableReason.FAILED_ATTEMPTS))
        .isFalse();

    assertThat(repository().findBitrateScanInputs(scan.mediaFileId()))
        .hasValueSatisfying(inputs -> assertThat(inputs.key()).isEqualTo(current));
  }

  @Test
  @DisplayName("Should store no measurement when the key names another measurement version")
  default void shouldStoreNoMeasurementWhenTheKeyNamesAnotherMeasurementVersion() {
    var scan = createFileNeedingScan();
    var otherVersion = otherMeasurementVersion(scan);

    assertThat(repository().publishMeasurement(measurementOf(otherVersion))).isFalse();
    assertThat(
            repository()
                .markMeasurementUnavailable(
                    scan.mediaFileId(),
                    otherVersion.key(),
                    StreamMeasurementUnavailableReason.FAILED_ATTEMPTS))
        .isFalse();

    assertThat(repository().findBitrateScanInputs(scan.mediaFileId())).isPresent();
  }

  private static StoredScan otherMeasurementVersion(StoredScan scan) {
    var key = scan.key();
    return new StoredScan(
        scan.mediaFileId(),
        new BitrateScanKey(
            key.snapshot(), key.keyframePositionsDigest(), key.measurementVersion() - 1));
  }

  private static BitrateScanChunkPublication publication(
      StoredScan scan, StoredBitrateScanChunk chunk) {
    return BitrateScanChunkPublication.builder()
        .mediaFileId(scan.mediaFileId())
        .key(scan.key())
        .chunk(chunk)
        .build();
  }

  private static StreamMeasurementPublication measurementOf(StoredScan scan) {
    return StreamMeasurementPublication.builder()
        .mediaFileId(scan.mediaFileId())
        .key(scan.key())
        .measurements(
            new StreamMeasurements(
                StreamMeasurementSource.BITRATE_SCAN,
                List.of(
                    MeasuredStream.builder()
                        .streamIndex(0)
                        .measuredBytes(200)
                        .packetCount(2)
                        .timeBaseNumerator(1)
                        .timeBaseDenominator(90_000)
                        .measuredDuration(180_000)
                        .keyframeIntervalBytes(KeyframeIntervalCounts.of(100, 100))
                        .keyframeIntervalPacketCounts(KeyframeIntervalCounts.of(1, 1))
                        .build())))
        .build();
  }
}
