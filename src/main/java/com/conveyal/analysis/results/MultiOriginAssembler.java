package com.conveyal.analysis.results;

import com.conveyal.analysis.AnalysisServerException;
import com.conveyal.analysis.components.TaskScheduler;
import com.conveyal.analysis.components.broker.Job;
import com.conveyal.analysis.models.RegionalAnalysis;
import com.conveyal.analysis.persistence.Persistence;
import com.conveyal.file.FileStorage;
import com.conveyal.file.FileStorageFormat;
import com.conveyal.r5.analyst.PointSet;
import com.conveyal.r5.analyst.cluster.PathResult;
import com.conveyal.r5.analyst.cluster.RegionalTask;
import com.conveyal.r5.analyst.cluster.RegionalWorkResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

import static com.conveyal.r5.common.Util.notNullOrEmpty;
import static com.google.common.base.Preconditions.checkArgument;

/**
 * This assembles regional results arriving from workers into one or more files per regional analysis on
 * the backend. This is not a singleton component: one MultiOriginAssembler instance is created per currently active
 * job awaiting results from workers. It delegates to ResultWriters to actually slot results into different file formats.
 */
public class MultiOriginAssembler {

    public static final Logger LOG = LoggerFactory.getLogger(MultiOriginAssembler.class);

    private static final int MAX_FREEFORM_OD_PAIRS = 16_000_000;

    private static final int MAX_FREEFORM_DESTINATIONS = 4_000_000;

    /**
     * The regional analysis for which this object is assembling results.
     * We retain the whole object rather than just its ID so we'll have the full details, e.g. destination point set
     * IDs and scenario, things that are stripped out of the template task sent to the workers.
     */
    private final RegionalAnalysis regionalAnalysis;

    /**
     * The object representing the progress of the regional analysis as tracked by the broker.
     * It may appear job.templateTask has all the information needed, making the regionalAnalysis field
     * unnecessary. But the templateTask is for worker consumption, while the regionalAnalysis has fields that are more
     * readily usable in the backend assembler (e.g. destination pointset id, instead of full storage key).
     */
    public final Job job;

    // One writer per CSV/Grids we're outputting
    private List<RegionalResultWriter> resultWriters = new ArrayList<>();

    /**
     * The number of distinct origin points for which we've received at least one result. If for
     * whatever reason we receive two or more results for the same origin this should only be
     * incremented once). It's incremented in a synchronized block to avoid race conditions.
     */
    public int nComplete = 0;

    /**
     * We need to keep track of which specific origins are completed, to avoid double counting if we
     * receive more than one result for the same origin. As with nComplete, access must be
     * synchronized to avoid race conditions. The nComplete field could be derived from this BitSet,
     * but nComplete can be read in constant time whereas counting true bits in a BitSet takes
     * linear time.
     * FIXME it doesn't seem like both the Job and the MultiOriginAssembler should be tracking job progress.
     *       Might be preferable to track this only in the job, and have it close the assembler when the job finishes.
     */
    private final BitSet originsReceived;

    /**
     * Total number of origin points for which we're expecting results. Note that the total
     * number of results received could be higher in the event of an overzealous task redelivery.
     */
    public final int nOriginsTotal;

    /// Set when a result has been received for every origin. Any result that arrives after that is ignored because
    /// the result files are then being compressed and stored. Like nComplete, access must be synchronized.
    private boolean allOriginsReceived = false;

    /// Used to compress and store the result files in the background once all origins have been received.
    private final TaskScheduler taskScheduler;

