package com.streamarr.server.repositories.media;

import static com.streamarr.server.jooq.generated.tables.MediaFile.MEDIA_FILE;
import static com.streamarr.server.jooq.generated.tables.MediaFileBitrateScanChunk.MEDIA_FILE_BITRATE_SCAN_CHUNK;
import static com.streamarr.server.jooq.generated.tables.MediaFileBitrateScanChunkStream.MEDIA_FILE_BITRATE_SCAN_CHUNK_STREAM;
import static com.streamarr.server.jooq.generated.tables.MediaFileContainerInfo.MEDIA_FILE_CONTAINER_INFO;
import static com.streamarr.server.jooq.generated.tables.MediaFileFlacMeasurement.MEDIA_FILE_FLAC_MEASUREMENT;
import static com.streamarr.server.jooq.generated.tables.MediaFileKeyframePositions.MEDIA_FILE_KEYFRAME_POSITIONS;
import static com.streamarr.server.jooq.generated.tables.MediaFileStreamInfo.MEDIA_FILE_STREAM_INFO;
import static com.streamarr.server.jooq.generated.tables.MediaFileStreamMeasurement.MEDIA_FILE_STREAM_MEASUREMENT;
import static com.streamarr.server.repositories.media.StoredOutcomeConditions.snapshotMatches;

