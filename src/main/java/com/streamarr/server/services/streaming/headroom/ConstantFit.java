package com.streamarr.server.services.streaming.headroom;

import com.streamarr.server.domain.streaming.headroom.CostConstant;
import com.streamarr.server.domain.streaming.headroom.CostTerm;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import lombok.Builder;
import lombok.NonNull;
import org.ojalgo.matrix.decomposition.Cholesky;
import org.ojalgo.matrix.store.MatrixStore;
import org.ojalgo.matrix.store.R064Store;
import org.ojalgo.optimisation.convex.ConvexSolver;

/**
 * A weighted least-squares fit of the headroom constants to measured costs. A prior on every
 * constant makes the solution unique. Each residual counts relative to its measured cost, so a
 * cheap 360p encode weighs as much as a costly 1080p encode.
 */
final class ConstantFit {

  // CPU seconds per megapixel. Measured constants range from about 0.002 to 0.1.
  private static final double ANCHOR_FLOOR = 0.01;
  // A constant this small adds under a thousandth of a CPU second per media second at 2160p60.
  static final double SMALLEST_CONSTANT = 1e-6;
  // A constant that a measurement names for the first time, with no starting or current value,
  // starts in the middle of the measured range on a log scale, with a pull so light that the
  // measurement's own cost, not this guess, gives it its value.
  private static final double NEW_CONSTANT = 0.01;
  private static final double NEW_CONSTANT_WEIGHT = 1e-6;
  // The measurements settle a new constant once the nominal values, each off by up to the largest
  // measured constant, could move it by at most this share of its value or of the anchor floor.
  private static final double SETTLED_SHARE = 1e-3;
  private static final double NOMINAL_ERROR = 0.1;
  private static final double NOMINAL_PRECISION =
      NEW_CONSTANT_WEIGHT / (NEW_CONSTANT * NEW_CONSTANT);
  // Each set of these constants held at the floor costs one more inversion of the normal matrix.
  private static final int MOST_CONSTANTS_NEAR_FLOOR = 6;
  // The share of a row that a solution may miss. A sound solution misses at most 3e-5 of a row. A
  // wrong one, which the solver can still call optimal, misses most of a row.
  private static final double OPTIMALITY_TOLERANCE = 1e-4;
  // A measurement whose weight has faded below this no longer counts.
  private static final double FADED = 1e-6;

  private final double forgetting;
  private final List<Measured> measurements = new ArrayList<>();
  private final Set<CostConstant> measured = new HashSet<>();
  private double startingFade = 1;

  private record Measured(List<CostTerm> terms, double measuredCost, double fade) {

    double weight() {
      return fade / (measuredCost * measuredCost);
    }

    // The sum of the entries that the measurement adds to the diagonal of the normal matrix.
    private double weightInNormalMatrix() {
      return weight()
          * terms.stream()
              .mapToDouble(term -> term.megapixelsPerSecond() * term.megapixelsPerSecond())
              .sum();
    }
  }

  /** The values that constants pull toward, and how strongly each set of values pulls. */
  @Builder
  record Anchors(
      @NonNull Map<CostConstant, Double> starting,
      double startingWeight,
      @NonNull Map<CostConstant, Double> current,
      double currentWeight) {

    private Set<CostConstant> constants() {
      var constants = new LinkedHashSet<>(starting.keySet());
      constants.addAll(current.keySet());
      return constants;
    }
  }

  /** The fit minimises x'Nx/2 - m'x, where N is the normal matrix and m the moments. */
  private static final class NormalEquations {

    private final double[][] normal;
    private final double[] moments;

    private NormalEquations(int size) {
      normal = new double[size][size];
      moments = new double[size];
    }

    private void add(Measured measurement, Map<CostConstant, Integer> index) {
      var weight = measurement.weight();
      for (var term : measurement.terms()) {
        var row = index.get(term.constant());
        moments[row] += weight * term.megapixelsPerSecond() * measurement.measuredCost();
        for (var other : measurement.terms()) {
          normal[row][index.get(other.constant())] +=
              weight * term.megapixelsPerSecond() * other.megapixelsPerSecond();
        }
      }
    }

    // The pull counts relative to the value, or to the anchor floor for a smaller value, so that a
    // constant near zero can still grow.
    private void pull(int row, double value, double weight) {
      var scale = Math.max(value, ANCHOR_FLOOR);
      normal[row][row] += weight / (scale * scale);
      moments[row] += weight * value / (scale * scale);
    }

