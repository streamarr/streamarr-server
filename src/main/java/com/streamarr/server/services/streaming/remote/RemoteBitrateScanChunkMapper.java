package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.BitrateScanChunkOutcome;
import com.streamarr.server.domain.streaming.BitrateScanChunkRequest;
import com.streamarr.server.domain.streaming.FlacOutput;
import com.streamarr.server.domain.streaming.KeyframeIntervalCounts;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.MeasuredChunkStream;
import com.streamarr.server.exceptions.ProbeContractViolationException;
import com.streamarr.transcode.v1.BitrateScanChunk;
import com.streamarr.transcode.v1.BitrateScanChunkResult;
import com.streamarr.transcode.v1.BitrateScanChunkStream;
import com.streamarr.transcode.v1.BitrateScanFlacUnavailable;
import com.streamarr.transcode.v1.FlacEncodeOutput;
import com.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.v1.StreamMeasurementIntervals;
import java.math.BigInteger;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Builds a bitrate scan chunk for a worker, and maps and validates the worker's result. */
final class RemoteBitrateScanChunkMapper {

  // RFC 9639 §9. The header needs four fixed bytes, a coded number and its CRC.
  private static final int MIN_FLAC_FRAME_HEADER_BYTES = 6;
  private static final int FLAC_SUBFRAME_HEADER_BYTES = 1;
  private static final int FLAC_FRAME_FOOTER_BYTES = 2;

  BitrateScanChunk chunk(BitrateScanChunkRequest request) {
    var chunk =
        BitrateScanChunk.newBuilder()
            .setMeasurementVersion(request.measurementVersion())
            .setChosenVideoStreamIndex(request.chosenVideoStreamIndex())
            .addAllMeasuredStreamIndexes(request.measuredStreamIndexes())
            .setTimeBaseNumerator(request.timeBaseNumerator())
            .setTimeBaseDenominator(request.timeBaseDenominator())
            .setFirstChunk(request.firstChunk());
    request
        .flacOutputsByStreamIndex()
        .forEach((index, output) -> chunk.putFlacOutputsByStreamIndex(index, flacOutput(output)));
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

  private static FlacEncodeOutput flacOutput(FlacOutput output) {
    return FlacEncodeOutput.newBuilder()
        .setChannelLayout(RemoteAudioChannelLayouts.channelLayout(output.channelLayout()))
        .setBitDepth(output.samples().bitDepth())
        .setSampleRateHz(output.samples().sampleRateHz())
        .build();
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
      case FLAC_UNAVAILABLE -> flacUnavailable(chunk, result.getFlacUnavailable(), intervals);
      case RESULT_NOT_SET -> throw violation("Worker bitrate scan chunk result reports no result");
    };
  }

  private static BitrateScanChunkOutcome flacUnavailable(
      BitrateScanChunkRequest chunk,
      BitrateScanFlacUnavailable unavailable,
      List<StreamMeasurementIntervals> intervals) {
    var outputs = chunk.flacOutputsByStreamIndex();
    if (outputs.isEmpty() || !intervals.isEmpty()) {
      throw violation("Only a FLAC chunk without counts can report FLAC unavailable");
    }

    if (unavailable.hasStreamIndex() && !outputs.containsKey(unavailable.getStreamIndex())) {
      throw violation("Worker reported FLAC unavailable for an unrequested stream");
    }

    return new BitrateScanChunkOutcome.FlacUnavailable(
        unavailable.hasStreamIndex()
            ? OptionalInt.of(unavailable.getStreamIndex())
            : OptionalInt.empty());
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
    var requested =
        chunk.flacOutputsByStreamIndex().isEmpty()
            ? Set.copyOf(chunk.measuredStreamIndexes())
            : chunk.flacOutputsByStreamIndex().keySet();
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

    var output = Optional.ofNullable(chunk.flacOutputsByStreamIndex().get(stream.getStreamIndex()));
    if (output.isPresent() != stream.hasFlacOutput()) {
      throw violation("Worker measured the wrong kind of bitrate scan chunk");
    }

    if (output.isPresent()) {
      var flac = output.orElseThrow();
      validateFlacOutput(flac, stream);
      validateFrameTimes(chunk, stream, packets);
      validateFrameCounts(bytes, packets, frameBytes(flac, stream));
    }

    return MeasuredChunkStream.builder()
        .streamIndex(stream.getStreamIndex())
        .measuredBytes(stream.getMeasuredBytes())
        .packetCount(stream.getPacketCount())
        .timeBaseNumerator(stream.getTimeBaseNumerator())
        .timeBaseDenominator(stream.getTimeBaseDenominator())
        .packetTimes(packetTimes)
        .flacOutput(output)
        .keyframeIntervalBytes(bytes)
        .keyframeIntervalPacketCounts(packets)
        .build();
  }

