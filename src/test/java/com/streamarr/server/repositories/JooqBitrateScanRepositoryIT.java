package com.streamarr.server.repositories;

import static com.streamarr.server.fixtures.StreamMeasurementFixture.measurement;
import static com.streamarr.server.fixtures.StreamMeasurementFixture.positions;
import static com.streamarr.server.jooq.generated.tables.MediaFileBitrateScanChunkStream.MEDIA_FILE_BITRATE_SCAN_CHUNK_STREAM;
import static com.streamarr.server.jooq.generated.tables.MediaFileKeyframePositions.MEDIA_FILE_KEYFRAME_POSITIONS;
import static com.streamarr.server.jooq.generated.tables.MediaFileMeasuredFlacStream.MEDIA_FILE_MEASURED_FLAC_STREAM;
import static com.streamarr.server.jooq.generated.tables.MediaFileStreamMeasurement.MEDIA_FILE_STREAM_MEASUREMENT;
import static com.streamarr.server.repositories.BitrateScanRepositoryContract.flacFrames;
import static com.streamarr.server.repositories.BitrateScanRepositoryContract.flacScan;
import static com.streamarr.server.repositories.BitrateScanRepositoryContract.measuredFlac;
import static com.streamarr.server.support.PostgresLockTestSupport.awaitBlockedBackendPidRunning;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.ChosenVideoStream;
import com.streamarr.server.domain.streaming.FlacMeasurement;
import com.streamarr.server.domain.streaming.FlacOutput;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePacketScanReason;
import com.streamarr.server.domain.streaming.KeyframePositionSource;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.ProbeContainer;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamMeasurementUnavailableReason;
import com.streamarr.server.domain.streaming.StreamMeasurements;
import com.streamarr.server.domain.streaming.WrittenSamples;
import com.streamarr.server.domain.task.BitrateScanChunkPublication;
import com.streamarr.server.domain.task.BitrateScanInputs;
import com.streamarr.server.domain.task.BitrateScanKey;
import com.streamarr.server.domain.task.KeyframePacketScanPublication;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.domain.task.StreamMeasurementPublication;
import com.streamarr.server.exceptions.MalformedStreamMeasurementException;
import com.streamarr.server.fixtures.BitrateScanChunkFixture;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.repositories.media.BitrateScanRepository;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.support.ConstraintViolations;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Bitrate Scan Repository Integration Tests")
class JooqBitrateScanRepositoryIT extends AbstractIntegrationTest
    implements BitrateScanRepositoryContract {

  private static final SourceFileSnapshot SNAPSHOT =
      new SourceFileSnapshot(1_234, Instant.parse("2026-10-30T10:00:00Z"));
  private static final String MATROSKA = "matroska,webm";
  private static final String MP4 = "mov,mp4,m4a,3gp,3g2,mj2";
  private static final String MPEG_TS = "mpegts";
  private static final int EARLIER_VERSION = ProbeVersion.CURRENT - 1;

  @Autowired private BitrateScanRepository repository;
  @Autowired private MediaFileContainerInfoRepository outcomes;
  @Autowired private MediaFileRepository mediaFiles;
  @Autowired private LibraryRepository libraries;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private DSLContext dsl;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbc;

  private final List<MediaFile> createdFiles = new ArrayList<>();
  private final List<Library> createdLibraries = new ArrayList<>();

  @AfterEach
  void removeCreatedFiles() {
    mediaFiles.deleteAll(createdFiles);
    libraries.deleteAll(createdLibraries);
  }

  @Override
  public BitrateScanRepository repository() {
    return repository;
  }

  @Override
  public StoredScan createFileNeedingScan() {
    var mediaFileId = createMediaFile();
    outcomes.publish(publication(mediaFileId, 1, outcome().build()));
    return new StoredScan(mediaFileId, currentKey(mediaFileId));
  }

  @Override
  public BitrateScanKey storeOtherKeyframePositions(UUID mediaFileId) {
    outcomes.publish(
        publication(mediaFileId, 1, outcome().keyframes(known(positions(45_000))).build()));
    return currentKey(mediaFileId);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("scannedOutcomes")
  @DisplayName("Should need a scan when the stored outcome has a copyable video and its positions")
  void shouldNeedAScanWhenTheStoredOutcomeHasACopyableVideoAndItsPositions(
      String description, ProbeOutcome.Success outcome) {
    var mediaFileId = createMediaFile();

    outcomes.publish(publication(mediaFileId, 1, outcome));

    assertThat(repository.findBitrateScanInputs(mediaFileId)).isPresent();
  }

  private static Stream<Arguments> scannedOutcomes() {
    return Stream.of(
        arguments("H.264 in Matroska", outcome().build()),
        arguments("HEVC", outcome().streams(List.of(video("hevc").build())).build()),
        arguments("AV1", outcome().streams(List.of(video("av1").build())).build()),
        arguments(
            "MP4 with positions from a packet scan",
            outcome()
                .container(container(MP4))
                .keyframes(known(positions(90_000, KeyframePositionSource.PACKET_SCAN)))
                .build()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("unscannedOutcomes")
  @DisplayName("Should need no scan when the stored outcome gives a copy nothing to measure")
  void shouldNeedNoScanWhenTheStoredOutcomeGivesACopyNothingToMeasure(
      String description, ProbeOutcome outcome) {
    var mediaFileId = createMediaFile();

    outcomes.publish(publication(mediaFileId, 1, outcome));

    assertThat(repository.findBitrateScanInputs(mediaFileId)).isEmpty();
  }

  private static Stream<Arguments> unscannedOutcomes() {
    return Stream.of(
        arguments("MPEG-2 video", outcome().streams(List.of(video("mpeg2video").build())).build()),
        arguments(
            "MP4 with positions from its sample tables",
            outcome().container(container(MP4)).build()),
        arguments(
            "positions that need a packet scan",
            outcome()
                .keyframes(
                    new KeyframeKnowledge.PacketScanRequired(
                        KeyframePacketScanReason.NO_CONTAINER_INDEX))
                .build()),
        arguments("a failed probe", new ProbeOutcome.Failure(ProbeError.INVALID_MEDIA)));
  }

  @Test
  @DisplayName(
      "Should read the positions, the duration, the audio streams and the probed bitrate when the"
          + " file needs a scan")
  void shouldReadThePositionsDurationAudioStreamsAndProbedBitrateWhenTheFileNeedsAScan() {
    var mediaFileId = createMediaFile();
    outcomes.publish(
        publication(
            mediaFileId,
            1,
            outcome()
                .streams(
                    List.of(
                        video("h264").bitrate(OptionalLong.of(8_000_000)).build(),
                        audio(1),
                        StreamInfo.builder().index(2).codecType("subtitle").build(),
                        audio(3)))
                .build()));

    assertThat(repository.findBitrateScanInputs(mediaFileId))
        .hasValueSatisfying(
            inputs -> {
              assertThat(inputs.key())
                  .isEqualTo(
                      new BitrateScanKey(
                          SNAPSHOT,
                          inputs.key().keyframePositionsDigest(),
                          StreamMeasurements.CURRENT_VERSION));
              assertThat(inputs.positions()).isEqualTo(positions(90_000));
              assertThat(inputs.containerDuration()).contains(Duration.ofMillis(2_500));
              assertThat(inputs.audioStreamIndexes()).containsExactly(1, 3);
              assertThat(inputs.chosenVideoHasProbedBitrate()).isTrue();
            });
  }

  @Test
  @DisplayName(
      "Should keep the stored chunks when a probe stores the same keyframe positions again")
  void shouldKeepTheStoredChunksWhenAProbeStoresTheSameKeyframePositionsAgain() {
    var scan = createFileNeedingScan();
    repository.storeChunk(chunkPublication(scan));

    outcomes.publish(publication(scan.mediaFileId(), 2, outcome().build()));

    assertThat(currentKey(scan.mediaFileId())).isEqualTo(scan.key());
    assertThat(repository.findChunks(scan.mediaFileId(), scan.key())).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should delete the stored chunks when a probe stores other keyframe positions, even once the"
          + " earlier positions return")
  void shouldDeleteTheStoredChunksWhenAProbeStoresOtherKeyframePositionsEvenOnceTheyReturn() {
    var scan = createFileNeedingScan();
    repository.storeChunk(chunkPublication(scan));
    storeOtherKeyframePositions(scan.mediaFileId());

    storeKeyframePositionsAgain(scan.mediaFileId());

    assertThat(repository.findChunks(scan.mediaFileId(), scan.key())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep the current measurement when a scan of earlier inputs publishes its measurement")
  void shouldKeepTheCurrentMeasurementWhenAScanOfEarlierInputsPublishesItsMeasurement() {
    var earlier = createFileNeedingScan();
    var current =
        new StoredScan(earlier.mediaFileId(), storeOtherKeyframePositions(earlier.mediaFileId()));
    var measurement = measurementOf(current);
    repository.publishMeasurement(measurement);

    assertThat(repository.publishMeasurement(measurementOf(earlier))).isFalse();

    assertThat(outcomes.findStreamMeasurements(earlier.mediaFileId()))
        .contains(measurement.measurements());
  }

  @Test
  @DisplayName(
      "Should keep the measurement when a new probe of the unchanged file keeps the scanned"
          + " keyframe positions")
  void shouldKeepTheMeasurementWhenANewProbeOfTheUnchangedFileKeepsTheScannedPositions() {
    var mediaFileId = storeMeasuredPacketScan();

    probeAgainKeepingScannedPositions(mediaFileId);

    assertThat(outcomes.findStreamMeasurements(mediaFileId)).contains(measurement());
    assertThat(repository.findBitrateScanInputs(mediaFileId)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep the measurement when the owed packet scan stores the kept keyframe positions"
          + " again")
  void shouldKeepTheMeasurementWhenTheOwedPacketScanStoresTheKeptPositionsAgain() {
    var mediaFileId = storeMeasuredPacketScan();
    probeAgainKeepingScannedPositions(mediaFileId);

    var published =
        outcomes.publishKeyframePacketScan(
            packetScanBuilder(mediaFileId)
                .probeVersion(ProbeVersion.CURRENT)
                .keyframes(known(scannedPositions()))
                .build());

    assertThat(published).isTrue();
    assertThat(outcomes.findKeyframeKnowledge(mediaFileId)).contains(known(scannedPositions()));
    assertThat(outcomes.findStreamMeasurements(mediaFileId)).contains(measurement());
    assertThat(repository.findBitrateScanInputs(mediaFileId)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should need a scan of the new keyframe positions when the owed packet scan stores other"
          + " positions in place of the kept ones")
  void shouldNeedAScanOfTheNewPositionsWhenTheOwedPacketScanStoresOtherPositions() {
    var mediaFileId = storeMeasuredPacketScan();
    probeAgainKeepingScannedPositions(mediaFileId);
    var rescanned = positions(45_000, KeyframePositionSource.PACKET_SCAN);

    var published =
        outcomes.publishKeyframePacketScan(
            packetScanBuilder(mediaFileId)
                .probeVersion(ProbeVersion.CURRENT)
                .keyframes(known(rescanned))
                .build());

    assertThat(published).isTrue();
    assertThat(outcomes.findStreamMeasurements(mediaFileId)).isEmpty();
    assertThat(repository.findBitrateScanInputs(mediaFileId))
        .hasValueSatisfying(inputs -> assertThat(inputs.positions()).isEqualTo(rescanned));
  }

  @Test
  @DisplayName("Should require the caller's transaction when the scan inputs are locked")
  void shouldRequireTheCallersTransactionWhenTheScanInputsAreLocked() {
    var scan = createFileNeedingScan();
    var mediaFileId = scan.mediaFileId();

    assertThatExceptionOfType(IllegalTransactionStateException.class)
        .isThrownBy(() -> repository.lockBitrateScanInputs(mediaFileId));
    assertThat(lockedInputs(scan.mediaFileId()))
        .hasValueSatisfying(inputs -> assertThat(inputs.key()).isEqualTo(scan.key()));
    assertThat(lockedInputs(UUID.randomUUID())).isEmpty();
  }

  // V111 widens the reasons that V110's check allowed, so every stored row satisfies the new check.
  // Validating it would only scan the table under ACCESS EXCLUSIVE.
  @Test
  @DisplayName("Should leave the unavailable reason constraint unvalidated when V111 widens it")
  void shouldLeaveTheUnavailableReasonConstraintUnvalidatedWhenV111WidensIt() {
    var validated =
        dsl.fetchSingle(
                """
                SELECT convalidated FROM pg_constraint
                WHERE conrelid = ?::regclass AND conname = ?
                """,
                MEDIA_FILE_STREAM_MEASUREMENT.getName(),
                "media_file_stream_measurement_unavailable_reason_check")
            .get(0, Boolean.class);

    assertThat(validated).isFalse();
  }

  @Test
  @DisplayName(
      "Should refuse an unavailable reason V111 does not name when a stored mark changes to it")
  void shouldRefuseAnUnavailableReasonV111DoesNotNameWhenAStoredMarkChangesToIt() {
    var scan = createFileNeedingScan();
    var mediaFileId = scan.mediaFileId();
    repository.markMeasurementUnavailable(
        mediaFileId, scan.key(), StreamMeasurementUnavailableReason.COPY_CHANGES_PACKETS);

    var unnamedReason =
        dsl.update(MEDIA_FILE_STREAM_MEASUREMENT)
            .set(MEDIA_FILE_STREAM_MEASUREMENT.UNAVAILABLE_REASON, "NO_PACKETS")
            .where(MEDIA_FILE_STREAM_MEASUREMENT.MEDIA_FILE_ID.eq(mediaFileId));

    assertThatThrownBy(unnamedReason::execute)
        .isInstanceOf(DataIntegrityViolationException.class)
        .extracting(ConstraintViolations::constraintName)
        .isEqualTo("media_file_stream_measurement_unavailable_reason_check");
  }

  @Test
  @DisplayName("Should preserve FLAC and packet rows when only the probe version changes")
  void shouldPreserveFlacAndPacketRowsWhenOnlyTheProbeVersionChanges() {
    var packet = createFileNeedingScan();
    var flac = flacScan(packet);
    var id = packet.mediaFileId();
    assertThat(repository.publishMeasurement(measurementOf(packet))).isTrue();
    assertThat(repository.publishFlacMeasurement(id, flac.key(), measuredFlac())).isTrue();

    assertThat(outcomes.publish(publication(id, 2, outcome().build()))).isTrue();

    assertThat(outcomes.findStreamMeasurements(id)).contains(measurement());
    assertThat(repository.findFlacMeasurement(id, flac.key())).contains(measuredFlac());
  }

  @Test
  @DisplayName("Should leave packet bytes intact when FLAC fails after a packet measurement")
  void shouldLeavePacketBytesIntactWhenFlacFailsAfterAPacketMeasurement() {
    var packet = createFileNeedingScan();
    var id = packet.mediaFileId();
    assertThat(repository.publishMeasurement(measurementOf(packet))).isTrue();
    var flac = flacScan(packet);
    assertThat(repository.publishFlacMeasurement(id, flac.key(), measuredFlac())).isTrue();

    assertThat(
            repository.publishFlacMeasurement(
                id, flac.key(), FlacMeasurement.Unavailable.FAILED_ATTEMPTS))
        .isTrue();

    assertThat(outcomes.findStreamMeasurements(id)).contains(measurement());
    assertThat(
            dsl.fetchCount(
                MEDIA_FILE_MEASURED_FLAC_STREAM,
                MEDIA_FILE_MEASURED_FLAC_STREAM.MEDIA_FILE_ID.eq(id)))
        .isZero();
  }

  private enum FlacWrite {
    STAGED_CHUNK,
    FILE_OUTCOME
  }

  private boolean writeBehindProbe(UUID id, String queryPattern, Callable<Boolean> write)
      throws Exception {
    try (var observer = dataSource.getConnection();
        var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var published =
          new TransactionTemplate(transactionManager)
              .execute(
                  _ -> {
                    storeOtherKeyframePositions(id);
                    var blocker = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                    var waiting = workers.submit(write);
                    awaitBlockedBackendPidRunning(observer, blocker, queryPattern);
                    return waiting;
                  });

      return published.get(5, TimeUnit.SECONDS);
    }
  }

  private boolean writeFlac(FlacWrite write, StoredScan scan) {
    return switch (write) {
      case STAGED_CHUNK -> repository.storeChunk(flacPublication(scan));
      case FILE_OUTCOME ->
          repository.publishFlacMeasurement(scan.mediaFileId(), scan.key(), measuredFlac());
    };
  }

  @ParameterizedTest
  @EnumSource(FlacWrite.class)
  @DisplayName(
      "Should discard a waiting FLAC publication when a probe changes the keyframes under the file lock")
  void shouldDiscardAWaitingFlacPublicationWhenAProbeChangesTheKeyframesUnderTheFileLock(
      FlacWrite write) throws Exception {
    var scan = flacScan(createFileNeedingScan());
    var id = scan.mediaFileId();
    var stored = writeBehindProbe(id, "%media_file%for update%", () -> writeFlac(write, scan));

    assertThat(stored).isFalse();

    storeKeyframePositionsAgain(id);
    assertThat(repository.findChunks(id, scan.key())).isEmpty();
    assertThat(repository.findFlacMeasurement(id, scan.key())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should leave the first interval free for FLAC when a probe overtakes a packet write")
  void shouldLeaveTheFirstIntervalFreeForFlacWhenAProbeOvertakesAPacketWrite() throws Exception {
    var packet = createFileNeedingScan();
    var id = packet.mediaFileId();

    var stale =
        writeBehindProbe(id, "%media_file%", () -> repository.storeChunk(chunkPublication(packet)));
    var flac = flacScan(new StoredScan(id, currentKey(id)));
    var current = flacPublication(flac);
    var stored = repository.storeChunk(current);

    assertSoftly(
        check -> {
          check.assertThat(stale).as("Stale packet chunk stored").isFalse();
          check.assertThat(stored).as("Current FLAC chunk stored").isTrue();
          check.assertThat(repository.findChunks(id, packet.key())).isEmpty();
          check.assertThat(repository.findChunks(id, flac.key())).containsExactly(current.chunk());
        });
  }

  @Test
  @DisplayName("Should reject a partial output when storing a FLAC chunk")
  void shouldRejectAPartialOutputWhenStoringAFlacChunk() {
    var scan = flacScan(createFileNeedingScan());
    assertThat(repository.storeChunk(flacPublication(scan))).isTrue();
    var stream = MEDIA_FILE_BITRATE_SCAN_CHUNK_STREAM;
    var removeDepth =
        dsl.update(stream)
            .setNull(stream.FLAC_BIT_DEPTH)
            .where(stream.MEDIA_FILE_ID.eq(scan.mediaFileId()));

    assertThatThrownBy(removeDepth::execute)
        .isInstanceOf(DataIntegrityViolationException.class)
        .extracting(ConstraintViolations::constraintName)
        .isEqualTo("complete_flac_chunk_output");
  }

  @Test
  @DisplayName("Should discard chunks and outcomes when their media file is deleted")
  void shouldDiscardChunksAndOutcomesWhenTheirMediaFileIsDeleted() {
    var scan = flacScan(createFileNeedingScan());
    var id = scan.mediaFileId();
    assertThat(repository.publishFlacMeasurement(id, scan.key(), measuredFlac())).isTrue();
    var publication = flacPublication(scan);
    assertThat(repository.storeChunk(publication)).isTrue();

    mediaFiles.deleteById(id);
    createdFiles.removeIf(file -> file.getId().equals(id));

    assertThat(repository.findFlacMeasurement(id, scan.key())).isEmpty();
    assertThat(repository.findChunks(id, scan.key())).isEmpty();
    assertThat(repository.publishFlacMeasurement(id, scan.key(), measuredFlac())).isFalse();
    assertThat(repository.storeChunk(publication)).isFalse();
  }

  @Test
  @DisplayName(
      "Should publish both outputs when FLAC covers every audio stream across nonconsecutive indexes")
  void shouldPublishBothOutputsWhenFlacCoversEveryAudioStreamAcrossNonconsecutiveIndexes() {
    var id = createMediaFile();
    var streams = List.of(video("h264").build(), audio(1), audio(3));
    assertThat(outcomes.publish(publication(id, 1, outcome().streams(streams).build()))).isTrue();
    var scan = flacScan(new StoredScan(id, currentKey(id)));
    var main = measuredFlac().tracks().getFirst();
    var commentary =
        new FlacMeasurement.Track(
            new FlacOutput(ChannelLayout.STEREO, new WrittenSamples(44_100, 16)),
            flacFrames()
                .streamIndex(3)
                .timeBaseDenominator(44_100)
                .measuredDuration(88_200)
                .build());
    var both = new FlacMeasurement.Measured(List.of(main, commentary));

    assertThat(repository.publishFlacMeasurement(id, scan.key(), measuredFlac())).isFalse();
    assertThat(
            repository.publishFlacMeasurement(
                id, scan.key(), new FlacMeasurement.Measured(List.of(main, main))))
        .isFalse();
    assertThat(repository.findFlacMeasurement(id, scan.key())).isEmpty();
    assertThat(repository.publishFlacMeasurement(id, scan.key(), both)).isTrue();
    assertThat(repository.findFlacMeasurement(id, scan.key())).contains(both);
  }

  @Test
  @DisplayName("Should read no FLAC result when the measured outcome has lost its tracks")
  void shouldReadNoFlacResultWhenTheMeasuredOutcomeHasLostItsTracks() {
    var scan = flacScan(createFileNeedingScan());
    var id = scan.mediaFileId();
    assertThat(repository.publishFlacMeasurement(id, scan.key(), measuredFlac())).isTrue();
    var audio = MEDIA_FILE_MEASURED_FLAC_STREAM;
    assertThat(dsl.deleteFrom(audio).where(audio.MEDIA_FILE_ID.eq(id)).execute()).isOne();

    assertThat(repository.findFlacMeasurement(id, scan.key())).isEmpty();
  }

  @Test
  @DisplayName("Should keep reading packets when a malformed FLAC interval fails to decode")
  void shouldKeepReadingPacketsWhenAMalformedFlacIntervalFailsToDecode() {
    var packet = createFileNeedingScan();
    var key = flacScan(packet).key();
    var id = packet.mediaFileId();
    assertThat(repository.publishMeasurement(measurementOf(packet))).isTrue();
    assertThat(repository.publishFlacMeasurement(id, key, measuredFlac())).isTrue();
    var audio = MEDIA_FILE_MEASURED_FLAC_STREAM;
    assertThat(
            dsl.update(audio)
                .set(audio.ENCODED_INTERVAL_BYTES, new byte[9])
                .where(audio.MEDIA_FILE_ID.eq(id))
                .execute())
        .isOne();

    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            _ -> {
              assertThatExceptionOfType(MalformedStreamMeasurementException.class)
                  .isThrownBy(() -> repository.findFlacMeasurement(id, key));
              assertThat(outcomes.findStreamMeasurements(id)).contains(measurement());
            });
  }

  @Test
  @DisplayName("Should refuse an empty FLAC measurement when the file has no audio")
  void shouldRefuseAnEmptyFlacMeasurementWhenTheFileHasNoAudio() {
    var id = createMediaFile();
    var videoOnly = outcome().streams(List.of(video("h264").build())).build();
    assertThat(outcomes.publish(publication(id, 1, videoOnly))).isTrue();
    var scan = flacScan(new StoredScan(id, currentKey(id)));

    assertThat(
            repository.publishFlacMeasurement(
                id, scan.key(), new FlacMeasurement.Measured(List.of())))
        .isFalse();
    assertThat(repository.findFlacMeasurement(id, scan.key())).isEmpty();
  }

  @Test
  @DisplayName("Should request padded FLAC when sample tables cover a DTS-HD MA track")
  void shouldRequestPaddedFlacWhenSampleTablesCoverADtsHdMaTrack() {
    var id = createMediaFile();
    var track =
        audio(1).toBuilder()
            .codec(Optional.of("dts"))
            .audioProfile(Optional.of("DTS-HD MA + DTS:X"))
            .channels(OptionalInt.of(4))
            .comment(Optional.of(false))
            .audioProperties(
                Optional.of(
                    AudioStreamProperties.builder()
                        .channelLayout(Optional.of("3.1"))
                        .sampleFormat(Optional.of("s32"))
                        .build()))
            .sampleRate(OptionalInt.of(48_000))
            .bitDepth(OptionalInt.of(24))
            .build();
    var source =
        outcome()
            .container(container(MP4))
            .streams(List.of(video("h264").build(), track))
            .streamMeasurements(Optional.of(measurement()))
            .build();

    assertThat(outcomes.publish(publication(id, 7, source))).isTrue();

    var scan = repository.findBitrateScanInputs(id).orElseThrow();
    assertThat(scan.key().measurementVersion()).isEqualTo(3);
    assertThat(scan.flacOutputsByStreamIndex())
        .containsExactlyEntriesOf(
            Map.of(
                1,
                new FlacOutput(ChannelLayout.FIVE_POINT_ONE_SIDE, new WrittenSamples(48_000, 24))));
    assertThat(outcomes.findStreamMeasurements(id)).contains(measurement());
  }

  @Test
  @DisplayName("Should defer FLAC when a probe predates the audio facts")
  void shouldDeferFlacWhenAProbePredatesTheAudioFacts() {
    var id = createMediaFile();
    var lossless =
        audio(1).toBuilder().codec(Optional.of("alac")).sampleRate(OptionalInt.of(44_100)).build();
    var source =
        outcome()
            .container(container(MP4))
            .streams(List.of(video("h264").build(), lossless))
            .build();

    assertThat(outcomes.publish(publication(id, 6, source))).isTrue();

    assertThat(repository.findBitrateScanInputs(id)).isEmpty();
  }

  @Test
  @DisplayName("Should skip packet measurements when the stored keyframe count is wrong")
  void shouldSkipPacketMeasurementsWhenTheStoredKeyframeCountIsWrong() {
    var file = createFileNeedingScan();
    var positions = MEDIA_FILE_KEYFRAME_POSITIONS;
    dsl.update(positions)
        .set(positions.KEYFRAME_COUNT, 3)
        .where(positions.MEDIA_FILE_ID.eq(file.mediaFileId()))
        .execute();

    assertThat(repository.findBitrateScanInputs(file.mediaFileId())).isEmpty();
    assertThat(lockedInputs(file.mediaFileId())).isEmpty();
  }

  private Optional<BitrateScanInputs> lockedInputs(UUID mediaFileId) {
    return new TransactionTemplate(transactionManager)
        .execute(_ -> repository.lockBitrateScanInputs(mediaFileId));
  }

  // A file without a container index whose packet scan, at the earlier probe version, a bitrate
  // scan has measured.
  private UUID storeMeasuredPacketScan() {
    var mediaFileId = createMediaFile();
    assertThat(
            outcomes.publish(
                publication(mediaFileId, EARLIER_VERSION, packetScanRequiredOutcome())))
        .isTrue();
    assertThat(
            outcomes.publishKeyframePacketScan(
                packetScanBuilder(mediaFileId)
                    .probeVersion(EARLIER_VERSION)
                    .keyframes(known(scannedPositions()))
                    .build()))
        .isTrue();
    assertThat(
            repository.publishMeasurement(
                measurementOf(new StoredScan(mediaFileId, currentKey(mediaFileId)))))
        .isTrue();
    return mediaFileId;
  }

  // A probe of the current version that requires a packet scan of the unchanged file again.
  private void probeAgainKeepingScannedPositions(UUID mediaFileId) {
    assertThat(
            outcomes.publish(
                publication(mediaFileId, ProbeVersion.CURRENT, packetScanRequiredOutcome())))
        .isTrue();
    assertThat(outcomes.findKeyframeKnowledge(mediaFileId))
        .as("The new probe kept the scanned positions beside the packet scan that it owes")
        .contains(
            new KeyframeKnowledge.PacketScanRequiredWithKeptPositions(
                KeyframePacketScanReason.NO_CONTAINER_INDEX, scannedPositions()));
  }

  private static KeyframePacketScanPublication.KeyframePacketScanPublicationBuilder
      packetScanBuilder(UUID mediaFileId) {
    return KeyframePacketScanPublication.builder().mediaFileId(mediaFileId).snapshot(SNAPSHOT);
  }

  private static KeyframePositions scannedPositions() {
    return positions(90_000, KeyframePositionSource.PACKET_SCAN);
  }

  // An H.264 stream in MPEG-TS, which has no container index, chosen as the video stream.
  private static ProbeOutcome.Success packetScanRequiredOutcome() {
    return outcome()
        .container(container(MPEG_TS))
        .keyframes(
            new KeyframeKnowledge.PacketScanRequired(KeyframePacketScanReason.NO_CONTAINER_INDEX))
        .chosenVideoStream(
            Optional.of(
                new ChosenVideoStream(
                    0, VideoPlaybackFactsFixture.declaredRateRule(new Fraction(24, 1)))))
        .build();
  }

  private void storeKeyframePositionsAgain(UUID mediaFileId) {
    outcomes.publish(publication(mediaFileId, 1, outcome().build()));
  }

  private BitrateScanKey currentKey(UUID mediaFileId) {
    return repository.findBitrateScanInputs(mediaFileId).orElseThrow().key();
  }

  private static BitrateScanChunkPublication flacPublication(StoredScan scan) {
    return BitrateScanRepositoryContract.publication(
        scan, BitrateScanChunkFixture.flacChunk(0, BitrateScanChunkFixture.flacStream(0).build()));
  }

  private static BitrateScanChunkPublication chunkPublication(StoredScan scan) {
    return BitrateScanRepositoryContract.publication(scan, BitrateScanChunkFixture.chunk(0, 2));
  }

  private static StreamMeasurementPublication measurementOf(StoredScan scan) {
    return StreamMeasurementPublication.builder()
        .mediaFileId(scan.mediaFileId())
        .key(scan.key())
        .measurements(measurement())
        .build();
  }

  private UUID createMediaFile() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    createdLibraries.add(library);
    var file =
        mediaFiles.saveAndFlush(
            MediaFile.builder()
                .libraryId(library.getId())
                .status(MediaFileStatus.MATCHED)
                .filename("scan.mkv")
                .filepathUri("file:///library/" + UUID.randomUUID() + ".mkv")
                .size(1_234)
                .build());
    createdFiles.add(file);
    return file.getId();
  }

  private static ProbePublication publication(
      UUID mediaFileId, int probeVersion, ProbeOutcome outcome) {
    return ProbePublication.builder()
        .mediaFileId(mediaFileId)
        .snapshot(SNAPSHOT)
        .probeVersion(probeVersion)
        .outcome(outcome)
        .build();
  }

  // An H.264 video stream and an AAC audio stream in Matroska, with two keyframes from the
  // container index.
  private static ProbeOutcome.Success.SuccessBuilder outcome() {
    return ProbeOutcome.Success.builder()
        .container(container(MATROSKA))
        .streams(List.of(video("h264").build(), audio(1)))
        .keyframes(known(positions(90_000)))
        .streamMeasurements(Optional.empty());
  }

  private static ProbeContainer container(String format) {
    return ProbeContainer.builder()
        .format(Optional.of(format))
        .duration(Optional.of(Duration.ofMillis(2_500)))
        .build();
  }

  private static StreamInfo.StreamInfoBuilder video(String codec) {
    return StreamInfo.builder().index(0).codecType("video").codec(Optional.of(codec));
  }

  private static StreamInfo audio(int index) {
    return StreamInfo.builder().index(index).codecType("audio").codec(Optional.of("aac")).build();
  }

  private static KeyframeKnowledge known(KeyframePositions positions) {
    return new KeyframeKnowledge.Known(positions);
  }
}
