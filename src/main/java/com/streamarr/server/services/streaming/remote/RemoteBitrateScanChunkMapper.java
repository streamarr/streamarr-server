package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.BitrateScanChunkOutcome;
import com.streamarr.server.domain.streaming.BitrateScanChunkRequest;
import com.streamarr.server.domain.streaming.KeyframeIntervalCounts;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.MeasuredChunkStream;
import com.streamarr.server.exceptions.ProbeContractViolationException;
import com.streamarr.transcode.v1.BitrateScanChunk;
import com.streamarr.transcode.v1.BitrateScanChunkResult;
import com.streamarr.transcode.v1.BitrateScanChunkStream;
import com.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.v1.StreamMeasurementIntervals;
import java.math.BigInteger;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Builds a bitrate scan chunk for a worker, and maps and validates the worker's result. */
final class RemoteBitrateScanChunkMapper {

  BitrateScanChunk chunk(BitrateScanChunkRequest request) {
    var chunk =
        BitrateScanChunk.newBuilder()
            .setMeasurementVersion(request.measurementVersion())
            .setChosenVideoStreamIndex(request.chosenVideoStreamIndex())
            .addAllMeasuredStreamIndexes(request.measuredStreamIndexes())
            .setTimeBaseNumerator(request.timeBaseNumerator())
            .setTimeBaseDenominator(request.timeBaseDenominator())
            .setFirstChunk(request.firstChunk());
    var previous = new KeyframePosition(0, 0);
    for (var keyframe : request.keyframes()) {
      chunk
          .addPresentationTimeDeltas(keyframe.presentationTime() - previous.presentationTime())
          .addDecodeTimeDeltas(keyframe.decodeTime() - previous.decodeTime());
      previous = keyframe;
    }

    request
        .end()
        .ifPresent(
            end ->
                chunk
                    .setEndPresentationTime(end.presentationTime())
                    .setEndDecodeTime(end.decodeTime()));
    return chunk.build();
  }

  BitrateScanChunkOutcome map(BitrateScanChunkRequest chunk, ProbeAttemptReport report) {
    var result = report.getResult();
    return switch (result.getOutcomeCase()) {
      case BITRATE_SCAN_CHUNK ->
          chunkResult(
              chunk, result.getBitrateScanChunk(), report.getStreamMeasurementIntervalsList());
      case MEDIA -> throw violation("Worker answered a bitrate scan chunk with a probe result");
      case FAILURE, OUTCOME_NOT_SET ->
          new BitrateScanChunkOutcome.MediaError(RemoteProbeFailureMapper.terminalError(result));
    };
  }

  private static BitrateScanChunkOutcome chunkResult(
      BitrateScanChunkRequest chunk,
      BitrateScanChunkResult result,
      List<StreamMeasurementIntervals> intervals) {
    return switch (result.getResultCase()) {
      case MEASURED -> measured(chunk, result, intervals);
      case COPY_CHANGES_PACKETS -> copyChangesPackets(chunk, result);
      case RESULT_NOT_SET -> throw violation("Worker bitrate scan chunk result reports no result");
    };
  }

  private static BitrateScanChunkOutcome copyChangesPackets(
      BitrateScanChunkRequest chunk, BitrateScanChunkResult result) {
    var streamIndex = result.getCopyChangesPackets().getStreamIndex();
    if (!chunk.measuredStreamIndexes().contains(streamIndex)) {
      throw violation("Worker bitrate scan chunk names a stream it was not asked to measure");
    }

    return new BitrateScanChunkOutcome.CopyChangesPackets(streamIndex);
  }

  private static BitrateScanChunkOutcome measured(
      BitrateScanChunkRequest chunk,
      BitrateScanChunkResult result,
      List<StreamMeasurementIntervals> intervals) {
    var requested = Set.copyOf(chunk.measuredStreamIndexes());
    var intervalsByStream =
        intervals.stream()
            .collect(
                Collectors.toMap(StreamMeasurementIntervals::getStreamIndex, Function.identity()));
    var measuredIndexes = new HashSet<Integer>();
    var streams =
        result.getMeasured().getStreamsList().stream()
            .map(
                stream -> {
                  if (!requested.contains(stream.getStreamIndex())) {
                    throw violation(
                        "Worker bitrate scan chunk names a stream it was not asked to measure");
                  }

                  if (!measuredIndexes.add(stream.getStreamIndex())) {
                    throw violation("Worker bitrate scan chunk measured one stream twice");
                  }

                  return measuredStream(chunk, stream, intervalsByStream);
                })
            .toList();
    if (!measuredIndexes.equals(requested)) {
      throw violation("Worker bitrate scan chunk leaves out a stream it was asked to measure");
    }

    if (!measuredIndexes.containsAll(intervalsByStream.keySet())) {
      throw violation(
          "Worker bitrate scan chunk sent keyframe interval bytes for a stream it did not measure");
    }

    return new BitrateScanChunkOutcome.Measured(streams);
  }

