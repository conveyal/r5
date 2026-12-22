package com.conveyal.r5.profile;

import com.conveyal.r5.analyst.FreeFormPointSet;
import com.conveyal.r5.analyst.PointSet;
import com.conveyal.r5.analyst.StreetTimesAndModes.StreetTimeAndMode;
import com.conveyal.r5.analyst.TravelTimeReducer;
import com.conveyal.r5.analyst.cluster.RegionalTask;
import com.conveyal.r5.analyst.network.scene.Scene;
import com.conveyal.r5.analyst.network.scene.SceneStop;
import com.conveyal.r5.analyst.network.scene.WayPreset;
import com.conveyal.r5.streets.EgressCostTable;
import com.conveyal.r5.streets.StreetRouter;
import com.conveyal.r5.transit.TransportNetwork;
import com.conveyal.r5.transit.path.Path;
import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Coordinate;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.IntStream;

import static com.conveyal.r5.profile.StreetMode.BICYCLE;
import static com.conveyal.r5.profile.StreetMode.CAR;
import static com.conveyal.r5.profile.StreetMode.WALK;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Egress propagation visits the stops near each target in ascending order of egress time and skips
/// stops that cannot improve any iteration. This differential test feeds PerTargetPropagater random
/// travel times to stops (with unreached stops, zeros, ties, times near the maximum, times 1 s under
/// the maximum or under the bound, a single stop holding the minimum travel time to any stop, and cases
/// with only one or two iterations) and checks that every per-iteration travel time equals that of the
/// exhaustive rule it replaces, applied to every stop in each egress cost table. When paths are requested, it also checks that each iteration
/// records the path and egress of the first stop, in ascending order of (linkage cost, stop index),
/// that reaches the target in the best time. Nine stops lie every 500 meters along one street, with
/// targets in between so each has several stops within walking, cycling and driving egress range.
public class PerTargetPropagaterPruningTest {

    private static final int UNREACHED = Integer.MAX_VALUE;

    private static final int[][] TARGET_XY = {{250, 20}, {1000, 20}, {1750, -20}, {2600, 20}, {3333, -20}, {4100, 20}, {4900, 0}};

    private static final List<StreetMode> EGRESS_MODES = List.of(WALK, BICYCLE, CAR);

    /// Records copies of the unsorted per-iteration travel times, paths and egress legs at each target.
    private static class CapturingReducer extends TravelTimeReducer {
        final int[][] times = new int[TARGET_XY.length][];
        final Path[][] paths = new Path[TARGET_XY.length][];
        final StreetTimeAndMode[][] egress = new StreetTimeAndMode[TARGET_XY.length][];
        CapturingReducer (RegionalTask task, TransportNetwork network) {
            super(task, network);
        }
        @Override
        public void extractTravelTimePercentilesAndRecord (int target, int[] timesSeconds) {
            times[target] = timesSeconds.clone(); // The superclass sorts the array in place.
            super.extractTravelTimePercentilesAndRecord(target, timesSeconds);
        }
        @Override
        public void recordPathsForTarget (int target, int[] perIterationTimes, Path[] perIterationPaths,
                                          StreetTimeAndMode[] perIterationEgress, int[] perIterationDepartureTimes) {
            // The placeholder paths below cannot be summarized, so the superclass is not called.
            paths[target] = perIterationPaths.clone();
            egress[target] = perIterationEgress.clone();
        }
    }

    /// Egress seconds for a linkage cost, as PerTargetPropagater computes them.
    private static int egressSeconds (int cost, int millimetersPerSecond) {
        return millimetersPerSecond == 0 ? cost : cost / millimetersPerSecond;
    }

