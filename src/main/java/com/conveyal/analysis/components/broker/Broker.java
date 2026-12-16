package com.conveyal.analysis.components.broker;

import com.conveyal.analysis.components.Component;
import com.conveyal.analysis.components.TaskScheduler;
import com.conveyal.analysis.components.WorkerLauncher;
import com.conveyal.analysis.components.eventbus.ErrorEvent;
import com.conveyal.analysis.components.eventbus.EventBus;
import com.conveyal.analysis.components.eventbus.RegionalAnalysisEvent;
import com.conveyal.analysis.components.eventbus.WorkerEvent;
import com.conveyal.analysis.models.RegionalAnalysis;
import com.conveyal.analysis.results.MultiOriginAssembler;
import com.conveyal.analysis.util.JsonUtil;
import com.conveyal.file.FileStorage;
import com.conveyal.file.FileStorageKey;
import com.conveyal.file.FileUtils;
import com.conveyal.r5.analyst.WorkerCategory;
import com.conveyal.r5.analyst.cluster.RegionalTask;
import com.conveyal.r5.analyst.cluster.RegionalWorkResult;
import com.conveyal.r5.analyst.cluster.WorkerStatus;
import com.conveyal.r5.analyst.scenario.Scenario;
import com.conveyal.r5.util.ExceptionUtils;
import com.google.common.collect.ListMultimap;
import com.google.common.collect.MultimapBuilder;
import gnu.trove.map.TObjectIntMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.conveyal.analysis.components.eventbus.RegionalAnalysisEvent.State.CANCELED;
import static com.conveyal.analysis.components.eventbus.RegionalAnalysisEvent.State.COMPLETED;
import static com.conveyal.analysis.components.eventbus.RegionalAnalysisEvent.State.STARTED;
import static com.conveyal.analysis.components.eventbus.WorkerEvent.Action.REQUESTED;
import static com.conveyal.analysis.components.eventbus.WorkerEvent.Role.REGIONAL;
import static com.conveyal.analysis.components.eventbus.WorkerEvent.Role.SINGLE_POINT;
import static com.conveyal.file.FileCategory.BUNDLES;
import static com.google.common.base.Preconditions.checkNotNull;

/**
 * This class distributes the tasks making up regional jobs to workers.
 * <p>
 * It respects the declared transport network affinity of each worker, giving the worker tasks that
 * relate to the same network it has been using recently, and is therefore already loaded in memory.
 * <p>
 * In our initial design, workers long-polled for work, holding lots of connections open. This was
 * soon revised to short-poll and sleep for a while when there's no work. This was found to be
 * simpler, allowing use of standard HTTP frameworks instead of custom networking code.
 * <p>
 * Issue conveyal/r5#596 arose because we'd only poll when a worker was running low on tasks or
 * idling. A worker could disappear for a long time, leaving the backend to assume it had shut down
 * or crashed. Workers were revised to poll more frequently even when they were busy and didn't
 * need any new tasks to work on, providing a signal to the broker that they are still alive and
 * functioning. This allows the broker to maintain a more accurate catalog of active workers.
 * <p>
 * Most methods on this class are synchronized because they can be called from many HTTP handler
 * threads at once (when many workers are polling at once). We should occasionally evaluate whether
 * synchronizing all methods to make this threadsafe is a performance issue. If so, fine-grained
 * locking may be advantageous, but as a rule it is much harder to design, test, and maintain.
 * <p>
 * Workers were originally intended to migrate from one network to another to handle subsequent jobs
 * without waiting for more cloud compute instances to start up. In practice we currently assign
 * each worker a single network, but the balance of workers assigned to each network and the reuse
 * of workers could in principle be made more sophisticated. The remainder of the comments below
 * provide context for how this could be refined or improved.
 *
 * Because (at least currently) two organizations never share the same graph, we could get by with
 * pulling tasks cyclically or randomly from all the jobs, and could actively shape the number of
 * workers with affinity for each graph by forcing some of them to accept tasks on graphs other than
 * the one they have declared affinity for. If the pool of workers was allowed to grow very large,
 * we could aim to draw tasks fairly from all organizations, and fairly from all jobs within each
 * organization.
 * <p>
 * We have described this approach as "affinity homeostasis": constantly keep track of the ideal
 * proportion of workers by graph (based on active jobs), and the true proportion of consumers by
 * graph (based on incoming polling), then we can decide when a worker's graph affinity should be
 * ignored and what graph it should be forced to.
 */
