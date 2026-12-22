package com.conveyal.analysis.controllers;

import com.conveyal.analysis.AnalysisServerException;
import com.conveyal.analysis.SelectingGridReducer;
import com.conveyal.analysis.UserPermissions;
import com.conveyal.analysis.components.TaskScheduler;
import com.conveyal.analysis.components.broker.Broker;
import com.conveyal.analysis.components.broker.Job;
import com.conveyal.analysis.components.broker.JobStatus;
import com.conveyal.analysis.models.AnalysisRequest;
import com.conveyal.analysis.models.Model;
import com.conveyal.analysis.models.OpportunityDataset;
import com.conveyal.analysis.models.RegionalAnalysis;
import com.conveyal.analysis.persistence.Persistence;
import com.conveyal.analysis.results.CsvResultType;
import com.conveyal.analysis.results.GridResultType;
import com.conveyal.analysis.util.HttpStatus;
import com.conveyal.analysis.util.JsonUtil;
import com.conveyal.file.FileStorage;
import com.conveyal.file.FileStorageFormat;
import com.conveyal.file.FileStorageKey;
import com.conveyal.file.FileUtils;
import com.conveyal.file.UrlWithHumanName;
import com.conveyal.r5.analyst.FreeFormPointSet;
import com.conveyal.r5.analyst.Grid;
import com.conveyal.r5.analyst.PointSet;
import com.conveyal.r5.analyst.PointSetCache;
import com.conveyal.r5.analyst.cluster.PathResult;
import com.conveyal.r5.analyst.cluster.RegionalTask;
import com.conveyal.r5.analyst.progress.Task;
import com.conveyal.r5.util.SemVer;
import com.google.common.primitives.Ints;
import com.mongodb.QueryBuilder;
import gnu.trove.list.array.TIntArrayList;
import org.mongojack.DBProjection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import spark.Request;
import spark.Response;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

import static com.conveyal.analysis.util.JsonUtil.toJson;
import static com.conveyal.file.FileCategory.BUNDLES;
import static com.conveyal.file.FileCategory.RESULTS;
import static com.conveyal.file.FileStorageFormat.GEOTIFF;
import static com.conveyal.file.FileStorageFormat.GRID;
import static com.conveyal.file.FileStorageFormat.PNG;
import static com.conveyal.file.UrlWithHumanName.filenameCleanString;
import static com.conveyal.r5.transit.TransportNetworkCache.getScenarioFilename;
import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static org.eclipse.jetty.http.MimeTypes.Type.APPLICATION_JSON;
import static org.eclipse.jetty.http.MimeTypes.Type.TEXT_HTML;
import static org.eclipse.jetty.http.MimeTypes.Type.TEXT_PLAIN;

/**
 * Spark HTTP handler methods that allow launching new regional analyses, as well as deleting them and fetching
 * information about them.
 */
public class RegionalAnalysisController implements HttpController {

    /** Until regional analysis config supplies percentiles in the request, hard-wire to our standard five. */
    private static final int[] DEFAULT_REGIONAL_PERCENTILES = new int[] {5, 25, 50, 75, 95};

    /**
     * Until the UI supplies cutoffs in the AnalysisRequest, hard-wire cutoffs.
     * The highest one is half our absolute upper limit of 120 minutes, which should by default save compute time.
     */
    public static final int[] DEFAULT_CUTOFFS = new int[] {5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 55, 60};

    /// The most freeform destinations allowed in a regional analysis that records travel times in a CSV file.
    private static final int MAX_FREEFORM_DESTINATIONS = 4_000_000;

    /// The most origin-destination pairs allowed in a regional analysis that records travel times in a CSV file.
    private static final long MAX_FREEFORM_OD_PAIRS = 16_000_000;

    /// The most origin-destination pairs allowed in a regional analysis that records paths in a CSV file.
    /// Path results have several rows per pair, so this limit is lower than the one for travel times.
    /// The most destinations per origin is PathResult.MAX_PATH_DESTINATIONS, which workers also enforce.
    private static final long MAX_PATH_OD_PAIRS = 8_000_000;

    private static final Logger LOG = LoggerFactory.getLogger(RegionalAnalysisController.class);

    private final Broker broker;
    private final FileStorage fileStorage;
    private final TaskScheduler taskScheduler;

    public RegionalAnalysisController (Broker broker, FileStorage fileStorage, TaskScheduler taskScheduler) {
        this.broker = broker;
        this.fileStorage = fileStorage;
        this.taskScheduler = taskScheduler;
    }

    private Collection<RegionalAnalysis> getRegionalAnalysesForRegion(String regionId, UserPermissions userPermissions) {
        return Persistence.regionalAnalyses.findPermitted(
                QueryBuilder.start().and(
                        QueryBuilder.start("regionId").is(regionId).get(),
                        QueryBuilder.start("deleted").is(false).get()
                ).get(),
                DBProjection.exclude("request.scenario.modifications"),
                userPermissions
        );
    }

