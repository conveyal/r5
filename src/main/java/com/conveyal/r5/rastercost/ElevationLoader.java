package com.conveyal.r5.rastercost;

import com.conveyal.r5.rastercost.ElevationCostField.ElevationCostCalculator;
import com.conveyal.r5.streets.EdgeStore;
import com.conveyal.r5.streets.StreetLayer;
import com.conveyal.r5.streets.VertexStore;
import com.conveyal.r5.util.LambdaCounter;
import gnu.trove.list.TIntList;
import gnu.trove.list.array.TIntArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.conveyal.r5.rastercost.ElevationCostField.DECIMETERS_PER_METER;

/**
 * Elevations are stored as int decimeters (see ElevationCostField.DECIMETERS_PER_METER).
 *
 * Does geotools support mosaicing coverages together?
 */
public class ElevationLoader implements CostField.Loader<ElevationCostField> {

    private static final Logger LOG = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    public static final int[] EMPTY_INT_ARRAY = new int[0];

    public static final double ELEVATION_SAMPLE_SPACING_METERS = 10;

    private final ElevationCostCalculator costCalculator;

    private final RasterDataSourceSampler rasterSampler;

    private double outputScale;

    public ElevationLoader (String dataSourceId, ElevationCostCalculator costCalculator) {
        // It could be useful to be able to configure interpolation.
        // We never want it for the 1/0 tree shade raster, but may or may not want it for elevation.
        this.rasterSampler = new RasterDataSourceSampler(dataSourceId, ELEVATION_SAMPLE_SPACING_METERS, false);
        this.costCalculator = costCalculator;
    }

    @Override
    public ElevationCostField load (StreetLayer streets) {
        // For debugging: To check out in the debugger which ImageII implementations were loaded.
        // IIORegistry registry = IIORegistry.getDefaultInstance();

        ElevationCostField result = new ElevationCostField(costCalculator, outputScale);

        final LambdaCounter vertexCounter = new LambdaCounter(LOG, streets.vertexStore.getVertexCount(), 100_000,
                "Added elevation to {} of {} vertices.");

        result.vertexElevationsDecimeters = toDecimeterTIntArrayList(
                IntStream.range(0, streets.vertexStore.getVertexCount())
                        .parallel()
                        .mapToDouble(v -> {
                            VertexStore.Vertex vertex = streets.vertexStore.getCursor(v);
                            vertexCounter.increment();
                            return rasterSampler.readElevation(vertex.getLon(), vertex.getLat());
                        }).toArray()
        );
        warnImplausibleElevations(result.vertexElevationsDecimeters);

        final LambdaCounter edgeCounter = new LambdaCounter(LOG, streets.edgeStore.nEdgePairs(), 100_000,
                "Added elevation to {} of {} edge pairs.");

        // Anecdotally this parallel stream approach is extremely effective. The speedup from parallelization seems to
        // far surpass any speedup from object reuse and avoiding garbage collection which are easier single-threaded.
        result.elevationProfilesDecimeters = IntStream.range(0, streets.edgeStore.nEdgePairs())
                .parallel()
                .mapToObj(ep -> {
                    EdgeStore.Edge e = streets.edgeStore.getCursor(ep * 2);
                    edgeCounter.increment();
                    return rasterSampler.sampleEdge(e);
                })
                .map(ElevationLoader::toDecimeterArray)
                .collect(Collectors.toList());

        // TODO filter out profiles for edges with near-constant slope. This may be an unnecessary optimization though.

        LOG.info("Averaging Tobler factors for all edges...");
        result.computeWeightedAverages(streets.edgeStore);
        LOG.info("Done averaging Tobler factors.");
        return result;
    }

    public static TIntArrayList toDecimeterTIntArrayList (double[] doubleArray) {
        return new TIntArrayList(toDecimeterArray(doubleArray));
    }

    public static int[] toDecimeterArray (double[] doubleArray) {
        if (doubleArray.length == 0) {
            return EMPTY_INT_ARRAY;
        }
        int[] result = new int[doubleArray.length];
        for (int i = 0; i < doubleArray.length; i++) {
            result[i] = toDecimeters(doubleArray[i]);
        }
        return result;
    }

    public static int toDecimeters (double meters) {
        return (int) Math.round(meters * DECIMETERS_PER_METER);
    }

    /**
     * Raster no-data values (e.g. -32768 in SRTM) are not masked, and are no longer wrapped by short storage. The
     * gradient clamps bound their effect on edge factors, but they are worth flagging. No land is below -430 m.
     */
    private static void warnImplausibleElevations (TIntList elevationsDecimeters) {
        final int minPlausibleDecimeters = toDecimeters(-500);
        int nImplausible = 0;
        for (int i = 0; i < elevationsDecimeters.size(); i++) {
            if (elevationsDecimeters.get(i) < minPlausibleDecimeters) nImplausible++;
        }
        if (nImplausible > 0) {
            LOG.warn("{} vertices have elevations below -500 m, probably raster no-data values.", nImplausible);
        }
    }


    @Override
    public void setNorthShiftMeters (double northShiftMeters) {
        rasterSampler.setNorthShiftMeters(northShiftMeters);
    }

    @Override
    public void setEastShiftMeters (double eastShiftMeters) {
        rasterSampler.setEastShiftMeters(eastShiftMeters);
    }

    @Override
    public void setInputScale (double inputScale) {
        rasterSampler.setInputScale(inputScale);
    }

    @Override
    public void setOutputScale (double outputScale) {
        this.outputScale = outputScale;
    }

}
