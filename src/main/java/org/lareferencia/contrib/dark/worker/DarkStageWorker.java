package org.lareferencia.contrib.dark.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lareferencia.contrib.dark.client.ARKResponse;
import org.lareferencia.contrib.dark.client.DarkMinterClient;
import org.lareferencia.contrib.dark.client.DarkMinterClientException;
import org.lareferencia.contrib.dark.client.DarkRemoteState;
import org.lareferencia.contrib.dark.client.ReserveBatchResponse;
import org.lareferencia.contrib.dark.client.ReservationDeferred;
import org.lareferencia.contrib.dark.client.StageArkRequest;
import org.lareferencia.contrib.dark.domain.DarkTrackingRecord;
import org.lareferencia.contrib.dark.domain.DarkTrackingRecordId;
import org.lareferencia.contrib.dark.domain.DarkTrackingState;
import org.lareferencia.contrib.dark.repositories.DarkTrackingRepository;
import org.lareferencia.contrib.dark.services.DarkErrorCodec;
import org.lareferencia.contrib.dark.services.DarkAttemptTracking;
import org.lareferencia.contrib.dark.services.DarkNetworkSettingsResolver;
import org.lareferencia.contrib.dark.services.DarkStagePayloadService;
import org.lareferencia.contrib.dark.services.DarkProperties;
import org.lareferencia.core.metadata.IMetadataStore;
import org.lareferencia.core.metadata.ISnapshotStore;
import org.lareferencia.core.metadata.SnapshotMetadata;
import org.lareferencia.core.domain.Network;
import org.lareferencia.core.repository.catalog.CatalogDatabaseManager;
import org.lareferencia.core.repository.catalog.OAIRecord;
import org.lareferencia.core.service.management.SnapshotLogService;
import org.lareferencia.core.worker.BaseBatchWorker;
import org.lareferencia.core.worker.NetworkRunningContext;
import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

public class DarkStageWorker extends BaseBatchWorker<OAIRecord, NetworkRunningContext> {

    private static final Logger logger = LogManager.getLogger(DarkStageWorker.class);
    private static final ObjectWriter HASH_WRITER = new ObjectMapper().writer()
            .with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private static final int SYSTEMIC_PREPARATION_MIN_RECORDS = 20;
    private static final double SYSTEMIC_PREPARATION_ERROR_RATIO = 0.90d;

    @Autowired
    private ISnapshotStore snapshotStore;

    @Autowired
    private CatalogDatabaseManager catalogDatabaseManager;

    @Autowired
    private IMetadataStore metadataStore;

    @Autowired
    private DarkProperties darkProperties;


    @Autowired
    private DarkTrackingRepository darkTrackingRepository;

    @Autowired
    private DarkMinterClient darkMinterClient;

    @Autowired
    private DarkNetworkSettingsResolver darkNetworkSettingsResolver;

    @Autowired
    private SnapshotLogService snapshotLogService;

    @Autowired
    private DarkStagePayloadService payloads;

    private DarkStagePayloadService.Profile l1Profile;

    private final DarkErrorCodec darkErrorCodec = new DarkErrorCodec();

    private TransactionTemplate outsidePage;

    @Autowired
    void configureAttemptTransactions(PlatformTransactionManager manager) {
        outsidePage = new TransactionTemplate(manager);
        outsidePage.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
    }

    private SnapshotMetadata snapshotMetadata;
    private String currentArkNaan;
    private String currentSourceMetadataSchema;
    private Map<String, DarkTrackingRecord> pageTracking;
    private int runSkippedBySource;
    private final List<DarkStageCandidate> recordsToReserve = new ArrayList<>();
    private final List<DarkStageCandidate> recordsToStage = new ArrayList<>();
    private int pageProcessed;
    private int pageQueuedForReserve;
    private int pageQueuedForStage;
    private int pageSkippedUnchanged;
    private int pageErrors;
    private int pageStageSuccesses;
    private int pageReserveFailures;
    private int pageStageFailures;
    private int runProcessed;
    private int runQueuedForReserve;
    private int runQueuedForStage;
    private int runSkippedUnchanged;
    private int runErrors;
    private int runStageSuccesses;
    private int runReserveFailures;
    private int runStageFailures;
    private boolean pageHaltedBySystemicError;
    private final Map<String, Integer> pagePreparationErrorSignatures = new HashMap<>();