  private static void validateFlacOutput(FlacOutput expected, BitrateScanChunkStream stream) {
    var output = stream.getFlacOutput();
    if (output.getChannelLayout()
            != RemoteAudioChannelLayouts.channelLayout(expected.channelLayout())
        || output.getBitDepth() != expected.samples().bitDepth()
        || output.getSampleRateHz() != expected.samples().sampleRateHz()) {
      throw violation("Worker measured a different FLAC output than requested");
    }

    if (stream.getTimeBaseNumerator() != 1
        || stream.getTimeBaseDenominator() != output.getSampleRateHz()) {
      throw violation("Worker FLAC times must count samples at the output rate");
    }
  }

  private record FrameBytes(long minimum, long maximum) {}

  private static FrameBytes frameBytes(FlacOutput output, BitrateScanChunkStream stream) {
    var channels = output.channelLayout().getChannels();
    var samples = output.samples();
    // The worker's encoder writes at least one sample per channel, even for a constant.
    // A wasted bit costs a bit in the header and a stereo side channel can only add depth.
    var minimum =
        MIN_FLAC_FRAME_HEADER_BYTES
            + channels * (FLAC_SUBFRAME_HEADER_BYTES + samples.bitDepth() / Byte.SIZE)
            + FLAC_FRAME_FOOTER_BYTES;
    var frameSamples = samplesForPayloadBound(stream, samples.flacFrameSamples());
    return new FrameBytes(minimum, samples.largestFlacFrameBytes(channels, frameSamples));
  }

  private static void validateFrameCounts(
      KeyframeIntervalCounts bytes, KeyframeIntervalCounts frames, FrameBytes bounds) {
    for (var i = 0; i < frames.intervalCount(); i++) {
      if (bytes.countOf(i) < frames.countOf(i) * bounds.minimum()) {
        throw violation("Worker FLAC interval has too few bytes for its frames");
      }

      // Dividing the payload avoids overflowing the product of the count and the frame bound.
      if (Math.ceilDiv(bytes.countOf(i), bounds.maximum()) > frames.countOf(i)) {
        throw violation("Worker FLAC interval has more bytes than its frames can hold");
      }
    }
  }

  private static void validateFrameTimes(
      BitrateScanChunkRequest chunk, BitrateScanChunkStream stream, KeyframeIntervalCounts frames) {
    if (!stream.hasFirstPresentationTime()) {
      return;
    }

    if (stream.getFirstPresentationTime() < 0
        || stream.getEndTime() == stream.getFirstPresentationTime()) {
      throw violation("Worker FLAC frames must start at or after zero and have positive duration");
    }

    var samples = chunk.flacOutputsByStreamIndex().get(stream.getStreamIndex()).samples();
    // Scale both timelines to samples times the video time-base denominator, without rounding.
    var first = ticks(stream.getFirstPresentationTime(), chunk.timeBaseDenominator());
    var end = ticks(stream.getEndTime(), chunk.timeBaseDenominator());
    var length = ticks(samples.flacFrameSamples(), chunk.timeBaseDenominator());
    var start =
        chunk.firstChunk()
            ? first
            : chunkTime(chunk, stream, chunk.keyframes().getFirst().presentationTime());
    var limit =
        chunk
            .end()
            .map(keyframe -> chunkTime(chunk, stream, keyframe.presentationTime()))
            .orElse(end);
    var lastPopulatedEnd = limit;
    for (var i = 0; i < frames.intervalCount(); i++) {
      var next =
          i + 1 < frames.intervalCount()
              ? chunkTime(chunk, stream, chunk.keyframes().get(i + 1).presentationTime())
              : limit;
      if (frames.countOf(i) == 0 && first.compareTo(start) >= 0 && first.compareTo(next) < 0) {
        throw violation("Worker FLAC interval containing the first frame start has no frames");
      }

      if (frames.countOf(i) > 0) {
        lastPopulatedEnd = next;
      }

      var overlap = end.min(next).subtract(first.max(start));
      if (BigInteger.valueOf(frames.countOf(i)).compareTo(maxFrameStarts(overlap, length)) > 0) {
        throw violation(
            "Worker FLAC frame starts do not fit the interval's overlap with the track");
      }

      start = next;
    }

    // A crossing frame must start strictly before its interval ends, even in the last chunk.
    if (end.subtract(length).compareTo(lastPopulatedEnd) >= 0) {
      throw violation("Worker FLAC final frame cannot start in its reported interval");
    }
  }

  // With multiple frames the reported span can include gaps in the source.
  private static int samplesForPayloadBound(BitrateScanChunkStream stream, int frameSamples) {
    if (stream.getPacketCount() != 1) {
      return frameSamples;
    }

    var duration = stream.getEndTime() - stream.getFirstPresentationTime();
    if (duration > frameSamples) {
      throw violation("Worker FLAC frame exceeds the output frame length");
    }

    return Math.toIntExact(duration);
  }

  private static BigInteger maxFrameStarts(BigInteger overlap, BigInteger frameLength) {
    if (overlap.signum() <= 0) {
      return BigInteger.ZERO;
    }

    // For n starts in a half-open interval, (n - 1) frame lengths fit strictly inside it.
    return overlap.add(frameLength).subtract(BigInteger.ONE).divide(frameLength);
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
