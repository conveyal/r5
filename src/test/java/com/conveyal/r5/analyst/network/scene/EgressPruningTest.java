package com.conveyal.r5.analyst.network.scene;

import com.conveyal.r5.analyst.FreeFormPointSet;
import com.conveyal.r5.analyst.TravelTimeComputer;
import com.conveyal.r5.analyst.WebMercatorExtents;
import com.conveyal.r5.analyst.cluster.PathResult;
import com.conveyal.r5.analyst.cluster.RegionalTask;
import com.conveyal.r5.analyst.decay.StepDecayFunction;
import com.conveyal.r5.analyst.network.TestPointSetCache;
import com.conveyal.r5.api.util.LegMode;
import com.conveyal.r5.api.util.TransitModes;
import com.conveyal.r5.transit.TransportNetwork;
import com.conveyal.r5.transit.path.RouteSequence;
import com.google.common.collect.Multimap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.locationtech.jts.geom.Coordinate;

import java.nio.file.Path;
import java.util.EnumSet;

import static com.conveyal.r5.analyst.WebMercatorExtents.DEFAULT_ZOOM;
import static com.conveyal.r5.analyst.network.scene.AddOnDemandTest.ZONE_RECT;
import static com.conveyal.r5.analyst.network.scene.SceneModifications.minutesByTransit;
import static com.conveyal.r5.analyst.network.scene.SceneModifications.useFileStorage;
import static com.conveyal.r5.analyst.network.scene.SceneRouting.NOON;
import static com.conveyal.r5.analyst.network.scene.SceneRouting.stopIndex;
import static com.conveyal.r5.api.util.LegMode.ON_DEMAND;
import static com.conveyal.r5.api.util.LegMode.WALK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests that egress propagation, which visits the stops near a destination in ascending order of egress
/// time and skips stops that cannot improve any travel time, still uses a stop with a longer egress leg
/// when transit reaches it much earlier. From the far junction a slow bus runs to "zone-stop" next to the
/// destination in 30 minutes, and a fast bus runs to "mid-stop", 1000 meters away, in 10 minutes. Both
/// leave every ten minutes at the same times, so in every iteration the fast bus and the 13 minute walk
/// beat the slow bus, and the travel time must equal the one with the fast bus alone. The recorded paths
/// must go through mid-stop too.
public class EgressPruningTest {

    @TempDir
    Path tempDir;

    private static final int WINDOW_START = 6 * 3600;

    private static final int WINDOW_END = 22 * 3600;

    private static final double[] FAR = {12500, 20};

    private static final double[] ZONE = {500, 20};

    @BeforeEach
    void fileStorage () {
        useFileStorage(tempDir);
    }

    /// Route from the far junction to the zone, with walk access and walk (and on-demand) egress.
    private static int minutes (boolean fast, boolean slow, boolean onDemand) {
        Scene scene = scene(fast, slow, onDemand);
        TransportNetwork network = scene.buildNetwork();
        EnumSet<LegMode> egress = onDemand ? EnumSet.of(WALK, ON_DEMAND) : EnumSet.of(WALK);
        return minutesByTransit(network, scene, FAR[0], FAR[1], EnumSet.of(WALK), egress, ZONE)[0];
    }

    /// Build the feeder streets with the fast bus, the slow bus or both, and optionally an on-demand
    /// service from around mid-stop into the zone.
    private static Scene scene (boolean fast, boolean slow, boolean onDemand) {
        Scene scene = new Scene();
        AddOnDemandTest.feederStreets(scene);
        SceneStop farStop = scene.stop("far-stop", 12510, 10);
        SceneStop midStop = scene.stop("mid-stop", 1510, 10);
        SceneStop zoneStop = scene.stop("zone-stop", 510, 10);
        if (fast) {
            scene.route("fast").stops(farStop, midStop).hopSeconds(600).departures(WINDOW_START, WINDOW_END, 600);
        }
        if (slow) {
            scene.route("slow").stops(farStop, zoneStop).hopSeconds(1800).departures(WINDOW_START, WINDOW_END, 600);
        }
        if (onDemand) {
            ScenePolygon midPolygon = scene.rectPolygon("mid", 1300, -150, 1700, 150);
            ScenePolygon zonePolygon = scene.rectPolygon("zone", ZONE_RECT[0], ZONE_RECT[1], ZONE_RECT[2], ZONE_RECT[3]);
            scene.onDemand("flex")
                .fromPolygon(midPolygon).pickupWindow(WINDOW_START, WINDOW_END)
                .toPolygon(zonePolygon).dropOffWindow(WINDOW_START, WINDOW_END)
                .durationOffset(60);
        }
        return scene;
    }