  private static MeasuredChunkStream measuredStream(
      BitrateScanChunkRequest chunk,
      BitrateScanChunkStream stream,
      Map<Integer, StreamMeasurementIntervals> intervalsByStream) {
    var keyframeCount = chunk.keyframes().size();
    if (stream.getMeasuredBytes() < 0 || stream.getPacketCount() < 0) {
      throw violation("Worker bitrate scan chunk bytes or packets exceed the contract's range");
    }

    if (stream.getTimeBaseNumerator() <= 0 || stream.getTimeBaseDenominator() <= 0) {
      throw violation("Worker bitrate scan chunk stream time base is not positive");
    }

    var intervals = intervalsByStream.get(stream.getStreamIndex());
    if (intervals == null
        || intervals.getKeyframeIntervalBytesCount() != keyframeCount
        || intervals.getKeyframeIntervalPacketCountsCount() != keyframeCount) {
      throw violation("Worker bitrate scan chunk stream's intervals differ from the chunk's");
    }

    var bytes =
        KeyframeIntervalCounts.ofUnsigned(keyframeCount, intervals::getKeyframeIntervalBytes);
    var packets =
        KeyframeIntervalCounts.ofUnsigned(
            keyframeCount, intervals::getKeyframeIntervalPacketCounts);
    if (bytes.total() != stream.getMeasuredBytes() || packets.total() != stream.getPacketCount()) {
      throw violation("Worker bitrate scan chunk stream's intervals differ from its totals");
    }

    var isChosenVideo = stream.getStreamIndex() == chunk.chosenVideoStreamIndex();
    if (isChosenVideo && hasEmptyInterval(packets)) {
      throw violation("Worker bitrate scan chunk has a keyframe interval without its keyframe");
    }

    var packetTimes = packetTimes(stream);
    if (!isChosenVideo && packetTimes.isPresent() && startsOutside(chunk, stream)) {
      throw violation("Worker bitrate scan chunk audio starts outside the chunk");
    }

    return MeasuredChunkStream.builder()
        .streamIndex(stream.getStreamIndex())
        .measuredBytes(stream.getMeasuredBytes())
        .packetCount(stream.getPacketCount())
        .timeBaseNumerator(stream.getTimeBaseNumerator())
        .timeBaseDenominator(stream.getTimeBaseDenominator())
        .packetTimes(packetTimes)
        .keyframeIntervalBytes(bytes)
        .keyframeIntervalPacketCounts(packets)
        .build();
  }

  private static Optional<MeasuredChunkStream.PacketTimes> packetTimes(
      BitrateScanChunkStream stream) {
    var holdsPackets = stream.getPacketCount() > 0;
    if (stream.hasFirstPresentationTime() != holdsPackets || stream.hasEndTime() != holdsPackets) {
      throw violation(
          "Worker bitrate scan chunk stream's times must be present exactly when it holds packets");
    }

    if (!holdsPackets) {
      return Optional.empty();
    }

    if (stream.getEndTime() < stream.getFirstPresentationTime()) {
      throw violation("Worker bitrate scan chunk stream ends before its first presentation time");
    }

    return Optional.of(
        new MeasuredChunkStream.PacketTimes(
            stream.getFirstPresentationTime(), stream.getEndTime()));
  }

  private static boolean hasEmptyInterval(KeyframeIntervalCounts packets) {
    for (var interval = 0; interval < packets.intervalCount(); interval++) {
      if (packets.countOf(interval) == 0) {
        return true;
      }
    }

    return false;
  }

  // Compares the audio's first presentation time with the chunk's bounds exactly, across the two
  // time bases.
  private static boolean startsOutside(
      BitrateScanChunkRequest chunk, BitrateScanChunkStream stream) {
    var first =
        ticks(stream.getFirstPresentationTime(), stream.getTimeBaseNumerator())
            .multiply(BigInteger.valueOf(chunk.timeBaseDenominator()));
    var startsBefore =
        !chunk.firstChunk()
            && first.compareTo(
                    chunkTime(chunk, stream, chunk.keyframes().getFirst().presentationTime()))
                < 0;
    var startsAfter =
        chunk.end().isPresent()
            && first.compareTo(
                    chunkTime(chunk, stream, chunk.end().orElseThrow().presentationTime()))
                >= 0;
    return startsBefore || startsAfter;
  }

  private static BigInteger chunkTime(
      BitrateScanChunkRequest chunk, BitrateScanChunkStream stream, long time) {
    return ticks(time, chunk.timeBaseNumerator())
        .multiply(BigInteger.valueOf(stream.getTimeBaseDenominator()));
  }

  private static BigInteger ticks(long time, int timeBaseNumerator) {
    return BigInteger.valueOf(time).multiply(BigInteger.valueOf(timeBaseNumerator));
  }

  private static ProbeContractViolationException violation(String message) {
    return new ProbeContractViolationException(message);
  }
}