    @Override
    protected void preRun() {
        darkMinterClient.requireModificationsEnabled();
        validateConfiguration();
        setPageSize(darkProperties.getStagePageSize());
        resetRunCounters();
        currentArkNaan = null;
        currentSourceMetadataSchema = runningContext.getNetwork().getMetadataStoreSchema();

        if (currentSourceMetadataSchema == null || currentSourceMetadataSchema.isBlank()) {
            logError("DARK stage cannot start for network " + runningContext.getNetwork().getAcronym()
                    + ": network.metadataStoreSchema must be configured");
            setPaginator(null);
            stop();
            return;
        }

        try {
            currentArkNaan = darkNetworkSettingsResolver.resolveArkNaan(runningContext.getNetwork());
        } catch (IllegalStateException e) {
            logError("DARK stage cannot start for network " + runningContext.getNetwork().getAcronym() + ": " + e.getMessage());
            setPaginator(null);
            stop();
            return;
        }

        Long snapshotId = runningContext instanceof DarkManualRunningContext manualContext
                ? manualContext.getSourceSnapshotId() : null;
        if (snapshotId == null) snapshotId = snapshotStore.findLastHarvestingSnapshot(runningContext.getNetwork());
        if (snapshotId == null) {
            logWarn("No harvested snapshot found for " + runningContext.getNetwork().getAcronym());
            setPaginator(null);
            stop();
            return;
        }

        snapshotMetadata = snapshotStore.getSnapshotMetadata(snapshotId);
        Long profileId = darkProperties.resolveL1Transformer(runningContext.getNetwork().getId(), currentSourceMetadataSchema);
        l1Profile = payloads.loadProfile(profileId, currentSourceMetadataSchema);
        Package workerPackage = DarkStageWorker.class.getPackage();
        String implementationVersion = workerPackage != null ? workerPackage.getImplementationVersion() : null;
        String codeSource = DarkStageWorker.class.getProtectionDomain() != null
                && DarkStageWorker.class.getProtectionDomain().getCodeSource() != null
                ? DarkStageWorker.class.getProtectionDomain().getCodeSource().getLocation().toString()
                : "unknown";
        logInfo(String.format(
                "DARK stage start | network=%s | snapshot=%s | naan=%s | minter=%s | pageSize=%s | maxPages=%s | batchSize=%s",
                runningContext.getNetwork().getAcronym(),
                snapshotId,
                currentArkNaan,
                darkProperties.getMinter().getBaseUrl(),
                darkProperties.getStagePageSize(),
                darkProperties.getStageMaxPagesPerRun() == 0 ? "all" : darkProperties.getStageMaxPagesPerRun(),
                darkProperties.getReserveBatchSize())
                + " | incremental=" + isIncremental()
                + String.format(" | schema=%s | mapping=%s | build=%s | source=%s",
                currentSourceMetadataSchema,
                profileId == null ? "packaged-" + currentSourceMetadataSchema : "transformer-" + profileId,
                implementationVersion != null ? implementationVersion : "unknown",
                codeSource));
        List<String> selectedOaiIds = runningContext instanceof DarkManualRunningContext manualContext
                ? manualContext.getOaiIds() : List.of();
        CatalogRecordPaginator paginator = new CatalogRecordPaginator(snapshotMetadata, catalogDatabaseManager, selectedOaiIds);
        paginator.setPageSize(getPageSize());
        paginator.setMaxPages(darkProperties.getStageMaxPagesPerRun());
        setPaginator(paginator);
    }

    @Override
    public void prePage() {
        darkTrackingRepository.lockWorkerPage(currentArkNaan);
        pageTracking = null;
        recordsToReserve.clear();
        recordsToStage.clear();
        pageProcessed = 0;
        pageQueuedForReserve = 0;
        pageQueuedForStage = 0;
        pageSkippedUnchanged = 0;
        pageErrors = 0;
        pageStageSuccesses = 0;
        pageReserveFailures = 0;
        pageStageFailures = 0;
        pageHaltedBySystemicError = false;
        pagePreparationErrorSignatures.clear();
    }

    @Override
    protected void preparePageItems(List<OAIRecord> items) {
        var ids = items.stream().map(OAIRecord::getIdentifier).toList();
        pageTracking = new HashMap<>();
        for (var row : darkTrackingRepository.findByIdArkNaanAndIdOaiIdIn(currentArkNaan, ids)) {
            pageTracking.put(row.getOaiId(), row);
        }
    }