public class Broker implements Component {

    private static final Logger LOG = LoggerFactory.getLogger(Broker.class);

    public interface Config {
        // TODO Really these first two should be WorkerLauncher / Compute config
        boolean offline ();
        int maxWorkers ();
        boolean testTaskRedelivery ();
    }

    private final Config config;

    // Component Dependencies
    private final FileStorage fileStorage;
    private final EventBus eventBus;
    private final WorkerLauncher workerLauncher;
    private final TaskScheduler taskScheduler;

    private final ListMultimap<WorkerCategory, Job> jobs = MultimapBuilder.hashKeys().arrayListValues().build();

    /**
     * The most tasks to deliver to a worker at a time. Workers may request less tasks than this, and the broker should
     * never send more than the minimum of the two values. 50 tasks gives response bodies of about 65kB. If this value
     * is too high, all remaining tasks in a job could be distributed to a single worker leaving none for the other
     * workers, creating a slow-joiner problem especially if the tasks are complicated and slow to complete.
     *
     * The value should eventually be tuned. The value of 16 is the value used by the previous sporadic
     * polling system (WorkerStatus.LEGACY_WORKER_MAX_TASKS) which may not be ideal but is known to work.
     *
     * NOTE that as a side effect this limits the total throughput of each worker to:
     * MAX_TASKS_PER_WORKER / AnalysisWorker#POLL_INTERVAL_MIN_SECONDS tasks per second.
     * It is entirely plausible for half or more of the origins in a job to be unconnected to any roadways (water,
     * deserts etc.) In this case the system may need to burn through millions of origins, only checking that they
     * aren't attached to anything in the selected scenario. Not doing so could double the run time of an analysis.
     * It may be beneficial to assign origins to workers more randomly, or to introduce a mechanism to pre-scan for
     * disconnected origins or at least concisely signal large blocks of them in worker responses.    
     */
    public static final int MAX_TASKS_PER_WORKER = 40;

    /** Keeps track of all the workers that have contacted this broker recently asking for work. */
    private WorkerCatalog workerCatalog = new WorkerCatalog();

    /** These objects piece together results received from workers into one regional analysis result file per job. */
    private Map<String, MultiOriginAssembler> resultAssemblers = new HashMap<>();

    public Broker (
            Config config,
            FileStorage fileStorage,
            EventBus eventBus,
            WorkerLauncher workerLauncher,
            TaskScheduler taskScheduler
    ) {
        this.config = config;
        this.fileStorage = fileStorage;
        this.eventBus = eventBus;
        this.workerLauncher = workerLauncher;
        this.taskScheduler = taskScheduler;
    }