    private Collection<RegionalAnalysis> getRegionalAnalysesForRegion(Request req, Response res) {
        return getRegionalAnalysesForRegion(req.params("regionId"), UserPermissions.from(req));
    }

    /// Deprecated because the UI does not call this endpoint, and it does not work. It is
    /// registered without a JSON response transformer, so the response body is not JSON. It also
    /// loads the whole record, including the modifications of the scenario, which can be very
    /// large. Every other method here excludes the modifications when it loads a record.
    ///
    /// This endpoint now refuses every request and logs an error, so that we will notice any
    /// remaining use before removing it. It used to return the result of
    /// Persistence.regionalAnalyses.findByIdIfPermitted for the ID in the request.
    @Deprecated
    private RegionalAnalysis getRegionalAnalysis(Request req, Response res) {
        LOG.error("Deprecated endpoint called: GET /api/regional/{}", req.params("_id"));
        throw AnalysisServerException.badRequest(
            "Fetching a single regional analysis from the backend is deprecated and has been disabled.");
    }

    /**
     * Looks up all regional analyses for a region and checks the broker for jobs associated with them. If a JobStatus
     * exists it adds it to the list of running analyses.
     * @return JobStatues with associated regional analysis embedded
     */
    private Collection<JobStatus> getRunningAnalyses(Request req, Response res) {
        Collection<RegionalAnalysis> allAnalysesInRegion = getRegionalAnalysesForRegion(req.params("regionId"), UserPermissions.from(req));
        List<JobStatus> runningStatusesForRegion = new ArrayList<>();
        Collection<JobStatus> allJobStatuses = broker.getAllJobStatuses();
        for (RegionalAnalysis ra : allAnalysesInRegion) {
            JobStatus jobStatus = allJobStatuses.stream().filter(j -> j.jobId.equals(ra._id)).findFirst().orElse(null);
            if (jobStatus != null) {
                jobStatus.regionalAnalysis = ra;
                runningStatusesForRegion.add(jobStatus);
            }
        }

        return runningStatusesForRegion;
    }

    private RegionalAnalysis deleteRegionalAnalysis (Request req, Response res) {
        UserPermissions userPermissions = UserPermissions.from(req);
        RegionalAnalysis analysis = Persistence.regionalAnalyses.findPermitted(
                QueryBuilder.start().and(
                        QueryBuilder.start("_id").is(req.params("_id")).get(),
                        QueryBuilder.start("deleted").is(false).get()
                ).get(),
                DBProjection.exclude("request.scenario.modifications"),
                userPermissions
        ).iterator().next();
        analysis.deleted = true;
        Persistence.regionalAnalyses.updateByUserIfPermitted(analysis, userPermissions);

        // clear it from the broker
        if (!analysis.complete) {
            String jobId = analysis._id;
            if (broker.deleteJob(jobId)) {
                LOG.debug("Deleted job {} from broker.", jobId);
            } else {
                LOG.error("Deleting job {} from broker failed.", jobId);
            }
        }
        return analysis;
    }

    private int getIntQueryParameter (Request req, String parameterName) {
        String paramValue = req.queryParams(parameterName);
        if (paramValue == null) {
            throw new IllegalArgumentException("Must provide query parameter " + parameterName);
        }
        try {
            return Integer.parseInt(paramValue);
        } catch (Exception ex) {
            String message = String.format(
                "Query parameter '%s' must be an integer, cannot parse '%s'.",
                parameterName,
                paramValue
            );
            throw new IllegalArgumentException(message, ex);
        }
    }

    /**
     * Associate a storage key with a human-readable name.
     * Currently, this record type is only used within the RegionalAnalysisController class.
     */
    private record HumanKey(FileStorageKey storageKey, String humanName) { };

    private String getFullExtension(GridResultType gridResultType, String extension) {
        if (gridResultType.equals(GridResultType.DUAL_ACCESS)) {
            return String.format("dual.%s", extension);
        }
        return extension;
    }

    private String getFullExtension(GridResultType gridResultType, FileStorageFormat fileFormat) {
        return getFullExtension(gridResultType, fileFormat.extension.toLowerCase(Locale.ROOT));
    }

