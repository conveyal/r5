package com.conveyal.r5.analyst;

import com.conveyal.r5.OneOriginResult;
import com.conveyal.r5.analyst.cluster.RegionalTask;
import com.conveyal.r5.analyst.decay.StepDecayFunction;
import com.conveyal.r5.profile.FastRaptorWorker;
import com.conveyal.r5.transit.TransitLayer;
import com.conveyal.r5.transit.TransportNetwork;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests for exact nearest-rank percentile indexing in {@link TravelTimeReducer}. */
class TravelTimeReducerTest {

    /**
     * Exact integer boundaries at N = 100, including p in {7, 14, 28, 55, 56} where
     * {@code percentile / 100.0 * nElements} overshoots an integer in binary floating point,
     * plus an exhaustive nearest-rank inequality sweep and 32-bit overflow check.
     */
    @Test
    void findPercentileIndexExactNearestRank () {
        for (int p : new int[] {1, 7, 14, 28, 55, 56, 100}) {
            assertEquals(p - 1, TravelTimeReducer.findPercentileIndex(100, p));
        }
        for (int n = 1; n <= 10_000; n++) {
            for (int p = 1; p <= 100; p++) {
                int idx = TravelTimeReducer.findPercentileIndex(n, p);
                long pn = (long) p * n;
                assertTrue(idx >= 0 && idx < n && 100L * idx < pn && pn <= 100L * (idx + 1));
            }
        }
        for (int p : new int[] {1, 7, 50, 99, 100}) {
            int idx = TravelTimeReducer.findPercentileIndex(Integer.MAX_VALUE, p);
            long pn = (long) p * Integer.MAX_VALUE;
            assertTrue(idx >= 0 && 100L * idx < pn && pn <= 100L * (idx + 1));
        }
        assertThrows(IllegalArgumentException.class, () -> TravelTimeReducer.findPercentileIndex(100, 0));
        assertThrows(IllegalArgumentException.class, () -> TravelTimeReducer.findPercentileIndex(100, 101));
    }

    /** End-to-end check on N = 100 for extracted travel time percentiles. */
    @Test
    void extractTravelTimePercentilesAtExactIntegerBoundaries () throws Exception {
        int[] affected = {7, 14, 28, 55, 56};
        TravelTimeReducer reducer = createReducer(100, affected);
        int[] timesSeconds = new int[100];
        for (int i = 0; i < 100; i++) timesSeconds[i] = i * 60;
        reducer.extractTravelTimePercentilesAndRecord(0, timesSeconds);
        OneOriginResult result = reducer.finish();
        assertArrayEquals(new int[] {6, 13, 27, 54, 55}, result.travelTimes.getTarget(0));
    }

    /** A zero-length time window gives zero iterations, but street-only travel times must still be recorded. */
    @Test
    void streetOnlyTravelTimeWithZeroLengthTimeWindow () throws Exception {
        TravelTimeReducer reducer = createReducer(0, new int[] {50});
        reducer.recordUnvaryingTravelTimeAtTarget(0, 10 * 60);
        assertArrayEquals(new int[] {10}, reducer.finish().travelTimes.getTarget(0));
    }

    /** At N = 100, p = 7, cutoff = 30 min: 7 iterations below the cutoff count; 6 do not. */
    @Test
    void stepAccessibilityAtExactIntegerBoundary () throws Exception {
        assertEquals(1, stepAccessibility(100, 7, 7));
        assertEquals(0, stepAccessibility(100, 7, 6));
    }

    private static TravelTimeReducer createReducer (int nIterations, int[] percentiles) throws Exception {
        String csv = "lat,lon,id,count\n0.0,0.0,0,1\n0.01,0.01,1,0\n";
        PointSet points = FreeFormPointSet.fromCsv(
                () -> new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)),
                "lat", "lon", "id", "count"
        );
        RegionalTask task = new RegionalTask();
        task.recordAccessibility = true;
        task.recordTimes = true;
        task.fromTime = 0;
        task.toTime = 60 * nIterations;
        task.percentiles = percentiles;
        task.cutoffsMinutes = new int[] {30};
        task.decayFunction = new StepDecayFunction();
        task.decayFunction.prepare();
        task.destinationPointSets = new PointSet[] {points};
        task.destinationPointSetKeys = new String[] {"opportunities"};
        TransportNetwork network = new TransportNetwork();
        network.transitLayer = new TransitLayer();
        network.transitLayer.hasFrequencies = false;
        return new TravelTimeReducer(task, network);
    }

    private static int stepAccessibility (int nIterations, int percentile, int nBelowCutoff) throws Exception {
        int[] timesSeconds = new int[nIterations];
        Arrays.fill(timesSeconds, FastRaptorWorker.UNREACHED);
        Arrays.fill(timesSeconds, 0, nBelowCutoff, 29 * 60);
        TravelTimeReducer reducer = createReducer(nIterations, new int[] {percentile});
        reducer.extractTravelTimePercentilesAndRecord(0, timesSeconds);
        return reducer.finish().accessibility.getIntValues()[0][0][0];
    }
}