    @Override
    public void processItem(OAIRecord record) {
        pageProcessed++;
        runProcessed++;

        // A missing key in a loaded page is a new record, not a reason to query again.
        DarkTrackingRecord existingRecord = pageTracking == null
                ? darkTrackingRepository.findById(trackingId(record.getIdentifier())).orElse(null)
                : pageTracking.get(record.getIdentifier());

        if (!isManualCommand() && existingRecord != null && existingRecord.hasArk()
                && darkErrorCodec.hasUnknownOutcome(existingRecord.getLastError())) {
            logWarn("DARK stage requires an explicit review before resending record " + record.getIdentifier()
                    + " because the previous modification outcome is unknown");
            pageSkippedUnchanged++;
            runSkippedUnchanged++;
            return;
        }

        if (isManualCommand() && (existingRecord == null || !existingRecord.hasArk())) {
            persistError(record.getIdentifier(), null, record.getOriginalMetadataHash(),
                    darkErrorCodec.encode("VALIDATION", "ARK_REQUIRED", "VALIDATE_REMOTE_STATE", null,
                            false, "Manual staging cannot reserve an ARK; reconcile or use the scheduled reservation flow first", Map.of()));
            return;
        }

        if (existingRecord != null && !existingRecord.hasArk()) {
            var pending = darkErrorCodec.readPendingReservation(existingRecord.getLastError());
            if (pending != null && !pending.due(Instant.now(), darkProperties)) return;
        }

        if (isIncremental() && !isManualCommand() && confirmedSourceMatches(record, existingRecord)) {
            pageSkippedUnchanged++;
            runSkippedUnchanged++;
            runSkippedBySource++;
            return;
        }

        DarkStageCandidate candidate;
        try {
            candidate = prepareStageCandidate(record, existingRecord);
        } catch (Exception e) {
            String signature = preparationErrorSignature(e);
            pagePreparationErrorSignatures.merge(signature, 1, Integer::sum);
            logWarn("DARK stage failed preparing record " + record.getIdentifier()
                    + " | sourceHash=" + record.getOriginalMetadataHash()
                    + " | sourceSchema=" + currentSourceMetadataSchema
                    + " | errorType=" + e.getClass().getSimpleName()
                    + " | message=" + safeErrorMessage(e));
            persistError(record.getIdentifier(), null, record.getOriginalMetadataHash(),
                    existingRecord != null && darkErrorCodec.hasUnknownOutcome(existingRecord.getLastError())
                            ? existingRecord.getLastError() : darkErrorCodec.encode(e, "VALIDATE_PAYLOAD"));
            return;
        }

        if (existingRecord == null || !existingRecord.hasArk()) {
            recordsToReserve.add(candidate);
            pageQueuedForReserve++;
            runQueuedForReserve++;
            logger.debug("DARK stage queued record {} for ARK reservation", candidate.getOaiId());
            return;
        }

        // A manual request is an explicit remote-state reconciliation point:
        // even an unchanged local PUBLISHED payload must inspect the minter.
        if (isManualCommand()) {
            recordsToStage.add(candidate);
            pageQueuedForStage++;
            runQueuedForStage++;
            logger.debug("DARK manual stage queued record {} for remote-state preflight", candidate.getOaiId());
            return;
        }

        if (existingRecord.getState() == DarkTrackingState.RESERVED
                || existingRecord.getState() == DarkTrackingState.UPDATE
                || existingRecord.getState() == DarkTrackingState.ERROR) {
            recordsToStage.add(candidate);
            pageQueuedForStage++;
            runQueuedForStage++;
            logger.debug("DARK stage queued record {} for staging using tracked ARK {} in state {}",
                    candidate.getOaiId(), existingRecord.getArk(), existingRecord.getState());
            return;
        }

        if (!existingRecord.samePayload(candidate.getStagePayloadHash())) {
            recordsToStage.add(candidate);
            pageQueuedForStage++;
            runQueuedForStage++;
            logger.debug("DARK stage queued record {} for update on ARK {} because payload changed", candidate.getOaiId(), existingRecord.getArk());
            return;
        }

        // A conversion may produce the same deposit from different source XML.
        if (confirmedDeposit(existingRecord)
                && !Objects.equals(record.getOriginalMetadataHash(), existingRecord.getSourceMetadataHash())) {
            existingRecord.setSourceMetadataHash(record.getOriginalMetadataHash());
            applySourceProvenance(existingRecord);
            darkTrackingRepository.save(existingRecord);
        }
        pageSkippedUnchanged++;
        runSkippedUnchanged++;
        logger.debug("DARK stage skipping record {} because tracking is up to date for ARK {}", candidate.getOaiId(), existingRecord.getArk());
    }

    private boolean confirmedSourceMatches(OAIRecord record, DarkTrackingRecord tracked) {
        String hash = record.getOriginalMetadataHash();
        return tracked != null && confirmedDeposit(tracked)
                && tracked.getSourceNetworkId() != null
                && tracked.getSourceNetworkId().equals(runningContext.getNetwork().getId())
                && hash != null && !hash.isBlank() && hash.equals(tracked.getSourceMetadataHash());
    }

    private boolean confirmedDeposit(DarkTrackingRecord tracked) {
        return tracked.hasArk() && tracked.getLastError() == null && tracked.getLastStagedAt() != null
                && tracked.getStagePayloadHash() != null && !tracked.getStagePayloadHash().isBlank()
                && (tracked.getState() == DarkTrackingState.DRAFT || tracked.getState() == DarkTrackingState.PUBLISHED);
    }

    private DarkStageCandidate prepareStageCandidate(OAIRecord record, DarkTrackingRecord existingRecord) throws Exception {
        String originalMetadata = metadataStore.getMetadata(snapshotMetadata, record.getOriginalMetadataHash());
        StageArkRequest request = payloads.prepare(l1Profile, snapshotMetadata, record, originalMetadata,
                currentSourceMetadataSchema);

        return DarkStageCandidate.builder()
                .oaiId(record.getIdentifier())
                .sourceMetadataHash(record.getOriginalMetadataHash())
                .stagePayloadHash(calculateStagePayloadHash(request))
                .request(request)
                .existingRecord(existingRecord)
                .ark(existingRecord != null ? existingRecord.getArk() : null)
                .build();
    }

    @Override
    public void postPage() {
        boolean systemicPreparationFailure = hasSystemicPreparationFailure();
        if (systemicPreparationFailure) {
            pageHaltedBySystemicError = true;
            recordsToReserve.clear();
            recordsToStage.clear();
            logError("DARK stage stopping network run because preparation errors are systemic"
                    + " | processed=" + pageProcessed
                    + " | errors=" + pageErrors
                    + " | dominantErrorCount=" + dominantPreparationErrorCount());
        } else {
            // Each reply must commit before the next send, even if the surrounding page later rolls back.
            outsidePage.executeWithoutResult(ignored -> {
                reservePendingRecords();
                if (!pageHaltedBySystemicError) stagePendingRecords(recordsToStage);
            });
        }
        logger.debug(String.format(
                "DARK stage page | network=%s | page=%s | processed=%s | reserve=%s | stage=%s | unchanged=%s | succeeded=%s | errors=%s | reserveFailed=%s | stageFailed=%s",
                runningContext.getNetwork().getAcronym(),
                getActualPage(),
                pageProcessed,
                pageQueuedForReserve,
                pageQueuedForStage,
                pageSkippedUnchanged,
                pageStageSuccesses,
                pageErrors,
                pageReserveFailures,
                pageStageFailures));
        if (systemicPreparationFailure) {
            closeSnapshotDataSource();
            stop();
        }
    }

