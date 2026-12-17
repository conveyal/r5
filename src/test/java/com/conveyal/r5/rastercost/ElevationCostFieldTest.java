package com.conveyal.r5.rastercost;

import com.conveyal.r5.analyst.scenario.FakeGraph;
import com.conveyal.r5.kryo.KryoNetworkSerializer;
import com.conveyal.r5.streets.EdgeStore;
import com.conveyal.r5.streets.StreetLayer;
import com.conveyal.r5.transit.TransportNetwork;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the edge factors derived from elevation profiles, using a hand-built street layer and elevations set directly
 * (no raster needed).
 */
public class ElevationCostFieldTest {

    /** Inverse of the normalized Tobler speed for a gradient, i.e. the factor for an edge of uniform slope. */
    private static double pace (double gradient) {
        return 1 / (1.2 * Math.exp(-3.5 * Math.abs(gradient + 0.05)));
    }

    /**
     * Build one edge pair of the given length between two vertices at the given elevations (in meters, converted as
     * ElevationLoader does), with the given interior profile, and compute its edge factors.
     */
    private static EdgeStore.Edge edgeWithElevation (
            ElevationCostField.ElevationCostCalculator calculator, int lengthMm, double fromM, double toM,
            double... profileM
    ) {
        StreetLayer streetLayer = new StreetLayer();
        int a = streetLayer.vertexStore.addVertex(45, 7);
        int b = streetLayer.vertexStore.addVertex(45, 7.001);
        EdgeStore edgeStore = streetLayer.edgeStore;
        edgeStore.addStreetPair(a, b, lengthMm, -1);
        ElevationCostField field = new ElevationCostField(calculator, 1);
        field.vertexElevationsDecimeters = ElevationLoader.toDecimeterTShortArrayList(new double[] {fromM, toM});
        field.elevationProfilesDecimeters = List.of(ElevationLoader.toDecimeterArray(profileM));
        field.computeWeightedAverages(edgeStore);
        edgeStore.costFields = List.of(field);
        return edgeStore.getCursor(0);
    }

    private static double edgeFactor (EdgeStore.Edge edge) {
        return edge.getEdgeStore().costFields.get(0).getDisplayValue(edge.getEdgeIndex());
    }

    @Test
    void highEdgeOfExactLengthNeitherWrapsNorIsNaN () {
        // 20 m edge from 3275.0 to 3277.0 m with samples at 10 and 20 m. This crosses the old short limit
        // (3276.7 m) and leaves a remainder of exactly 0 m after the samples.
        EdgeStore.Edge edge = edgeWithElevation(new ToblerCalculator(), 20_000, 3275.0, 3277.0, 3276.0, 3277.0);
        assertEquals(pace(0.1) - 1, edgeFactor(edge), 1e-5);
        edge.advance(); // backward edge: the same profile downhill
        assertEquals(pace(-0.1) - 1, edgeFactor(edge), 1e-5);
    }

    @Test
    void elevationsOutsideStorableRangeAreClamped () {
        // Differences survive across the old short limit (3276.7 m), e.g. from La Paz up to El Alto.
        assertEquals(10_000, ElevationLoader.toStoredDecimeters(4000) - ElevationLoader.toStoredDecimeters(3000));
        // Raster no-data (-32768 in SRTM) and summits are clamped to -500 m and 6053.5 m instead of wrapping around.
        assertEquals(Short.MIN_VALUE, ElevationLoader.toStoredDecimeters(-32768));
        assertEquals(Short.MIN_VALUE, ElevationLoader.toStoredDecimeters(-500));
        assertEquals(Short.MIN_VALUE + 1, ElevationLoader.toStoredDecimeters(-499.9));
        assertEquals(Short.MAX_VALUE, ElevationLoader.toStoredDecimeters(6053.5));
        assertEquals(Short.MAX_VALUE, ElevationLoader.toStoredDecimeters(8849));
    }

    @Test
    void minettiEdgeOfExactLengthIsFinite () {
        // Same exact-multiple layout as above: Minetti also received the 0 m remainder segment and returned NaN.
        EdgeStore.Edge edge = edgeWithElevation(new MinettiCalculator(), 20_000, 100, 102, 101, 102);
        assertEquals(MinettiCalculator.minettiCwi(10, 1) - 1, edgeFactor(edge), 1e-5);
    }

    @Test
    void cliffOnShortEdgeStaysBounded () {
        // A 5 m edge whose end vertex is 1000 m higher, as next to a DEM hole. The gradient is clamped, so the factor
        // stays finite instead of overflowing the traversal time.
        EdgeStore.Edge edge = edgeWithElevation(new ToblerCalculator(), 5_000, 0, 1000);
        assertEquals(pace(ToblerCalculator.MAX_GRADIENT) - 1, edgeFactor(edge), 1e-4);
        int extraSeconds = edge.getEdgeStore().costFields.get(0).additionalTraversalTimeSeconds(edge, 10);
        assertTrue(extraSeconds > 0 && extraSeconds < 400, "extra seconds: " + extraSeconds);
    }

    @Test
    void zeroLengthEdgeHasNoElevationCost () {
        assertEquals(0, edgeFactor(edgeWithElevation(new ToblerCalculator(), 0, 100, 100)));
        assertEquals(0, edgeFactor(edgeWithElevation(new MinettiCalculator(), 0, 100, 100)));
    }

    @Test
    void elevationsSurviveSerialization () throws Exception {
        TransportNetwork network = FakeGraph.buildNetwork(FakeGraph.TransitNetwork.MULTIPLE_LINES);
        EdgeStore edgeStore = network.streetLayer.edgeStore;
        int nVertices = network.streetLayer.vertexStore.getVertexCount();
        // Vertex elevations both above the old short limit (3276.7 m) and below zero.
        double[] vertexElevations = new double[nVertices];
        for (int v = 0; v < nVertices; v++) vertexElevations[v] = (v % 2 == 0) ? 3280 : -100;
        ElevationCostField field = new ElevationCostField(new ToblerCalculator(), 1);
        field.vertexElevationsDecimeters = ElevationLoader.toDecimeterTShortArrayList(vertexElevations);
        List<short[]> profiles = new ArrayList<>();
        for (int ep = 0; ep < edgeStore.nEdgePairs(); ep++) {
            int nSamples = edgeStore.getCursor(ep * 2).getLengthMm() / 10_000;
            double[] profile = new double[nSamples];
            for (int i = 0; i < nSamples; i++) profile[i] = 3275 + i * 0.3;
            profiles.add(ElevationLoader.toDecimeterArray(profile));
        }
        field.elevationProfilesDecimeters = profiles;
        field.computeWeightedAverages(edgeStore);
        edgeStore.costFields = new ArrayList<>(List.of(field));

        File file = File.createTempFile("elevation-cost-field", ".dat");
        file.deleteOnExit();
        KryoNetworkSerializer.write(network, file);
        ElevationCostField loaded = (ElevationCostField) KryoNetworkSerializer.read(file)
                .streetLayer.edgeStore.costFields.get(0);

        assertArrayEquals(field.vertexElevationsDecimeters.toArray(), loaded.vertexElevationsDecimeters.toArray());
        assertEquals(profiles.size(), loaded.elevationProfilesDecimeters.size());
        for (int i = 0; i < profiles.size(); i++) {
            assertArrayEquals(profiles.get(i), loaded.elevationProfilesDecimeters.get(i));
        }
        float[] factors = loaded.edgeFactors.toArray();
        assertArrayEquals(field.edgeFactors.toArray(), factors);
        for (float factor : factors) assertFalse(Float.isNaN(factor) || Float.isInfinite(factor));
    }

}
