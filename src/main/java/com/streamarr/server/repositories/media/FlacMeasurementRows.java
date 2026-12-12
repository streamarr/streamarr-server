package com.streamarr.server.repositories.media;

import static com.streamarr.server.jooq.generated.tables.MediaFileFlacMeasurement.MEDIA_FILE_FLAC_MEASUREMENT;
import static com.streamarr.server.jooq.generated.tables.MediaFileMeasuredFlacStream.MEDIA_FILE_MEASURED_FLAC_STREAM;

import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.FlacMeasurement;
import com.streamarr.server.domain.streaming.FlacOutput;
import com.streamarr.server.domain.streaming.MeasuredStream;
import com.streamarr.server.domain.streaming.WrittenSamples;
import com.streamarr.server.domain.task.BitrateScanKey;
import com.streamarr.server.jooq.generated.tables.records.MediaFileMeasuredFlacStreamRecord;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;

/** One FLAC outcome per file with the measured outputs of its audio streams (ADR 0054). */
@RequiredArgsConstructor
final class FlacMeasurementRows {

  private final DSLContext dsl;

  Optional<FlacMeasurement> find(UUID id, BitrateScanKey key) {
    var file = MEDIA_FILE_FLAC_MEASUREMENT;
    var audio = MEDIA_FILE_MEASURED_FLAC_STREAM;
    var rows =
        dsl.select(file.UNAVAILABLE_REASON, audio.asterisk())
            .from(file)
            .leftJoin(audio)
            .on(audio.MEDIA_FILE_ID.eq(file.MEDIA_FILE_ID))
            .where(file.MEDIA_FILE_ID.eq(id))
            .and(file.SOURCE_SIZE.eq(key.snapshot().size()))
            .and(file.SOURCE_MODIFIED_EPOCH_SECOND.eq(key.snapshot().modifiedAt().getEpochSecond()))
            .and(file.SOURCE_MODIFIED_NANOS.eq(key.snapshot().modifiedAt().getNano()))
            .and(
                file.KEYFRAME_POSITIONS_DIGEST.eq(
                    HexFormat.of().parseHex(key.keyframePositionsDigest())))
            .and(file.MEASUREMENT_VERSION.eq(key.measurementVersion()))
            .and(file.UNAVAILABLE_REASON.isNotNull().or(audio.STREAM_INDEX.isNotNull()))
            .orderBy(audio.STREAM_INDEX)
            .fetch();
    if (rows.isEmpty()) {
      return Optional.empty();
    }

    var reason = rows.getFirst().get(file.UNAVAILABLE_REASON);
    if (reason != null) {
      return Optional.of(FlacMeasurement.Unavailable.valueOf(reason));
    }

    var tracks = rows.stream().map(row -> track(row.into(audio))).toList();
    return Optional.of(new FlacMeasurement.Measured(tracks));
  }

  private static FlacMeasurement.Track track(MediaFileMeasuredFlacStreamRecord row) {
    var output =
        new FlacOutput(
            ChannelLayout.valueOf(row.getChannelLayout()),
            new WrittenSamples(row.getSampleRateHz(), row.getBitDepth()));
    var frames =
        MeasuredStream.builder()
            .streamIndex(row.getStreamIndex())
            .timeBaseNumerator(1)
            .timeBaseDenominator(row.getSampleRateHz())
            .measuredBytes(row.getMeasuredBytes())
            .packetCount(row.getFrameCount())
            .measuredDuration(row.getMeasuredSamples())
            .keyframeIntervalBytes(
                KeyframeIntervalCountsCodec.decode(row.getEncodedIntervalBytes()))
            .keyframeIntervalPacketCounts(
                KeyframeIntervalCountsCodec.decode(row.getEncodedIntervalFrameCounts()))
            .build();
    return new FlacMeasurement.Track(output, frames);
  }

  // The caller holds the file lock and has checked the current snapshot and keyframe positions.
  void replace(UUID id, BitrateScanKey key, FlacMeasurement outcome) {
    var file = MEDIA_FILE_FLAC_MEASUREMENT;
    dsl.deleteFrom(file).where(file.MEDIA_FILE_ID.eq(id)).execute();
    var row = dsl.newRecord(file);
    row.setMediaFileId(id);
    row.setSourceSize(key.snapshot().size());
    row.setSourceModifiedEpochSecond(key.snapshot().modifiedAt().getEpochSecond());
    row.setSourceModifiedNanos(key.snapshot().modifiedAt().getNano());
    row.setKeyframePositionsDigest(HexFormat.of().parseHex(key.keyframePositionsDigest()));
    row.setMeasurementVersion(key.measurementVersion());
    var tracks =
        switch (outcome) {
          case FlacMeasurement.Unavailable reason -> {
            row.setStatus(StreamMeasurementRows.Status.UNAVAILABLE.name());
            row.setUnavailableReason(reason.name());
            yield List.<FlacMeasurement.Track>of();
          }
          case FlacMeasurement.Measured(var measured) -> {
            row.setStatus(StreamMeasurementRows.Status.MEASURED.name());
            yield measured;
          }
        };
    dsl.executeInsert(row);
    if (!tracks.isEmpty()) {
      dsl.batchInsert(tracks.stream().map(track -> trackRow(id, track)).toList()).execute();
    }
  }

  private MediaFileMeasuredFlacStreamRecord trackRow(UUID id, FlacMeasurement.Track track) {
    var row = dsl.newRecord(MEDIA_FILE_MEASURED_FLAC_STREAM);
    var frames = track.frames();
    row.setMediaFileId(id);
    row.setStreamIndex(frames.streamIndex());
    row.setChannelLayout(track.output().channelLayout().name());
    row.setBitDepth(track.output().samples().bitDepth());
    row.setSampleRateHz(track.output().samples().sampleRateHz());
    row.setMeasuredBytes(frames.measuredBytes());
    row.setFrameCount(frames.packetCount());
    row.setMeasuredSamples(frames.measuredDuration());
    row.setKeyframeIntervalCount(frames.keyframeIntervalBytes().intervalCount());
    row.setEncodedIntervalBytes(KeyframeIntervalCountsCodec.encode(frames.keyframeIntervalBytes()));
    row.setEncodedIntervalFrameCounts(
        KeyframeIntervalCountsCodec.encode(frames.keyframeIntervalPacketCounts()));
    return row;
  }
}