    @Override
    protected void postRun() {
        if (!recordsToReserve.isEmpty() || !recordsToStage.isEmpty()) {
            postPage();
        }
        logInfo(String.format(
                "DARK stage done | network=%s | processed=%s | reserve=%s | stage=%s | unchanged=%s | succeeded=%s | errors=%s | reserveFailed=%s | stageFailed=%s",
                runningContext.getNetwork().getAcronym(),
                runProcessed,
                runQueuedForReserve,
                runQueuedForStage,
                runSkippedUnchanged,
                runStageSuccesses,
                runErrors,
                runReserveFailures,
                runStageFailures) + " | skippedBySource=" + runSkippedBySource);
        if (snapshotMetadata != null) {
            catalogDatabaseManager.closeDataSource(snapshotMetadata.getSnapshotId());
        }
    }

    @Override
    protected boolean shouldSuppressPageExceptionStackTrace(Exception e) {
        return e instanceof DarkMinterClientException;
    }

    @Override
    protected void onPageFailure(Exception e) {
        logError("DARK stage failed on page " + getActualPage() + ": " + e.getMessage());
        if (snapshotMetadata != null) {
            catalogDatabaseManager.closeDataSource(snapshotMetadata.getSnapshotId());
        }
    }

    @Override
    public String getStatus() {
        DarkManualProgress progress = getManualProgress();
        int totalPages = getTotalPages();
        int currentPage = Math.max(0, Math.min(getActualPage(), totalPages));
        int percentage = totalPages <= 0 ? 0 : (int) Math.round((currentPage * 100.0d) / totalPages);
        return "phase=" + progress.phase() + " page=" + currentPage + "/" + totalPages + " (" + percentage
                + "%) processed=" + progress.processed() + " succeeded=" + progress.succeeded() + " skipped="
                + progress.skipped() + " failed=" + progress.failed();
    }

    public DarkManualProgress getManualProgress() {
        return new DarkManualProgress("STAGE", runProcessed, runStageSuccesses, runSkippedUnchanged, runErrors);
    }

    /** The caller owns a page transaction; remote receipts still commit individually in postPage. */
    void retryReservations(Network network, Long snapshotId, String naan, List<String> ids) {
        currentArkNaan = naan;
        setRunningContext(new NetworkRunningContext(network));
        prePage(); // Serialize with regular stage and reconcile before re-reading the tracking rows.
        if (!naan.equals(darkNetworkSettingsResolver.resolveArkNaan(network))) return;
        snapshotMetadata = snapshotStore.getSnapshotMetadata(snapshotId);
        if (snapshotMetadata == null || snapshotMetadata.getNetwork() == null
                || !network.getId().equals(snapshotMetadata.getNetwork().getId())) {
            throw new IllegalStateException("Reservation source snapshot unavailable: " + snapshotId);
        }
        var rows = new HashMap<String, DarkTrackingRecord>();
        for (var row : darkTrackingRepository.findByIdArkNaanAndIdOaiIdIn(naan, ids)) {
            if (!row.hasArk() && row.getState() == DarkTrackingState.ERROR
                    && snapshotId.equals(row.getSourceSnapshotId()) && network.getId().equals(row.getSourceNetworkId()))
                rows.put(row.getOaiId(), row);
        }
        if (rows.isEmpty()) return;
        pageTracking = rows;
        var catalog = CatalogRecordPaginator.readOnly(snapshotMetadata, catalogDatabaseManager, List.copyOf(rows.keySet()));
        catalog.setPageSize(rows.size());
        var records = catalog.nextPage().getContent();
        synchronized (darkProperties) {
            darkMinterClient.requireModificationsEnabled();
            currentSourceMetadataSchema = network.getMetadataStoreSchema();
            l1Profile = payloads.loadProfile(darkProperties.resolveL1Transformer(network.getId(), currentSourceMetadataSchema), currentSourceMetadataSchema);
            for (var record : records) {
                var row = rows.get(record.getIdentifier());
                var pending = darkErrorCodec.readPendingReservation(row.getLastError());
                if (pending != null && pending.due(Instant.now(), darkProperties)
                        && Objects.equals(record.getOriginalMetadataHash(), row.getSourceMetadataHash())) {
                    processItem(record);
                }
            }
            postPage();
        }
    }

    private boolean isManualCommand() {
        return runningContext instanceof DarkManualRunningContext;
    }

    private DarkAttemptTracking.Batch attempt(List<DarkStageCandidate> candidates) {
        var items = candidates.stream().map(candidate -> new DarkAttemptTracking.Item(
                candidate.getOaiId(), candidate.getArk(), candidate.getStagePayloadHash(), candidate.getSourceMetadataHash(),
                candidate.getRequest().getTarget(), runningContext.getNetwork().getId(), snapshotMetadata.getSnapshotId())).toList();
        return new DarkAttemptTracking.Batch(currentArkNaan, items);
    }

