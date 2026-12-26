package com.streamarr.server.repositories.media;

import static com.streamarr.server.repositories.media.NullableColumns.toDuration;
import static com.streamarr.server.repositories.media.NullableColumns.toFraction;
import static com.streamarr.server.repositories.media.NullableColumns.toOptionalDouble;
import static com.streamarr.server.repositories.media.NullableColumns.toOptionalLong;

import com.streamarr.server.domain.streaming.ChosenVideoStream;
import com.streamarr.server.domain.streaming.FieldOrder;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.FrameRatePacketScan;
import com.streamarr.server.domain.streaming.FrameRateRule;
import com.streamarr.server.domain.streaming.FrameRateRuleInputs;
import com.streamarr.server.domain.streaming.MatroskaStatistics;
import com.streamarr.server.domain.streaming.OutputFrameRateBasis;
import com.streamarr.server.jooq.generated.tables.records.MediaFileContainerInfoRecord;
import java.time.Duration;
import java.util.Optional;

// Writes the chosen video stream and the frame-rate rule's result into an outcome row, and reads
// them back. An outcome of an earlier probe version names no chosen stream.
final class ChosenVideoStreamRow {

  private ChosenVideoStreamRow() {}

  static void set(MediaFileContainerInfoRecord row, ChosenVideoStream stream) {
    var rule = stream.frameRateRule();
    var inputs = rule.inputs();
    row.setChosenVideoStreamIndex(stream.streamIndex());
    row.setOutputFrameRateBasis(rule.basis().name());
    row.setOutputFrameRateNumerator(numerator(rule.outputFrameRate()));
    row.setOutputFrameRateDenominator(denominator(rule.outputFrameRate()));
    row.setBaseRateNumerator(numerator(inputs.baseRate()));
    row.setBaseRateDenominator(denominator(inputs.baseRate()));
    row.setAverageRateNumerator(numerator(inputs.averageRate()));
    row.setAverageRateDenominator(denominator(inputs.averageRate()));
    row.setFieldOrder(inputs.fieldOrder().map(Enum::name).orElse(null));
    row.setTimeBaseNumerator(numerator(inputs.timeBase()));
    row.setTimeBaseDenominator(denominator(inputs.timeBase()));
    inputs
        .matroskaStatistics()
        .ifPresent(statistics -> {
          var frames = statistics.numberOfFrames();
          row.setMatroskaNumberOfFrames(frames.isPresent() ? frames.getAsLong() : null);
          row.setMatroskaDurationSeconds(
              statistics.duration().map(Duration::getSeconds).orElse(null));
          row.setMatroskaDurationNanos(statistics.duration().map(Duration::getNano).orElse(null));
        });
    inputs
        .packetScan()
        .ifPresent(scan -> {
          row.setPacketScanFrameCount(scan.scannedFrameCount());
          row.setPacketScanMotionRate(
              scan.motionRate().isPresent() ? scan.motionRate().getAsDouble() : null);
          row.setPacketScanDurationSeconds(
              scan.scannedDuration().map(Duration::getSeconds).orElse(null));
          row.setPacketScanDurationNanos(
              scan.scannedDuration().map(Duration::getNano).orElse(null));
        });
  }

  static Optional<ChosenVideoStream> read(MediaFileContainerInfoRecord row) {
    if (row.getChosenVideoStreamIndex() == null) {
      return Optional.empty();
    }

    var inputs =
        FrameRateRuleInputs.builder()
            .baseRate(toFraction(row.getBaseRateNumerator(), row.getBaseRateDenominator()))
            .averageRate(toFraction(row.getAverageRateNumerator(), row.getAverageRateDenominator()))
            .fieldOrder(Optional.ofNullable(row.getFieldOrder()).map(FieldOrder::valueOf))
            .timeBase(toFraction(row.getTimeBaseNumerator(), row.getTimeBaseDenominator()))
            .matroskaStatistics(matroskaStatistics(row))
            .packetScan(packetScan(row))
            .build();
    var rule =
        FrameRateRule.builder()
            .outputFrameRate(
                toFraction(row.getOutputFrameRateNumerator(), row.getOutputFrameRateDenominator()))
            .basis(OutputFrameRateBasis.valueOf(row.getOutputFrameRateBasis()))
            .inputs(inputs)
            .build();
    return Optional.of(new ChosenVideoStream(row.getChosenVideoStreamIndex(), rule));
  }

  private static Optional<MatroskaStatistics> matroskaStatistics(MediaFileContainerInfoRecord row) {
    if (row.getMatroskaNumberOfFrames() == null && row.getMatroskaDurationSeconds() == null) {
      return Optional.empty();
    }

    return Optional.of(
        new MatroskaStatistics(
            toOptionalLong(row.getMatroskaNumberOfFrames()),
            toDuration(row.getMatroskaDurationSeconds(), row.getMatroskaDurationNanos())));
  }

  private static Optional<FrameRatePacketScan> packetScan(MediaFileContainerInfoRecord row) {
    if (row.getPacketScanFrameCount() == null) {
      return Optional.empty();
    }

    return Optional.of(
        FrameRatePacketScan.builder()
            .motionRate(toOptionalDouble(row.getPacketScanMotionRate()))
            .scannedFrameCount(row.getPacketScanFrameCount())
            .scannedDuration(
                toDuration(row.getPacketScanDurationSeconds(), row.getPacketScanDurationNanos()))
            .build());
  }

  private static Integer numerator(Optional<Fraction> fraction) {
    return fraction.map(Fraction::numerator).orElse(null);
  }

  private static Integer denominator(Optional<Fraction> fraction) {
    return fraction.map(Fraction::denominator).orElse(null);
  }
}