    /**
     * Enqueue a set of tasks for a regional analysis.
     * Only a single task is passed in, which the broker will expand into all the individual tasks for a regional job.
     * This method as a whole is not synchronized, only its critical section. Its slowest steps (storing the scenario,
     * requesting a worker, and creating the result files) do not hold the broker lock to avoid blocking worker polling.
     */
    public void enqueueTasksForRegionalJob (RegionalAnalysis regionalAnalysis) {

        // Make a copy of the regional task inside the RegionalAnalysis, replacing the scenario with a scenario ID.
        // This also stores the scenario for retrieval by workers.
        RegionalTask templateTask = templateTaskFromRegionalAnalysis(regionalAnalysis);

        LOG.info("Enqueuing tasks for job {} using template task.", templateTask.jobId);
        if (findJob(templateTask.jobId) != null) {
            LOG.error("Someone tried to enqueue job {} but it already exists.", templateTask.jobId);
            throw new RuntimeException("Enqueued duplicate job " + templateTask.jobId);
        }
        // Create the Job object to share with the MultiOriginAssembler, but defer adding this job to the Multimap of
        // active jobs until we're sure the result assembler was constructed without any errors.
        WorkerTags workerTags = WorkerTags.fromRegionalAnalysis(regionalAnalysis);
        Job job = new Job(templateTask, workerTags);

        // Request a worker before registering the job. In the event that the request is rejected with an exception
        // (e.g. a nonexistent worker version) the function will exit early and not leave a stalled job behind
        // repeatedly requesting more workers. If this is a fake job for task redelivery testing, do not launch a
        // worker as this would confuse the worker startup code with a null graph ID.
        if (!config.testTaskRedelivery() && workerCatalog.noWorkersAvailable(job.workerCategory, config.offline())) {
            createSingleWorker(job.workerCategory, workerTags);
        }

        // Register the regional job so results received from multiple workers can be assembled into one file.
        // If any parameters fail checks here, an exception may cause this method to exit early.
        // TODO encapsulate MultiOriginAssemblers in a new Component
        MultiOriginAssembler assembler = new MultiOriginAssembler(regionalAnalysis, job, fileStorage, taskScheduler);

        // A MultiOriginAssembler was successfully created. It is now safe to register and start the Job. Always add
        // and remove the Job and corresponding MultiOriginAssembler as a unit in the same synchronized block of code
        // (see #887). Only this step holds the broker lock.
        synchronized (this) {
            // Now that we hold the lock, check again in case the same job was simultaneously enqueued by another thread.
            if (findJob(templateTask.jobId) != null) {
                throw new RuntimeException("Enqueued duplicate job " + templateTask.jobId);
            }
            resultAssemblers.put(templateTask.jobId, assembler);
            jobs.put(job.workerCategory, job);
        }
        eventBus.send(new RegionalAnalysisEvent(templateTask.jobId, STARTED).forUser(workerTags.user, workerTags.group));
    }

    /**
     * The single RegionalTask object represents a lot of individual accessibility tasks at many different origin
     * points, typically on a grid. Before passing that RegionalTask on to the Broker (which distributes tasks to
     * workers and tracks progress), we remove the details of the scenario, substituting the scenario's unique ID
     * to save time and bandwidth. This avoids repeatedly sending the scenario details to the worker in every task,
     * as they are often quite voluminous. The workers will fetch the scenario once from S3 and cache it based on
     * its ID only. We protectively clone this task because we're going to null out its scenario field, and don't
     * want to affect the original object which contains all the scenario details.
     * TODO Why is all this detail added after the Persistence call?
     *      We don't want to store all the details added below in Mongo?
     */
    private RegionalTask templateTaskFromRegionalAnalysis (RegionalAnalysis regionalAnalysis) {
        RegionalTask templateTask = regionalAnalysis.request.clone();
        // First replace the inline scenario with a scenario ID, storing the scenario for retrieval by workers.
        Scenario scenario = templateTask.scenario;
        templateTask.scenarioId = scenario.id;
        // Null out the scenario in the template task, avoiding repeated serialization to the workers as massive JSON.
        templateTask.scenario = null;
        String fileName = String.format("%s_%s.json", regionalAnalysis.bundleId, scenario.id);
        FileStorageKey fileStorageKey = new FileStorageKey(BUNDLES, fileName);
        try {
            File localScenario = FileUtils.createScratchFile("json");
            JsonUtil.objectMapper.writeValue(localScenario, scenario);
            // This method uses a potentially very slow network service, so must not be called while holding the lock.
            fileStorage.moveIntoStorage(fileStorageKey, localScenario);
        } catch (IOException e) {
            LOG.error("Error storing scenario for retrieval by workers.", e);
        }
        // Fill in all the fields in the template task that will remain the same across all tasks in a job.
        // I am not sure why we are re-setting all these fields, it seems like they are already set when the task is
        // initialized by AnalysisRequest.populateTask. But we'd want to thoroughly check that assumption before
        // eliminating or moving these lines.
        templateTask.jobId = regionalAnalysis._id;
        templateTask.graphId = regionalAnalysis.bundleId;
        templateTask.workerVersion = regionalAnalysis.workerVersion;
        templateTask.height = regionalAnalysis.height;
        templateTask.width = regionalAnalysis.width;
        templateTask.north = regionalAnalysis.north;
        templateTask.west = regionalAnalysis.west;
        templateTask.zoom = regionalAnalysis.zoom;
        return templateTask;
    }