    private void reservePendingRecords() {
        if (recordsToReserve.isEmpty()) {
            return;
        }

        for (List<DarkStageCandidate> chunk : chunks(recordsToReserve, darkProperties.getReserveBatchSize())) {
            if (pageHaltedBySystemicError) {
                break;
            }
            logger.debug("DARK stage reserving {} ARKs for network {}",
                    chunk.size(), runningContext.getNetwork().getAcronym());
            ReserveBatchResponse response;
            try {
                response = darkMinterClient.reserveBatch(
                        darkProperties.getAuthorityId(), attempt(chunk));
            } catch (ReservationDeferred deferred) {
                String pending = darkErrorCodec.pendingReservation(deferred);
                for (DarkStageCandidate candidate : chunk) {
                    var previous = candidate.getExistingRecord();
                    // A definite refusal only describes this attempt. Retain any earlier uncertainty.
                    if (previous != null && darkErrorCodec.hasUnknownOutcome(previous.getLastError())) continue;
                    var record = darkTrackingRepository.findById(trackingId(candidate.getOaiId()))
                            .orElseGet(DarkTrackingRecord::new);
                    if (record.hasArk()) continue;
                    record.setArkNaan(currentArkNaan);
                    record.setOaiId(candidate.getOaiId());
                    record.setSourceMetadataHash(candidate.getSourceMetadataHash());
                    applySourceProvenance(record);
                    record.setState(DarkTrackingState.ERROR);
                    record.setLastError(pending);
                    darkTrackingRepository.save(record);
                }
                logWarn("DARK reservation deferred | records=" + chunk.size() + " | retryAt=" + deferred.getRetryAt());
                continue;
            } catch (DarkMinterClientException e) {
                for (DarkStageCandidate candidate : chunk) {
                    persistReservationError(candidate, candidate.getOaiId(), darkErrorCodec.encode(e, "RESERVE"));
                }
                handleReservationMinterFailure(e);
                break;
            }
            validateReserveResponse(response);
            Map<String, ARKResponse> resultsByItemId = new HashMap<>();
            for (ARKResponse result : response.getResults()) {
                if (result != null && result.getClientItemId() != null) {
                    resultsByItemId.put(result.getClientItemId(), result);
                }
            }

            Set<String> erroredItemIds = new HashSet<>();
            for (ReserveBatchResponse.BatchError error : response.getErrors()) {
                if (error == null || error.getClientItemId() == null || error.getClientItemId().isBlank()) {
                    continue;
                }
                if (!erroredItemIds.add(error.getClientItemId())) {
                    continue;
                }
                logWarn("DARK stage reservation error for record " + error.getClientItemId() + ": " + error.getError());
                DarkStageCandidate failedCandidate = findCandidate(chunk, error.getClientItemId());
                if (failedCandidate == null) continue;
                persistReservationError(failedCandidate, error.getClientItemId(),
                        darkErrorCodec.encode("REMOTE_PERMANENT", "RESERVATION_FAILED", "RESERVE", null,
                                false, error.getError(), Map.of()));
            }

            failOnSystemicReservationFailure(response, chunk.size());
            List<DarkStageCandidate> reservedCandidates = new ArrayList<>();
            for (DarkStageCandidate candidate : chunk) {
                ARKResponse result = resultsByItemId.get(candidate.getOaiId());
                if (result == null) {
                    if (erroredItemIds.contains(candidate.getOaiId())) {
                        continue;
                    }
                    logWarn("DARK stage reservation returned no ARK for record " + candidate.getOaiId());
                    persistReservationError(candidate, candidate.getOaiId(),
                            darkErrorCodec.encode("REMOTE_TRANSIENT", DarkMinterClientException.MODIFICATION_OUTCOME_UNKNOWN, "RESERVE", null,
                                    false, "ARK reservation did not return a result for the record", Map.of()));
                    continue;
                }
                if (result.getArk() == null || result.getArk().isBlank()) {
                    persistReservationError(candidate, candidate.getOaiId(),
                            darkErrorCodec.encode("REMOTE_TRANSIENT", DarkMinterClientException.MODIFICATION_OUTCOME_UNKNOWN, "RESERVE", null,
                                    false, "ARK reservation returned a blank ARK", Map.of()));
                    continue;
                }
                DarkStageCandidate reservedCandidate = candidate.withArk(result.getArk());
                persistReserved(reservedCandidate);
                logger.debug("DARK stage reserved ARK {} for record {}", result.getArk(), candidate.getOaiId());
                reservedCandidates.add(reservedCandidate);
            }

            stagePendingRecords(reservedCandidates);
            if (pageHaltedBySystemicError) {
                break;
            }
        }
        recordsToReserve.clear();
    }

    private void handleReservationMinterFailure(DarkMinterClientException e) {
        if (e.isRetryable()) {
            logError("DARK stage stopping because dARK minter returned a retryable error while reserving ARKs"
                    + " | errorCode=" + e.getErrorCode() + ": " + e.getMessage());
            pageHaltedBySystemicError = true;
            stop();
            return;
        }

        logError("DARK stage stopping because dARK minter returned a non-retryable error while reserving ARKs"
                + " | errorCode=" + e.getErrorCode() + ": " + e.getMessage());
        throw e;
    }

