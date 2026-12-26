package com.streamarr.server.services.streaming.headroom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.assertj.core.api.Assertions.withinPercentage;
import static org.junit.jupiter.params.provider.Arguments.argumentSet;

import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.headroom.CostConstant;
import com.streamarr.server.domain.streaming.headroom.CpuLimit;
import com.streamarr.server.domain.streaming.headroom.DecodeBackend;
import com.streamarr.server.domain.streaming.headroom.EncoderAndPreset;
import com.streamarr.server.domain.streaming.headroom.HeadroomConstants;
import com.streamarr.server.domain.streaming.headroom.JobAttemptLoad;
import com.streamarr.server.domain.streaming.headroom.PixelRate;
import com.streamarr.server.domain.streaming.headroom.PredictionCheck;
import com.streamarr.server.domain.streaming.headroom.SourceDecoder;
import com.streamarr.server.domain.streaming.headroom.ToneMapping;
import com.streamarr.server.fakes.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Worker Calibration Tests")
class WorkerCalibrationTest {

  private static final Duration SEGMENT = Duration.ofSeconds(3);
  // 25 megapixels per second of output and 50 of source keep each cost a round number.
  private static final PixelRate SMALL_OUTPUT = PixelRate.of(1000, 1000, 25);
  private static final PixelRate LARGE_OUTPUT = PixelRate.of(2000, 1000, 25);
  private static final PixelRate SOURCE = PixelRate.of(2000, 1000, 25);
  private static final EncoderBackend LIBX264 =
      EncoderBackend.builder()
          .codecFamily("h264")
          .encoder("libx264")
          .kind(EncoderBackend.Kind.SOFTWARE)
          .build();
  private static final EncoderAndPreset LIBX264_FASTER =
      new EncoderAndPreset(LIBX264, EncoderPreset.FASTER);
  private static final EncoderAndPreset LIBX264_VERYFAST =
      new EncoderAndPreset(LIBX264, EncoderPreset.VERYFAST);
  private static final EncoderAndPreset LIBX264_MEDIUM =
      new EncoderAndPreset(LIBX264, EncoderPreset.MEDIUM);
  private static final SourceDecoder SOFTWARE_H264 =
      new SourceDecoder("h264", DecodeBackend.SOFTWARE);
  private static final SourceDecoder SOFTWARE_HEVC =
      new SourceDecoder("hevc", DecodeBackend.SOFTWARE);
  private static final SourceDecoder SOFTWARE_VP9 =
      new SourceDecoder("vp9", DecodeBackend.SOFTWARE);

  // Small output: 0.04 x 25 + 0.01 x 50 = 1.5 CPU s per media s. Large output: 2.5.
  private static final HeadroomConstants ACCURATE =
      HeadroomConstants.builder()
          .cpuSecondsPerMegapixel(Map.of(LIBX264_FASTER, 0.04, SOFTWARE_H264, 0.01))
          .coresAlone(Map.of(LIBX264_FASTER, 6.0))
          .build();

  // The instant at which each test's clock starts.
  private static final Instant NOW = new MutableClock().instant();
  // Windows that the constants of fasterAndVeryfastCalibration() predict exactly.
  private static final List<PredictionCheck> ACCURATE_AT_FASTER = twentyPredictions(1.5, 2.5);
  private static final List<PredictionCheck> ACCURATE_AT_VERYFAST = twentyPredictions(1.0, 1.5);

  /**
   * Twenty concurrent predictions without error that alternate between the small and the large
   * rung, measured now at these costs.
   */
  private static List<PredictionCheck> twentyPredictions(double smallCost, double largeCost) {
    var small =
        PredictionCheck.builder()
            .relativeError(0)
            .besideOtherEncodes(true)
            .outputPixelRate(SMALL_OUTPUT)
            .sourcePixelRate(SOURCE)
            .measuredCpuSecondsPerMediaSecond(smallCost)
            .measuredAt(NOW)
            .build();
    var large =
        small.toBuilder()
            .outputPixelRate(LARGE_OUTPUT)
            .measuredCpuSecondsPerMediaSecond(largeCost)
            .build();
    return IntStream.range(0, 20).mapToObj(index -> index % 2 == 0 ? small : large).toList();
  }

  /** The same predictions, with recorded errors that cycle through these. */
  private static List<PredictionCheck> missingBy(
      List<PredictionCheck> predictions, double... relativeErrors) {
    return IntStream.range(0, predictions.size())
        .mapToObj(index ->
            predictions.get(index).toBuilder()
                .relativeError(relativeErrors[index % relativeErrors.length])
                .build())
        .toList();
  }

  private static JobAttemptLoad.JobAttemptLoadBuilder libx264FasterLoad() {
    return JobAttemptLoad.builder()
        .encoderAndPreset(LIBX264_FASTER)
        .outputPixelRate(SMALL_OUTPUT)
        .sourceDecoder(SOFTWARE_H264)
        .sourcePixelRate(SOURCE)
        .toneMapping(ToneMapping.NONE);
  }

  private static WorkerCalibration.WorkerCalibrationBuilder tenCoreCalibration() {
    return WorkerCalibration.builder()
        .cpuLimit(new CpuLimit(10))
        .startingConstants(ACCURATE)
        .clock(new MutableClock());
  }

  /** Ten cores, these constants, and six cores alone for their presets and every libx264 preset. */
  private static WorkerCalibration.WorkerCalibrationBuilder calibrationWith(
      Map<CostConstant, Double> cpuSecondsPerMegapixel) {
    var presets =
        cpuSecondsPerMegapixel.keySet().stream()
            .filter(EncoderAndPreset.class::isInstance)
            .map(EncoderAndPreset.class::cast);
    var libx264Presets =
        Arrays.stream(EncoderPreset.values()).map(preset -> new EncoderAndPreset(LIBX264, preset));
    return tenCoreCalibration()
        .startingConstants(
            HeadroomConstants.builder()
                .cpuSecondsPerMegapixel(cpuSecondsPerMegapixel)
                .coresAlone(
                    Stream.concat(presets, libx264Presets)
                        .distinct()
                        .collect(Collectors.toMap(preset -> preset, _ -> 6.0)))
                .build());
  }

  /** A benchmark that measured every libx264 preset's cores alone, but only faster's constant. */
  private static WorkerCalibration.WorkerCalibrationBuilder fasterOnlyCalibration() {
    return calibrationWith(ACCURATE.cpuSecondsPerMegapixel());
  }

  /** Small output with veryfast: 0.02 x 25 + 0.01 x 50 = 1.0 CPU s per media s. Large: 1.5. */
  private static WorkerCalibration.WorkerCalibrationBuilder fasterAndVeryfastCalibration() {
    return calibrationWith(
        Map.of(LIBX264_FASTER, 0.04, LIBX264_VERYFAST, 0.02, SOFTWARE_H264, 0.01));
  }

  private static Duration productionTimeAtSpeed(double productionSpeed) {
    return Duration.ofNanos(Math.round(SEGMENT.toNanos() / productionSpeed));
  }

  /** A measurement whose speed matches the true cost when the worker runs that many encodes. */
  private static ProductionMeasurement measuredAtCost(
      JobAttemptLoad load, double cpuSecondsPerMediaSecond, int encodesRunning) {
    var share = Math.min(10.0 / encodesRunning, 6.0);
    return ProductionMeasurement.builder()
        .load(load)
        .otherEncodes(Collections.nCopies(encodesRunning - 1, load))
        .mediaDuration(SEGMENT)
        .productionTime(productionTimeAtSpeed(share / cpuSecondsPerMediaSecond))
        .build();
  }

  /**
   * The index-th of measurements that alternate between the small rung (output half the source's
   * pixel rate, true cost 1.5 x costFactor) and the large rung (output equal to it, 2.5 x
   * costFactor).
   */
  private static ProductionMeasurement rungMeasurement(
      int index, double costFactor, int encodesRunning) {
    if (index % 2 == 0) {
      return measuredAtCost(libx264FasterLoad().build(), 1.5 * costFactor, encodesRunning);
    }

    return measuredAtCost(
        libx264FasterLoad().outputPixelRate(LARGE_OUTPUT).build(),
        2.5 * costFactor,
        encodesRunning);
  }

  /** Fits measurements that alternate between the two rungs, each beside one other encode. */
  private static void fitRungs(WorkerCalibration calibration, int count, double costFactor) {
    for (var i = 0; i < count; i++) {
      calibration.fit(rungMeasurement(i, costFactor, 2));
    }
  }

  private static double predictedAloneSpeed(WorkerCalibration calibration, JobAttemptLoad load) {
    var attempt = UUID.randomUUID();
    return calibration.predictProductionSpeeds(Map.of(attempt, load)).orElseThrow().get(attempt);
  }

  @Nested
  @DisplayName("Speed Prediction Tests")
  class SpeedPredictionTests {

    @Test
    @DisplayName(
        "Should give each job attempt an equal part of the CPU limit when several encodes run on the worker")
    void shouldGiveEachJobAttemptAnEqualPartOfTheCpuLimitWhenSeveralEncodesRunOnTheWorker() {
      var calibration = tenCoreCalibration().cpuLimit(new CpuLimit(9)).build();
      var small = UUID.randomUUID();
      var large = UUID.randomUUID();
      var other = UUID.randomUUID();

      var speeds =
          calibration.predictProductionSpeeds(
              Map.of(
                  small, libx264FasterLoad().build(),
                  large, libx264FasterLoad().outputPixelRate(LARGE_OUTPUT).build(),
                  other, libx264FasterLoad().build()));

      // 9 cores over three job attempts: 3 cores each, divided by each cost.
      assertThat(speeds)
          .hasValueSatisfying(predicted -> {
            assertThat(predicted.get(small)).isCloseTo(3 / 1.5, within(1e-9));
            assertThat(predicted.get(large)).isCloseTo(3 / 2.5, within(1e-9));
            assertThat(predicted.get(other)).isCloseTo(3 / 1.5, within(1e-9));
          });
    }

    @Test
    @DisplayName(
        "Should cap a job attempt's share at the cores that one job attempt uses alone when it runs alone")
    void shouldCapAJobAttemptsShareAtTheCoresThatOneJobAttemptUsesAloneWhenItRunsAlone() {
      var calibration = tenCoreCalibration().build();

      assertThat(predictedAloneSpeed(calibration, libx264FasterLoad().build()))
          .isCloseTo(6 / 1.5, within(1e-9));
    }

    @Test
    @DisplayName("Should predict no speeds when a running job attempt's constant is unknown")
    void shouldPredictNoSpeedsWhenARunningJobAttemptsConstantIsUnknown() {
      var calibration = fasterOnlyCalibration().build();

      assertThat(calibration.predictProductionSpeeds(fasterBesideVeryfast())).isEmpty();
    }

    @Test
    @DisplayName("Should predict no speeds when a running job attempt's cores alone are unknown")
    void shouldPredictNoSpeedsWhenARunningJobAttemptsCoresAloneAreUnknown() {
      var calibration =
          tenCoreCalibration()
              .startingConstants(
                  HeadroomConstants.builder()
                      .cpuSecondsPerMegapixel(
                          Map.of(LIBX264_FASTER, 0.04, LIBX264_VERYFAST, 0.02, SOFTWARE_H264, 0.01))
                      .coresAlone(ACCURATE.coresAlone())
                      .build())
              .build();

      assertThat(calibration.predictProductionSpeeds(fasterBesideVeryfast())).isEmpty();
    }

    private static Map<UUID, JobAttemptLoad> fasterBesideVeryfast() {
      return Map.of(
          UUID.randomUUID(), libx264FasterLoad().build(),
          UUID.randomUUID(), libx264FasterLoad().encoderAndPreset(LIBX264_VERYFAST).build());
    }
  }

  @Nested
  @DisplayName("Continuous Fit Tests")
  class ContinuousFitTests {

    private WorkerCalibration recordedHostCalibrationWithoutCostConstants() {
      return WorkerCalibration.builder()
          .cpuLimit(RecordedCapacityRuns.CPU_LIMIT)
          .startingConstants(
              HeadroomConstants.builder()
                  .cpuSecondsPerMegapixel(Map.of())
                  .coresAlone(RecordedCapacityRuns.CORES_ALONE)
                  .build())
          .clock(new MutableClock())
          .build();
    }