    /**
     * Create one on-demand worker for a given category.
     */
    public void createSingleWorker(WorkerCategory category, WorkerTags workerTags) {
        // A single-point request may arrive every few seconds while the relevant worker starts up.
        // Don't request another worker while one appears to still be starting.
        if (workerLauncher.pendingWorkersInCategory(category) > 0) {
            LOG.debug("Not requesting a worker on {}, a recently requested one should start soon.", category);
            return;
        }
        int requested = createWorkersInCategory(category, workerTags, 1, false);
        if (requested > 0) {
            eventBus.send(new WorkerEvent(SINGLE_POINT, category, REQUESTED, requested).forUser(workerTags.user, workerTags.group));
        }
    }

    /**
     * Create on-demand or spot workers for a regional job.
     * Return the number actually requested after limits were imposed.
     * TODO lift all the limits out of createWorkersInCategory into FleetManager so callers
     *      don't need to check if their request was reduced or zeroed
     */
    public int createRegionalWorkers(WorkerCategory category, WorkerTags workerTags, int nWorkers, boolean spot) {
        int n = createWorkersInCategory(category, workerTags, nWorkers, spot);
        eventBus.send(new WorkerEvent(REGIONAL, category, REQUESTED, n).forUser(workerTags.user, workerTags.group));
        return n;
    }

    /**
     * Create on-demand or spot workers for a given job, after certain checks. The actual number requested may be
     * lower if the total number of workers running is approaching the maximum specified in the Broker config.
     * @param nWorkers number of instances to request
     * @param spot whether to request spot instances rather than on-demand ones
     * @return the number actually requested after limits were imposed
     */
    int createWorkersInCategory (WorkerCategory category, WorkerTags workerTags, int nWorkers, boolean spot) {
        // Log error messages rather than throwing exceptions, as this code often runs in worker poll handlers.
        // Throwing an exception there would not report any useful information to anyone.
        if (config.offline()) {
            LOG.info("Work offline enabled, not creating workers for {}.", category);
            return 0;
        }

        if (nWorkers <= 0) {
            LOG.error("Requested number of workers is not positive, not starting any.");
            return 0;
        }

        // Zeno's worker pool management: never start more than half the remaining capacity.
        final int remainingCapacity = config.maxWorkers() - workerCatalog.totalWorkerCount();
        final int maxToStart = remainingCapacity / 2;
        if (maxToStart <= 0) {
            LOG.error("Due to capacity limiting, not starting any workers.");
            return 0;
        }

        if (nWorkers > maxToStart) {
            LOG.warn("Request for {} workers is more than half the remaining worker pool capacity.", nWorkers);
            nWorkers = maxToStart;
            LOG.warn("Lowered to {} workers.", nWorkers);
        }

        // Just an assertion for consistent state - this should never happen.
        if (workerCatalog.totalWorkerCount() + nWorkers > config.maxWorkers()) {
            LOG.error(
                "Starting workers would exceed the maximum capacity of {}. Jobs may stall on {}.",
                config.maxWorkers(),
                category
            );
            return 0;
        }

        workerLauncher.launch(category, workerTags, nWorkers, spot);
        LOG.info("Requested {} {} workers on {}", nWorkers, spot ? "spot" : "on-demand", category);
        return nWorkers;
    }

    /**
     * Attempt to find some tasks that match what a worker is requesting.
     * Always returns a non-null List, which may be empty if there is nothing to deliver.
     * Number of tasks in the list is strictly limited to maxTasksRequested.
     */
    public synchronized List<RegionalTask> getSomeWork (WorkerCategory workerCategory, int maxTasksRequested) {
        if (maxTasksRequested <= 0) {
            return Collections.EMPTY_LIST;
        }
        Job job;
        if (config.offline()) {
            // Working in offline mode; get tasks from the first job that has any tasks to deliver.
            job = jobs.values().stream()
                    .filter(j -> j.hasTasksToDeliver()).findFirst().orElse(null);
        } else {
            // This worker has a preferred network, get tasks from a job on that network.
            job = jobs.get(workerCategory).stream()
                    .filter(j -> j.hasTasksToDeliver()).findFirst().orElse(null);
        }
        if (job == null) {
            // No matching job was found.
            return Collections.EMPTY_LIST;
        }
        // Return up to N tasks that are waiting to be processed.
        if (maxTasksRequested > MAX_TASKS_PER_WORKER) {
            maxTasksRequested = MAX_TASKS_PER_WORKER;
        }
        return job.generateSomeTasksToDeliver(maxTasksRequested);
    }