    private void failOnSystemicReservationFailure(ReserveBatchResponse response, int requestedCount) {
        if (response.getErrors() == null || response.getErrors().isEmpty()) {
            return;
        }

        int resultCount = response.getResults() == null ? 0 : response.getResults().size();
        if (resultCount > 0 || response.getErrors().size() < requestedCount) {
            return;
        }

        Optional<String> systemicError = response.getErrors().stream()
                .map(ReserveBatchResponse.BatchError::getError)
                .filter(DarkMinterClientException::isSystemicMessage)
                .findFirst();

        if (systemicError.isPresent()) {
            throw new DarkMinterClientException(
                    500,
                    "BATCH_RESERVATION_FAILED",
                    true,
                    "dARK minter reservation batch failed before allocating ARKs: " + systemicError.get());
        }
    }

    private void stagePendingRecords(List<DarkStageCandidate> candidates) {
        if (candidates.isEmpty()) {
            return;
        }

        logger.debug("DARK stage staging {} records for network {}",
                candidates.size(), runningContext.getNetwork().getAcronym());
        for (DarkStageCandidate candidate : candidates) {
            String ark = candidate.getArk();
            boolean stageSubmitted = false;
            try {
                if ((isManualCommand() || "dark2".equals(darkProperties.getMinter().getAuthentication().getMode()))
                        && !manualStageAllowed(candidate)) {
                    continue;
                }
                logger.debug("DARK stage sending metadata for record {} to ARK {}", candidate.getOaiId(), ark);
                ARKResponse response = darkMinterClient.stageArk(ark, candidate.getRequest(), attempt(List.of(candidate)));
                stageSubmitted = true;
                validateStageResponse(candidate, response);
                persistSuccess(candidate, response);
            } catch (DarkMinterClientException e) {
                if (stageSubmitted) {
                    e = new DarkMinterClientException(e.getStatusCode(), DarkMinterClientException.MODIFICATION_OUTCOME_UNKNOWN,
                            true, "Minter response could not confirm the submitted stage; reconcile before resending");
                }
                var previous = candidate.getExistingRecord();
                String stageError = previous != null && darkErrorCodec.hasUnknownOutcome(previous.getLastError())
                        ? previous.getLastError() : darkErrorCodec.encode(e, "STAGE");
                if (e.isRetryable()) {
                    logError("DARK stage stopping because dARK minter returned a retryable error while staging record "
                            + candidate.getOaiId() + " | errorCode=" + e.getErrorCode() + ": " + e.getMessage());
                    persistRetryableStageFailure(candidate, stageError);
                    pageHaltedBySystemicError = true;
                    stop();
                    return;
                }
                if (e.isSystemic()) {
                    logError("DARK stage stopping because dARK minter returned a non-retryable systemic error while staging record "
                            + candidate.getOaiId() + " | errorCode=" + e.getErrorCode() + ": " + e.getMessage());
                    persistRetryableStageFailure(candidate, stageError);
                    pageHaltedBySystemicError = true;
                    stop();
                    return;
                }
                if (candidate.getExistingRecord() == null || !candidate.getExistingRecord().hasArk()) {
                    logWarn("DARK stage failed after reserving ARK " + ark + " for record " + candidate.getOaiId() + ": " + e.getMessage());
                    persistReservedFailure(candidate, stageError);
                } else {
                    logWarn("DARK stage failed updating ARK " + ark + " for record " + candidate.getOaiId() + ": " + e.getMessage());
                    persistError(candidate.getOaiId(), ark, candidate.getSourceMetadataHash(),
                            stageError);
                }
            }
        }
        candidates.clear();
    }

    /**
     * A selected manual action follows the minter's current state, rather than
     * trusting a possibly stale tracking row. DRAFT and UPDATE must be
     * reconciled before an operator can stage them again.
     */
    private boolean manualStageAllowed(DarkStageCandidate candidate) {
        ARKResponse remote = darkMinterClient.getArk(candidate.getArk());
        if (remote == null || remote.getState() == null)
            throw new DarkMinterClientException(502, "INVALID_READ_RESPONSE", true, "Minter preflight response is missing state");
        DarkRemoteState remoteState = remote.getState();
        if (remoteState == DarkRemoteState.RESERVED || remoteState == DarkRemoteState.PUBLISHED) {
            return true;
        }

        DarkTrackingRecord record = darkTrackingRepository.findById(trackingId(candidate.getOaiId()))
                .orElseGet(DarkTrackingRecord::new);
        record.setArkNaan(currentArkNaan);
        record.setOaiId(candidate.getOaiId());
        record.setArk(candidate.getArk());
        applySourceProvenance(record);
        record.setState(remoteState.toTrackingState());
        record.setLastReconciledAt(LocalDateTime.now());
        if (remoteState == DarkRemoteState.DRAFT || remoteState == DarkRemoteState.UPDATE) {
            if (!darkErrorCodec.hasUnknownOutcome(record.getLastError()))
                record.setLastError(darkErrorCodec.encode("CONFLICT", "PENDING_RECONCILIATION", "READ_REMOTE_STATE", null,
                        false, "Remote ARK state requires reconciliation before staging", Map.of("remoteState", remoteState.name())));
            darkTrackingRepository.save(record);
            pageSkippedUnchanged++;
            runSkippedUnchanged++;
            return false;
        }

        if (!darkErrorCodec.hasUnknownOutcome(record.getLastError())) {
            record.setLastError(darkErrorCodec.encode("CONFLICT", "REMOTE_TOMBSTONE", "READ_REMOTE_STATE", null,
                    false, "Remote ARK is tombstoned and cannot be staged", Map.of("remoteState", remoteState.name())));
        }
        darkTrackingRepository.save(record);
        pageErrors++;
        runErrors++;
        return false;
    }