    private static double medianOf(List<Double> evenlyManyErrors) {
      var sorted = evenlyManyErrors.stream().sorted().toList();
      var middle = sorted.size() / 2;
      return (sorted.get(middle - 1) + sorted.get(middle)) / 2;
    }

    private ProductionMeasurement recordedMeasurement(
        RecordedCapacityRuns.RecordedRun run, RecordedCapacityRuns.RecordedVariant variant) {
      return ProductionMeasurement.builder()
          .load(variant.load())
          .otherEncodes(run.loadsBeside(variant))
          .mediaDuration(variant.segment())
          .productionTime(variant.productionTime())
          .build();
    }

    @Test
    @DisplayName(
        "Should predict the recorded production speeds when the constants are fitted from the recorded production times")
    void
        shouldPredictTheRecordedProductionSpeedsWhenTheConstantsAreFittedFromTheRecordedProductionTimes() {
      var runs = RecordedCapacityRuns.load();
      var calibration = recordedHostCalibrationWithoutCostConstants();
      for (var run : runs) {
        for (var variant : run.variants()) {
          calibration.fit(recordedMeasurement(run, variant));
        }
      }

      var errors = new ArrayList<Double>();
      for (var run : runs) {
        var loads = new LinkedHashMap<UUID, RecordedCapacityRuns.RecordedVariant>();
        run.variants().forEach(variant -> loads.put(UUID.randomUUID(), variant));
        var predicted =
            calibration
                .predictProductionSpeeds(
                    loads.entrySet().stream()
                        .collect(
                            Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue().load())))
                .orElseThrow();
        loads.forEach((attempt, variant) ->
            errors.add(
                Math.abs(predicted.get(attempt) - variant.productionSpeed())
                    / variant.productionSpeed()));
      }

      assertThat(errors).hasSize(180);
      assertThat(medianOf(errors)).as("median relative error").isLessThan(0.10);
      assertThat(Collections.max(errors)).as("largest relative error").isLessThan(0.25);
    }

    @Test
    @DisplayName(
        "Should predict the recorded production speeds within the validation bound when predicting before each fit")
    void
        shouldPredictTheRecordedProductionSpeedsWithinTheValidationBoundWhenPredictingBeforeEachFit() {
      var calibration = recordedHostCalibrationWithoutCostConstants();
      var errors = new ArrayList<Double>();
      for (var run : RecordedCapacityRuns.load()) {
        for (var variant : run.variants()) {
          var attempt = UUID.randomUUID();
          var running = new HashMap<UUID, JobAttemptLoad>();
          running.put(attempt, variant.load());
          run.loadsBeside(variant).forEach(other -> running.put(UUID.randomUUID(), other));
          calibration
              .predictProductionSpeeds(running)
              .ifPresent(speeds ->
                  errors.add(
                      Math.abs(speeds.get(attempt) - variant.productionSpeed())
                          / variant.productionSpeed()));
          calibration.fit(recordedMeasurement(run, variant));
        }
      }

      // Of 180 measurements of five presets, only each preset's first finds its constant without a
      // value, and the first preset's second finds its encode and decode constants not yet
      // separated.
      assertThat(errors).hasSize(174);
      assertThat(medianOf(errors)).as("median relative error").isLessThan(0.10);
    }

    @Test
    @DisplayName("Should keep the starting constants when no measurement has arrived")
    void shouldKeepTheStartingConstantsWhenNoMeasurementHasArrived() {
      var calibration = tenCoreCalibration().build();

      assertThat(calibration.constants()).isEqualTo(ACCURATE);
    }

    @Test
    @DisplayName(
        "Should predict between the benchmark and the measurement when one measurement disagrees with the benchmark")
    void
        shouldPredictBetweenTheBenchmarkAndTheMeasurementWhenOneMeasurementDisagreesWithTheBenchmark() {
      var calibration = tenCoreCalibration().build();
      var load = libx264FasterLoad().build();

      calibration.fit(measuredAtCost(load, 3.0, 1));

      // The benchmark predicts 6 / 1.5 = 4.0 alone; the worker measured 6 / 3.0 = 2.0.
      assertThat(predictedAloneSpeed(calibration, load)).isStrictlyBetween(2.0, 4.0);
    }

    @Test
    @DisplayName(
        "Should predict the measured speed when many measurements disagree with the benchmark")
    void shouldPredictTheMeasuredSpeedWhenManyMeasurementsDisagreeWithTheBenchmark() {
      var calibration = tenCoreCalibration().build();
      var small = libx264FasterLoad().build();
      var large = libx264FasterLoad().outputPixelRate(LARGE_OUTPUT).build();

      for (var i = 0; i < 300; i++) {
        calibration.fit(measuredAtCost(small, 3.0, 1));
        calibration.fit(measuredAtCost(large, 5.0, 2));
      }

      assertThat(predictedAloneSpeed(calibration, small)).isCloseTo(6 / 3.0, within(0.1));
      assertThat(predictedAloneSpeed(calibration, large)).isCloseTo(6 / 5.0, within(0.06));
    }