import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.AudioTrackFormat;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.FlacMeasurement;
import com.streamarr.server.domain.streaming.FlacOutput;
import com.streamarr.server.domain.streaming.KeyframePositionSource;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.MeasuredChunkStream;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamMeasurementUnavailableReason;
import com.streamarr.server.domain.streaming.StreamMeasurements;
import com.streamarr.server.domain.streaming.WrittenSamples;
import com.streamarr.server.domain.task.BitrateScanChunkPublication;
import com.streamarr.server.domain.task.BitrateScanInputs;
import com.streamarr.server.domain.task.BitrateScanKey;
import com.streamarr.server.domain.task.StoredBitrateScanChunk;
import com.streamarr.server.domain.task.StreamMeasurementPublication;
import com.streamarr.server.exceptions.MalformedStreamMeasurementException;
import com.streamarr.server.jooq.generated.tables.records.MediaFileBitrateScanChunkStreamRecord;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JooqBitrateScanRepository implements BitrateScanRepository {

  // The codec families that a fragmented MP4 HLS copy carries.
  private static final Set<String> COPYABLE_VIDEO_CODECS = Set.of("h264", "hevc", "av1");
  // ffprobe's format name for MP4 and MOV files.
  private static final String MP4_FORMAT_NAME = "mov,mp4,m4a,3gp,3g2,mj2";
  private static final HexFormat HEX = HexFormat.of();

  private final DSLContext dsl;
  private final StreamMeasurementRows measurementRows;
  private final FlacMeasurementRows flacRows;

  public JooqBitrateScanRepository(DSLContext dsl) {
    this.dsl = dsl;
    this.measurementRows = new StreamMeasurementRows(dsl);
    this.flacRows = new FlacMeasurementRows(dsl);
  }

  @Override
  @Transactional(readOnly = true)
  public Optional<BitrateScanInputs> findBitrateScanInputs(UUID mediaFileId) {
    return readBitrateScanInputs(mediaFileId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<BitrateScanInputs> lockBitrateScanInputs(UUID mediaFileId) {
    if (!lockFile(mediaFileId)) {
      return Optional.empty();
    }

    return readBitrateScanInputs(mediaFileId);
  }

  private boolean lockFile(UUID mediaFileId) {
    return dsl.select(MEDIA_FILE.ID)
        .from(MEDIA_FILE)
        .where(MEDIA_FILE.ID.eq(mediaFileId))
        .forUpdate()
        .fetchOptional()
        .isPresent();
  }

  private Optional<BitrateScanInputs> readBitrateScanInputs(UUID mediaFileId) {
    var outcome = MEDIA_FILE_CONTAINER_INFO;
    var positions = MEDIA_FILE_KEYFRAME_POSITIONS;
    var chosen = MEDIA_FILE_STREAM_INFO;
    var flac = MEDIA_FILE_FLAC_MEASUREMENT;
    var needsPackets = needsBitrateScan().as("needs_packets");
    var row =
        dsl.select(
                outcome.SOURCE_SIZE,
                outcome.SOURCE_MODIFIED_EPOCH_SECOND,
                outcome.SOURCE_MODIFIED_NANOS,
                outcome.DURATION_SECONDS,
                outcome.DURATION_NANOS,
                positions.STREAM_INDEX,
                positions.TIME_BASE_NUMERATOR,
                positions.TIME_BASE_DENOMINATOR,
                positions.SOURCE,
                positions.ENCODED_TIMES,
                positions.POSITIONS_DIGEST,
                chosen.BITRATE,
                needsPackets,
                outcome.PROBE_VERSION,
                flac.STATUS,
                flac.UNAVAILABLE_REASON)
            .from(outcome)
            .join(positions)
            .on(positions.MEDIA_FILE_ID.eq(outcome.MEDIA_FILE_ID))
            .join(chosen)
            .on(chosen.MEDIA_FILE_ID.eq(outcome.MEDIA_FILE_ID))
            .and(chosen.STREAM_INDEX.eq(positions.STREAM_INDEX))
            .leftJoin(flac)
            .on(flac.MEDIA_FILE_ID.eq(outcome.MEDIA_FILE_ID))
            .and(flac.SOURCE_SIZE.eq(outcome.SOURCE_SIZE))
            .and(flac.SOURCE_MODIFIED_EPOCH_SECOND.eq(outcome.SOURCE_MODIFIED_EPOCH_SECOND))
            .and(flac.SOURCE_MODIFIED_NANOS.eq(outcome.SOURCE_MODIFIED_NANOS))
            .and(flac.KEYFRAME_POSITIONS_DIGEST.eq(positions.POSITIONS_DIGEST))
            .and(flac.MEASUREMENT_VERSION.eq(FlacOutput.MEASUREMENT_VERSION))
            .where(outcome.MEDIA_FILE_ID.eq(mediaFileId))
            .and(outcome.PROBE_ERROR.isNull())
            .fetchOptional();
    return row.flatMap(
        found -> {
          if (Boolean.TRUE.equals(found.get(needsPackets))) {
            return Optional.of(
                toInputs(found, StreamMeasurements.CURRENT_VERSION)
                    .audioStreamIndexes(audioStreamIndexes(mediaFileId))
                    .build());
          }

          return flacScan(mediaFileId, found);
        });
  }

  private Optional<BitrateScanInputs> flacScan(UUID id, Record row) {
    var flac = MEDIA_FILE_FLAC_MEASUREMENT;
    var missingRate =
        FlacMeasurement.Unavailable.INVALID_SAMPLE_RATE
            .name()
            .equals(row.get(flac.UNAVAILABLE_REASON));
    if (row.get(MEDIA_FILE_CONTAINER_INFO.PROBE_VERSION) < ProbeVersion.FIRST_TO_REPORT_AUDIO_FACTS
        || (row.get(flac.STATUS) != null && !missingRate)) {
      return Optional.empty();
    }

    var tracks = audioTracks(id);
    if (tracks.stream().noneMatch(AudioTrackFormat::isLossless)) {
      return Optional.empty();
    }

    var scan =
        toInputs(row, FlacOutput.MEASUREMENT_VERSION)
            .audioStreamIndexes(tracks.stream().map(StreamInfo::index).toList());
    for (var track : tracks) {
      FlacOutput.forScan(track).ifPresent(output -> scan.flacOutput(track.index(), output));
    }

    var inputs = scan.build();
    return missingRate && inputs.hasInvalidSampleRate() ? Optional.empty() : Optional.of(inputs);
  }

  private List<StreamInfo> audioTracks(UUID id) {
    var audio = MEDIA_FILE_STREAM_INFO;
    return dsl.select(
            audio.STREAM_INDEX,
            audio.CODEC,
            audio.AUDIO_PROFILE,
            audio.CHANNELS,
            audio.CHANNEL_LAYOUT,
            audio.SAMPLE_FORMAT,
            audio.SAMPLE_RATE_HZ,
            audio.BIT_DEPTH)
        .from(audio)
        .where(audio.MEDIA_FILE_ID.eq(id))
        .and(audio.CODEC_TYPE.eq("audio"))
        .orderBy(audio.STREAM_INDEX)
        .fetch(
            row ->
                StreamInfo.builder()
                    .index(row.get(audio.STREAM_INDEX))
                    .codecType("audio")
                    .codec(Optional.ofNullable(row.get(audio.CODEC)))
                    .audioProfile(Optional.ofNullable(row.get(audio.AUDIO_PROFILE)))
                    .channels(optionalInt(row.get(audio.CHANNELS)))
                    .sampleRate(optionalInt(row.get(audio.SAMPLE_RATE_HZ)))
                    .bitDepth(optionalInt(row.get(audio.BIT_DEPTH)))
                    .audioProperties(
                        Optional.of(
                            AudioStreamProperties.builder()
                                .channelLayout(Optional.ofNullable(row.get(audio.CHANNEL_LAYOUT)))
                                .sampleFormat(Optional.ofNullable(row.get(audio.SAMPLE_FORMAT)))
                                .build()))
                    .build());
  }

  private static OptionalInt optionalInt(Integer value) {
    return value == null ? OptionalInt.empty() : OptionalInt.of(value);
  }

  // ADR 0054's packet scan reads only files whose chosen video stream a copy could carry, and
  // never an MP4 or MOV file whose sample tables the probe read.
  private static Condition needsBitrateScan() {
    var outcome = MEDIA_FILE_CONTAINER_INFO;
    var positions = MEDIA_FILE_KEYFRAME_POSITIONS;
    var measurement = MEDIA_FILE_STREAM_MEASUREMENT;
    return MEDIA_FILE_STREAM_INFO
        .CODEC
        .in(COPYABLE_VIDEO_CODECS)
        .and(
            outcome
                .FORMAT
                .isDistinctFrom(MP4_FORMAT_NAME)
                .or(positions.SOURCE.ne(KeyframePositionSource.CONTAINER_INDEX.name())))
        .andNotExists(
            DSL.selectOne()
                .from(measurement)
                .where(measurement.MEDIA_FILE_ID.eq(outcome.MEDIA_FILE_ID))
                .and(measurement.SOURCE_SIZE.eq(outcome.SOURCE_SIZE))
                .and(
                    measurement.SOURCE_MODIFIED_EPOCH_SECOND.eq(
                        outcome.SOURCE_MODIFIED_EPOCH_SECOND))
                .and(measurement.SOURCE_MODIFIED_NANOS.eq(outcome.SOURCE_MODIFIED_NANOS))
                .and(measurement.KEYFRAME_POSITIONS_DIGEST.eq(positions.POSITIONS_DIGEST))
                .and(measurement.MEASUREMENT_VERSION.eq(StreamMeasurements.CURRENT_VERSION)));
  }

  private List<Integer> audioStreamIndexes(UUID mediaFileId) {
    return dsl.select(MEDIA_FILE_STREAM_INFO.STREAM_INDEX)
        .from(MEDIA_FILE_STREAM_INFO)
        .where(MEDIA_FILE_STREAM_INFO.MEDIA_FILE_ID.eq(mediaFileId))
        .and(MEDIA_FILE_STREAM_INFO.CODEC_TYPE.eq("audio"))
        .orderBy(MEDIA_FILE_STREAM_INFO.STREAM_INDEX)
        .fetch(MEDIA_FILE_STREAM_INFO.STREAM_INDEX);
  }

  private static BitrateScanInputs.BitrateScanInputsBuilder toInputs(Record row, int version) {
    var outcome = MEDIA_FILE_CONTAINER_INFO;
    var positions = MEDIA_FILE_KEYFRAME_POSITIONS;
    var snapshot =
        new SourceFileSnapshot(
            row.get(outcome.SOURCE_SIZE),
            Instant.ofEpochSecond(
                row.get(outcome.SOURCE_MODIFIED_EPOCH_SECOND),
                row.get(outcome.SOURCE_MODIFIED_NANOS)));
    var durationSeconds = row.get(outcome.DURATION_SECONDS);
    var duration =
        Optional.ofNullable(durationSeconds)
            .map(seconds -> Duration.ofSeconds(seconds, row.get(outcome.DURATION_NANOS)));
    return BitrateScanInputs.builder()
        .key(
            new BitrateScanKey(
                snapshot, HEX.formatHex(row.get(positions.POSITIONS_DIGEST)), version))
        .positions(
            KeyframePositions.builder()
                .streamIndex(row.get(positions.STREAM_INDEX))
                .timeBaseNumerator(row.get(positions.TIME_BASE_NUMERATOR))
                .timeBaseDenominator(row.get(positions.TIME_BASE_DENOMINATOR))
                .source(KeyframePositionSource.valueOf(row.get(positions.SOURCE)))
                .keyframes(KeyframePositionsCodec.decode(row.get(positions.ENCODED_TIMES)))
                .build())
        .containerDuration(duration)
        .chosenVideoHasProbedBitrate(row.get(MEDIA_FILE_STREAM_INFO.BITRATE) != null);
  }

  @Override
  @Transactional
  public boolean storeChunk(BitrateScanChunkPublication publication) {
    if (!publication.hasExpectedStreamOutputs()) {
      return false;
    }

    var chunk = MEDIA_FILE_BITRATE_SCAN_CHUNK;
    var key = publication.key();
    var stored = publication.chunk();
    if (!lockFile(publication.mediaFileId())) {
      return false;
    }

    var inserted =
        dsl.insertInto(
                chunk,
                chunk.MEDIA_FILE_ID,
                chunk.FIRST_KEYFRAME_INTERVAL,
                chunk.KEYFRAME_INTERVAL_COUNT,
                chunk.SOURCE_SIZE,
                chunk.SOURCE_MODIFIED_EPOCH_SECOND,
                chunk.SOURCE_MODIFIED_NANOS,
                chunk.MEASUREMENT_VERSION,
                chunk.KEYFRAME_POSITIONS_DIGEST)
            .select(
                dsl.select(
                        MEDIA_FILE_CONTAINER_INFO.MEDIA_FILE_ID,
                        DSL.val(stored.firstKeyframeInterval()),
                        DSL.val(stored.keyframeIntervalCount()),
                        MEDIA_FILE_CONTAINER_INFO.SOURCE_SIZE,
                        MEDIA_FILE_CONTAINER_INFO.SOURCE_MODIFIED_EPOCH_SECOND,
                        MEDIA_FILE_CONTAINER_INFO.SOURCE_MODIFIED_NANOS,
                        DSL.val(key.measurementVersion()),
                        MEDIA_FILE_KEYFRAME_POSITIONS.POSITIONS_DIGEST)
                    .from(MEDIA_FILE_CONTAINER_INFO)
                    .join(MEDIA_FILE_KEYFRAME_POSITIONS)
                    .on(
                        MEDIA_FILE_KEYFRAME_POSITIONS.MEDIA_FILE_ID.eq(
                            MEDIA_FILE_CONTAINER_INFO.MEDIA_FILE_ID))
                    .where(MEDIA_FILE_CONTAINER_INFO.MEDIA_FILE_ID.eq(publication.mediaFileId()))
                    .and(storedOutcomeFollows(key)))
            .onConflictDoNothing()
            .execute();
    if (inserted == 0) {
      return false;
    }

    dsl.batchInsert(
            stored.streams().stream()
                .map(
                    stream ->
                        toChunkStreamRow(
                            publication.mediaFileId(), stored.firstKeyframeInterval(), stream))
                .toList())
        .execute();
    return true;
  }

  private MediaFileBitrateScanChunkStreamRecord toChunkStreamRow(
      UUID mediaFileId, int firstKeyframeInterval, MeasuredChunkStream stream) {
    var row = dsl.newRecord(MEDIA_FILE_BITRATE_SCAN_CHUNK_STREAM);
    row.setMediaFileId(mediaFileId);
    row.setFirstKeyframeInterval(firstKeyframeInterval);
    row.setStreamIndex(stream.streamIndex());
    row.setMeasuredBytes(stream.measuredBytes());
    row.setPacketCount(stream.packetCount());
    row.setTimeBaseNumerator(stream.timeBaseNumerator());
    row.setTimeBaseDenominator(stream.timeBaseDenominator());
    stream
        .flacOutput()
        .ifPresent(
            output -> {
              row.setFlacChannelLayout(output.channelLayout().name());
              row.setFlacBitDepth(output.samples().bitDepth());
              row.setFlacSampleRateHz(output.samples().sampleRateHz());
            });
    stream
        .packetTimes()
        .ifPresent(
            times -> {
              row.setFirstPresentationTime(times.firstPresentationTime());
              row.setEndTime(times.endTime());
            });
    row.setEncodedKeyframeIntervalBytes(
        KeyframeIntervalCountsCodec.encode(stream.keyframeIntervalBytes()));
    row.setEncodedKeyframeIntervalPacketCounts(
        KeyframeIntervalCountsCodec.encode(stream.keyframeIntervalPacketCounts()));
    return row;
  }

  @Override
  @Transactional(readOnly = true)
  public List<StoredBitrateScanChunk> findChunks(UUID mediaFileId, BitrateScanKey key) {
    var chunk = MEDIA_FILE_BITRATE_SCAN_CHUNK;
    var streams = MEDIA_FILE_BITRATE_SCAN_CHUNK_STREAM;
    var rows =
        dsl.select(chunk.KEYFRAME_INTERVAL_COUNT, streams.asterisk())
            .from(chunk)
            .join(streams)
            .on(streams.MEDIA_FILE_ID.eq(chunk.MEDIA_FILE_ID))
            .and(streams.FIRST_KEYFRAME_INTERVAL.eq(chunk.FIRST_KEYFRAME_INTERVAL))
            .where(chunk.MEDIA_FILE_ID.eq(mediaFileId))
            .and(chunkFollows(key))
            .orderBy(chunk.FIRST_KEYFRAME_INTERVAL, streams.STREAM_INDEX)
            .fetch();
    // jOOQ keeps the groups in the order of the rows.
    return rows.intoGroups(chunk.FIRST_KEYFRAME_INTERVAL).entrySet().stream()
        .map(
            group ->
                StoredBitrateScanChunk.builder()
                    .firstKeyframeInterval(group.getKey())
                    .keyframeIntervalCount(
                        group.getValue().getFirst().get(chunk.KEYFRAME_INTERVAL_COUNT))
                    .streams(
                        group.getValue().stream()
                            .map(row -> toMeasuredChunkStream(row.into(streams)))
                            .toList())
                    .build())
        .toList();
  }

  private static MeasuredChunkStream toMeasuredChunkStream(
      MediaFileBitrateScanChunkStreamRecord row) {
    var packetTimes =
        Optional.ofNullable(row.getFirstPresentationTime())
            .map(first -> new MeasuredChunkStream.PacketTimes(first, row.getEndTime()));
    return MeasuredChunkStream.builder()
        .streamIndex(row.getStreamIndex())
        .measuredBytes(row.getMeasuredBytes())
        .packetCount(row.getPacketCount())
        .timeBaseNumerator(row.getTimeBaseNumerator())
        .timeBaseDenominator(row.getTimeBaseDenominator())
        .packetTimes(packetTimes)
        .flacOutput(
            Optional.ofNullable(row.getFlacChannelLayout())
                .map(
                    layout ->
                        new FlacOutput(
                            ChannelLayout.valueOf(layout),
                            new WrittenSamples(row.getFlacSampleRateHz(), row.getFlacBitDepth()))))
        .keyframeIntervalBytes(
            KeyframeIntervalCountsCodec.decode(row.getEncodedKeyframeIntervalBytes()))
        .keyframeIntervalPacketCounts(
            KeyframeIntervalCountsCodec.decode(row.getEncodedKeyframeIntervalPacketCounts()))
        .build();
  }

  @Override
  @Transactional
  public void deleteChunksNotFollowing(UUID mediaFileId, BitrateScanKey key) {
    dsl.deleteFrom(MEDIA_FILE_BITRATE_SCAN_CHUNK)
        .where(MEDIA_FILE_BITRATE_SCAN_CHUNK.MEDIA_FILE_ID.eq(mediaFileId))
        .and(chunkFollows(key).not())
        .execute();
  }

  @Override
  @Transactional
  public void deleteChunks(UUID mediaFileId) {
    dsl.deleteFrom(MEDIA_FILE_BITRATE_SCAN_CHUNK)
        .where(MEDIA_FILE_BITRATE_SCAN_CHUNK.MEDIA_FILE_ID.eq(mediaFileId))
        .execute();
  }

  @Override
  @Transactional(readOnly = true, noRollbackFor = MalformedStreamMeasurementException.class)
  public Optional<FlacMeasurement> findFlacMeasurement(UUID mediaFileId, BitrateScanKey key) {
    if (key.measurementVersion() != FlacOutput.MEASUREMENT_VERSION) {
      return Optional.empty();
    }

    return flacRows.find(mediaFileId, key);
  }

  @Override
  @Transactional
  public boolean publishFlacMeasurement(
      UUID mediaFileId, BitrateScanKey key, FlacMeasurement outcome) {
    if (key.measurementVersion() != FlacOutput.MEASUREMENT_VERSION || !lockFile(mediaFileId)) {
      return false;
    }

    // Re-read after taking the lock. A probe ahead of us may have replaced the stored outcome.
    var positions = MEDIA_FILE_KEYFRAME_POSITIONS;
    var count =
        dsl.select(positions.KEYFRAME_COUNT)
            .from(positions)
            .join(MEDIA_FILE_CONTAINER_INFO)
            .on(MEDIA_FILE_CONTAINER_INFO.MEDIA_FILE_ID.eq(positions.MEDIA_FILE_ID))
            .where(positions.MEDIA_FILE_ID.eq(mediaFileId))
            .and(storedOutcomeFollows(key))
            .fetchOptional(positions.KEYFRAME_COUNT);
    if (count.isEmpty()) {
      return false;
    }

    if (outcome instanceof FlacMeasurement.Measured measured
        && !measured.covers(audioStreamIndexes(mediaFileId), count.orElseThrow())) {
      return false;
    }

    flacRows.replace(mediaFileId, key, outcome);
    return true;
  }

  @Override
  @Transactional
  public boolean publishMeasurement(StreamMeasurementPublication publication) {
    if (publication.key().measurementVersion() != StreamMeasurements.CURRENT_VERSION) {
      return false;
    }

    return measurementRows.replace(
        publication.mediaFileId(),
        storedOutcomeFollows(publication.key()),
        publication.measurements());
  }

  @Override
  @Transactional
  public boolean markMeasurementUnavailable(
      UUID mediaFileId, BitrateScanKey key, StreamMeasurementUnavailableReason reason) {
    if (key.measurementVersion() != StreamMeasurements.CURRENT_VERSION) {
      return false;
    }

    return measurementRows.markUnavailable(mediaFileId, storedOutcomeFollows(key), reason);
  }

  private static Condition storedOutcomeFollows(BitrateScanKey key) {
    return snapshotMatches(key.snapshot())
        .and(
            MEDIA_FILE_KEYFRAME_POSITIONS.POSITIONS_DIGEST.eq(
                HEX.parseHex(key.keyframePositionsDigest())));
  }

  private static Condition chunkFollows(BitrateScanKey key) {
    var chunk = MEDIA_FILE_BITRATE_SCAN_CHUNK;
    var snapshot = key.snapshot();
    return chunk
        .SOURCE_SIZE
        .eq(snapshot.size())
        .and(chunk.SOURCE_MODIFIED_EPOCH_SECOND.eq(snapshot.modifiedAt().getEpochSecond()))
        .and(chunk.SOURCE_MODIFIED_NANOS.eq(snapshot.modifiedAt().getNano()))
        .and(chunk.KEYFRAME_POSITIONS_DIGEST.eq(HEX.parseHex(key.keyframePositionsDigest())))
        .and(chunk.MEASUREMENT_VERSION.eq(key.measurementVersion()));
  }
}