    private void persistReserved(DarkStageCandidate candidate) {
        DarkTrackingRecord record = darkTrackingRepository.findById(trackingId(candidate.getOaiId()))
                .orElseGet(DarkTrackingRecord::new);
        record.setArkNaan(currentArkNaan);
        record.setOaiId(candidate.getOaiId());
        record.setArk(candidate.getArk());
        record.setSourceMetadataHash(candidate.getSourceMetadataHash());
        record.setTargetUrl(candidate.getRequest().getTarget());
        record.setState(DarkTrackingState.RESERVED);
        record.setLastError(null);
        darkTrackingRepository.save(record);
    }

    private void persistSuccess(DarkStageCandidate candidate, ARKResponse response) {
        DarkTrackingRecord record = darkTrackingRepository.findById(trackingId(candidate.getOaiId()))
                .orElseGet(DarkTrackingRecord::new);
        record.setArkNaan(currentArkNaan);
        record.setOaiId(candidate.getOaiId());
        record.setArk(response.getArk());
        applySourceProvenance(record);
        record.setSourceMetadataHash(candidate.getSourceMetadataHash());
        record.setStagePayloadHash(candidate.getStagePayloadHash());
        record.setTargetUrl(candidate.getRequest().getTarget());
        record.setState(response.getState().toTrackingState());
        record.setLastError(null);
        record.setLastStagedAt(LocalDateTime.now());
        if (response.getState() == DarkRemoteState.PUBLISHED) {
            record.setPublishedAt(LocalDateTime.now());
        }
        darkTrackingRepository.save(record);
        pageStageSuccesses++;
        runStageSuccesses++;
        logger.debug("DARK stage stored tracking for record {} with ARK {} in state={}",
                candidate.getOaiId(),
                response.getArk(),
                record.getState().getValue());
    }

    private void persistReservedFailure(DarkStageCandidate candidate, String error) {
        DarkTrackingRecord record = darkTrackingRepository.findById(trackingId(candidate.getOaiId()))
                .orElseGet(DarkTrackingRecord::new);
        record.setArkNaan(currentArkNaan);
        record.setOaiId(candidate.getOaiId());
        record.setArk(candidate.getArk());
        applySourceProvenance(record);
        record.setSourceMetadataHash(candidate.getSourceMetadataHash());
        record.setTargetUrl(candidate.getRequest().getTarget());
        record.setState(DarkTrackingState.ERROR);
        record.setLastError(error);
        darkTrackingRepository.save(record);
        pageReserveFailures++;
        runReserveFailures++;
    }

    private void persistRetryableStageFailure(DarkStageCandidate candidate, String error) {
        DarkTrackingRecord record = darkTrackingRepository.findById(trackingId(candidate.getOaiId()))
                .orElseGet(DarkTrackingRecord::new);
        record.setArkNaan(currentArkNaan);
        record.setOaiId(candidate.getOaiId());
        record.setArk(candidate.getArk());
        applySourceProvenance(record);
        record.setSourceMetadataHash(candidate.getSourceMetadataHash());
        record.setTargetUrl(candidate.getRequest().getTarget());
        record.setState(retryableFailureState(candidate));
        record.setLastError(error);
        darkTrackingRepository.save(record);
        pageStageFailures++;
        runStageFailures++;
    }

    private DarkTrackingState retryableFailureState(DarkStageCandidate candidate) {
        DarkTrackingRecord existingRecord = candidate.getExistingRecord();
        if (existingRecord == null || !existingRecord.hasArk() || existingRecord.getState() == DarkTrackingState.RESERVED) {
            return DarkTrackingState.RESERVED;
        }
        if (existingRecord.getState() == DarkTrackingState.ERROR) {
            return DarkTrackingState.ERROR;
        }
        return DarkTrackingState.UPDATE;
    }

    private void persistError(String oaiId, String ark, String sourceMetadataHash, String error) {
        DarkTrackingRecord record = darkTrackingRepository.findById(trackingId(oaiId))
                .orElseGet(DarkTrackingRecord::new);
        record.setArkNaan(currentArkNaan);
        record.setOaiId(oaiId);
        record.setArk(ark != null ? ark : record.getArk());
        applySourceProvenance(record);
        record.setSourceMetadataHash(sourceMetadataHash != null ? sourceMetadataHash : record.getSourceMetadataHash());
        record.setState(DarkTrackingState.ERROR);
        record.setLastError(error);
        darkTrackingRepository.save(record);
        pageErrors++;
        runErrors++;
        if (ark != null) {
            pageStageFailures++;
            runStageFailures++;
        }
    }

