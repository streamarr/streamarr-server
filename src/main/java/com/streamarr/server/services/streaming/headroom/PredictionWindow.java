package com.streamarr.server.services.streaming.headroom;

import com.streamarr.server.domain.streaming.headroom.PredictionCheck;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.function.ToDoubleFunction;

/** One encode configuration's latest predictions, and what they say about its validation. */
final class PredictionWindow {

  enum Verdict {
    VALIDATED,
    FAILED,
    TOO_LITTLE_EVIDENCE
  }

  private static final int SIZE = 20;
  private static final Duration LIFETIME = Duration.ofDays(7);
  private static final int CONCURRENT_REQUIRED = 5;
  private static final int FAILING_REQUIRED = 5;
  private static final double VALIDATED_MEDIAN_ERROR = 0.10;
  // A measured cost is rounded before its error is computed, so an error of exactly the limit can
  // come out about 1e-16 above it. One more nanosecond of production time adds far more than this.
  private static final double ROUNDING_TOLERANCE = 1e-12;
  // Within one encode configuration, two rungs this far apart separate the encode term from the
  // source terms.
  private static final double REQUIRED_RATIO_SPREAD = 2;

  // Oldest first.
  private final List<PredictionCheck> checks = new ArrayList<>();

  /** Keeps the latest predictions by the time of their measurement, whatever order they come in. */
  void keep(PredictionCheck check) {
    checks.add(check);
    checks.sort(Comparator.comparing(PredictionCheck::measuredAt));
    if (checks.size() > SIZE) {
      checks.removeFirst();
    }
  }

  /**
   * The predictions whose lifetime has not ended, oldest first. A kept calibration can come from a
   * server whose clock runs ahead, so they include predictions dated after now.
   */
  List<PredictionCheck> unexpired(Instant now) {
    var oldest = now.minus(LIFETIME);
    return checks.stream().filter(check -> check.measuredAt().isAfter(oldest)).toList();
  }

  /** The unexpired predictions that the clock has reached. Only these count in a decision. */
  private List<PredictionCheck> live(Instant now) {
    return unexpired(now).stream().filter(check -> !check.measuredAt().isAfter(now)).toList();
  }

  /**
   * What the live predictions say, given how far the current constants miss each prediction's
   * measurement. Current constants that miss fail the configuration even with few predictions.
   */
  Verdict verdict(Instant now, ToDoubleFunction<PredictionCheck> currentError) {
    var live = live(now);
    if (!live.isEmpty() && isOverLimit(medianError(live, currentError))) {
      return Verdict.FAILED;
    }

    if (live.size() >= FAILING_REQUIRED
        && isOverLimit(medianError(live, PredictionCheck::relativeError))) {
      return Verdict.FAILED;
    }

    if (live.size() < SIZE || !isConcurrentAndSpread(live)) {
      return Verdict.TOO_LITTLE_EVIDENCE;
    }

    return Verdict.VALIDATED;
  }

  private static boolean isOverLimit(double medianError) {
    return medianError > VALIDATED_MEDIAN_ERROR + ROUNDING_TOLERANCE;
  }

  private static boolean isConcurrentAndSpread(List<PredictionCheck> live) {
    var concurrent = live.stream().filter(PredictionCheck::besideOtherEncodes).count();
    var ratios = live.stream().mapToDouble(PredictionCheck::outputToSourceRatio).toArray();
    var spread =
        Arrays.stream(ratios).max().orElseThrow() / Arrays.stream(ratios).min().orElseThrow();
    return concurrent >= CONCURRENT_REQUIRED && spread >= REQUIRED_RATIO_SPREAD;
  }

  /**
   * The largest overprediction among the live predictions and the current constants' predictions of
   * their measurements, or zero when none overpredicted.
   */
  double largestOverprediction(Instant now, ToDoubleFunction<PredictionCheck> currentError) {
    var largest =
        live(now).stream()
            .mapToDouble(
                check -> Math.max(check.relativeError(), currentError.applyAsDouble(check)))
            .max()
            .orElse(0);
    return Math.max(0, largest);
  }

  private static double medianError(
      List<PredictionCheck> live, ToDoubleFunction<PredictionCheck> error) {
    var errors =
        live.stream().mapToDouble(check -> Math.abs(error.applyAsDouble(check))).sorted().toArray();
    var middle = errors.length / 2;
    if (errors.length % 2 == 1) {
      return errors[middle];
    }

    return (errors[middle - 1] + errors[middle]) / 2;
  }
}