    /**
     * Get a regional analysis results raster for a single combination of parameters, in one of
     * several image file formats. This method was factored out for use from two different API endpoints, one for
     * fetching a single grid, and another for fetching grids for all combinations of parameters at once.
     * It returns the unique FileStorageKey for those results, associated with a non-unique human-readable name.
     */
    private HumanKey getSingleCutoffGrid (
            RegionalAnalysis analysis,
            OpportunityDataset destinations,
            int threshold,
            int percentile,
            GridResultType gridResultType,
            FileStorageFormat fileFormat
    ) throws IOException {
        final String regionalAnalysisId = analysis._id;
        final String destinationPointSetId = destinations._id;
        // Selecting the zeroth cutoff still makes sense for older analyses that don't allow an array of N cutoffs.
        int thresholdIndex = 0;
        if (gridResultType.equals(GridResultType.DUAL_ACCESS)) {
            thresholdIndex = new TIntArrayList(analysis.request.dualAccessThresholds).indexOf(threshold);
            checkState(thresholdIndex >= 0);
        } else if (analysis.cutoffsMinutes != null) {
            thresholdIndex = new TIntArrayList(analysis.cutoffsMinutes).indexOf(threshold);
            checkState(thresholdIndex >= 0);
        }
        LOG.info(
            "Returning {} minute accessibility to pointset {} (percentile {}) for regional analysis {} in format {}.",
                threshold, destinationPointSetId, percentile, regionalAnalysisId, fileFormat
        );
        // Analysis grids now have the percentile and cutoff in their S3 key, because there can be many of each.
        // We do this even for results generated by older workers, so they will be re-extracted with the new name.
        // These grids are reasonably small, we may be able to just send all cutoffs to the UI instead of selecting.
        String singleCutoffExtension = getFullExtension(gridResultType, fileFormat);
        String singleCutoffName = String.format("%s_%s_P%d_C%d", regionalAnalysisId, destinationPointSetId, percentile, threshold);
        String singleCutoffKey = String.format("%s.%s", singleCutoffName, singleCutoffExtension);
        FileStorageKey singleCutoffFileStorageKey = new FileStorageKey(RESULTS, singleCutoffKey);
        if (!fileStorage.exists(singleCutoffFileStorageKey)) {
            // An accessibility grid for this particular cutoff has apparently never been extracted from the
            // regional results file before. Extract one and save it for future reuse.
            String multiCutoffName = String.format("%s_%s_P%d", regionalAnalysisId, destinationPointSetId, percentile);
            String multiCutoffExtension = getFullExtension(gridResultType, "access");
            String multiCutoffKey = String.format("%s.%s", multiCutoffName, multiCutoffExtension);
            FileStorageKey multiCutoffFileStorageKey = new FileStorageKey(RESULTS, multiCutoffKey);
            LOG.debug("Single-cutoff grid {} not found on S3, deriving it from {}.", singleCutoffKey, multiCutoffKey);

            InputStream multiCutoffInputStream = FileUtils.getInputStream(fileStorage.getFile(multiCutoffFileStorageKey));
            Grid grid = new SelectingGridReducer(thresholdIndex).compute(multiCutoffInputStream);

            File localFile = FileUtils.createScratchFile(fileFormat.toString());
            OutputStream fos = FileUtils.getOutputStream(localFile);

            switch (fileFormat) {
                case GRID:
                    grid.write(new GZIPOutputStream(fos));
                    break;
                case PNG:
                    grid.writePng(fos);
                    break;
                case GEOTIFF:
                    grid.writeGeotiff(fos);
                    break;
            }
            LOG.debug("Finished deriving single-cutoff grid {}. Transferring to storage.", singleCutoffKey);
            fileStorage.moveIntoStorage(singleCutoffFileStorageKey, localFile);
            LOG.debug("Finished transferring single-cutoff grid {} to storage.", singleCutoffKey);
        }
        String analysisHumanName = humanNameForEntity(analysis);
        String destinationHumanName = humanNameForEntity(destinations);
        String resultHumanFilename = filenameCleanString(
                String.format("%s_%s_P%d_C%d", analysisHumanName, destinationHumanName, percentile, threshold)
            ) + "." + singleCutoffExtension;
        // Note that the returned human filename already contains the appropriate extension.
        return new HumanKey(singleCutoffFileStorageKey, resultHumanFilename);
    }

    // Prevent multiple requests from creating the same files in parallel.
    // This could potentially be integrated into FileStorage with enum return values or an additional boolean method.
    private Set<String> filesBeingPrepared = Collections.synchronizedSet(new HashSet<>());