    @Test
    void earlierStopWithLongerEgressStillWins () {
        int fastOnly = minutes(true, false, false);
        int slowOnly = minutes(false, true, false);
        assertTrue(fastOnly < slowOnly, "The fast bus and walk should beat the slow bus, not " + fastOnly
            + " against " + slowOnly + " minutes.");
        assertEquals(fastOnly, minutes(true, true, false), "The nearer but later stop must not hide the earlier one.");
    }

    /// With both buses, every recorded path must also go through mid-stop, which comes second in the
    /// sorted egress table: routing must retain the paths to stops beyond the nearest one.
    @Test
    void pathsGoThroughTheEarlierStop () {
        Scene scene = scene(true, true, false);
        TransportNetwork network = scene.buildNetwork();
        RegionalTask task = new RegionalTask();
        task.date = Scene.SERVICE_DATE;
        task.fromTime = NOON - 1800;
        task.toTime = NOON + 1800;
        task.fromLat = scene.latForY(FAR[1]);
        task.fromLon = scene.lonForXY(FAR[0], FAR[1]);
        task.accessModes = EnumSet.of(WALK);
        task.directModes = EnumSet.of(WALK);
        task.egressModes = EnumSet.of(WALK);
        task.transitModes = EnumSet.allOf(TransitModes.class);
        task.percentiles = new int[] {50};
        task.cutoffsMinutes = new int[] {60};
        task.decayFunction = new StepDecayFunction();
        task.recordTimes = true;
        task.includePathResults = true;
        WebMercatorExtents extents = WebMercatorExtents.forWgsEnvelope(network.streetLayer.envelope, DEFAULT_ZOOM);
        task.zoom = extents.zoom;
        task.north = extents.north;
        task.west = extents.west;
        task.width = extents.width;
        task.height = extents.height;
        TestPointSetCache cache = new TestPointSetCache();
        Coordinate zone = new Coordinate(scene.lonForXY(ZONE[0], ZONE[1]), scene.latForY(ZONE[1]));
        cache.put("POINTS", new FreeFormPointSet(new Coordinate[] {zone}));
        task.destinationPointSetKeys = new String[] {"POINTS"};
        task.loadAndValidateDestinationPointSets(cache);

        PathResult pathResult = new TravelTimeComputer(task, network).computeTravelTimes().paths;
        Multimap<RouteSequence, PathResult.Iteration> paths = pathResult.iterationsForPathTemplates[0];
        int midStop = stopIndex(network, "mid-stop");
        assertFalse(paths.isEmpty(), "Paths should be recorded.");
        for (RouteSequence path : paths.keySet()) {
            assertEquals(1, path.routes.size(), "Each path should take one bus, in " + paths.get(path).size()
                + " iterations.");
            assertEquals(midStop, path.stopSequence.alightStops.get(0), "Each path should leave the bus at mid-stop.");
        }
    }

    /// The on-demand egress ride from mid-stop runs after the pruned walk egress, and must still apply.
    @Test
    void onDemandEgressAfterPrunedWalkEgress () {
        int walkOnly = minutes(true, true, false);
        int fastWithRide = minutes(true, false, true);
        assertTrue(fastWithRide < walkOnly, "The ride should beat the 13 minute walk, not " + fastWithRide
            + " against " + walkOnly + " minutes.");
        assertEquals(fastWithRide, minutes(true, true, true), "Pruning walk egress must not affect on-demand egress.");
    }

}