    /**
     * Take a normal (non-priority) task out of a job queue, marking it as completed so it will not
     * be re-delivered. The result of the computation is supplied. This could potentially be merged
     * with handleRegionalWorkResult, but they have different synchronization requirements.
     * TODO separate marking complete from returning the work product, since they have different
     *      synchronization requirements. This would also allow returning errors as JSON and the
     *      grid result separately.
     *
     * @return whether the task was found and removed.
     */
    public synchronized void markTaskCompleted (Job job, int taskId) {
        checkNotNull(job);
        if (!job.markTaskCompleted(taskId)) {
            LOG.error("Failed to mark task {} completed on job {}.", taskId, job.jobId);
        }
        // Once the last task is marked as completed, the job is finished.
        // Remove it and its associated result assembler from the maps.
        // The caller should already have a reference to the result assembler so it can process the final results.
        if (job.isComplete()) {
            job.verifyComplete();
            jobs.remove(job.workerCategory, job);
            resultAssemblers.remove(job.jobId);
            eventBus.send(new RegionalAnalysisEvent(job.jobId, COMPLETED).forUser(job.workerTags.user, job.workerTags.group));
        }
    }

    /**
     * Record an error that happened while a worker was processing a task on the given job. This method is tolerant
     * of job being null, because it's called on a code path where any number of things could be wrong or missing.
     * This method also ensures synchronization of writes to Jobs from any non-synchronized sections of an HTTP handler.
     * Once job.errors is non-empty, job.isErrored() becomes true and job.isActive() becomes false.
     * The Job will stop delivering tasks, allowing workers to shut down, but will continue to exist allowing the user
     * to see the error message. User will then need to manually delete it, which will remove the result assembler.
     */
    private synchronized void recordJobError (Job job, String error) {
        if (job != null) {
            // Limit the number of errors recorded to one.
            // Still using a Set<String> instead of just String since the set of errors is exposed in a UI-facing API.
            if (job.errors.isEmpty()) {
                job.errors.add(error);
            }
        }
    }

    /**
     * Simple method for querying all current job statuses.
     * @return List of JobStatuses
     */
    public synchronized Collection<JobStatus> getAllJobStatuses () {
        TObjectIntMap<String> workersPerJob = workerCatalog.activeWorkersPerJob();
        Collection<JobStatus> jobStatuses = new ArrayList<>();
        for (Job job : jobs.values()) {
            JobStatus jobStatus = new JobStatus(job);
            jobStatus.activeWorkers = workersPerJob.get(job.jobId);
            jobStatuses.add(jobStatus);
        }
        return jobStatuses;
    }

    /** Find the job for the given jobId, returning null if that job does not exist. */
    public synchronized Job findJob (String jobId) {
        return jobs.values().stream()
                .filter(job -> job.jobId.equals(jobId))
                .findFirst()
                .orElse(null);
    }

    /**
     * Delete the job with the given ID.
     */
    public synchronized boolean deleteJob (String jobId) {
        // Remove the job from the broker so we stop distributing its tasks to workers.
        Job job = findJob(jobId);
        if (job == null) return false;
        boolean success = jobs.remove(job.workerCategory, job);
        // Shut down the object used for assembling results, removing its associated temporary disk file.
        // TODO just put the assembler in the Job object
        MultiOriginAssembler assembler = resultAssemblers.remove(jobId);
        try {
            assembler.terminate();
        } catch (Exception e) {
            LOG.error(
                "Could not terminate grid result assembler, this may waste disk space. Reason: {}",
                e.toString()
            );
            success = false;
        }
        eventBus.send(new RegionalAnalysisEvent(job.jobId, CANCELED).forUser(job.workerTags.user, job.workerTags.group));
        // Note updateByUserIfPermitted in caller, which deletes regional analysis from Persistence
        return success;
    }