    private Object getAllRegionalResults (Request req, Response res) throws IOException {
        final String regionalAnalysisId = req.params("_id");
        final UserPermissions userPermissions = UserPermissions.from(req);
        final RegionalAnalysis analysis = getAnalysis(regionalAnalysisId, userPermissions);
        if (analysis.request.originPointSetKey != null) {
            throw AnalysisServerException.badRequest("Batch result download only available for gridded origins.");
        }
        FileStorageKey zippedResultsKey = new FileStorageKey(RESULTS, analysis._id + "_ALL.zip");
        if (fileStorage.exists(zippedResultsKey)) {
            res.type(APPLICATION_JSON.asString());
            String analysisHumanName = humanNameForEntity(analysis);
            return fileStorage.getJsonUrl(zippedResultsKey, analysisHumanName, "zip");
        }
        if (filesBeingPrepared.contains(zippedResultsKey.path)) {
            res.type(TEXT_PLAIN.asString());
            res.status(HttpStatus.ACCEPTED_202);
            return "Geotiff zip is already being prepared in the background.";
        }
        // File did not exist. Create it in the background and ask caller to request it later.
        filesBeingPrepared.add(zippedResultsKey.path);
        Task task = Task.create("Preparing regional results archive (hit download again when complete)")
            .forUser(userPermissions)
            .withAction(progressListener -> {
                int nSteps = analysis.destinationPointSetIds.length * analysis.cutoffsMinutes.length *
                        analysis.travelTimePercentiles.length * 2 + 1;
                progressListener.beginTask("Creating and archiving geotiffs...", nSteps);
                // Iterate over all dest, cutoff, percentile combinations and generate one geotiff for each combination.
                List<HumanKey> humanKeys = new ArrayList<>();
                GridResultType gridResultType = determineGridResultType(analysis);
                for (String destinationPointSetId : analysis.destinationPointSetIds) {
                    OpportunityDataset destinations = getDestinations(destinationPointSetId, userPermissions);
                    for (int threshold : getValidThresholds(analysis)) {
                        for (int percentile : analysis.travelTimePercentiles) {
                            HumanKey gridKey = getSingleCutoffGrid(
                                analysis, destinations, threshold, percentile, gridResultType, GEOTIFF
                            );
                            humanKeys.add(gridKey);
                            progressListener.increment();
                        }
                    }
                }
                File tempZipFile = File.createTempFile("regional", ".zip");
                // Zipfs can't open existing empty files, the file has to not exist. FIXME: Non-dangerous race condition
                // Examining ZipFileSystemProvider reveals a "useTempFile" env parameter, but this is for the individual
                // entries. May be better to just use zipOutputStream which would also allow gzip - zip CSV conversion.
                tempZipFile.delete();
                Map<String, String> env = Map.of("create", "true");
                URI uri = URI.create("jar:file:" + tempZipFile.getAbsolutePath());
                try (FileSystem zipFilesystem = FileSystems.newFileSystem(uri, env)) {
                    for (HumanKey key : humanKeys) {
                        Path storagePath = fileStorage.getFile(key.storageKey).toPath();
                        Path zipPath = zipFilesystem.getPath(key.humanName);
                        Files.copy(storagePath, zipPath, StandardCopyOption.REPLACE_EXISTING);
                        progressListener.increment();
                    }
                }
                fileStorage.moveIntoStorage(zippedResultsKey, tempZipFile);
                progressListener.increment();
                filesBeingPrepared.remove(zippedResultsKey.path);
            });
        taskScheduler.enqueue(task);
        res.type(TEXT_PLAIN.asString());
        res.status(HttpStatus.ACCEPTED_202);
        return "Building geotiff zip in background.";
    }

    /**
     * Given an Entity, make a human-readable name for the entity composed of its user-supplied name as well as
     * the most rapidly changing digits of its ID to disambiguate in case multiple entities have the same name.
     * It is also possible to find the exact entity in many web UI fields using this suffix of its ID.
     */
    private static String humanNameForEntity (Model entity) {
        // Most or all IDs encountered are MongoDB ObjectIDs. The first four and middle five bytes are slow-changing
        // and would not disambiguate between data sets. Only the 3-byte counter at the end will be sure to change.
        // See https://www.mongodb.com/docs/manual/reference/method/ObjectId/
        final String id = entity._id;
        checkArgument(id.length() > 6, "ID had too few characters.");
        String shortId = id.substring(id.length() - 6, id.length());
        String humanName = "%s_%s".formatted(filenameCleanString(entity.name), shortId);
        return humanName;
    }

    /** Fetch destination OpportunityDataset from database, followed by a check that it was present. */
    private static OpportunityDataset getDestinations (String destinationPointSetId, UserPermissions userPermissions) {
        OpportunityDataset opportunityDataset =
                Persistence.opportunityDatasets.findByIdIfPermitted(destinationPointSetId, userPermissions);
        checkNotNull(opportunityDataset, "Opportunity dataset could not be found in database.");
        return opportunityDataset;
    }

    /** Fetch RegionalAnalysis from database by ID, followed by a check that it was present and not deleted. */
    private static RegionalAnalysis getAnalysis (String analysisId, UserPermissions userPermissions) {
        RegionalAnalysis analysis = Persistence.regionalAnalyses.findPermitted(
                QueryBuilder.start("_id").is(analysisId).get(),
                DBProjection.exclude("request.scenario.modifications"),
                userPermissions
        ).iterator().next();
        if (analysis == null || analysis.deleted) {
            throw AnalysisServerException.notFound("The specified regional analysis is unknown or has been deleted.");
        }
        return analysis;
    }