    /**
     * Whether each constant already has its best value while the others stay. Only the minimum has
     * this property, and a solution with a nonfinite value never does.
     */
    private boolean areMinimisedBy(double[] values) {
      return IntStream.range(0, values.length)
          .allMatch(row -> missedShare(row, values) <= OPTIMALITY_TOLERANCE);
    }

    // How much of its row a constant would change by moving to its best value.
    private double missedShare(int row, double[] values) {
      var gradient = -moments[row];
      var scale = moments[row];
      for (var column = 0; column < values.length; column++) {
        var term = normal[row][column] * values[column];
        gradient += term;
        scale += term;
      }

      var best = Math.max(values[row] - gradient / normal[row][row], SMALLEST_CONSTANT);
      return Math.abs(values[row] - best) * normal[row][row] / scale;
    }
  }

  ConstantFit(double forgetting) {
    this.forgetting = forgetting;
  }

  /**
   * Fits a new measurement, or returns empty when it leaves the fit. A measurement far faster than
   * the others can outweigh them until rounding hides them. So while a solve fails, the heaviest
   * measurement leaves, whether it is the new one or an older one that the fit had accepted.
   */
  Optional<Map<CostConstant, Double>> fit(
      List<CostTerm> terms, double measuredCost, Anchors anchors) {
    startingFade *= forgetting;
    measurements.replaceAll(
        older -> new Measured(older.terms(), older.measuredCost(), older.fade() * forgetting));
    measurements.removeIf(older -> older.fade() < FADED);
    var newest = new Measured(terms, measuredCost, 1);
    measurements.add(newest);

    while (measurements.contains(newest)) {
      var solved = solve(anchors);
      if (solved.isPresent()) {
        terms.forEach(term -> measured.add(term.constant()));
        return solved;
      }

      measurements.remove(
          Collections.max(
              measurements, Comparator.comparingDouble(Measured::weightInNormalMatrix)));
    }

    return Optional.empty();
  }

  /** The constants that an accepted measurement named, even those without a value yet. */
  Set<CostConstant> measuredConstants() {
    return Set.copyOf(measured);
  }

  /**
   * Every anchored constant, and every new constant that the measurements settle. A split of one
   * cost that only the nominal values decide gives no constant a value. Empty when the solver finds
   * no solution or a wrong one, or when rounding hides how far the nominal values move it.
   */
  private Optional<Map<CostConstant, Double>> solve(Anchors anchors) {
    var index = new HashMap<CostConstant, Integer>();
    anchors.constants().forEach(constant -> index.put(constant, index.size()));
    var newConstants =
        measurements.stream()
            .flatMap(measurement -> measurement.terms().stream())
            .map(CostTerm::constant)
            .filter(constant -> !index.containsKey(constant))
            .collect(Collectors.toCollection(LinkedHashSet::new));
    newConstants.forEach(constant -> index.put(constant, index.size()));

    var equations = new NormalEquations(index.size());
    measurements.forEach(measurement -> equations.add(measurement, index));
    var startingWeight = anchors.startingWeight() * startingFade;
    anchors
        .starting()
        .forEach((constant, value) -> equations.pull(index.get(constant), value, startingWeight));
    anchors
        .current()
        .forEach((constant, value) ->
            equations.pull(index.get(constant), value, anchors.currentWeight()));
    var newRows = newConstants.stream().map(index::get).collect(Collectors.toSet());
    newRows.forEach(row -> equations.pull(row, NEW_CONSTANT, NEW_CONSTANT_WEIGHT));

    return smallestPositiveSolution(equations)
        .flatMap(values ->
            nominalPull(equations.normal, values, newRows)
                .map(nominalPull -> {
                  var solved = new HashMap<CostConstant, Double>();
                  index.forEach((constant, row) -> {
                    if (!newConstants.contains(constant)
                        || isSettled(values[row], nominalPull[row])) {
                      solved.put(constant, values[row]);
                    }
                  });
                  return solved;
                }));
  }

  private static boolean isSettled(double value, double nominalPull) {
    return nominalPull <= SETTLED_SHARE * Math.max(value, ANCHOR_FLOOR);
  }