    /**
     * Given a worker commit ID and transport network, return the IP or DNS name of a worker that has that software
     * and network already loaded. If none exist, return null. The caller can then try to start one.
     */
    public synchronized String getWorkerAddress(WorkerCategory workerCategory) {
        if (config.offline()) {
            return "localhost";
        }
        // First try to get a worker that's already loaded the right network.
        // This value will be null if no workers exist in this category - caller should attempt to create some.
        String workerAddress = workerCatalog.getSinglePointWorkerAddressForCategory(workerCategory);
        return workerAddress;
    }


    /**
     * Get a collection of all the workers that have recently reported to this broker.
     * The returned objects are designed to be serializable so they can be returned over an HTTP API.
     */
    public Collection<WorkerObservation> getWorkerObservations () {
        return workerCatalog.getAllWorkerObservations();
    }

    public synchronized void unregisterSinglePointWorker (WorkerCategory category) {
        workerCatalog.tryToReassignSinglePointWork(category);
    }

    /**
     * Record information that a worker sent about itself.
     */
    public void recordWorkerObservation(WorkerStatus workerStatus) {
        workerCatalog.catalog(workerStatus);
    }

    /**
     * Slots a single regional work result received from a worker into the appropriate position in the appropriate
     * files.
     * @param workResult an object representing accessibility results for a single origin point, sent by a worker.
     */
    public void handleRegionalWorkResult(RegionalWorkResult workResult) {
        // Retrieving the job and assembler from their maps is not thread safe, so we use synchronized block here.
        Job job = null;
        try {
            MultiOriginAssembler assembler;
            synchronized (this) {
                job = findJob(workResult.jobId);
                // Record any error reported by the worker and don't pass bad results on to regional result assembly.
                // This will mark the job as errored and not-active, stopping distribution of tasks to workers.
                // To ensure that happens, record errors before any other conditional that could exit this method.
                if (workResult.error != null) {
                    recordJobError(job, workResult.error);
                    return;
                }
                assembler = resultAssemblers.get(workResult.jobId);
                if (job == null || assembler == null || !job.isActive()) {
                    // This will happen naturally for all delivered tasks after a job is deleted or it errors out.
                    LOG.debug("Ignoring result for unrecognized, deleted, or inactive job ID {}.", workResult.jobId);
                    return;
                }
                // Mark tasks completed first before passing results to the assembler. On the final result received,
                // this will minimize the risk of race conditions by quickly making the job invisible to incoming stray
                // results from spurious redeliveries, before the assembler is busy finalizing and uploading results.
                markTaskCompleted(job, workResult.taskId);
            }
            // Unlike the above block, result assembly does not synchronize on the broker. When the last result of a
            // job arrives, the assembler compresses and stores the result files in a background task, which can take
            // minutes. This thread is handling a worker poll and must return promptly.
            assembler.handleMessage(workResult);
        } catch (Throwable t) {
            recordJobError(job, ExceptionUtils.stackTraceString(t));
            eventBus.send(new ErrorEvent(t));
        }
    }

    /// Report facts about each worker category referenced across all active regional jobs.
    /// This includes how many workers are currently polling for work on that category, as well as
    /// how many tasks are finished and unfinished on those jobs. All information in the return
    /// object is assembled within this one synchronized method block so it is consistent.
    public synchronized List<WorkerDemand> getWorkerDemand () {
        List<WorkerDemand> demand = new ArrayList<>();
        for (WorkerCategory category : jobs.keySet()) {
            List<Job> activeJobs = jobs.get(category).stream().filter(Job::isActive).toList();
            if (activeJobs.isEmpty()) continue;
            demand.add(new WorkerDemand(category, workerCatalog.countWorkersInCategory(category), activeJobs));
        }
        return demand;
    }

    public synchronized boolean anyJobsActive () {
        for (Job job : jobs.values()) {
            if (job.isActive()) return true;
        }
        return false;
    }

    public synchronized void logJobStatus() {
        for (Job job : jobs.values()) {
            LOG.info(job.toString());
        }
    }

}
