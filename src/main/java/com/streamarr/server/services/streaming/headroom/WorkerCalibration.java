package com.streamarr.server.services.streaming.headroom;

import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.headroom.CostConstant;
import com.streamarr.server.domain.streaming.headroom.CostTerm;
import com.streamarr.server.domain.streaming.headroom.CpuLimit;
import com.streamarr.server.domain.streaming.headroom.DecodeBackend;
import com.streamarr.server.domain.streaming.headroom.EncodeConfiguration;
import com.streamarr.server.domain.streaming.headroom.EncoderAndPreset;
import com.streamarr.server.domain.streaming.headroom.HeadroomConstants;
import com.streamarr.server.domain.streaming.headroom.JobAttemptLoad;
import com.streamarr.server.domain.streaming.headroom.PredictionCheck;
import com.streamarr.server.domain.streaming.headroom.ToneMapping;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;
import lombok.Builder;
import lombok.NonNull;
import lombok.Singular;

/**
 * One worker's calibration (ADR 0044): constants that the server fits continuously from the
 * production times the worker reports, and each encode configuration's latest predictions, which
 * tell whether that configuration is validated.
 */
public final class WorkerCalibration {

  // A measurement's weight halves after about 70 later measurements.
  private static final double FORGETTING = 0.99;
  // A constant's relative change from its starting value first costs the fit as much as a tenth of
  // a measurement's relative miss, so the starting constants settle only what the measurements
  // cannot separate. That pull fades as the measurements do.
  private static final double STARTING_WEIGHT = 0.1;
  // A constant that no measurement supports any longer keeps its fitted value.
  private static final double CURRENT_WEIGHT = 0.01;
  // CPU seconds per megapixel: 200 times below the smallest measured constant, and ten times above
  // the costs whose weight is so large that rounding hides the other measurements.
  private static final double SMALLEST_PLAUSIBLE_COST = 1e-5;
  // A cost of exactly that much can come out about 1e-16 of its value lower. One nanosecond of
  // production time changes such a cost by far more than this share.
  private static final double ROUNDING_TOLERANCE = 1e-12;

  private final CpuLimit cpuLimit;
  private final HeadroomConstants startingConstants;
  // The value each starting constant pulls toward: its starting value, or, for a preset that
  // follows the Automatic preset, its latest followed value.
  private final Map<CostConstant, Double> anchors;
  private final ConstantFit fit = new ConstantFit(FORGETTING);
  private final Clock clock;
  private final Map<EncodeConfiguration, PredictionWindow> windows = new HashMap<>();
  private final Set<CostConstant> restoredMeasuredConstants;
  private HeadroomConstants constants;

  /**
   * Starts from a benchmark's constants with no predictions, or from a kept calibration's constants
   * with each encode configuration's latest predictions.
   */
  @Builder
  private WorkerCalibration(
      @NonNull CpuLimit cpuLimit,
      @NonNull HeadroomConstants startingConstants,
      @NonNull Clock clock,
      @Singular Map<EncodeConfiguration, List<PredictionCheck>> latestPredictions,
      @Singular Set<CostConstant> measuredConstants) {
    this.cpuLimit = cpuLimit;
    this.startingConstants = startingConstants;
    this.anchors = new HashMap<>(startingConstants.cpuSecondsPerMegapixel());
    this.constants = startingConstants;
    this.clock = clock;
    this.restoredMeasuredConstants = Set.copyOf(measuredConstants);
    latestPredictions.forEach(
        (configuration, checks) -> checks.forEach(check -> windowOf(configuration).keep(check)));
  }

  /**
   * Checks the current constants against the measurement, then fits it. A measurement counts for
   * nothing when its cost is implausibly low, or when a hardware encode, a hardware decode or
   * unknown cores alone hide its share. Without a sound solution, the constants stay.
   */
  public synchronized void fit(@NonNull ProductionMeasurement measurement) {
    var running = new ArrayList<JobAttemptLoad>();
    running.add(measurement.load());
    running.addAll(measurement.otherEncodes());
    if (running.stream().anyMatch(WorkerCalibration::usesGpuEngines)) {
      return;
    }

    var shares = sharesOfCores(running);
    if (shares.isEmpty()) {
      return;
    }

    var measuredCost = shares.get()[0] / measurement.productionSpeed();
    var terms = measurement.load().costTerms();
    var megapixelsPerSecond = terms.stream().mapToDouble(CostTerm::megapixelsPerSecond).sum();
    if (measuredCost / megapixelsPerSecond < SMALLEST_PLAUSIBLE_COST * (1 - ROUNDING_TOLERANCE)) {
      return;
    }

    constants
        .cpuSecondsPerMediaSecond(measurement.load())
        .ifPresent(cost -> {
          var load = measurement.load();
          windowOf(load.configuration())
              .keep(
                  PredictionCheck.builder()
                      .relativeError(measuredCost / cost - 1)
                      .besideOtherEncodes(!measurement.otherEncodes().isEmpty())
                      .outputPixelRate(load.outputPixelRate())
                      .sourcePixelRate(load.sourcePixelRate())
                      .measuredCpuSecondsPerMediaSecond(measuredCost)
                      .measuredAt(clock.instant())
                      .build());
        });
    fit.fit(
            terms,
            measuredCost,
            ConstantFit.Anchors.builder()
                .starting(Map.copyOf(anchors))
                .startingWeight(STARTING_WEIGHT)
                .current(constants.cpuSecondsPerMegapixel())
                .currentWeight(CURRENT_WEIGHT)
                .build())
        .ifPresent(solved ->
            constants =
                HeadroomConstants.builder()
                    .cpuSecondsPerMegapixel(withUnmeasuredPresetsFollowingAutomatic(solved))
                    .coresAlone(startingConstants.coresAlone())
                    .build());
  }