  /**
   * The most that the nominal values can move each constant. The solution moves linearly while one
   * set of constants stays at the floor, so the pull is the largest move over every set that can
   * reach or leave it. With too many such constants, the pull is the coarser move bound.
   */
  private static Optional<double[]> nominalPull(
      double[][] normal, double[] values, Set<Integer> newRows) {
    var allRows = IntStream.range(0, values.length).boxed().toList();
    var inverse = inverseOver(normal, allRows);
    if (inverse.isEmpty()) {
      return Optional.empty();
    }

    var moveBound = moveBound(inverse.get(), newRows);
    var nearFloor =
        allRows.stream()
            .filter(row -> values[row] - moveBound[row] < 2 * SMALLEST_CONSTANT)
            .toList();
    if (nearFloor.size() > MOST_CONSTANTS_NEAR_FLOOR) {
      return Optional.of(moveBound);
    }

    var pull = new double[values.length];
    for (var held = 0; held < 1 << nearFloor.size(); held++) {
      var moving = rowsExceptHeld(allRows, nearFloor, held);
      var movingInverse = inverseOver(normal, moving);
      if (movingInverse.isEmpty()) {
        return Optional.empty();
      }

      var moves = nominalMoves(movingInverse.get(), moving, newRows);
      for (var index = 0; index < moves.length; index++) {
        pull[moving.get(index)] = Math.max(pull[moving.get(index)], moves[index]);
      }
    }

    return Optional.of(pull);
  }

  // Each bit of held holds one of the constants near the floor.
  private static List<Integer> rowsExceptHeld(
      List<Integer> allRows, List<Integer> nearFloor, int held) {
    return allRows.stream()
        .filter(row -> !nearFloor.contains(row) || (held >> nearFloor.indexOf(row) & 1) == 0)
        .toList();
  }

  /**
   * A bound on each constant's move, whichever constants reach the floor. The floor projects the
   * solution in the norm of N, which never lengthens a move, and a move of length L in that norm
   * moves a constant by at most L times the root of its diagonal entry of N^-1.
   */
  private static double[] moveBound(MatrixStore<Double> inverse, Set<Integer> newRows) {
    var spread = 0.0;
    for (var row : newRows) {
      for (var column : newRows) {
        spread += Math.abs(inverse.doubleValue(row, column));
      }
    }

    var longestMove = NOMINAL_ERROR * NOMINAL_PRECISION * Math.sqrt(spread);
    var bound = new double[(int) inverse.countRows()];
    for (var row = 0; row < bound.length; row++) {
      bound[row] = Math.sqrt(inverse.doubleValue(row, row)) * longestMove;
    }

    return bound;
  }

  /** How far the nominal values can move each of these constants while only these move. */
  private static double[] nominalMoves(
      MatrixStore<Double> inverse, List<Integer> moving, Set<Integer> newRows) {
    var moves = new double[moving.size()];
    for (var row = 0; row < moves.length; row++) {
      for (var column = 0; column < moves.length; column++) {
        if (newRows.contains(moving.get(column))) {
          moves[row] +=
              NOMINAL_ERROR * NOMINAL_PRECISION * Math.abs(inverse.doubleValue(row, column));
        }
      }
    }

    return moves;
  }

  /** Empty when the rows' scales differ so much that rounding leaves no usable inverse. */
  private static Optional<MatrixStore<Double>> inverseOver(double[][] normal, List<Integer> rows) {
    var matrix = R064Store.FACTORY.make(rows.size(), rows.size());
    for (var row = 0; row < rows.size(); row++) {
      for (var column = 0; column < rows.size(); column++) {
        matrix.set(row, column, normal[rows.get(row)][rows.get(column)]);
      }
    }

    var cholesky = Cholesky.R064.make();
    if (!cholesky.decompose(matrix)) {
      return Optional.empty();
    }

    return Optional.of(cholesky.getInverse())
        .filter(inverse -> Arrays.stream(inverse.toRawCopy1D()).allMatch(Double::isFinite));
  }

  /**
   * Minimises x'Nx/2 - m'x with every x at least the smallest constant. A prior on every constant
   * keeps N positive definite, so the minimum is unique.
   */
  private static Optional<double[]> smallestPositiveSolution(NormalEquations equations) {
    var size = equations.moments.length;
    var problem = ConvexSolver.newBuilder(size);
    for (var row = 0; row < size; row++) {
      problem.objective(row, equations.moments[row]);
      for (var column = 0; column < size; column++) {
        problem.objective(row, column, equations.normal[row][column]);
      }

      var atLeastSmallest = new double[size];
      atLeastSmallest[row] = -1;
      problem.inequality(-SMALLEST_CONSTANT, atLeastSmallest);
    }

    var result = problem.solve();
    if (!result.getState().isOptimal()) {
      return Optional.empty();
    }

    var values = new double[size];
    for (var row = 0; row < size; row++) {
      // The solver meets the bound to within its tolerance.
      values[row] = Math.max(result.doubleValue(row), SMALLEST_CONSTANT);
    }

    return Optional.of(values).filter(equations::areMinimisedBy);
  }
}