    /** Extract a particular percentile and cutoff of a regional analysis in one of several different raster formats. */
    private UrlWithHumanName getRegionalResults (Request req, Response res) throws IOException {
        // It is possible that regional analysis is complete, but UI is trying to fetch gridded results when there
        // aren't any (only CSV, because origins are freeform). How should we determine whether this analysis is
        // expected to have no gridded results and cleanly return a 404?
        final String regionalAnalysisId = req.params("_id");
        FileStorageFormat format = FileStorageFormat.valueOf(req.params("format").toUpperCase());
        if (!List.of(GRID, PNG, GEOTIFF).contains(format)) {
            throw AnalysisServerException.badRequest("Parameter 'format' must be one of [grid, png, geotiff].");
        }
        final UserPermissions userPermissions = UserPermissions.from(req);
        RegionalAnalysis analysis = getAnalysis(regionalAnalysisId, userPermissions);
        GridResultType gridResultType = determineGridResultType(analysis);
        // The threshold parameter holds the value in minutes, not the position in the array of thresholds.
        int threshold = getAndValidateIntParameter(req, "threshold", getValidThresholds(analysis));
        int percentile = getAndValidateIntParameter(req, "percentile", analysis.travelTimePercentiles);
        String destinationPointSetId = getAndValidateStringParameter(
              req, "destinationPointSetId", analysis.destinationPointSetIds);
        // We started implementing the ability to retrieve and display partially completed analyses.
        // We eventually decided these should not be available here at the same endpoint as complete, immutable results.
        if (broker.findJob(regionalAnalysisId) != null) {
            throw AnalysisServerException.notFound("Analysis is incomplete, no results file is available.");
        }
        // Significant overhead here: UI contacts backend, backend calls S3, backend responds to UI, UI contacts S3.
        OpportunityDataset destinations = getDestinations(destinationPointSetId, userPermissions);
        HumanKey gridKey = getSingleCutoffGrid(analysis, destinations, threshold, percentile, gridResultType, format);
        res.type(APPLICATION_JSON.asString());
        return fileStorage.getJsonUrl(gridKey.storageKey, gridKey.humanName);
    }

    private int[] getValidThresholds (RegionalAnalysis analysis) {
        return switch (determineGridResultType(analysis)) {
            case ACCESS -> analysis.cutoffsMinutes;
            case DUAL_ACCESS -> analysis.request.dualAccessThresholds;
        };
    }

    // This assumes each set of regional analysis results has only primal or dual access, not both.
    // TODO handle regional analyses that include both regular accessibility and dual access results.
    private GridResultType determineGridResultType (RegionalAnalysis analysis) {
        return analysis.request.includeTemporalDensity ? GridResultType.DUAL_ACCESS : GridResultType.ACCESS;
    }

    /// Get the value for a given query parameter name, check that it's non-null and can be parsed
    /// as an integer, and check that the value is present in an array of valid values.
    private int getAndValidateIntParameter (Request req, String parameterName, int[] allowedValues) {
        int value = getIntQueryParameter(req, parameterName);
        checkState(allowedValues != null && allowedValues.length > 0, "Lacking values for " + parameterName);
        checkArgument(Ints.contains(allowedValues, value), "Parameter '%s' must be one of: %s",
              parameterName, Arrays.toString(allowedValues));
        return value;
    }