    @Test
    void prunedPropagationMatchesExhaustivePropagation () {
        Scene scene = new Scene();
        scene.way(WayPreset.STREET).named("Main Rd").from(-500, 0).east(5500);
        SceneStop[] stops = new SceneStop[9];
        for (int s = 0; s < stops.length; s++) {
            stops[s] = scene.stop("stop-" + s, 500 * s, 10);
        }
        scene.route("line").stops(stops).departures(6 * 3600, 22 * 3600, 600);
        TransportNetwork network = scene.buildNetwork();
        Coordinate[] coordinates = new Coordinate[TARGET_XY.length];
        for (int t = 0; t < TARGET_XY.length; t++) {
            coordinates[t] = new Coordinate(scene.lonForXY(TARGET_XY[t][0], TARGET_XY[t][1]), scene.latForY(TARGET_XY[t][1]));
        }
        FreeFormPointSet targets = new FreeFormPointSet(coordinates);
        int nStops = network.transitLayer.getStopCount();

        // One distinct placeholder path per stop, to identify the stop whose path an iteration records. Built from
        // a single-round state, so each logs that it has no transit segment.
        Path[] pathByStop = new Path[nStops];
        for (int stop = 0; stop < nStops; stop++) {
            pathByStop[stop] = new Path(new RaptorState(nStops, 3600), stop);
        }

        // Reference (stop, cost) entries per mode and target, copied from the stop-major tables before propagation
        // transposes and sorts them, so the expected values do not depend on the structure under test. Each list is
        // then ordered by ascending cost and stop index, the order in which paths are expected to win ties.
        Map<StreetMode, List<List<int[]>>> reference = new EnumMap<>(StreetMode.class);
        Map<StreetMode, Boolean> costInSeconds = new EnumMap<>(StreetMode.class);
        for (StreetMode mode : EGRESS_MODES) {
            EgressCostTable table = network.linkageCache.getLinkage(targets, network.streetLayer, mode).getEgressCostTable();
            costInSeconds.put(mode, table.linkageCostUnit == StreetRouter.State.RoutingVariable.DURATION_SECONDS);
            List<List<int[]>> entries = new ArrayList<>();
            for (int t = 0; t < TARGET_XY.length; t++) entries.add(new ArrayList<>());
            for (int stop = 0; stop < table.stopToPointLinkageCostTables.size(); stop++) {
                int[] pointsAndCosts = table.stopToPointLinkageCostTables.get(stop);
                for (int i = 0; pointsAndCosts != null && i < pointsAndCosts.length; i += 2) {
                    entries.get(pointsAndCosts[i]).add(new int[] {stop, pointsAndCosts[i + 1]});
                }
            }
            for (List<int[]> list : entries) {
                list.sort(Comparator.<int[]>comparingInt(e -> e[1]).thenComparingInt(e -> e[0]));
            }
            reference.put(mode, entries);
        }
        boolean sortedTablesChecked = false;

        // How often each pruning branch is taken over all cases, to check that the inputs exercise all of them.
        int breaksAtEgressLimit = 0, breaksAtBound = 0, skippedStops = 0, visitedStops = 0, pathCases = 0;
        int boundBreaksAfterPositiveMinimum = 0, equalCostPairs = 0;
        int timesOneSecondUnderMax = 0, timesFromUniqueMinimum = 0, egressAtLimit = 0, targetsOneSecondUnderBound = 0;
        int targetsByTransitWithFewIterations = 0;
        for (List<List<int[]>> entries : reference.values()) {
            for (List<int[]> list : entries) {
                for (int i = 1; i < list.size(); i++) {
                    if (list.get(i)[1] == list.get(i - 1)[1]) equalCostPairs++;
                }
            }
        }
        for (EnumSet<StreetMode> modes : List.of(EnumSet.of(WALK), EnumSet.of(WALK, BICYCLE), EnumSet.of(WALK, BICYCLE, CAR))) {
            for (int maxTripMinutes : new int[] {25, 60}) {
                for (int seed = 0; seed < 25; seed++) {
                    Random random = new Random(seed * 1000 + maxTripMinutes);
                    int maxTT = maxTripMinutes * 60;
                    // A few cases have one or two iterations (a one-minute window without frequency-based routes has
                    // one), where the first and last iterations alone set the bound and the minimum times to stops.
                    int drawnIterations = 20 + random.nextInt(41);
                    int nIterations = (seed % 6 == 5) ? 1 + (seed / 6) % 2 : drawnIterations;
                    RegionalTask task = new RegionalTask();
                    task.fromTime = 8 * 3600;
                    task.toTime = task.fromTime + nIterations * 60;
                    task.percentiles = new int[] {50};
                    task.maxTripDurationMinutes = maxTripMinutes;
                    task.maxWalkTime = new int[] {10, 20, 30}[random.nextInt(3)];
                    task.maxBikeTime = new int[] {5, 10, 30}[random.nextInt(3)];
                    task.maxCarTime = (seed % 3 == 0) ? 1 : 30;
                    boolean withPaths = seed % 2 == 0;
                    if (withPaths) {
                        task.includePathResults = true;
                        task.destinationPointSets = new PointSet[] {targets};
                        pathCases++;
                    }

                    // Travel times to stops on a one-minute grid (many ties), plus unreached, minimum and near-maximum
                    // values. Some stops are never reached, and with seeds 9 and 19 no stop is reached at all. The
                    // minimum is positive in about half the cases, as in real searches, where it lowers the bound on
                    // egress times; it is zero in the others.
                    int floor = (seed % 4 >= 2) ? 60 * (1 + seed % 5) : 0;
                    int[][] timesToStops = new int[nIterations][nStops];
                    for (int s = 0; s < nStops; s++) {
                        boolean dead = seed % 10 == 9 || random.nextInt(5) == 0;
                        int base = 60 * random.nextInt(maxTripMinutes);
                        for (int i = 0; i < nIterations; i++) {
                            int r = random.nextInt(20);
                            timesToStops[i][s] = (dead || r < 3) ? UNREACHED
                                : (r == 3) ? floor
                                : (r < 6) ? maxTT - 2 + random.nextInt(4)
                                : Math.max(floor, base + 60 * random.nextInt(5));
                        }
                    }
                    int[] nonTransit = new int[TARGET_XY.length];
                    for (int t = 0; t < nonTransit.length; t++) {
                        int r = random.nextInt(4);
                        nonTransit[t] = (r == 0) ? UNREACHED : (r == 1) ? random.nextInt(300) : random.nextInt(maxTT + 600);
                    }

                    // Boundary cases, set on top of the random inputs. In some cases the stop nearest to one target
                    // reaches it 1 s before the maximum travel time in even iterations, which must be recorded, and
                    // exactly at the maximum in odd ones, which must not. In others that stop is the only one reached,
                    // at 3 minutes in every iteration, and the target's time without transit is 1 s longer than its
                    // time through that stop, so the bound is 1 s above the time to record. In others the walk egress
                    // from the stop nearest to one target equals the walk time limit, so that stop must be skipped:
                    // the limit is 1 minute and the walking speed is the linkage distance per minute. In others a
                    // single stop holds the minimum travel time to any stop: 0 s in the first or the last iteration,
                    // while no other stop is reached before half the maximum travel time.
                    if (seed % 5 == 1 && !reference.get(WALK).get(seed % TARGET_XY.length).isEmpty()) {
                        int target = seed % TARGET_XY.length;
                        int[] nearest = reference.get(WALK).get(target).get(0);
                        int egress = egressSeconds(nearest[1], (int) (task.getSpeedForMode(WALK) * 1000));
                        if (egress < task.getMaxTimeSeconds(WALK) && egress < maxTT) {
                            for (int i = 0; i < nIterations; i++) {
                                timesToStops[i][nearest[0]] = maxTT - 1 - egress + i % 2;
                            }
                            nonTransit[target] = UNREACHED;
                        }
                    }
                    int boundTarget = -1;
                    if (seed % 5 == 2 && !reference.get(WALK).get(seed % TARGET_XY.length).isEmpty()) {
                        int target = seed % TARGET_XY.length;
                        int[] nearest = reference.get(WALK).get(target).get(0);
                        int egress = egressSeconds(nearest[1], (int) (task.getSpeedForMode(WALK) * 1000));
                        if (egress < task.getMaxTimeSeconds(WALK) && 180 + egress + 1 < maxTT) {
                            for (int[] times : timesToStops) {
                                Arrays.fill(times, UNREACHED);
                                times[nearest[0]] = 180;
                            }
                            nonTransit[target] = 180 + egress + 1;
                            boundTarget = target;
                        }
                    }
                    if (seed % 5 == 4 && !reference.get(WALK).get(seed % TARGET_XY.length).isEmpty()) {
                        int[] nearest = reference.get(WALK).get(seed % TARGET_XY.length).get(0);
                        task.maxWalkTime = 1;
                        task.walkSpeed = (nearest[1] / 60) / 1000f;
                    }
                    int uniqueMinimumStop = (seed % 5 == 3) ? (2 * seed) % nStops : -1;
                    int uniqueMinimumIteration = ((seed / 5) % 2 == 0) ? 0 : nIterations - 1;
                    if (uniqueMinimumStop >= 0) {
                        for (int[] times : timesToStops) {
                            for (int s = 0; s < nStops; s++) {
                                if (times[s] != UNREACHED) times[s] = Math.max(times[s], maxTT / 2);
                            }
                        }
                        timesToStops[uniqueMinimumIteration][uniqueMinimumStop] = 0;
                    }

                    PerTargetPropagater propagater = new PerTargetPropagater(
                        targets, network.streetLayer, modes, task, timesToStops, nonTransit);
                    CapturingReducer reducer = new CapturingReducer(task, network);
                    propagater.travelTimeReducer = reducer;
                    if (withPaths) {
                        propagater.pathsToStopsForIteration = Collections.nCopies(nIterations, pathByStop);
                    }
                    propagater.propagate();

                    if (!sortedTablesChecked) {
                        // Each sorted table must hold exactly the reference entries, by ascending cost then stop index.
                        for (StreetMode mode : modes) {
                            EgressCostTable table = network.linkageCache.getLinkage(targets, network.streetLayer, mode).getEgressCostTable();
                            for (int t = 0; t < TARGET_XY.length; t++) {
                                int[] pairs = reference.get(mode).get(t).stream().flatMapToInt(IntStream::of).toArray();
                                int[] actual = table.getCostTableForPoint(t);
                                assertArrayEquals(pairs, actual == null ? new int[0] : actual, mode + " target " + t);
                            }
                        }
                        sortedTablesChecked = modes.containsAll(EGRESS_MODES);
                    }

                    for (int t = 0; t < TARGET_XY.length; t++) {
                        // Exhaustive rule: every stop in every mode's table, in ascending order of (cost, stop) within
                        // each mode, recording the stop and egress leg of each strict improvement.
                        int[] expected = new int[nIterations];
                        Arrays.fill(expected, nonTransit[t]);
                        int[] expectedStop = new int[nIterations];
                        Arrays.fill(expectedStop, -1);
                        int[] expectedEgressSeconds = new int[nIterations];
                        Arrays.fill(expectedEgressSeconds, -1);
                        StreetMode[] expectedEgressMode = new StreetMode[nIterations];
                        for (StreetMode mode : modes) {
                            int speed = costInSeconds.get(mode) ? 0 : (int) (task.getSpeedForMode(mode) * 1000);
                            for (int[] entry : reference.get(mode).get(t)) {
                                int egress = egressSeconds(entry[1], speed);
                                if (egress >= task.getMaxTimeSeconds(mode)) continue;
                                for (int i = 0; i < nIterations; i++) {
                                    int time = timesToStops[i][entry[0]];
                                    if (time < maxTT && time < expected[i] && time + egress < maxTT && time + egress < expected[i]) {
                                        expected[i] = time + egress;
                                        expectedStop[i] = entry[0];
                                        expectedEgressSeconds[i] = egress;
                                        expectedEgressMode[i] = mode;
                                    }
                                }
                            }
                        }
                        for (int i = 0; i < nIterations; i++) {
                            if (expected[i] == maxTT - 1 && expectedStop[i] >= 0) timesOneSecondUnderMax++;
                        }
                        if (uniqueMinimumStop >= 0 && expectedStop[uniqueMinimumIteration] == uniqueMinimumStop) {
                            timesFromUniqueMinimum++;
                        }
                        if (t == boundTarget) {
                            int timeThroughStop = nonTransit[t] - 1;
                            if (IntStream.of(expected).allMatch(time -> time == timeThroughStop)) targetsOneSecondUnderBound++;
                        }
                        if (nIterations <= 2 && IntStream.of(expectedStop).anyMatch(stop -> stop >= 0)) {
                            targetsByTransitWithFewIterations++;
                        }
                        String label = String.format("modes %s, max %d min, seed %d, target %d", modes, maxTripMinutes, seed, t);
                        assertArrayEquals(expected, reducer.times[t], label);
                        if (withPaths) {
                            int[] actualStop = new int[nIterations];
                            int[] actualEgressSeconds = new int[nIterations];
                            StreetMode[] actualEgressMode = new StreetMode[nIterations];
                            for (int i = 0; i < nIterations; i++) {
                                Path path = reducer.paths[t][i];
                                actualStop[i] = path == null ? -1 : Arrays.asList(pathByStop).indexOf(path);
                                StreetTimeAndMode egress = reducer.egress[t][i];
                                actualEgressSeconds[i] = egress == null ? -1 : egress.time;
                                actualEgressMode[i] = egress == null ? null : egress.mode;
                            }
                            assertArrayEquals(expectedStop, actualStop, "path stops, " + label);
                            assertArrayEquals(expectedEgressSeconds, actualEgressSeconds, "egress seconds, " + label);
                            assertArrayEquals(expectedEgressMode, actualEgressMode, "egress modes, " + label);
                        }

                        // Replay the sorted scan to count which pruning branch each visit takes.
                        int[] best = new int[nIterations];
                        Arrays.fill(best, nonTransit[t]);
                        int minAny = UNREACHED;
                        int[] minByStop = new int[nStops];
                        for (int stop = 0; stop < nStops; stop++) {
                            final int st = stop;
                            minByStop[stop] = IntStream.range(0, nIterations).map(i -> timesToStops[i][st]).min().getAsInt();
                            minAny = Math.min(minAny, minByStop[stop]);
                        }
                        for (StreetMode mode : modes) {
                            int speed = costInSeconds.get(mode) ? 0 : (int) (task.getSpeedForMode(mode) * 1000);
                            for (int[] entry : reference.get(mode).get(t)) {
                                int egress = egressSeconds(entry[1], speed);
                                int bound = Math.min(IntStream.of(best).max().getAsInt(), maxTT);
                                if (egress == task.getMaxTimeSeconds(mode)) egressAtLimit++;
                                if (egress >= task.getMaxTimeSeconds(mode)) { breaksAtEgressLimit++; break; }
                                if (egress >= bound - minAny) {
                                    breaksAtBound++;
                                    if (minAny > 0) boundBreaksAfterPositiveMinimum++;
                                    break;
                                }
                                if (minByStop[entry[0]] >= bound - egress) { skippedStops++; continue; }
                                visitedStops++;
                                for (int i = 0; i < nIterations; i++) {
                                    int time = timesToStops[i][entry[0]];
                                    if (time < maxTT && time < best[i] && time + egress < maxTT && time + egress < best[i]) {
                                        best[i] = time + egress;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        String counts = String.format("%d breaks at the egress limit (%d with an egress time equal to the limit), %d at " +
                "the bound (%d with a positive minimum travel time to stops), %d skipped and %d visited stops; %d cases " +
                "with paths; %d pairs of stops at equal cost; %d times 1 s under the maximum; %d times set by a stop " +
                "alone at the minimum travel time to any stop; %d targets 1 s under the bound in every iteration; %d " +
                "targets reached through transit with one or two iterations.",
            breaksAtEgressLimit, egressAtLimit, breaksAtBound, boundBreaksAfterPositiveMinimum, skippedStops, visitedStops,
            pathCases, equalCostPairs, timesOneSecondUnderMax, timesFromUniqueMinimum, targetsOneSecondUnderBound,
            targetsByTransitWithFewIterations);
        assertTrue(breaksAtEgressLimit > 0 && boundBreaksAfterPositiveMinimum > 0 && skippedStops > 0 && visitedStops > 0
            && equalCostPairs > 0 && egressAtLimit > 0 && timesOneSecondUnderMax > 0 && timesFromUniqueMinimum > 0
            && targetsOneSecondUnderBound > 0 && targetsByTransitWithFewIterations > 0,
            "Inputs should exercise every branch, the stop-index tie-break and the boundary cases: " + counts);
        System.out.println("Pruning branches: " + counts);
    }

}