    @Test
    @DisplayName(
        "Should follow the worker's newer measurements when the content it encodes turns costlier")
    void shouldFollowTheWorkersNewerMeasurementsWhenTheContentItEncodesTurnsCostlier() {
      var calibration = tenCoreCalibration().build();
      var load = libx264FasterLoad().build();
      for (var i = 0; i < 300; i++) {
        calibration.fit(measuredAtCost(load, 1.5, 2));
      }

      for (var i = 0; i < 600; i++) {
        calibration.fit(measuredAtCost(load, 2.25, 2));
      }

      // Weighing every measurement alike would predict a cost near 1.9 and a speed near 3.2.
      assertThat(predictedAloneSpeed(calibration, load)).isCloseTo(6 / 2.25, within(0.1));
    }
  }

  @Nested
  @DisplayName("Unmeasurable Share Tests")
  class UnmeasurableShareTests {

    private static final EncoderAndPreset NVENC_FASTER =
        new EncoderAndPreset(
            EncoderBackend.builder()
                .codecFamily("h264")
                .encoder("h264_nvenc")
                .kind(EncoderBackend.Kind.HARDWARE)
                .build(),
            EncoderPreset.FASTER);
    private static final SourceDecoder HARDWARE_H264 =
        new SourceDecoder("h264", DecodeBackend.HARDWARE);
    private static final JobAttemptLoad SOFTWARE = libx264FasterLoad().build();
    private static final JobAttemptLoad HARDWARE_ENCODE =
        libx264FasterLoad().encoderAndPreset(NVENC_FASTER).build();
    private static final JobAttemptLoad HARDWARE_DECODE =
        libx264FasterLoad().sourceDecoder(HARDWARE_H264).build();
    private static final JobAttemptLoad UNKNOWN_CORES_ALONE =
        libx264FasterLoad().encoderAndPreset(LIBX264_MEDIUM).build();

    /** Prices each of these loads, and knows the cores alone of every preset except medium. */
    private static WorkerCalibration calibrationWithHardware() {
      return tenCoreCalibration()
          .startingConstants(
              HeadroomConstants.builder()
                  .cpuSecondsPerMegapixel(
                      Map.of(
                          LIBX264_FASTER, 0.04,
                          LIBX264_MEDIUM, 0.08,
                          NVENC_FASTER, 0.01,
                          SOFTWARE_H264, 0.01,
                          HARDWARE_H264, 0.002))
                  .coresAlone(Map.of(LIBX264_FASTER, 6.0, NVENC_FASTER, 2.0))
                  .build())
          .build();
    }

    static Stream<Arguments> loadsWithoutAMeasurableShare() {
      return Stream.of(
          argumentSet("a hardware encode", HARDWARE_ENCODE, List.of()),
          argumentSet("a hardware decode", HARDWARE_DECODE, List.of()),
          argumentSet("unknown cores alone", UNKNOWN_CORES_ALONE, List.of()),
          argumentSet("beside a hardware encode", SOFTWARE, List.of(HARDWARE_ENCODE)),
          argumentSet("beside a hardware decode", SOFTWARE, List.of(HARDWARE_DECODE)),
          argumentSet("beside unknown cores alone", SOFTWARE, List.of(UNKNOWN_CORES_ALONE)));
    }

    @ParameterizedTest(name = "{argumentSetName}")
    @MethodSource("loadsWithoutAMeasurableShare")
    @DisplayName(
        "Should learn nothing from a measurement when hardware or unknown cores alone hide a job attempt's share of the cores")
    void
        shouldLearnNothingFromAMeasurementWhenHardwareOrUnknownCoresAloneHideAJobAttemptsShareOfTheCores(
            JobAttemptLoad load, List<JobAttemptLoad> otherEncodes) {
      var calibration = calibrationWithHardware();
      var before = calibration.constants();

      calibration.fit(
          ProductionMeasurement.builder()
              .load(load)
              .otherEncodes(otherEncodes)
              .mediaDuration(SEGMENT)
              .productionTime(Duration.ofMillis(1800))
              .build());

      assertThat(calibration.constants()).isEqualTo(before);
      assertThat(calibration.measuredConstants()).isEmpty();
      assertThat(calibration.latestPredictions()).isEmpty();
    }

    static Stream<Arguments> loadsOnGpuEngines() {
      return Stream.of(
          argumentSet("a hardware encode", HARDWARE_ENCODE),
          argumentSet("a hardware decode", HARDWARE_DECODE));
    }

    @ParameterizedTest(name = "{argumentSetName}")
    @MethodSource("loadsOnGpuEngines")
    @DisplayName("Should predict no speeds when a job attempt uses a GPU engine")
    void shouldPredictNoSpeedsWhenAJobAttemptUsesAGpuEngine(JobAttemptLoad onGpuEngine) {
      var calibration = calibrationWithHardware();

      assertThat(calibration.predictProductionSpeeds(Map.of(UUID.randomUUID(), onGpuEngine)))
          .as("alone")
          .isEmpty();
      assertThat(
              calibration.predictProductionSpeeds(
                  Map.of(UUID.randomUUID(), onGpuEngine, UUID.randomUUID(), SOFTWARE)))
          .as("beside a software encode")
          .isEmpty();
    }
  }

  @Nested
  @DisplayName("Unequal Ceiling Tests")
  class UnequalCeilingTests {

    @Test
    @DisplayName(
        "Should give the other job attempt the cores that a job attempt with a lower ceiling leaves when both run")
    void shouldGiveTheOtherJobAttemptTheCoresThatAJobAttemptWithALowerCeilingLeavesWhenBothRun() {
      var veryfast = new EncoderAndPreset(LIBX264, EncoderPreset.VERYFAST);
      var calibration =
          tenCoreCalibration()
              .startingConstants(
                  HeadroomConstants.builder()
                      .cpuSecondsPerMegapixel(
                          Map.of(LIBX264_FASTER, 0.04, veryfast, 0.002, SOFTWARE_H264, 0.01))
                      .coresAlone(Map.of(LIBX264_FASTER, 8.0, veryfast, 2.0))
                      .build())
              .build();
      var fasterAttempt = UUID.randomUUID();
      var veryfastAttempt = UUID.randomUUID();

      var speeds =
          calibration.predictProductionSpeeds(
              Map.of(
                  fasterAttempt, libx264FasterLoad().build(),
                  veryfastAttempt, libx264FasterLoad().encoderAndPreset(veryfast).build()));

      // 10 cores: the veryfast attempt uses at most 2 alone, so faster gets the other 8, not 5.
      assertThat(speeds)
          .hasValueSatisfying(predicted -> {
            assertThat(predicted.get(fasterAttempt)).isCloseTo(8 / 1.5, within(1e-9));
            assertThat(predicted.get(veryfastAttempt))
                .isCloseTo(2 / (0.002 * 25 + 0.5), within(1e-9));
          });
    }
  }

  @Nested
  @DisplayName("Dormant Constant Tests")
  class DormantConstantTests {

    @Test
    @DisplayName("Should keep a constant at its starting value when no measurement prices it")
    void shouldKeepAConstantAtItsStartingValueWhenNoMeasurementPricesIt() {
      var calibration =
          calibrationWith(Map.of(LIBX264_FASTER, 0.04, SOFTWARE_H264, 0.01, SOFTWARE_HEVC, 0.013))
              .build();

      fitRungs(calibration, 300, 2);

      assertThat(calibration.constants().cpuSecondsPerMegapixel().get(SOFTWARE_HEVC))
          .isCloseTo(0.013, within(1e-9));
    }

    @Test
    @DisplayName(
        "Should keep following the active constants when a constant that no starting value names stops appearing")
    void
        shouldKeepFollowingTheActiveConstantsWhenAConstantThatNoStartingValueNamesStopsAppearing() {
      var calibration = fasterOnlyCalibration().build();
      var faster = libx264FasterLoad().build();
      var medium = libx264FasterLoad().encoderAndPreset(LIBX264_MEDIUM).build();
      calibration.fit(measuredAtCost(medium, 2.5, 1));
      for (var i = 0; i < 2000; i++) {
        calibration.fit(measuredAtCost(faster, 1.5, 2));
      }

      for (var i = 0; i < 1000; i++) {
        calibration.fit(measuredAtCost(faster, 3.0, 2));
      }

      assertThat(predictedAloneSpeed(calibration, faster)).isCloseTo(6 / 3.0, within(0.1));
    }

    @Test
    @DisplayName(
        "Should keep a starting constant's learned value when only another preset's measurements follow for a long time")
    void
        shouldKeepAStartingConstantsLearnedValueWhenOnlyAnotherPresetsMeasurementsFollowForALongTime() {
      var calibration = fasterAndVeryfastCalibration().build();
      var veryfast = libx264FasterLoad().encoderAndPreset(LIBX264_VERYFAST);
      // veryfast truly costs 0.06 CPU s per megapixel, three times what the benchmark measured.
      for (var i = 0; i < 200; i++) {
        calibration.fit(measuredAtCost(veryfast.outputPixelRate(SMALL_OUTPUT).build(), 2.0, 2));
        calibration.fit(measuredAtCost(veryfast.outputPixelRate(LARGE_OUTPUT).build(), 3.5, 2));
      }

      fitRungs(calibration, 2000, 1);

      assertThat(calibration.constants().cpuSecondsPerMegapixel().get(LIBX264_VERYFAST))
          .isCloseTo(0.06, withinPercentage(5));
    }
  }

  @Nested
  @DisplayName("New Constant Tests")
  class NewConstantTests {

    private static void assertPqAtThePositiveFloor(WorkerCalibration calibration) {
      assertThat(calibration.constants().cpuSecondsPerMegapixel().get(ToneMapping.PQ))
          .as("PQ after its first measurement")
          .isCloseTo(1e-6, within(1e-9));
    }

    @Test
    @DisplayName(
        "Should leave a new tone-mapping constant unknown when another new constant's nominal value could drive a new decode constant to the positive floor")
    void
        shouldLeaveANewToneMappingConstantUnknownWhenAnotherNewConstantsNominalValueCouldDriveANewDecodeConstantToThePositiveFloor() {
      var calibration = fasterOnlyCalibration().build();
      var mediumFrom8kHevc =
          libx264FasterLoad()
              .encoderAndPreset(LIBX264_MEDIUM)
              .outputPixelRate(PixelRate.of(640, 360, 24))
              .sourceDecoder(SOFTWARE_HEVC)
              .sourcePixelRate(PixelRate.of(7680, 4320, 24));

      calibration.fit(measuredAtCost(mediumFrom8kHevc.build(), 0.2, 2));
      fitRungs(calibration, 1100, 1);

      calibration.fit(measuredAtCost(mediumFrom8kHevc.toneMapping(ToneMapping.PQ).build(), 0.5, 2));

      assertThat(calibration.constants().cpuSecondsPerMegapixel())
          .doesNotContainKey(ToneMapping.PQ);
    }

    @Test
    @DisplayName(
        "Should leave a new tone-mapping constant unknown when a new decode constant held at the positive floor lets another new constant's nominal value move it")
    void
        shouldLeaveANewToneMappingConstantUnknownWhenANewDecodeConstantHeldAtThePositiveFloorLetsAnotherNewConstantsNominalValueMoveIt() {
      var calibration = fasterOnlyCalibration().build();
      var mediumFrom2160pHevc =
          libx264FasterLoad()
              .encoderAndPreset(LIBX264_MEDIUM)
              .sourceDecoder(SOFTWARE_HEVC)
              .sourcePixelRate(PixelRate.of(3840, 2160, 24));

      // Three outputs of one source whose costs drive the HEVC decode constant to the floor.
      calibration.fit(
          measuredAtCost(
              mediumFrom2160pHevc.outputPixelRate(PixelRate.of(640, 360, 24)).build(),
              1.9889648837812222,
              2));
      fitRungs(calibration, 347, 1);

      calibration.fit(
          measuredAtCost(
              mediumFrom2160pHevc
                  .outputPixelRate(PixelRate.of(1280, 720, 24))
                  .toneMapping(ToneMapping.PQ)
                  .build(),
              9.05919681750958,
              2));
      fitRungs(calibration, 40, 1);

      calibration.fit(
          measuredAtCost(
              mediumFrom2160pHevc
                  .outputPixelRate(PixelRate.of(1920, 1080, 24))
                  .toneMapping(ToneMapping.NONE)
                  .build(),
              18.17211992397742,
              2));

      assertThat(calibration.constants().cpuSecondsPerMegapixel())
          .doesNotContainKey(ToneMapping.PQ);
    }

    @Test
    @DisplayName(
        "Should price a new constant close to zero and keep fitting the known constants when its first measurement implies a negative cost")
    void
        shouldPriceANewConstantCloseToZeroAndKeepFittingTheKnownConstantsWhenItsFirstMeasurementImpliesANegativeCost() {
      var calibration = tenCoreCalibration().build();
      // The known constants already price this load at 1.5, so PQ would cost less than nothing.
      calibration.fit(
          measuredAtCost(libx264FasterLoad().toneMapping(ToneMapping.PQ).build(), 1.4, 1));

      fitRungs(calibration, 300, 2);

      assertThat(predictedAloneSpeed(calibration, libx264FasterLoad().build()))
          .isCloseTo(6 / 3.0, within(0.1));
      assertThat(calibration.constants().cpuSecondsPerMegapixel())
          .hasEntrySatisfying(
              ToneMapping.PQ, constant -> assertThat(constant).isPositive().isLessThan(1e-4));
    }

    @Test
    @DisplayName(
        "Should keep fitting the known constants when a new constant has learned a cost close to zero")
    void shouldKeepFittingTheKnownConstantsWhenANewConstantHasLearnedACostCloseToZero() {
      var calibration = tenCoreCalibration().build();
      // PQ adds 2e-9 CPU s per media s, so its constant comes out at the positive floor.
      calibration.fit(
          measuredAtCost(libx264FasterLoad().toneMapping(ToneMapping.PQ).build(), 1.5 + 2e-9, 1));

      assertPqAtThePositiveFloor(calibration);

      fitRungs(calibration, 300, 2);

      assertThat(predictedAloneSpeed(calibration, libx264FasterLoad().build()))
          .isCloseTo(6 / 3.0, within(0.1));
    }

    @Test
    @DisplayName(
        "Should learn a new constant's real cost when it first came out close to zero and later measurements separate it")
    void
        shouldLearnANewConstantsRealCostWhenItFirstCameOutCloseToZeroAndLaterMeasurementsSeparateIt() {
      var calibration = tenCoreCalibration().build();
      var pq = libx264FasterLoad().toneMapping(ToneMapping.PQ);
      calibration.fit(measuredAtCost(pq.build(), 1.5 + 2e-9, 1));

      assertPqAtThePositiveFloor(calibration);

      // PQ truly costs 0.02 CPU s per megapixel: 1.0 more at either rung.
      for (var i = 0; i < 1000; i++) {
        calibration.fit(rungMeasurement(i, 1, 2));
        calibration.fit(
            measuredAtCost(
                pq.outputPixelRate(i % 2 == 0 ? SMALL_OUTPUT : LARGE_OUTPUT).build(),
                i % 2 == 0 ? 2.5 : 3.5,
                2));
      }

      assertThat(calibration.constants().cpuSecondsPerMegapixel().get(ToneMapping.PQ))
          .isCloseTo(0.02, withinPercentage(5));
    }

    @Test
    @DisplayName(
        "Should keep fitting the known constants when two new constants have only appeared together")
    void shouldKeepFittingTheKnownConstantsWhenTwoNewConstantsHaveOnlyAppearedTogether() {
      var calibration = tenCoreCalibration().build();
      calibration.fit(
          measuredAtCost(
              libx264FasterLoad().sourceDecoder(SOFTWARE_HEVC).toneMapping(ToneMapping.PQ).build(),
              3.0,
              1));

      fitRungs(calibration, 300, 2);

      assertThat(predictedAloneSpeed(calibration, libx264FasterLoad().build()))
          .isCloseTo(6 / 3.0, within(0.1));
      assertThat(calibration.measuredConstants()).contains(SOFTWARE_HEVC, ToneMapping.PQ);
      assertThat(calibration.constants().cpuSecondsPerMegapixel())
          .doesNotContainKeys(SOFTWARE_HEVC, ToneMapping.PQ);
    }

    @Test
    @DisplayName(
        "Should keep another preset's followed constant, and price a new constant only once that preset is measured apart, when one measurement prices both")
    void
        shouldKeepAnotherPresetsFollowedConstantAndPriceANewConstantOnlyOnceThatPresetIsMeasuredApartWhenOneMeasurementPricesBoth() {
      var calibration = fasterAndVeryfastCalibration().build();
      fitRungs(calibration, 300, 2);

      // veryfast follows faster to 0.04, so this PQ attempt costs 0.04 x 25 + 0.02 x 50 + 0.02 x
      // 50.
      calibration.fit(
          measuredAtCost(
              libx264FasterLoad()
                  .encoderAndPreset(LIBX264_VERYFAST)
                  .toneMapping(ToneMapping.PQ)
                  .build(),
              3.0,
              2));

      fitRungs(calibration, 20, 2);

      assertThat(calibration.constants().cpuSecondsPerMegapixel())
          .hasEntrySatisfying(
              LIBX264_VERYFAST,
              constant -> assertThat(constant).isCloseTo(0.04, withinPercentage(2)))
          .as("while veryfast is measured only together with PQ")
          .doesNotContainKey(ToneMapping.PQ);

      // Veryfast at 0.04 with H264 decode at 0.02: 1.0 + 1.0 and 2.0 + 1.0.
      var veryfast = libx264FasterLoad().encoderAndPreset(LIBX264_VERYFAST);
      for (var i = 0; i < 5; i++) {
        calibration.fit(measuredAtCost(veryfast.outputPixelRate(SMALL_OUTPUT).build(), 2.0, 2));
        calibration.fit(measuredAtCost(veryfast.outputPixelRate(LARGE_OUTPUT).build(), 3.0, 2));
      }

      assertThat(calibration.constants().cpuSecondsPerMegapixel())
          .as("once veryfast is measured apart")
          .hasEntrySatisfying(
              ToneMapping.PQ,
              constant -> assertThat(constant).isCloseTo(0.02, withinPercentage(5)));
    }

    @Test
    @DisplayName(
        "Should give a new constant its value when the measurements that share it also price two constants they cannot separate")
    void
        shouldGiveANewConstantItsValueWhenTheMeasurementsThatShareItAlsoPriceTwoConstantsTheyCannotSeparate() {
      var calibration = fasterOnlyCalibration().build();
      var mediumHdr =
          libx264FasterLoad()
              .encoderAndPreset(LIBX264_MEDIUM)
              .sourceDecoder(SOFTWARE_HEVC)
              .toneMapping(ToneMapping.PQ)
              .build();
      // 0.08 x 25 + 0.01 x 50 = 2.5 CPU s per media s.
      var mediumSdr = libx264FasterLoad().encoderAndPreset(LIBX264_MEDIUM).build();

      for (var i = 0; i < 20; i++) {
        calibration.fit(measuredAtCost(mediumHdr, 3.0, 1));
        calibration.fit(measuredAtCost(mediumSdr, 2.5, 1));
      }

      assertThat(calibration.constants().cpuSecondsPerMegapixel())
          .doesNotContainKeys(SOFTWARE_HEVC, ToneMapping.PQ)
          .hasEntrySatisfying(
              LIBX264_MEDIUM, constant -> assertThat(constant).isCloseTo(0.08, within(1e-3)));
    }

    @Test
    @DisplayName(
        "Should give a new constant its value when two other new constants that only appear together cannot be separated")
    void
        shouldGiveANewConstantItsValueWhenTwoOtherNewConstantsThatOnlyAppearTogetherCannotBeSeparated() {
      var calibration = tenCoreCalibration().build();
      calibration.fit(
          measuredAtCost(
              libx264FasterLoad().sourceDecoder(SOFTWARE_HEVC).toneMapping(ToneMapping.PQ).build(),
              3.0,
              1));

      // 0.04 x 25 + 0.02 x 50 = 2.0 CPU s per media s.
      calibration.fit(
          measuredAtCost(libx264FasterLoad().sourceDecoder(SOFTWARE_VP9).build(), 2.0, 1));

      assertThat(calibration.constants().cpuSecondsPerMegapixel())
          .doesNotContainKeys(SOFTWARE_HEVC, ToneMapping.PQ)
          .hasEntrySatisfying(
              SOFTWARE_VP9, constant -> assertThat(constant).isCloseTo(0.02, within(1e-3)));
    }

    @Test
    @DisplayName(
        "Should fit the shared constant between its measurements and keep every constant positive when two new constants that only appear together would need a negative total")
    void
        shouldFitTheSharedConstantBetweenItsMeasurementsAndKeepEveryConstantPositiveWhenTwoNewConstantsThatOnlyAppearTogetherWouldNeedANegativeTotal() {
      var calibration = fasterOnlyCalibration().build();
      // SDR prices medium at 0.08 (2.0 + 0.5); HDR at 1.5 would need medium at 0.06 or HEVC
      // decode and PQ together at -0.01.
      var mediumSdr = libx264FasterLoad().encoderAndPreset(LIBX264_MEDIUM).build();
      var mediumHdr =
          libx264FasterLoad()
              .encoderAndPreset(LIBX264_MEDIUM)
              .sourceDecoder(SOFTWARE_HEVC)
              .toneMapping(ToneMapping.PQ)
              .build();

      for (var i = 0; i < 20; i++) {
        calibration.fit(measuredAtCost(mediumSdr, 2.5, 1));
        calibration.fit(measuredAtCost(mediumHdr, 1.5, 1));
      }

      var constants = calibration.constants().cpuSecondsPerMegapixel();
      assertThat(constants).doesNotContainKeys(SOFTWARE_HEVC, ToneMapping.PQ);
      assertThat(constants.values()).allSatisfy(constant -> assertThat(constant).isPositive());
      assertThat(constants.get(LIBX264_MEDIUM)).isStrictlyBetween(0.06, 0.08);
    }

    @Test
    @DisplayName(
        "Should leave a new constant unknown when more than six constants are near the positive floor")
    void shouldLeaveANewConstantUnknownWhenMoreThanSixConstantsAreNearThePositiveFloor() {
      // HEVC decode and PQ, which only appear together, are near the floor too.
      assertThat(constantsAfterVp9BesideDecodersAtTheFloor(4))
          .as("six near the floor")
          .hasEntrySatisfying(
              SOFTWARE_VP9, constant -> assertThat(constant).isCloseTo(0.02, within(1e-4)));
      assertThat(constantsAfterVp9BesideDecodersAtTheFloor(5))
          .as("seven near the floor")
          .doesNotContainKey(SOFTWARE_VP9);
    }

    private Map<CostConstant, Double> constantsAfterVp9BesideDecodersAtTheFloor(int decoders) {
      var starting = new HashMap<>(ACCURATE.cpuSecondsPerMegapixel());
      Stream.of("mpeg1video", "mpeg2video", "h263", "vp8", "mjpeg")
          .limit(decoders)
          .forEach(codec -> starting.put(new SourceDecoder(codec, DecodeBackend.SOFTWARE), 1e-6));
      var calibration = calibrationWith(starting).build();
      var hevcHdr = libx264FasterLoad().sourceDecoder(SOFTWARE_HEVC).toneMapping(ToneMapping.PQ);

      calibration.fit(measuredAtCost(hevcHdr.build(), 3.0, 2));
      // 0.04 x 25 + 0.02 x 50 = 2.0 CPU s per media s.
      calibration.fit(
          measuredAtCost(libx264FasterLoad().sourceDecoder(SOFTWARE_VP9).build(), 2.0, 2));
      return calibration.constants().cpuSecondsPerMegapixel();
    }
  }

  @Nested
  @DisplayName("Unusable Measurement Tests")
  class UnusableMeasurementTests {

    // Both terms at 50 megapixels per second.
    private static final JobAttemptLoad LARGE =
        libx264FasterLoad().outputPixelRate(LARGE_OUTPUT).build();

    private static ProductionMeasurement measuredAloneIn(
        JobAttemptLoad load, Duration productionTime) {
      return ProductionMeasurement.builder()
          .load(load)
          .otherEncodes(List.of())
          .mediaDuration(SEGMENT)
          .productionTime(productionTime)
          .build();
    }

    /** Veryfast from HEVC, with both terms at this rate. */
    private static JobAttemptLoad veryfastFromHevcAt(PixelRate pixelRate) {
      return LARGE.toBuilder()
          .encoderAndPreset(LIBX264_VERYFAST)
          .outputPixelRate(pixelRate)
          .sourceDecoder(SOFTWARE_HEVC)
          .sourcePixelRate(pixelRate)
          .build();
    }

    static Stream<Arguments> measurementsCheaperThanAnyRealEncode() {
      var oneCore = new CpuLimit(1);
      var eighthOfACore = new CpuLimit(0.125);
      var fromAVeryLargeSource =
          LARGE.toBuilder()
              .outputPixelRate(new PixelRate(500_000_000))
              .sourcePixelRate(new PixelRate(2_000_000_000))
              .build();
      return Stream.of(
          argumentSet(
              "one nanosecond too fast on six cores",
              fasterOnlyCalibration(),
              measuredAloneIn(LARGE, Duration.ofNanos(1_250_000_000)),
              measuredAloneIn(LARGE, Duration.ofNanos(499_999))),
          argumentSet(
              "a new preset and codec in 200 microseconds",
              fasterOnlyCalibration().cpuLimit(oneCore),
              measuredAloneIn(libx264FasterLoad().build(), Duration.ofMillis(4500)),
              measuredAloneIn(veryfastFromHevcAt(SOURCE), Duration.ofNanos(200_000))),
          argumentSet(
              "two new constants in 100 nanoseconds",
              calibrationWith(Map.of()).cpuLimit(oneCore),
              measuredAloneIn(LARGE, Duration.ofMillis(7500)),
              measuredAloneIn(LARGE, Duration.ofNanos(100))),
          argumentSet(
              "two new constants in 500 nanoseconds",
              calibrationWith(Map.of()).cpuLimit(oneCore),
              measuredAloneIn(LARGE, Duration.ofMillis(7500)),
              measuredAloneIn(LARGE, Duration.ofNanos(500))),
          argumentSet(
              "2,000 megapixels per second on an eighth of a core, with constants at the floor",
              calibrationWith(Map.of(LIBX264_FASTER, 1e-6, SOFTWARE_H264, 1e-6, SOFTWARE_VP9, 0.02))
                  .cpuLimit(eighthOfACore),
              measuredAloneIn(fromAVeryLargeSource, Duration.ofMillis(1200)),
              measuredAloneIn(
                  veryfastFromHevcAt(new PixelRate(2_000_000_000)), Duration.ofNanos(91_200_000))),
          argumentSet(
              "8K at 60 frames per second on an eighth of a core",
              calibrationWith(Map.of(LIBX264_FASTER, 0.001, SOFTWARE_H264, 0.004))
                  .cpuLimit(eighthOfACore),
              measuredAloneIn(LARGE, Duration.ofSeconds(6)),
              measuredAloneIn(
                  veryfastFromHevcAt(PixelRate.of(7680, 4320, 60)), Duration.ofMillis(24))));
    }

    @ParameterizedTest(name = "{argumentSetName}")
    @MethodSource("measurementsCheaperThanAnyRealEncode")
    @DisplayName(
        "Should learn nothing from a measurement when it costs less than 1e-5 CPU seconds per megapixel")
    void
        shouldLearnNothingFromAMeasurementWhenItCostsLessThanAHundredThousandthOfACpuSecondPerMegapixel(
            WorkerCalibration.WorkerCalibrationBuilder worker,
            ProductionMeasurement ordinary,
            ProductionMeasurement tooCheap) {
      var calibration = worker.build();
      var withoutTheMeasurement = worker.build();
      for (var i = 0; i < 100; i++) {
        calibration.fit(ordinary);
        withoutTheMeasurement.fit(ordinary);
      }

      assertThat(calibration.measuredConstants()).as("before the measurement").isNotEmpty();

      calibration.fit(tooCheap);

      assertThat(calibration.constants()).isEqualTo(withoutTheMeasurement.constants());
      assertThat(calibration.measuredConstants())
          .isEqualTo(withoutTheMeasurement.measuredConstants());
      assertThat(calibration.latestPredictions())
          .isEqualTo(withoutTheMeasurement.latestPredictions());

      calibration.fit(ordinary);
      withoutTheMeasurement.fit(ordinary);

      assertThat(calibration.constants())
          .as("after the next measurement")
          .isEqualTo(withoutTheMeasurement.constants());
    }

    @ParameterizedTest(name = "{0} ns: {1}")
    @CsvSource({"149999, false", "150000, true", "150001, true"})
    @DisplayName(
        "Should fit a measurement when it costs at least 1e-5 CPU seconds per megapixel to the nanosecond")
    void
        shouldFitAMeasurementWhenItCostsAtLeastAHundredThousandthOfACpuSecondPerMegapixelToTheNanosecond(
            long nanoseconds, boolean fitted) {
      // Six cores for 150 microseconds are 0.0003 CPU s per media s, for 10 + 20 megapixels.
      var small =
          LARGE.toBuilder()
              .outputPixelRate(new PixelRate(10_000_000))
              .sourcePixelRate(new PixelRate(20_000_000))
              .build();
      var calibration = fasterOnlyCalibration().build();

      calibration.fit(measuredAloneIn(small, Duration.ofNanos(nanoseconds)));

      assertThat(calibration.latestPredictions().containsKey(small.configuration()))
          .isEqualTo(fitted);
      assertThat(calibration.measuredConstants().contains(LIBX264_FASTER)).isEqualTo(fitted);
    }

    @Test
    @DisplayName(
        "Should fit later measurements as if the rejected ones had never arrived when the solver's solution with them is wrong")
    void
        shouldFitLaterMeasurementsAsIfTheRejectedOnesHadNeverArrivedWhenTheSolversSolutionWithThemIsWrong() {
      // Faster starts almost free. Its first measurement therefore moves veryfast, which follows
      // it, to hundreds of CPU s per megapixel.
      var worker =
          calibrationWith(
              Map.of(LIBX264_FASTER, 1e-6, LIBX264_VERYFAST, 0.02, SOFTWARE_H264, 0.01));
      var calibration = worker.build();
      var withoutTheRejected = worker.build();
      fitRungs(calibration, 4, 1);
      fitRungs(withoutTheRejected, 4, 1);

      var mediumFromHevc =
          LARGE.toBuilder().encoderAndPreset(LIBX264_MEDIUM).sourceDecoder(SOFTWARE_HEVC).build();
      for (var i = 0; i < 100; i++) {
        calibration.fit(measuredAtCost(mediumFromHevc, 0.002, 2));
      }

      assertThat(calibration.constants()).isEqualTo(withoutTheRejected.constants());
      assertThat(calibration.measuredConstants()).isEqualTo(withoutTheRejected.measuredConstants());

      var twiceAsCostly = measuredAtCost(LARGE, 5.0, 2);
      calibration.fit(twiceAsCostly);
      withoutTheRejected.fit(twiceAsCostly);

      assertThat(calibration.constants())
          .as("after the next measurement")
          .isEqualTo(withoutTheRejected.constants());
    }
  }

  @Nested
  @DisplayName("Ambiguous Measurement Tests")
  class AmbiguousMeasurementTests {

    @Test
    @DisplayName(
        "Should keep the known constants accurate when measurements that two new constants cannot separate keep arriving")
    void
        shouldKeepTheKnownConstantsAccurateWhenMeasurementsThatTwoNewConstantsCannotSeparateKeepArriving() {
      var calibration = tenCoreCalibration().build();
      var hevcPq =
          libx264FasterLoad().sourceDecoder(SOFTWARE_HEVC).toneMapping(ToneMapping.PQ).build();

      for (var i = 0; i < 200; i++) {
        calibration.fit(measuredAtCost(hevcPq, 3.0, 2));
        calibration.fit(rungMeasurement(i, 1, 2));
      }

      assertThat(calibration.constants().cpuSecondsPerMegapixel().get(LIBX264_FASTER))
          .isCloseTo(0.04, withinPercentage(2));
      assertThat(predictedAloneSpeed(calibration, libx264FasterLoad().build()))
          .isCloseTo(6 / 1.5, within(0.1));
    }
  }

  @Nested
  @DisplayName("Unseparated Constant Tests")
  class UnseparatedConstantTests {

    private WorkerCalibration calibrationWithoutBenchmark() {
      return calibrationWith(Map.of()).build();
    }

    @Test
    @DisplayName(
        "Should predict no speeds when one load's measurements cannot separate its encode and decode constants")
    void shouldPredictNoSpeedsWhenOneLoadsMeasurementsCannotSeparateItsEncodeAndDecodeConstants() {
      var calibration = calibrationWithoutBenchmark();
      var load = libx264FasterLoad().build();

      for (var i = 0; i < 10; i++) {
        calibration.fit(measuredAtCost(load, 1.5, 2));
      }

      assertThat(calibration.predictProductionSpeeds(Map.of(UUID.randomUUID(), load))).isEmpty();
    }

    @Test
    @DisplayName(
        "Should price the decode constant close to zero when the measurements imply a negative decode constant")
    void shouldPriceTheDecodeConstantCloseToZeroWhenTheMeasurementsImplyANegativeDecodeConstant() {
      var calibration = calibrationWithoutBenchmark();
      var small = libx264FasterLoad().build();
      var large = libx264FasterLoad().outputPixelRate(LARGE_OUTPUT).build();

      // Doubling the output pixel rate triples the cost, so the decode constant would be negative.
      for (var i = 0; i < 10; i++) {
        calibration.fit(measuredAtCost(small, 1.0, 2));
        calibration.fit(measuredAtCost(large, 3.0, 2));
      }

      assertThat(calibration.constants().cpuSecondsPerMegapixel())
          .hasEntrySatisfying(
              SOFTWARE_H264, constant -> assertThat(constant).isPositive().isLessThan(1e-4));
      assertThat(predictedAloneSpeed(calibration, small)).isPositive();
    }
  }

  @Nested
  @DisplayName("Validation Tests")
  class ValidationTests {

    private final JobAttemptLoad load = libx264FasterLoad().build();

    @Test
    @DisplayName(
        "Should count the encode configuration as validated when its constants predict twenty measured speeds of two rungs that include concurrent encodes")
    void
        shouldCountTheEncodeConfigurationAsValidatedWhenItsConstantsPredictTwentyMeasuredSpeedsOfTwoRungsThatIncludeConcurrentEncodes() {
      var calibration = tenCoreCalibration().build();
      for (var i = 0; i < 19; i++) {
        calibration.fit(rungMeasurement(i, 1, 1 + i % 3));
      }

      assertThat(calibration.isValidatedFor(List.of(load))).as("after 19 measurements").isFalse();

      calibration.fit(rungMeasurement(19, 1, 2));

      assertThat(calibration.isValidatedFor(List.of(load))).as("after 20 measurements").isTrue();
    }

    @Test
    @DisplayName(
        "Should leave the encode configuration unvalidated when no measured job attempt ran beside another encode")
    void
        shouldLeaveTheEncodeConfigurationUnvalidatedWhenNoMeasuredJobAttemptRanBesideAnotherEncode() {
      var calibration = tenCoreCalibration().build();

      for (var i = 0; i < 40; i++) {
        calibration.fit(rungMeasurement(i, 1, 1));
      }

      assertThat(calibration.isValidatedFor(List.of(load))).isFalse();
    }

    @Test
    @DisplayName(
        "Should leave the encode configuration unvalidated when every measurement priced the same ratio of output to source")
    void
        shouldLeaveTheEncodeConfigurationUnvalidatedWhenEveryMeasurementPricedTheSameRatioOfOutputToSource() {
      var calibration = tenCoreCalibration().build();

      for (var i = 0; i < 40; i++) {
        calibration.fit(measuredAtCost(load, 1.5, 2));
      }

      assertThat(calibration.isValidatedFor(List.of(load))).isFalse();
    }

    @Test
    @DisplayName(
        "Should leave the encode configuration unvalidated when the measured speeds of one load scatter beyond any prediction")
    void
        shouldLeaveTheEncodeConfigurationUnvalidatedWhenTheMeasuredSpeedsOfOneLoadScatterBeyondAnyPrediction() {
      var calibration = tenCoreCalibration().build();

      for (var i = 0; i < 100; i++) {
        calibration.fit(rungMeasurement(i, i % 4 < 2 ? 1 : 2, 2));
      }

      assertThat(calibration.isValidatedFor(List.of(load))).isFalse();
    }

    @Test
    @DisplayName(
        "Should validate the encode configuration when the continuous fit has learned the cost that the benchmark missed")
    void
        shouldValidateTheEncodeConfigurationWhenTheContinuousFitHasLearnedTheCostThatTheBenchmarkMissed() {
      var calibration = tenCoreCalibration().build();

      fitRungs(calibration, 200, 2);

      assertThat(calibration.isValidatedFor(List.of(load))).isTrue();
    }

    @Test
    @DisplayName("Should lose the validation when the constants start missing the measured speeds")
    void shouldLoseTheValidationWhenTheConstantsStartMissingTheMeasuredSpeeds() {
      var calibration = tenCoreCalibration().build();
      fitRungs(calibration, 20, 1);

      assertThat(calibration.isValidatedFor(List.of(load)))
          .as("while the constants predict")
          .isTrue();

      fitRungs(calibration, 20, 2);

      assertThat(calibration.isValidatedFor(List.of(load)))
          .as("after the content turned costlier")
          .isFalse();
    }

    @Test
    @DisplayName(
        "Should keep the validation when a calibration starts from a kept calibration's latest predictions")
    void shouldKeepTheValidationWhenACalibrationStartsFromAKeptCalibrationsLatestPredictions() {
      var kept = tenCoreCalibration().build();
      fitRungs(kept, 20, 1);

      var restarted =
          tenCoreCalibration()
              .startingConstants(kept.constants())
              .latestPredictions(kept.latestPredictions())
              .build();

      assertThat(restarted.isValidatedFor(List.of(load))).isTrue();
    }

    @ParameterizedTest(name = "{0} CPU s per media s against 10: {1}")
    @CsvSource({"11, 0.1", "9, -0.1"})
    @DisplayName(
        "Should record whether the server predicted too fast or too slow a speed when a measurement misses the prediction")
    void
        shouldRecordWhetherTheServerPredictedTooFastOrTooSlowASpeedWhenAMeasurementMissesThePrediction(
            double measuredCost, double recordedError) {
      // 0.2 x 25 + 0.1 x 50 = 10 CPU s per media s.
      var calibration = calibrationWith(Map.of(LIBX264_FASTER, 0.2, SOFTWARE_H264, 0.1)).build();

      calibration.fit(measuredAtCost(load, measuredCost, 1));

      assertThat(calibration.latestPredictions().get(load.configuration()))
          .singleElement()
          .satisfies(
              check -> assertThat(check.relativeError()).isCloseTo(recordedError, within(1e-6)));
    }

    @Test
    @DisplayName(
        "Should check the prediction against the constants from before the fit when the measurement changes them")
    void
        shouldCheckThePredictionAgainstTheConstantsFromBeforeTheFitWhenTheMeasurementChangesThem() {
      var calibration = tenCoreCalibration().build();

      calibration.fit(measuredAtCost(load, 3.0, 1));

      // The benchmark predicted 6 / 1.5 = 4.0, and the worker measured 6 / 3.0 = 2.0.
      assertThat(calibration.latestPredictions().get(load.configuration()))
          .singleElement()
          .satisfies(check -> {
            assertThat(check.relativeError()).isCloseTo(1.0, within(1e-6));
            assertThat(check.besideOtherEncodes()).isFalse();
            assertThat(check.outputToSourceRatio()).isCloseTo(0.5, within(1e-12));
          });
    }

    // Predictions of one instant keep the order in which they arrived.
    @ParameterizedTest(name = "{0} seconds apart, newest first: {1}")
    @CsvSource({"60, false", "60, true", "0, false"})
    @DisplayName(
        "Should keep an encode configuration's latest 20 predictions, oldest first, when a kept calibration brings 25")
    void shouldKeepAnEncodeConfigurationsLatest20PredictionsOldestFirstWhenAKeptCalibrationBrings25(
        int secondsApart, boolean newestFirst) {
      var oldestFirst =
          IntStream.range(0, 25)
              .mapToObj(index ->
                  ACCURATE_AT_FASTER.getFirst().toBuilder()
                      .relativeError(index / 100.0)
                      .measuredAt(NOW.minusSeconds((24L - index) * secondsApart))
                      .build())
              .toList();

      var calibration =
          tenCoreCalibration()
              .latestPrediction(
                  load.configuration(), newestFirst ? oldestFirst.reversed() : oldestFirst)
              .build();

      assertThat(calibration.latestPredictions().get(load.configuration()))
          .containsExactlyElementsOf(oldestFirst.subList(5, 25));
    }

    @Test
    @DisplayName(
        "Should count predictions as live only once the clock reaches them when they are dated after now")
    void shouldCountPredictionsAsLiveOnlyOnceTheClockReachesThemWhenTheyAreDatedAfterNow() {
      var clock = new MutableClock();
      var fromAFasterClock =
          ACCURATE_AT_FASTER.stream()
              .map(check -> check.toBuilder().measuredAt(NOW.plusSeconds(1)).build())
              .toList();
      var calibration =
          tenCoreCalibration()
              .clock(clock)
              .latestPrediction(load.configuration(), fromAFasterClock)
              .build();

      assertThat(calibration.isValidatedFor(List.of(load))).as("one second early").isFalse();

      clock.advance(Duration.ofSeconds(1));

      assertThat(calibration.isValidatedFor(List.of(load))).as("on time").isTrue();
    }

    @Test
    @DisplayName(
        "Should leave another encoder's encode configuration unvalidated when only libx264 measurements arrived")
    void
        shouldLeaveAnotherEncodersEncodeConfigurationUnvalidatedWhenOnlyLibx264MeasurementsArrived() {
      var libx265 =
          EncoderBackend.builder()
              .codecFamily("hevc")
              .encoder("libx265")
              .kind(EncoderBackend.Kind.SOFTWARE)
              .build();
      var libx265Veryfast = new EncoderAndPreset(libx265, EncoderPreset.VERYFAST);
      var calibration =
          calibrationWith(Map.of(LIBX264_FASTER, 0.04, libx265Veryfast, 0.12, SOFTWARE_H264, 0.01))
              .build();
      var libx265Load = libx264FasterLoad().encoderAndPreset(libx265Veryfast).build();

      fitRungs(calibration, 20, 1);

      assertThat(calibration.isValidatedFor(List.of(load))).as("libx264").isTrue();
      assertThat(calibration.isValidatedFor(List.of(libx265Load))).as("libx265").isFalse();
      assertThat(calibration.isValidatedFor(List.of(load, libx265Load)))
          .as("both running")
          .isFalse();
    }

    @Test
    @DisplayName(
        "Should leave an encode configuration unvalidated when only other configurations priced its constants at a second ratio")
    void
        shouldLeaveAnEncodeConfigurationUnvalidatedWhenOnlyOtherConfigurationsPricedItsConstantsAtASecondRatio() {
      var libx265Veryfast =
          new EncoderAndPreset(
              EncoderBackend.builder()
                  .codecFamily("hevc")
                  .encoder("libx265")
                  .kind(EncoderBackend.Kind.SOFTWARE)
                  .build(),
              EncoderPreset.VERYFAST);
      var calibration =
          calibrationWith(
                  Map.of(
                      LIBX264_FASTER, 0.04,
                      libx265Veryfast, 0.12,
                      SOFTWARE_H264, 0.01,
                      SOFTWARE_HEVC, 0.01))
              .build();
      var x264FromH264 = libx264FasterLoad().outputPixelRate(SMALL_OUTPUT).build();
      var x264FromHevc =
          libx264FasterLoad().outputPixelRate(LARGE_OUTPUT).sourceDecoder(SOFTWARE_HEVC).build();
      var x265FromH264 =
          libx264FasterLoad()
              .encoderAndPreset(libx265Veryfast)
              .outputPixelRate(LARGE_OUTPUT)
              .build();
      var x265FromHevc =
          libx264FasterLoad()
              .encoderAndPreset(libx265Veryfast)
              .outputPixelRate(SMALL_OUTPUT)
              .sourceDecoder(SOFTWARE_HEVC)
              .build();

      // Each constant sees output-to-source ratios of 0.5 and 1, but each configuration only one.
      for (var i = 0; i < 20; i++) {
        calibration.fit(measuredAtCost(x264FromH264, 1.5, 2));
        calibration.fit(measuredAtCost(x264FromHevc, 2.5, 2));
        calibration.fit(measuredAtCost(x265FromH264, 6.5, 2));
        calibration.fit(measuredAtCost(x265FromHevc, 3.5, 2));
      }

      assertThat(calibration.latestPredictions().get(x264FromH264.configuration())).hasSize(20);
      assertThat(calibration.isValidatedFor(List.of(x264FromH264))).as("at one ratio").isFalse();

      calibration.fit(
          measuredAtCost(x264FromH264.toBuilder().outputPixelRate(LARGE_OUTPUT).build(), 2.5, 2));

      assertThat(calibration.isValidatedFor(List.of(x264FromH264))).as("at a second").isTrue();
    }

    @Test
    @DisplayName("Should lose the validation when its predictions are seven days old")
    void shouldLoseTheValidationWhenItsPredictionsAreSevenDaysOld() {
      var clock = new MutableClock();
      var calibration = tenCoreCalibration().clock(clock).build();
      fitRungs(calibration, 20, 1);

      clock.advance(Duration.ofDays(7).minusNanos(1));

      assertThat(calibration.isValidatedFor(List.of(load))).as("a nanosecond before").isTrue();

      clock.advance(Duration.ofNanos(1));

      assertThat(calibration.isValidatedFor(List.of(load))).as("at seven days").isFalse();
      assertThat(calibration.latestPredictions().get(load.configuration())).isEmpty();
    }

    @Test
    @DisplayName(
        "Should lose the validation when another configuration's measurements move a constant that both configurations share")
    void
        shouldLoseTheValidationWhenAnotherConfigurationsMeasurementsMoveAConstantThatBothConfigurationsShare() {
      var calibration =
          calibrationWith(Map.of(LIBX264_FASTER, 0.04, SOFTWARE_H264, 0.01, SOFTWARE_HEVC, 0.01))
              .build();
      fitRungs(calibration, 20, 1);

      assertThat(calibration.isValidatedFor(List.of(load))).as("before").isTrue();

      // From HEVC sources, faster costs 0.016 CPU s per megapixel: 0.4 + 0.5 and 0.8 + 0.5.
      var fromHevc = libx264FasterLoad().sourceDecoder(SOFTWARE_HEVC);
      for (var i = 0; i < 150; i++) {
        calibration.fit(measuredAtCost(fromHevc.outputPixelRate(SMALL_OUTPUT).build(), 0.9, 2));
        calibration.fit(measuredAtCost(fromHevc.outputPixelRate(LARGE_OUTPUT).build(), 1.3, 2));
      }

      assertThat(calibration.isValidatedFor(List.of(load))).as("after").isFalse();
    }

    @Test
    @DisplayName("Should start without validation when the calibration starts from a benchmark")
    void shouldStartWithoutValidationWhenTheCalibrationStartsFromABenchmark() {
      assertThat(tenCoreCalibration().build().isValidatedFor(List.of(load))).isFalse();
    }
  }

  @Nested
  @DisplayName("Validation Limit Tests")
  class ValidationLimitTests {

    private final JobAttemptLoad load = libx264FasterLoad().build();

    @ParameterizedTest(name = "{0} and {1} CPU s per media s against 10 and 15: {2}")
    @CsvSource({"11, 16.5, true", "9, 13.5, true", "11.01, 16.515, false", "8.99, 13.485, false"})
    @DisplayName(
        "Should accept the current constants when their median miss of the measured costs is at most 10 %")
    void shouldAcceptTheCurrentConstantsWhenTheirMedianMissOfTheMeasuredCostsIsAtMost10Percent(
        double smallCost, double largeCost, boolean validated) {
      // Small output: 0.2 x 25 + 0.1 x 50 = 10 CPU s per media s. Large output: 15.
      var calibration =
          calibrationWith(Map.of(LIBX264_FASTER, 0.2, SOFTWARE_H264, 0.1))
              .latestPrediction(load.configuration(), twentyPredictions(smallCost, largeCost))
              .build();

      assertThat(calibration.isValidatedFor(List.of(load))).isEqualTo(validated);
    }

    @ParameterizedTest(name = "half the errors at {0}, half at {1}: {2}")
    @CsvSource({
      "0.1, 0.1, true",
      "-0.1, -0.1, true",
      "0.101, 0.101, false",
      "-0.101, -0.101, false",
      "0.08, 0.12, true",
      "0.08, 0.122, false"
    })
    @DisplayName(
        "Should accept the recorded predictions when their median miss is at most 10 % and the current constants are exact")
    void
        shouldAcceptTheRecordedPredictionsWhenTheirMedianMissIsAtMost10PercentAndTheCurrentConstantsAreExact(
            double oneError, double otherError, boolean validated) {
      var calibration =
          tenCoreCalibration()
              .latestPrediction(
                  load.configuration(), missingBy(ACCURATE_AT_FASTER, oneError, otherError))
              .build();

      assertThat(calibration.isValidatedFor(List.of(load))).isEqualTo(validated);
    }

    @ParameterizedTest(name = "{0} beside other encodes: {1}")
    @CsvSource({"4, false", "5, true"})
    @DisplayName(
        "Should validate the encode configuration when at least five of its predictions ran beside other encodes")
    void shouldValidateTheEncodeConfigurationWhenAtLeastFiveOfItsPredictionsRanBesideOtherEncodes(
        int besideOthers, boolean validated) {
      var predictions =
          IntStream.range(0, 20)
              .mapToObj(index ->
                  ACCURATE_AT_FASTER.get(index).toBuilder()
                      .besideOtherEncodes(index < besideOthers)
                      .build())
              .toList();
      var calibration =
          tenCoreCalibration().latestPrediction(load.configuration(), predictions).build();

      assertThat(calibration.isValidatedFor(List.of(load))).isEqualTo(validated);
    }

    @ParameterizedTest(name = "a larger output of {0} times the smaller: {1}")
    @CsvSource({"1.99, false", "2, true"})
    @DisplayName(
        "Should validate the encode configuration when its largest ratio of output to source is at least twice its smallest")
    void
        shouldValidateTheEncodeConfigurationWhenItsLargestRatioOfOutputToSourceIsAtLeastTwiceItsSmallest(
            double spread, boolean validated) {
      var larger =
          ACCURATE_AT_FASTER.getFirst().toBuilder()
              .outputPixelRate(new PixelRate(SMALL_OUTPUT.pixelsPerSecond() * spread))
              .measuredCpuSecondsPerMediaSecond(0.04 * 25 * spread + 0.01 * 50)
              .build();
      var predictions = new ArrayList<>(ACCURATE_AT_FASTER);
      predictions.replaceAll(
          check -> check.outputPixelRate().equals(LARGE_OUTPUT) ? larger : check);
      var calibration =
          tenCoreCalibration().latestPrediction(load.configuration(), predictions).build();

      assertThat(calibration.isValidatedFor(List.of(load))).isEqualTo(validated);
    }

    @ParameterizedTest(name = "1.1 s {0} ns: {1}")
    @CsvSource({"-1, true", "0, true", "1, false"})
    @DisplayName(
        "Should accept a production time when it brings the median miss to at most 10 % to the nanosecond")
    void shouldAcceptAProductionTimeWhenItBringsTheMedianMissToAtMost10PercentToTheNanosecond(
        long nanosecondsMore, boolean validated) {
      var veryfast = libx264FasterLoad().encoderAndPreset(LIBX264_VERYFAST).build();
      var calibration =
          fasterAndVeryfastCalibration()
              .cpuLimit(new CpuLimit(6))
              .latestPrediction(load.configuration(), ACCURATE_AT_FASTER)
              .latestPrediction(
                  veryfast.configuration(),
                  missingBy(
                      Collections.nCopies(4, ACCURATE_AT_VERYFAST.getFirst()), 0, 0, 0.2, 0.2))
              .build();

      // On three of the six cores, a cost of 1 CPU s per media s predicts one second.
      calibration.fit(
          ProductionMeasurement.builder()
              .load(veryfast)
              .otherEncodes(List.of(veryfast))
              .mediaDuration(SEGMENT)
              .productionTime(Duration.ofMillis(1100).plusNanos(nanosecondsMore))
              .build());

      assertThat(calibration.isValidatedFor(List.of(veryfast))).isEqualTo(validated);
    }

    @Test
    @DisplayName(
        "Should validate the encode configuration when every measured production time is 10 % longer than predicted")
    void
        shouldValidateTheEncodeConfigurationWhenEveryMeasuredProductionTimeIs10PercentLongerThanPredicted() {
      // Small output: 0.03125 x 16 + 0.015625 x 32 = 1 CPU s per media s. Large output: 1.5.
      var worker =
          calibrationWith(Map.of(LIBX264_FASTER, 0.03125, SOFTWARE_H264, 0.015625))
              .cpuLimit(new CpuLimit(1));
      var small =
          load.toBuilder()
              .outputPixelRate(new PixelRate(16_000_000))
              .sourcePixelRate(new PixelRate(32_000_000))
              .build();
      var large = small.toBuilder().outputPixelRate(new PixelRate(32_000_000)).build();
      var predictions = new ArrayList<PredictionCheck>();
      for (var i = 0; i < 20; i++) {
        // Half a core each, against the benchmark's own constants.
        var benchmark = worker.build();
        benchmark.fit(
            ProductionMeasurement.builder()
                .load(i < 11 ? small : large)
                .otherEncodes(List.of(small))
                .mediaDuration(SEGMENT)
                .productionTime(Duration.ofMillis(i < 11 ? 6600 : 9900))
                .build());
        predictions.addAll(benchmark.latestPredictions().get(load.configuration()));
      }

      var calibration = worker.latestPrediction(load.configuration(), predictions).build();

      assertThat(calibration.isValidatedFor(List.of(load))).isTrue();
    }
  }

  @Nested
  @DisplayName("Unmeasured Preset Tests")
  class UnmeasuredPresetTests {

    private static final EncoderAndPreset LIBX264_SLOW =
        new EncoderAndPreset(LIBX264, EncoderPreset.SLOW);

    private final JobAttemptLoad veryfast =
        libx264FasterLoad().encoderAndPreset(LIBX264_VERYFAST).build();

    /** Medium would share faster's validation as soon as its constant had a value. */
    private WorkerCalibration validatedAtFasterOnly() {
      var calibration = fasterOnlyCalibration().build();
      fitRungs(calibration, 20, 1);
      return calibration;
    }

    private void assertMediumUnvalidatedAlsoAfterARestart(WorkerCalibration calibration) {
      var restarted =
          tenCoreCalibration()
              .startingConstants(calibration.constants())
              .measuredConstants(calibration.measuredConstants())
              .latestPredictions(calibration.latestPredictions())
              .build();

      var medium = List.of(libx264FasterLoad().encoderAndPreset(LIBX264_MEDIUM).build());
      assertThat(calibration.isValidatedFor(medium)).as("before the restart").isFalse();
      assertThat(restarted.isValidatedFor(medium)).as("after the restart").isFalse();
    }

    @Test
    @DisplayName(
        "Should count another preset as validated when only the validated Automatic preset has predictions")
    void shouldCountAnotherPresetAsValidatedWhenOnlyTheValidatedAutomaticPresetHasPredictions() {
      var calibration = fasterAndVeryfastCalibration().build();

      fitRungs(calibration, 20, 1);

      assertThat(calibration.isValidatedFor(List.of(veryfast))).isTrue();
    }

    @Test
    @DisplayName(
        "Should count libsvtav1's preset 10 as validated when only its Automatic preset 9 has predictions")
    void shouldCountLibsvtav1sPreset10AsValidatedWhenOnlyItsAutomaticPreset9HasPredictions() {
      var libsvtav1 =
          EncoderBackend.builder()
              .codecFamily("av1")
              .encoder("libsvtav1")
              .kind(EncoderBackend.Kind.SOFTWARE)
              .build();
      // The preset scale of ADR 0098 maps fast to 9 and faster to 10.
      var preset9 = new EncoderAndPreset(libsvtav1, EncoderPreset.FAST);
      var preset10 = new EncoderAndPreset(libsvtav1, EncoderPreset.FASTER);
      var calibration =
          calibrationWith(Map.of(preset9, 0.04, preset10, 0.03, SOFTWARE_H264, 0.01)).build();
      var atPreset9 = libx264FasterLoad().encoderAndPreset(preset9);
      for (var i = 0; i < 10; i++) {
        calibration.fit(measuredAtCost(atPreset9.outputPixelRate(SMALL_OUTPUT).build(), 1.5, 2));
        calibration.fit(measuredAtCost(atPreset9.outputPixelRate(LARGE_OUTPUT).build(), 2.5, 2));
      }

      var atPreset10 = libx264FasterLoad().encoderAndPreset(preset10).build();
      assertThat(calibration.isValidatedFor(List.of(atPreset10))).isTrue();
    }

    @Test
    @DisplayName(
        "Should move another preset's constant with the Automatic preset's constant at the benchmark's ratio when no measurement priced the other preset")
    void
        shouldMoveAnotherPresetsConstantWithTheAutomaticPresetsConstantAtTheBenchmarksRatioWhenNoMeasurementPricedTheOtherPreset() {
      var calibration = fasterAndVeryfastCalibration().build();

      fitRungs(calibration, 300, 2);

      var constants = calibration.constants().cpuSecondsPerMegapixel();
      assertThat(constants.get(LIBX264_VERYFAST) / constants.get(LIBX264_FASTER))
          .isCloseTo(0.02 / 0.04, within(1e-9));
    }

    @Test
    @DisplayName(
        "Should keep another preset's constant at the positive floor when the Automatic preset that it follows reaches the floor")
    void
        shouldKeepAnotherPresetsConstantAtThePositiveFloorWhenTheAutomaticPresetThatItFollowsReachesTheFloor() {
      var calibration = fasterAndVeryfastCalibration().build();
      var small = libx264FasterLoad().build();
      var large = libx264FasterLoad().outputPixelRate(LARGE_OUTPUT).build();

      // Twice the output costs less, so faster's own constant falls to the floor.
      for (var i = 0; i < 30; i++) {
        calibration.fit(measuredAtCost(small, 1.5, 2));
        calibration.fit(measuredAtCost(large, 1.4, 2));
      }

      assertThat(calibration.constants().cpuSecondsPerMegapixel())
          .containsEntry(LIBX264_FASTER, 1e-6)
          .containsEntry(LIBX264_VERYFAST, 1e-6);
    }

    @ParameterizedTest(name = "recorded errors of {0}: {1}")
    @CsvSource({"0, true", "0.2, false"})
    @DisplayName(
        "Should share the Automatic preset's validation when another preset's twenty predictions at one ratio were accurate")
    void
        shouldShareTheAutomaticPresetsValidationWhenAnotherPresetsTwentyPredictionsAtOneRatioWereAccurate(
            double error, boolean validated) {
      var atOneRatio = Collections.nCopies(20, ACCURATE_AT_VERYFAST.getFirst());
      var calibration =
          fasterAndVeryfastCalibration()
              .latestPrediction(libx264FasterLoad().build().configuration(), ACCURATE_AT_FASTER)
              .latestPrediction(veryfast.configuration(), missingBy(atOneRatio, error))
              .build();

      assertThat(calibration.isValidatedFor(List.of(veryfast))).isEqualTo(validated);
      assertThat(calibration.overpredictionMarginFor(List.of(veryfast)).isPresent())
          .isEqualTo(validated);
    }

    @ParameterizedTest(name = "{0} predictions, {1} of them 20 % too fast: {2}")
    @CsvSource({"4, 4, true", "5, 5, false", "5, 3, false", "5, 2, true"})
    @DisplayName(
        "Should share the Automatic preset's validation when another preset has fewer than five predictions or a median miss of at most 10 %")
    void
        shouldShareTheAutomaticPresetsValidationWhenAnotherPresetHasFewerThanFivePredictionsOrAMedianMissOfAtMost10Percent(
            int predictions, int misses, boolean validated) {
      var errors =
          IntStream.range(0, predictions).mapToDouble(index -> index < misses ? 0.2 : 0).toArray();
      var calibration =
          fasterAndVeryfastCalibration()
              .latestPrediction(libx264FasterLoad().build().configuration(), ACCURATE_AT_FASTER)
              .latestPrediction(
                  veryfast.configuration(),
                  missingBy(ACCURATE_AT_VERYFAST.subList(0, predictions), errors))
              .build();

      assertThat(calibration.isValidatedFor(List.of(veryfast))).isEqualTo(validated);
    }

    @Test
    @DisplayName(
        "Should share the Automatic preset's validation with a failed preset again when its failed predictions are seven days old")
    void
        shouldShareTheAutomaticPresetsValidationWithAFailedPresetAgainWhenItsFailedPredictionsAreSevenDaysOld() {
      var clock = new MutableClock();
      var calibration = fasterAndVeryfastCalibration().clock(clock).build();
      fitRungs(calibration, 20, 1);

      for (var i = 0; i < 6; i++) {
        calibration.fit(measuredAtCost(veryfast, i % 2 == 0 ? 1.0 : 3.0, 2));
      }

      assertThat(calibration.isValidatedFor(List.of(veryfast))).as("after the misses").isFalse();

      clock.advance(Duration.ofDays(7));
      fitRungs(calibration, 20, 1);

      assertThat(calibration.isValidatedFor(List.of(veryfast))).as("seven days later").isTrue();
    }

    @Test
    @DisplayName(
        "Should keep a measured preset's constant when a kept calibration restarts and only the Automatic preset's measurements follow")
    void
        shouldKeepAMeasuredPresetsConstantWhenAKeptCalibrationRestartsAndOnlyTheAutomaticPresetsMeasurementsFollow() {
      var calibration =
          calibrationWith(Map.of(LIBX264_FASTER, 0.04, LIBX264_VERYFAST, 0.06, SOFTWARE_H264, 0.01))
              .measuredConstant(LIBX264_VERYFAST)
              .build();

      fitRungs(calibration, 300, 0.5);

      assertThat(calibration.constants().cpuSecondsPerMegapixel().get(LIBX264_VERYFAST))
          .isCloseTo(0.06, withinPercentage(5));
      assertThat(calibration.measuredConstants()).contains(LIBX264_VERYFAST, LIBX264_FASTER);
    }

    @Test
    @DisplayName(
        "Should leave another preset unvalidated when the constants cannot price it, although the Automatic preset is validated")
    void
        shouldLeaveAnotherPresetUnvalidatedWhenTheConstantsCannotPriceItAlthoughTheAutomaticPresetIsValidated() {
      var calibration = tenCoreCalibration().build();
      fitRungs(calibration, 20, 1);

      assertThat(calibration.isValidatedFor(List.of(veryfast))).isFalse();
    }

    @Test
    @DisplayName(
        "Should leave another preset unvalidated when the current constants miss its few live measurements, although the Automatic preset is validated")
    void
        shouldLeaveAnotherPresetUnvalidatedWhenTheCurrentConstantsMissItsFewLiveMeasurementsAlthoughTheAutomaticPresetIsValidated() {
      var calibration =
          calibrationWith(
                  Map.of(
                      LIBX264_FASTER, 0.04,
                      LIBX264_VERYFAST, 0.02,
                      SOFTWARE_H264, 0.01,
                      SOFTWARE_HEVC, 0.01))
              .build();
      fitRungs(calibration, 20, 1);

      for (var i = 0; i < 2; i++) {
        calibration.fit(measuredAtCost(veryfast, 1.0, 2));
      }

      // From HEVC sources, veryfast costs 0.002 CPU s per megapixel: 0.05 + 0.5 and 0.1 + 0.5.
      var fromHevc =
          libx264FasterLoad().encoderAndPreset(LIBX264_VERYFAST).sourceDecoder(SOFTWARE_HEVC);
      for (var i = 0; i < 100; i++) {
        calibration.fit(measuredAtCost(fromHevc.outputPixelRate(SMALL_OUTPUT).build(), 0.55, 2));
        calibration.fit(measuredAtCost(fromHevc.outputPixelRate(LARGE_OUTPUT).build(), 0.6, 2));
        calibration.fit(rungMeasurement(i, 1, 2));
      }

      assertThat(calibration.isValidatedFor(List.of(veryfast))).isFalse();
    }

    @Test
    @DisplayName(
        "Should leave another preset unvalidated when its miss, dated after now, comes due after a second restart")
    void shouldLeaveAnotherPresetUnvalidatedWhenItsMissDatedAfterNowComesDueAfterASecondRestart() {
      var clock = new MutableClock();
      var missFromAFasterClock =
          ACCURATE_AT_VERYFAST.getFirst().toBuilder()
              .relativeError(0.5)
              .measuredCpuSecondsPerMediaSecond(1.5)
              .measuredAt(NOW.plusSeconds(1))
              .build();
      var restarted =
          fasterAndVeryfastCalibration()
              .clock(clock)
              .latestPrediction(libx264FasterLoad().build().configuration(), ACCURATE_AT_FASTER)
              .latestPrediction(veryfast.configuration(), List.of(missFromAFasterClock))
              .build();

      var restartedAgain =
          fasterAndVeryfastCalibration()
              .clock(clock)
              .latestPredictions(restarted.latestPredictions())
              .build();

      assertThat(restartedAgain.isValidatedFor(List.of(veryfast))).as("one second early").isTrue();

      clock.advance(Duration.ofSeconds(1));

      assertThat(restartedAgain.isValidatedFor(List.of(veryfast))).as("on time").isFalse();
    }

    @Test
    @DisplayName(
        "Should leave another preset unvalidated, also after a restart, when its only measurement cannot separate its constant from two new constants")
    void
        shouldLeaveAnotherPresetUnvalidatedAlsoAfterARestartWhenItsOnlyMeasurementCannotSeparateItsConstantFromTwoNewConstants() {
      var calibration = validatedAtFasterOnly();

      // Medium at 0.08 with HEVC decode and PQ at 0.02 together costs 3.0, as does any other split.
      calibration.fit(
          measuredAtCost(
              libx264FasterLoad()
                  .encoderAndPreset(LIBX264_MEDIUM)
                  .sourceDecoder(SOFTWARE_HEVC)
                  .toneMapping(ToneMapping.PQ)
                  .build(),
              3.0,
              1));
      assertMediumUnvalidatedAlsoAfterARestart(calibration);
    }

    // Medium at 0.02 with HEVC decode at 0.0016 costs 0.4 CPU s per media s in the first row, and
    // 0.08 with 0.002 costs 0.84 in the second, as does any other split along the one ratio.
    @ParameterizedTest(name = "{0} megapixels per second of output from {1} of source")
    @CsvSource({"16, 50, 0.4", "5.52960, 199.06560, 0.8404992"})
    @DisplayName(
        "Should leave another preset unvalidated, also after a restart, when repeated measurements of one load cannot separate its constant from a new decode constant")
    void
        shouldLeaveAnotherPresetUnvalidatedAlsoAfterARestartWhenRepeatedMeasurementsOfOneLoadCannotSeparateItsConstantFromANewDecodeConstant(
            double outputMegapixels, double sourceMegapixels, double cost) {
      var calibration = validatedAtFasterOnly();
      var mediumFromHevc =
          libx264FasterLoad()
              .encoderAndPreset(LIBX264_MEDIUM)
              .outputPixelRate(new PixelRate(outputMegapixels * 1_000_000))
              .sourceDecoder(SOFTWARE_HEVC)
              .sourcePixelRate(new PixelRate(sourceMegapixels * 1_000_000))
              .build();
      for (var i = 0; i < 20; i++) {
        calibration.fit(measuredAtCost(mediumFromHevc, cost, 2));
      }

      assertMediumUnvalidatedAlsoAfterARestart(calibration);
    }

    @Test
    @DisplayName(
        "Should leave another preset unknown and unvalidated, also after a restart, when measurements at nearly equal ratios barely separate it from a new decode constant")
    void
        shouldLeaveAnotherPresetUnknownAndUnvalidatedAlsoAfterARestartWhenMeasurementsAtNearlyEqualRatiosBarelySeparateItFromANewDecodeConstant() {
      var calibration = validatedAtFasterOnly();

      // Medium costs 0.02 and HEVC decode 0.002: 1.0 + 0.1 at 50 output megapixels per second and
      // 0.992 + 0.1 at 49.6.
      var mediumFromHevc =
          libx264FasterLoad().encoderAndPreset(LIBX264_MEDIUM).sourceDecoder(SOFTWARE_HEVC);
      for (var i = 0; i < 20; i++) {
        calibration.fit(
            measuredAtCost(mediumFromHevc.outputPixelRate(LARGE_OUTPUT).build(), 1.1, 2));
        calibration.fit(
            measuredAtCost(
                mediumFromHevc.outputPixelRate(PixelRate.of(1984, 1000, 25)).build(), 1.092, 2));
      }

      assertThat(calibration.constants().cpuSecondsPerMegapixel())
          .doesNotContainKey(LIBX264_MEDIUM);
      assertMediumUnvalidatedAlsoAfterARestart(calibration);
    }

    @Test
    @DisplayName(
        "Should leave another preset unvalidated, also after a restart, when a third new constant takes only a small part of a cost split that the measurements cannot separate")
    void
        shouldLeaveAnotherPresetUnvalidatedAlsoAfterARestartWhenAThirdNewConstantTakesOnlyASmallPartOfACostSplitThatTheMeasurementsCannotSeparate() {
      var calibration = validatedAtFasterOnly();

      // Medium at 0.08, HEVC decode at 0.002 and VP9 decode at 0.004: 3.981 + 0.0995 CPU s per
      // media s from HEVC and 0.442 + 0.796 from VP9. Two loads give two equations for three
      // constants.
      var mediumFromHevc =
          libx264FasterLoad()
              .encoderAndPreset(LIBX264_MEDIUM)
              .outputPixelRate(PixelRate.of(1920, 1080, 24))
              .sourceDecoder(SOFTWARE_HEVC)
              .sourcePixelRate(PixelRate.of(1920, 1080, 24))
              .build();
      var mediumFromVp9 =
          libx264FasterLoad()
              .encoderAndPreset(LIBX264_MEDIUM)
              .outputPixelRate(PixelRate.of(640, 360, 24))
              .sourceDecoder(SOFTWARE_VP9)
              .sourcePixelRate(PixelRate.of(3840, 2160, 24))
              .build();
      for (var i = 0; i < 200; i++) {
        calibration.fit(measuredAtCost(mediumFromHevc, 4.0808448, 2));
      }

      calibration.fit(measuredAtCost(mediumFromVp9, 1.2386304, 2));
      calibration.fit(measuredAtCost(mediumFromHevc, 4.0808448, 2));

      assertMediumUnvalidatedAlsoAfterARestart(calibration);
    }

    @Test
    @DisplayName(
        "Should leave another preset unvalidated, also after a restart, when the fit can move a valued decode constant that its measurements share")
    void
        shouldLeaveAnotherPresetUnvalidatedAlsoAfterARestartWhenTheFitCanMoveAValuedDecodeConstantThatItsMeasurementsShare() {
      var calibration = validatedAtFasterOnly();

      // Slow at 0.08 and HEVC decode at 0.002 settle from 1080p and 720p outputs of a 1080p source.
      var slowFromHevc =
          libx264FasterLoad()
              .encoderAndPreset(LIBX264_SLOW)
              .sourceDecoder(SOFTWARE_HEVC)
              .sourcePixelRate(PixelRate.of(1920, 1080, 24));
      calibration.fit(
          measuredAtCost(
              slowFromHevc.outputPixelRate(PixelRate.of(1920, 1080, 24)).build(), 4.0808448, 2));
      calibration.fit(
          measuredAtCost(
              slowFromHevc.outputPixelRate(PixelRate.of(1280, 720, 24)).build(), 1.8690048, 2));
      calibration.fit(
          measuredAtCost(
              slowFromHevc.outputPixelRate(PixelRate.of(1920, 1080, 24)).build(), 4.0808448, 2));

      // Medium at 0.08 from an 8K HEVC source: 0.442 + 1.593 CPU s per media s, so a small rise of
      // the decode constant would pay for most of medium's cost.
      var mediumFrom8kHevc =
          libx264FasterLoad()
              .encoderAndPreset(LIBX264_MEDIUM)
              .outputPixelRate(PixelRate.of(640, 360, 24))
              .sourceDecoder(SOFTWARE_HEVC)
              .sourcePixelRate(PixelRate.of(7680, 4320, 24))
              .build();
      for (var i = 0; i < 4; i++) {
        calibration.fit(measuredAtCost(mediumFrom8kHevc, 2.0348928, 2));
      }

      assertMediumUnvalidatedAlsoAfterARestart(calibration);
    }

    @Test
    @DisplayName(
        "Should validate another preset by its own predictions when its twentieth accurate prediction arrives")
    void shouldValidateAnotherPresetByItsOwnPredictionsWhenItsTwentiethAccuratePredictionArrives() {
      var calibration =
          fasterAndVeryfastCalibration()
              .latestPrediction(veryfast.configuration(), ACCURATE_AT_VERYFAST.subList(0, 19))
              .build();

      assertThat(calibration.isValidatedFor(List.of(veryfast))).as("with 19").isFalse();

      calibration.fit(measuredAtCost(veryfast, 1.0, 2));

      assertThat(calibration.isValidatedFor(List.of(veryfast))).as("with 20").isTrue();
    }
  }

  @Nested
  @DisplayName("Overprediction Margin Tests")
  class OverpredictionMarginTests {

    private final JobAttemptLoad faster = libx264FasterLoad().build();
    private final JobAttemptLoad veryfast =
        libx264FasterLoad().encoderAndPreset(LIBX264_VERYFAST).build();

    @Test
    @DisplayName(
        "Should give the largest overprediction among the live predictions as the margin when the encode configuration is validated")
    void
        shouldGiveTheLargestOverpredictionAmongTheLivePredictionsAsTheMarginWhenTheEncodeConfigurationIsValidated() {
      var calibration =
          tenCoreCalibration()
              .latestPrediction(
                  faster.configuration(), missingBy(ACCURATE_AT_FASTER, 0.02, -0.04, 0.08, -0.01))
              .build();

      assertThat(calibration.overpredictionMarginFor(List.of(faster)))
          .hasValueCloseTo(0.08, within(1e-12));
    }

    @Test
    @DisplayName(
        "Should give the current constants' overprediction as the margin when it is larger than every recorded one")
    void
        shouldGiveTheCurrentConstantsOverpredictionAsTheMarginWhenItIsLargerThanEveryRecordedOne() {
      // The large rung measured 2.7 CPU s per media s, 8 % more than the constants' 2.5.
      var calibration =
          tenCoreCalibration()
              .latestPrediction(
                  faster.configuration(), missingBy(twentyPredictions(1.5, 2.7), 0.01))
              .build();

      assertThat(calibration.overpredictionMarginFor(List.of(faster)))
          .hasValueCloseTo(0.08, within(1e-12));
    }

    @Test
    @DisplayName(
        "Should give a margin of zero when neither the recorded predictions nor the current constants overpredict")
    void
        shouldGiveAMarginOfZeroWhenNeitherTheRecordedPredictionsNorTheCurrentConstantsOverpredict() {
      // Both rungs measured 4 % less than the constants' 1.5 and 2.5.
      var calibration =
          tenCoreCalibration()
              .latestPrediction(
                  faster.configuration(), missingBy(twentyPredictions(1.44, 2.4), -0.06))
              .build();

      assertThat(calibration.overpredictionMarginFor(List.of(faster)))
          .hasValueCloseTo(0.0, within(1e-12));
    }

    @Test
    @DisplayName("Should give no margin when an encode configuration is not validated")
    void shouldGiveNoMarginWhenAnEncodeConfigurationIsNotValidated() {
      var calibration =
          tenCoreCalibration()
              .latestPrediction(faster.configuration(), missingBy(ACCURATE_AT_FASTER, 0.02, -0.04))
              .build();
      var otherSource = libx264FasterLoad().sourceDecoder(SOFTWARE_HEVC).build();

      assertThat(calibration.overpredictionMarginFor(List.of(faster, otherSource))).isEmpty();
    }

    @ParameterizedTest(name = "Automatic {0}, own {1}: {2}")
    @CsvSource({"0.09, 0.02, 0.09", "0.02, 0.08, 0.08"})
    @DisplayName(
        "Should give the larger of its own and the Automatic preset's overprediction as the margin when another preset shares the validation")
    void
        shouldGiveTheLargerOfItsOwnAndTheAutomaticPresetsOverpredictionAsTheMarginWhenAnotherPresetSharesTheValidation(
            double automaticError, double ownError, double margin) {
      var calibration =
          fasterAndVeryfastCalibration()
              .latestPrediction(
                  faster.configuration(), missingBy(ACCURATE_AT_FASTER, automaticError, -0.03))
              .latestPrediction(
                  veryfast.configuration(),
                  missingBy(ACCURATE_AT_VERYFAST.subList(0, 2), ownError, -0.01))
              .build();

      assertThat(calibration.overpredictionMarginFor(List.of(veryfast)))
          .hasValueCloseTo(margin, within(1e-12));
    }

    @Test
    @DisplayName(
        "Should leave the Automatic preset's overprediction out of the margin when another preset is validated by its own predictions")
    void
        shouldLeaveTheAutomaticPresetsOverpredictionOutOfTheMarginWhenAnotherPresetIsValidatedByItsOwnPredictions() {
      var calibration =
          fasterAndVeryfastCalibration()
              .latestPrediction(faster.configuration(), missingBy(ACCURATE_AT_FASTER, 0.09))
              .latestPrediction(veryfast.configuration(), missingBy(ACCURATE_AT_VERYFAST, 0.02))
              .build();

      assertThat(calibration.overpredictionMarginFor(List.of(veryfast)))
          .hasValueCloseTo(0.02, within(1e-12));
    }

    @ParameterizedTest(name = "from H.264 {0}, from HEVC {1}")
    @CsvSource({"0.03, 0.07", "0.07, 0.03"})
    @DisplayName(
        "Should give the largest margin among the encode configurations when several variants run")
    void shouldGiveTheLargestMarginAmongTheEncodeConfigurationsWhenSeveralVariantsRun(
        double fromH264Error, double fromHevcError) {
      var fromHevc = libx264FasterLoad().sourceDecoder(SOFTWARE_HEVC).build();
      var calibration =
          calibrationWith(Map.of(LIBX264_FASTER, 0.04, SOFTWARE_H264, 0.01, SOFTWARE_HEVC, 0.01))
              .latestPrediction(
                  faster.configuration(), missingBy(ACCURATE_AT_FASTER, fromH264Error, -0.03))
              .latestPrediction(
                  fromHevc.configuration(), missingBy(ACCURATE_AT_FASTER, fromHevcError, -0.02))
              .build();

      assertThat(calibration.overpredictionMarginFor(List.of(faster, fromHevc)))
          .hasValueCloseTo(0.07, within(1e-12));
    }
  }
}