    /// Should behave identically to getAndValidateIntParameter, but for Strings.
    private String getAndValidateStringParameter (Request req, String parameterName, String[] allowedValues) {
        checkState(allowedValues != null && allowedValues.length > 0, "Lacking values for " + parameterName);
        String value = req.queryParams(parameterName);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("Must provide query parameter " + parameterName);
        }
        checkArgument(List.of(allowedValues).contains(value), "Parameter '%s' must be one of: %s",
              parameterName, Arrays.toString(allowedValues));
        return value;
    }

    private Object getCsvResults (Request req, Response res) {
        final String regionalAnalysisId = req.params("_id");
        final CsvResultType resultType = CsvResultType.valueOf(req.params("resultType").toUpperCase());
        // If the resultType parameter received on the API is unrecognized, valueOf throws IllegalArgumentException

        RegionalAnalysis analysis = Persistence.regionalAnalyses.findPermitted(
                QueryBuilder.start("_id").is(regionalAnalysisId).get(),
                DBProjection.exclude("request.scenario.modifications"),
                UserPermissions.from(req)
        ).iterator().next();

        if (analysis == null || analysis.deleted) {
            throw AnalysisServerException.notFound("The specified analysis is unknown, incomplete, or deleted.");
        }

        String storageKey = analysis.resultStorage.get(resultType);
        if (storageKey == null) {
            throw AnalysisServerException.notFound("This regional analysis does not contain CSV results of type " + resultType);
        }

        FileStorageKey fileStorageKey = new FileStorageKey(RESULTS, storageKey);

        // TODO handle JSON with human name on UI side
        // res.type(APPLICATION_JSON.asString());
        // return fileStorage.getJsonUrl(fileStorageKey, analysis.name, resultType + ".csv");
        res.type(TEXT_HTML.asString());
        return fileStorage.getURL(fileStorageKey);
    }

    /**
     * Deserialize a description of a new regional analysis (an AnalysisRequest object) POSTed as JSON over the HTTP API.
     * Derive an internal RegionalAnalysis object, which is enqueued in the broker and also returned to the caller
     * in the body of the HTTP response.
     */
    private RegionalAnalysis createRegionalAnalysis (Request req, Response res) throws IOException {
        final UserPermissions userPermissions = UserPermissions.from(req);

        AnalysisRequest analysisRequest = JsonUtil.objectMapper.readValue(req.body(), AnalysisRequest.class);

        // If the UI has requested creation of a "static site", set all the necessary switches on the requests
        // that will go to the worker: break travel time down into waiting, riding, and walking, record paths to
        // destinations, and save results on S3.
        if (analysisRequest.name.contains("STATIC_SITE")) {
            // Hidden feature: allows us to run static sites experimentally without exposing a checkbox to all users.
            analysisRequest.makeTauiSite = true;
        }

        if (analysisRequest.name.contains("MULTI_CUTOFF")) {
            // Hidden feature: allows us to test multiple cutoffs and percentiles without modifying UI.
            // These arrays could also be sent in the API payload. Either way, they will override any single cutoff.
            analysisRequest.cutoffsMinutes = DEFAULT_CUTOFFS;
            analysisRequest.percentiles = DEFAULT_REGIONAL_PERCENTILES;
        }

        // Create an internal RegionalTask and RegionalAnalysis from the AnalysisRequest sent by the client.
        // TODO now this is setting cutoffs and percentiles in the regional (template) task.
        //   why is some stuff set in this populate method, and other things set here in the caller?
        RegionalTask task = new RegionalTask();
        analysisRequest.populateTask(task, userPermissions);

        // Set the destination PointSets, which are required for all non-Taui regional requests.
        if (!analysisRequest.makeTauiSite) {
            checkNotNull(analysisRequest.destinationPointSetIds);
            checkState(analysisRequest.destinationPointSetIds.length > 0,
                "At least one destination pointset ID must be supplied.");
            int nPointSets = analysisRequest.destinationPointSetIds.length;
            task.destinationPointSetKeys = new String[nPointSets];
            List<OpportunityDataset> opportunityDatasets = new ArrayList<>();
            for (int i = 0; i < nPointSets; i++) {
                String destinationPointSetId = analysisRequest.destinationPointSetIds[i];
                OpportunityDataset opportunityDataset = Persistence.opportunityDatasets.findByIdIfPermitted(
                        destinationPointSetId,
                        userPermissions
                );
                checkNotNull(opportunityDataset, "Opportunity dataset could not be found in database.");
                opportunityDatasets.add(opportunityDataset);
                task.destinationPointSetKeys[i] = opportunityDataset.storageLocation();
            }

            // Check that we have either a single freeform pointset, or only gridded pointsets at indentical zooms.
            // The worker will perform equivalent checks via the GridTransformWrapper constructor,
            // WebMercatorExtents.expandToInclude and WebMercatorExtents.forPointsets. Potential to share code.
            for (OpportunityDataset dataset : opportunityDatasets) {
                if (dataset.format == FileStorageFormat.FREEFORM) {
                    checkArgument(
                        nPointSets == 1,
                        "If a freeform destination PointSet is specified, it must be the only one."
                    );
                } else {
                    checkArgument(
                        dataset.zoom == opportunityDatasets.get(0).zoom,
                        "If multiple grids are specified as destinations, they must have identical resolutions (web mercator zoom levels)."
                    );
                }
            }
            // Also do a preflight validation of the cutoffs and percentiles arrays for all non-TAUI regional tasks.
            task.validateCutoffsMinutes();
            task.validatePercentiles();
        }

        // Set the origin pointset key if an ID is specified. Currently this will always be a freeform pointset.
        // Also load this freeform origin pointset instance itself, so broker can see point coordinates, ids etc.
        if (analysisRequest.originPointSetId != null) {
            task.originPointSetKey = Persistence.opportunityDatasets
                    .findByIdIfPermitted(analysisRequest.originPointSetId, userPermissions).storageLocation();
            task.originPointSet = PointSetCache.readFreeFormFromFileStore(task.originPointSetKey);
        }

        task.oneToOne = analysisRequest.oneToOne;
        task.recordTimes = analysisRequest.recordTimes;
        // For now, we support calculating paths in regional analyses only for freeform origins.
        task.includePathResults = analysisRequest.originPointSetId != null && analysisRequest.recordPaths;
        task.recordAccessibility = analysisRequest.recordAccessibility;

        // Making a Taui site implies writing static travel time and path files per origin, but not accessibility.
        if (analysisRequest.makeTauiSite) {
            task.makeTauiSite = true;
            task.recordAccessibility = false;
        }

        // If our destinations are freeform, pre-load the destination pointset on the backend.
        // This allows MultiOriginAssembler to know the number of points, and in one-to-one mode to look up their IDs.
        // Initialization order is important here: task fields makeTauiSite and destinationPointSetKeys must already be
        // set above.
        if (!task.makeTauiSite && task.destinationPointSetKeys[0].endsWith(FileStorageFormat.FREEFORM.extension)) {
            checkArgument(task.destinationPointSetKeys.length == 1);
            task.destinationPointSets = new PointSet[] {
                    PointSetCache.readFreeFormFromFileStore(task.destinationPointSetKeys[0])
            };
        }
        if (task.recordTimes) {
            checkArgument(
                task.destinationPointSets != null &&
                task.destinationPointSets.length == 1 &&
                task.destinationPointSets[0] instanceof FreeFormPointSet,
                "recordTimes can only be used with a single destination pointset, which must be freeform (non-grid)."
            );
        }
        checkCsvResultSize(task);
        if (task.includeTemporalDensity) {
            task.validateDualAccessThresholds();

            checkArgument(
                    SemVer.gte(task.workerVersion, "v7.4"),
                    "Dual access results require a minimum worker version of v7.4"
            );
        }

        // TODO remove duplicate fields from RegionalAnalysis that are already in the nested task.
        // The RegionalAnalysis should just be a minimal wrapper around the template task, adding the origin point set.
        // The RegionalAnalysis object contains a reference to the worker task itself.
        // In fact, there are three separate classes all containing almost the same info:
        // AnalysisRequest (from UI to backend), RegionalTask (template sent to worker), RegionalAnalysis (in Mongo).
        // And for regional analyses, two instances of the worker task: the one with the scenario, and the templateTask.
        RegionalAnalysis regionalAnalysis = new RegionalAnalysis();
        regionalAnalysis.request = task;
        regionalAnalysis.height = task.height;
        regionalAnalysis.north = task.north;
        regionalAnalysis.west = task.west;
        regionalAnalysis.width = task.width;

        regionalAnalysis.accessGroup = userPermissions.accessGroup;
        regionalAnalysis.bundleId = analysisRequest.bundleId;
        regionalAnalysis.createdBy = userPermissions.email;
        regionalAnalysis.destinationPointSetIds = analysisRequest.destinationPointSetIds;
        regionalAnalysis.name = analysisRequest.name;
        regionalAnalysis.projectId = analysisRequest.projectId;
        regionalAnalysis.regionId = analysisRequest.regionId;
        regionalAnalysis.scenarioId = analysisRequest.scenarioId;
        regionalAnalysis.workerVersion = analysisRequest.workerVersion;
        regionalAnalysis.zoom = task.zoom;

        // Store the full array of multiple cutoffs.
        checkNotNull(analysisRequest.cutoffsMinutes);
        checkArgument(analysisRequest.cutoffsMinutes.length > 0);
        regionalAnalysis.cutoffsMinutes = analysisRequest.cutoffsMinutes;

        // Same process as for cutoffsMinutes, but for percentiles.
        checkNotNull(analysisRequest.percentiles);
        checkArgument(analysisRequest.percentiles.length > 0);
        regionalAnalysis.travelTimePercentiles = analysisRequest.percentiles;

        // Persist this newly created RegionalAnalysis to Mongo.
        // This assigns it creation/update time stamps and an ID, which is needed to name any output CSV files.
        regionalAnalysis = Persistence.regionalAnalyses.create(regionalAnalysis);

        // Register the regional job with the broker, which will distribute individual tasks to workers and track progress.
        broker.enqueueTasksForRegionalJob(regionalAnalysis);

        // Flush to the database any information added to the RegionalAnalysis object when it was enqueued.
        // This includes the paths of any CSV files that will be produced by this analysis.
        // TODO verify whether there is a reason to use regionalAnalyses.modifyWithoutUpdatingLock() or put().
        Persistence.regionalAnalyses.modifiyWithoutUpdatingLock(regionalAnalysis);

        return regionalAnalysis;
    }

    /// Rejects a regional analysis whose CSV results would be too large. Travel time and path results have rows for
    /// every origin-destination pair, so they are limited by the number of destinations and the number of
    /// pairs. This is checked before the regional analysis is saved to the database and before workers are
    /// requested. It applies only to freeform destinations, which must already be loaded into the task.
    private static void checkCsvResultSize (RegionalTask task) {
        if (task.makeTauiSite || !task.destinationPointSetKeys[0].endsWith(FileStorageFormat.FREEFORM.extension)) {
            return;
        }
        int nDestinations = task.destinationPointSets[0].featureCount();
        int nOrigins = Job.nOrigins(task);
        // The product is computed as a long because it can exceed the range of an int.
        long nODPairs = task.oneToOne ? nOrigins : (long) nOrigins * nDestinations;
        if (task.recordTimes &&
            (nDestinations > MAX_FREEFORM_DESTINATIONS || nODPairs > MAX_FREEFORM_OD_PAIRS)) {
            throw AnalysisServerException.badRequest(String.format(
                "Travel time results limited to %d destinations and %d origin-destination pairs.",
                MAX_FREEFORM_DESTINATIONS, MAX_FREEFORM_OD_PAIRS
            ));
        }
        if (task.includePathResults &&
            (nDestinations > PathResult.MAX_PATH_DESTINATIONS || nODPairs > MAX_PATH_OD_PAIRS)) {
            throw AnalysisServerException.badRequest(String.format(
                "Path results limited to %d destinations and %d origin-destination pairs.",
                PathResult.MAX_PATH_DESTINATIONS, MAX_PATH_OD_PAIRS
            ));
        }
    }

    /// Deprecated because the UI does not call this endpoint. The UI updates regional analysis
    /// records in the database itself. This method used to replace the whole stored record with
    /// the one in the request body. If that record contained the modifications of its scenario,
    /// they were parsed into R5 modification objects and written back to the database in whatever
    /// form those objects serialize to, which is not guaranteed to match what was stored. A
    /// modification that cannot be written back, such as one with inline polygons, would have made
    /// the update fail.
    ///
    /// This endpoint now refuses every request and logs an error, so that we will notice any
    /// remaining use before removing it. It used to parse the request body as a RegionalAnalysis
    /// and pass it to Persistence.regionalAnalyses.updateByUserIfPermitted.
    @Deprecated
    private RegionalAnalysis updateRegionalAnalysis (Request request, Response response) {
        LOG.error("Deprecated endpoint called: PUT /api/regional/{}", request.params("_id"));
        throw AnalysisServerException.badRequest(
            "Updating a regional analysis through the backend is deprecated and has been disabled.");
    }

    /**
     * Return a JSON-wrapped URL for the file in FileStorage containing the JSON representation of the scenario for
     * the given regional analysis.
     */
    private UrlWithHumanName getScenarioJsonUrl (Request request, Response response) {
        RegionalAnalysis regionalAnalysis = Persistence.regionalAnalyses.findByIdIfPermitted(
                request.params("_id"),
                DBProjection.exclude("request.scenario.modifications"),
                UserPermissions.from(request)
        );
        // In the persisted objects, regionalAnalysis.scenarioId seems to be null. Get it from the embedded request.
        final String networkId = regionalAnalysis.bundleId;
        final String scenarioId = regionalAnalysis.request.scenarioId;
        checkNotNull(networkId, "RegionalAnalysis did not contain a network ID.");
        checkNotNull(scenarioId, "RegionalAnalysis did not contain an embedded request with scenario ID.");
        FileStorageKey scenarioKey = new FileStorageKey(BUNDLES, getScenarioFilename(regionalAnalysis.bundleId, scenarioId));
        response.type(APPLICATION_JSON.asString());
        return fileStorage.getJsonUrl(scenarioKey, regionalAnalysis.name, "scenario.json");
    }

    @Override
    public void registerEndpoints (spark.Service sparkService) {
        sparkService.path("/api/region", () -> {
            sparkService.get("/:regionId/regional", this::getRegionalAnalysesForRegion, toJson);
            sparkService.get("/:regionId/regional/running", this::getRunningAnalyses, toJson);
        });
        sparkService.path("/api/regional", () -> {
            sparkService.get("/:_id", this::getRegionalAnalysis);
            sparkService.get("/:_id/all", this::getAllRegionalResults, toJson);
            sparkService.get("/:_id/grid/:format", this::getRegionalResults, toJson);
            sparkService.get("/:_id/csv/:resultType", this::getCsvResults);
            sparkService.get("/:_id/scenarioJsonUrl", this::getScenarioJsonUrl, toJson);
            sparkService.delete("/:_id", this::deleteRegionalAnalysis, toJson);
            sparkService.post("", this::createRegionalAnalysis, toJson);
            sparkService.put("/:_id", this::updateRegionalAnalysis, toJson);
        });
    }

}