  public synchronized HeadroomConstants constants() {
    return constants;
  }

  /**
   * The constants that an accepted measurement named, even those that the fit cannot give a value
   * yet. A kept calibration stores them, so they include those of the one this started from.
   */
  public synchronized Set<CostConstant> measuredConstants() {
    var all = new HashSet<>(restoredMeasuredConstants);
    all.addAll(fit.measuredConstants());
    return Set.copyOf(all);
  }

  /**
   * Each encode configuration's latest predictions that have not expired, oldest first, as a kept
   * calibration stores them. They include predictions dated after now, which do not count yet.
   */
  public synchronized Map<EncodeConfiguration, List<PredictionCheck>> latestPredictions() {
    var now = clock.instant();
    var copy = new HashMap<EncodeConfiguration, List<PredictionCheck>>();
    windows.forEach((configuration, window) -> copy.put(configuration, window.unexpired(now)));
    return Map.copyOf(copy);
  }

  /** True when the encode configuration of every one of these job attempts is validated. */
  public synchronized boolean isValidatedFor(@NonNull Collection<JobAttemptLoad> loads) {
    var now = clock.instant();
    return loads.stream()
        .map(JobAttemptLoad::configuration)
        .allMatch(configuration -> isValidated(configuration, now));
  }

  /**
   * The margin by which a decision keeps these job attempts' predicted speeds above the speed floor
   * (ADR 0044), or empty while one of their encode configurations is not validated.
   */
  public synchronized OptionalDouble overpredictionMarginFor(
      @NonNull Collection<JobAttemptLoad> loads) {
    var now = clock.instant();
    var configurations = loads.stream().map(JobAttemptLoad::configuration).distinct().toList();
    if (!configurations.stream().allMatch(configuration -> isValidated(configuration, now))) {
      return OptionalDouble.empty();
    }

    return OptionalDouble.of(
        configurations.stream()
            .mapToDouble(configuration -> marginOf(configuration, now))
            .max()
            .orElse(0));
  }

  /**
   * The production speed of each job attempt when exactly these job attempts encode on the worker,
   * or empty while a constant that one of them needs is unknown or one of them encodes or decodes
   * in hardware.
   */
  public synchronized Optional<Map<UUID, Double>> predictProductionSpeeds(
      @NonNull Map<UUID, JobAttemptLoad> running) {
    var attempts = List.copyOf(running.keySet());
    var loads = attempts.stream().map(running::get).toList();
    if (loads.stream().anyMatch(WorkerCalibration::usesGpuEngines)) {
      return Optional.empty();
    }

    var shares = sharesOfCores(loads);
    if (shares.isEmpty()) {
      return Optional.empty();
    }

    var speeds = new HashMap<UUID, Double>();
    for (var index = 0; index < attempts.size(); index++) {
      var cost = constants.cpuSecondsPerMediaSecond(loads.get(index));
      if (cost.isEmpty()) {
        return Optional.empty();
      }

      speeds.put(attempts.get(index), shares.get()[index] / cost.getAsDouble());
    }

    return Optional.of(Map.copyOf(speeds));
  }

  /**
   * An encode configuration whose own predictions are too little evidence either way shares the
   * validation that the configuration with its encoder's Automatic preset has from its own
   * predictions (ADR 0044).
   */
  private boolean isValidated(EncodeConfiguration configuration, Instant now) {
    if (!isPriced(configuration)) {
      return false;
    }

    return switch (verdictOf(configuration, now)) {
      case VALIDATED -> true;
      case FAILED -> false;
      case TOO_LITTLE_EVIDENCE ->
          automaticPresetOf(configuration.encoderAndPreset())
              .map(configuration::withEncoderAndPreset)
              .map(automatic -> verdictOf(automatic, now) == PredictionWindow.Verdict.VALIDATED)
              .orElse(false);
    };
  }

  private boolean isPriced(EncodeConfiguration configuration) {
    var priced = constants.cpuSecondsPerMegapixel();
    return priced.containsKey(configuration.encoderAndPreset())
        && priced.containsKey(configuration.sourceDecoder())
        && (configuration.toneMapping() == ToneMapping.NONE
            || priced.containsKey(configuration.toneMapping()));
  }