    /**
     * Constructor. This sets up one or more ResultWriters depending on whether we're writing gridded or non-gridded
     * cumulative opportunities accessibility, or origin-destination travel times.
     * TODO do not pass the FileStorage component down into this non-component and the ResultWriter non-component,
     *      clarify design concepts on this point (e.g. only components should know other components exist).
     *      Rather than pushing the component all the way down to the leaf function call, we return the finished
     *      file up to an umbrella location where a single reference to the file storage can be used to
     *      store all of them.
     *      The same reservation applies to the TaskScheduler component, which is also passed in here. The eventual
     *      aim is for result assembly to be a singleton component itself, holding some state for each job.
     */
    public MultiOriginAssembler (
            RegionalAnalysis regionalAnalysis,
            Job job,
            FileStorage fileStorage,
            TaskScheduler taskScheduler
    ) {
        try {
            this.taskScheduler = taskScheduler;
            this.regionalAnalysis = regionalAnalysis;
            this.job = job;
            this.nOriginsTotal = job.nTasksTotal;
            this.originsReceived = new BitSet(job.nTasksTotal);
            // If results have been requested for freeform origins, check that the origin and
            // destination pointsets are not too big for generating CSV files.
            RegionalTask task = job.templateTask;
            if (!task.makeTauiSite && task.destinationPointSetKeys[0].endsWith(FileStorageFormat.FREEFORM.extension)) {
                // This requires us to have already loaded this destination pointset instance into the transient field.
                PointSet destinationPointSet = task.destinationPointSets[0];
                int nDestinations = destinationPointSet.featureCount();
                int nODPairs = task.oneToOne ? nOriginsTotal : nOriginsTotal * nDestinations;
                if (task.recordTimes &&
                    (nDestinations > MAX_FREEFORM_DESTINATIONS || nODPairs > MAX_FREEFORM_OD_PAIRS)) {
                    throw AnalysisServerException.badRequest(String.format(
                       "Travel time results limited to %d destinations and %d origin-destination pairs.",
                       MAX_FREEFORM_DESTINATIONS, MAX_FREEFORM_OD_PAIRS
                    ));
                }
                if (task.includePathResults &&
                    (nDestinations > PathResult.MAX_PATH_DESTINATIONS || nODPairs > MAX_FREEFORM_OD_PAIRS)) {
                    throw AnalysisServerException.badRequest(String.format(
                        "Path results limited to %d destinations and %d origin-destination pairs.",
                        PathResult.MAX_PATH_DESTINATIONS, MAX_FREEFORM_OD_PAIRS
                    ));
                }
            }

            if (job.templateTask.recordAccessibility) {
                if (job.templateTask.originPointSet != null) {
                    // Freeform origins - create CSV regional analysis results
                    resultWriters.add(new AccessCsvResultWriter(job.templateTask, fileStorage));
                } else {
                    // Gridded origins - create gridded regional analysis results
                    resultWriters.add(new MultiGridResultWriter(
                            regionalAnalysis,
                            job.templateTask,
                            job.templateTask.cutoffsMinutes.length,
                            fileStorage,
                            GridResultType.ACCESS
                    ));
                }
            }

            if (job.templateTask.recordTimes) {
                resultWriters.add(new TimeCsvResultWriter(job.templateTask, fileStorage));
            }

            if (job.templateTask.includePathResults) {
                resultWriters.add(new PathCsvResultWriter(job.templateTask, fileStorage));
            }

            if (job.templateTask.includeTemporalDensity) {
                if (job.templateTask.originPointSet == null) {
                    // Gridded origins.
                    resultWriters.add(new MultiGridResultWriter(
                            regionalAnalysis,
                            job.templateTask,
                            job.templateTask.dualAccessThresholds.length,
                            fileStorage,
                            GridResultType.DUAL_ACCESS
                    ));
                } else {
                    // Freeform origins.
                    // Output includes temporal density of opportunities and optionally dual access.
                    resultWriters.add(new TemporalDensityCsvResultWriter(
                            job.templateTask,
                            fileStorage
                    ));
                }
            }

            checkArgument(job.templateTask.makeTauiSite || notNullOrEmpty(resultWriters),
                "A non-Taui regional analysis should always create at least one grid or CSV file.");

            // Record the paths of any CSV files that will be produced by this analysis.
            // The caller must flush the RegionalAnalysis back out to the database to retain this information.
            // We avoid database access here in constructors, especially when called in synchronized methods.
            for (RegionalResultWriter writer : resultWriters) {
                // FIXME instanceof+cast is ugly, do this some other way or even record the Grids
                if (writer instanceof CsvResultWriter) {
                    CsvResultWriter csvWriter = (CsvResultWriter) writer;
                    regionalAnalysis.resultStorage.put(csvWriter.resultType, csvWriter.fileName);
                }
            }
        } catch (AnalysisServerException e) {
            throw e;
        } catch (Exception e) {
            // Handle any obscure problems we don't want end users to see without context of MultiOriginAssembler.
            throw new RuntimeException("Exception while creating multi-origin assembler: " + e.toString(), e);
        }
    }

    /// Gzip the output files and persist them to cloud storage. This can take minutes for large results, so
    /// handleMessage runs it as a background task and not on the thread that is handling worker polling. This method
    /// does not hold the lock on this assembler, so a result that arrives late is ignored by handleMessage
    /// immediately instead of waiting for the files to be stored. Nothing else uses the result writers once
    /// allOriginsReceived is set.
    private void finish() {
        LOG.info("Finished receiving data for multi-origin analysis {}", job.jobId);
        try {
            for (RegionalResultWriter writer : resultWriters) {
                writer.finish();
            }
            regionalAnalysis.complete = true;
            // Write updated regionalAnalysis object back out to database, to mark it complete and record locations
            // of any CSV files generated. Use method that updates lock/timestamp, otherwise updates are not seen in UI.
            // TODO verify whether there is a reason to use regionalAnalyses.modifyWithoutUpdatingLock().
            Persistence.regionalAnalyses.put(regionalAnalysis);
        } catch (Exception e) {
            LOG.error("Error uploading results of multi-origin analysis {}", job.jobId, e);
        }
    }

    /**
     * There is a bit of logic in this method that wouldn't strictly need to be synchronized (the dimension checks) but
     * those should take a trivial amount of time. For safety and simplicity we synchronize the whole method. The
     * downside is that this prevents one thread from writing accessibility while another was writing travel time CSV,
     * but this should not be assumed to have any impact on performance unless measured. The writeOneValue methods on
     * this class are also synchronized for good measure. There should be no additional cost to retaining the lock when
     * entering those methods.
     */
    public synchronized void handleMessage (RegionalWorkResult workResult) throws Exception {
        if (allOriginsReceived) {
            // A duplicate result arrived after the last origin. The result files are already being stored.
            return;
        }
        for (RegionalResultWriter writer : resultWriters) {
            writer.writeOneWorkResult(workResult);
        }
        // Don't double-count origins if we receive them more than once. Atomic get-and-increment requires
        // synchronization, currently achieved by synchronizing this entire method.
        if (!originsReceived.get(workResult.taskId)) {
            originsReceived.set(workResult.taskId);
            nComplete += 1;
        }
        if (nComplete == nOriginsTotal) {
            allOriginsReceived = true;
            taskScheduler.enqueueHeavyTask(this::finish);
        }
    }

    /** Clean up and cancel this grid assembler, typically when a job is canceled while still being processed. */
    public synchronized void terminate () throws Exception {
        for (RegionalResultWriter writer : resultWriters) {
            writer.terminate();
        }
    }

}