    private void persistReservationError(DarkStageCandidate candidate, String oaiId, String error) {
        persistError(oaiId, null, candidate != null ? candidate.getSourceMetadataHash() : null, error);
        pageReserveFailures++;
        runReserveFailures++;
    }

    private void applySourceProvenance(DarkTrackingRecord record) {
        if (runningContext == null || runningContext.getNetwork() == null || snapshotMetadata == null) {
            return;
        }
        record.setSourceNetworkId(runningContext.getNetwork().getId());
        record.setSourceSnapshotId(snapshotMetadata.getSnapshotId());
    }

    private void validateConfiguration() {
        if (darkProperties.getAuthorityId() == null || darkProperties.getAuthorityId().isBlank()) {
            throw new IllegalStateException("dark.authority-id must be configured");
        }
    }

    private String calculateStagePayloadHash(StageArkRequest request) throws Exception {
        // Fingerprint the deposit with unordered JSON object keys, including maps
        // nested inside lists. List order and the original metadata text are significant.
        Map<String, Object> payload = new HashMap<>();
        payload.put("targetSchema", request.getMetadataSchema());
        payload.put("metadataMediaType", request.getMetadataMediaType());
        payload.put("targetUrl", request.getTarget());
        payload.put("minimalMetadata", request.getMinimalMetadata());
        payload.put("originalMetadata", request.getOriginalMetadata());
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(HASH_WRITER.writeValueAsBytes(payload));
        return HexFormat.of().formatHex(digest);
    }

    private boolean hasSystemicPreparationFailure() {
        return pageProcessed >= SYSTEMIC_PREPARATION_MIN_RECORDS
                && dominantPreparationErrorCount() >= Math.ceil(pageProcessed * SYSTEMIC_PREPARATION_ERROR_RATIO);
    }

    private int dominantPreparationErrorCount() {
        return pagePreparationErrorSignatures.values().stream().mapToInt(Integer::intValue).max().orElse(0);
    }

    private String preparationErrorSignature(Exception error) {
        return error.getClass().getName() + ":" + safeErrorMessage(error);
    }

    private String safeErrorMessage(Exception error) {
        return error.getMessage() == null || error.getMessage().isBlank() ? "No error message" : error.getMessage();
    }

    private void validateReserveResponse(ReserveBatchResponse response) {
        if (response == null) {
            throw new DarkMinterClientException(502, "dARK minter returned an empty reservation response");
        }
        if (response.getResults() == null) {
            response.setResults(new ArrayList<>());
        }
        if (response.getErrors() == null) {
            response.setErrors(new ArrayList<>());
        }
    }

    private void validateStageResponse(DarkStageCandidate candidate, ARKResponse response) {
        if (response == null) {
            throw new DarkMinterClientException(502, "dARK minter returned an empty stage response");
        }
        if (response.getArk() == null || response.getArk().isBlank()) {
            throw new DarkMinterClientException(502, "dARK minter stage response is missing ark");
        }
        if (!Objects.equals(candidate.getArk(), response.getArk())) {
            throw new DarkMinterClientException(502, "dARK minter stage response returned a different ark");
        }
        if (response.getState() == null) {
            throw new DarkMinterClientException(502, "dARK minter stage response is missing state");
        }
    }

    private DarkStageCandidate findCandidate(List<DarkStageCandidate> candidates, String oaiId) {
        return candidates.stream().filter(candidate -> Objects.equals(candidate.getOaiId(), oaiId)).findFirst().orElse(null);
    }

    private void closeSnapshotDataSource() {
        if (snapshotMetadata != null) {
            catalogDatabaseManager.closeDataSource(snapshotMetadata.getSnapshotId());
        }
    }

    private List<List<DarkStageCandidate>> chunks(List<DarkStageCandidate> input, int chunkSize) {
        List<List<DarkStageCandidate>> chunks = new ArrayList<>();
        if (input.isEmpty()) {
            return chunks;
        }
        int size = Math.max(chunkSize, 1);
        for (int start = 0; start < input.size(); start += size) {
            chunks.add(new ArrayList<>(input.subList(start, Math.min(start + size, input.size()))));
        }
        return chunks;
    }

    private void resetRunCounters() {
        runSkippedBySource = 0;
        runProcessed = 0;
        runQueuedForReserve = 0;
        runQueuedForStage = 0;
        runSkippedUnchanged = 0;
        runErrors = 0;
        runStageSuccesses = 0;
        runReserveFailures = 0;
        runStageFailures = 0;
    }

    private void logInfo(String message) {
        logger.info(message);
        addSnapshotLogEntry("INFO", message);
    }

    private void logWarn(String message) {
        logger.warn(message);
        addSnapshotLogEntry("WARN", message);
    }

    private void logError(String message) {
        logger.error(message);
        addSnapshotLogEntry("ERROR", message);
    }

    private void addSnapshotLogEntry(String level, String message) {
        if (snapshotLogService == null || snapshotMetadata == null || snapshotMetadata.getSnapshotId() == null) {
            return;
        }
        snapshotLogService.addEntry(snapshotMetadata.getSnapshotId(), level + ": " + message);
    }

    private DarkTrackingRecordId trackingId(String oaiId) {
        return DarkTrackingRecordId.of(currentArkNaan, oaiId);
    }
}