  private double marginOf(EncodeConfiguration configuration, Instant now) {
    var own = largestOverprediction(configuration, now);
    if (verdictOf(configuration, now) == PredictionWindow.Verdict.VALIDATED) {
      return own;
    }

    return automaticPresetOf(configuration.encoderAndPreset())
        .map(configuration::withEncoderAndPreset)
        .map(automatic -> Math.max(own, largestOverprediction(automatic, now)))
        .orElse(own);
  }

  private double largestOverprediction(EncodeConfiguration configuration, Instant now) {
    var window = windows.get(configuration);
    if (window == null) {
      return 0;
    }

    return window.largestOverprediction(now, check -> currentError(configuration, check));
  }

  /**
   * How far the current constants miss a prediction's measurement, or an unbounded error while a
   * constant that the configuration needs is unknown.
   */
  private double currentError(EncodeConfiguration configuration, PredictionCheck check) {
    var load =
        JobAttemptLoad.builder()
            .encoderAndPreset(configuration.encoderAndPreset())
            .outputPixelRate(check.outputPixelRate())
            .sourceDecoder(configuration.sourceDecoder())
            .sourcePixelRate(check.sourcePixelRate())
            .toneMapping(configuration.toneMapping())
            .build();
    var cost = constants.cpuSecondsPerMediaSecond(load);
    if (cost.isEmpty()) {
      return Double.POSITIVE_INFINITY;
    }

    return check.relativeErrorAtCost(cost.getAsDouble());
  }

  private PredictionWindow.Verdict verdictOf(EncodeConfiguration configuration, Instant now) {
    var window = windows.get(configuration);
    if (window == null) {
      return PredictionWindow.Verdict.TOO_LITTLE_EVIDENCE;
    }

    return window.verdict(now, check -> currentError(configuration, check));
  }

  private PredictionWindow windowOf(EncodeConfiguration configuration) {
    return windows.computeIfAbsent(configuration, _ -> new PredictionWindow());
  }

  /**
   * A preset's constant that no accepted measurement named keeps the benchmark's ratio to the
   * constant of its encoder's Automatic preset, but never falls below the smallest constant.
   */
  private Map<CostConstant, Double> withUnmeasuredPresetsFollowingAutomatic(
      Map<CostConstant, Double> solved) {
    var starting = startingConstants.cpuSecondsPerMegapixel();
    var measured = measuredConstants();
    var adjusted = new HashMap<>(solved);
    starting.forEach((constant, startingValue) -> {
      if (measured.contains(constant) || !(constant instanceof EncoderAndPreset encoderAndPreset)) {
        return;
      }

      automaticPresetOf(encoderAndPreset)
          .filter(automatic -> starting.containsKey(automatic) && solved.containsKey(automatic))
          .ifPresent(automatic -> {
            var atBenchmarkRatio = startingValue * solved.get(automatic) / starting.get(automatic);
            var followed = Math.max(atBenchmarkRatio, ConstantFit.SMALLEST_CONSTANT);
            adjusted.put(constant, followed);
            anchors.put(constant, followed);
          });
    });

    return adjusted;
  }

  /**
   * A hardware encode or decode counts against a shared GPU engine, not against a share of the
   * cores (ADR 0044). This model does not price GPU engines yet.
   */
  private static boolean usesGpuEngines(JobAttemptLoad load) {
    return load.encoderAndPreset().backend().kind() == EncoderBackend.Kind.HARDWARE
        || load.sourceDecoder().backend() == DecodeBackend.HARDWARE;
  }

  private static Optional<EncoderAndPreset> automaticPresetOf(EncoderAndPreset encoderAndPreset) {
    var automatic =
        new EncoderAndPreset(
            encoderAndPreset.backend(),
            EncoderPreset.automaticFor(encoderAndPreset.backend().codecFamily()));
    if (automatic.equals(encoderAndPreset)) {
      return Optional.empty();
    }

    return Optional.of(automatic);
  }

  /**
   * Each job attempt's share of the CPU limit: an equal part, never more than the job attempt uses
   * alone, with the cores that a capped job attempt leaves divided among the others. Empty while a
   * job attempt's cores alone are unknown.
   */
  private Optional<double[]> sharesOfCores(List<JobAttemptLoad> loads) {
    var ceilings = new double[loads.size()];
    for (var index = 0; index < loads.size(); index++) {
      var ceiling = constants.coresAlone(loads.get(index));
      if (ceiling.isEmpty()) {
        return Optional.empty();
      }

      ceilings[index] = ceiling.getAsDouble();
    }

    var byCeiling =
        IntStream.range(0, ceilings.length)
            .boxed()
            .sorted(Comparator.comparingDouble(index -> ceilings[index]))
            .toList();
    var shares = new double[ceilings.length];
    var cores = cpuLimit.cores();
    var uncapped = ceilings.length;
    for (var index : byCeiling) {
      shares[index] = Math.min(ceilings[index], cores / uncapped);
      cores -= shares[index];
      uncapped--;
    }

    return Optional.of(shares);
  }
}
