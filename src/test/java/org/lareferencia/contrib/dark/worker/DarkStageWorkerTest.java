package org.lareferencia.contrib.dark.worker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.lareferencia.contrib.dark.client.ARKResponse;
import org.lareferencia.contrib.dark.client.DarkMinterClient;
import org.lareferencia.contrib.dark.client.DarkMinterClientException;
import org.lareferencia.contrib.dark.client.DarkRemoteState;
import org.lareferencia.contrib.dark.client.ReserveBatchResponse;
import org.lareferencia.contrib.dark.domain.DarkTrackingRecord;
import org.lareferencia.contrib.dark.domain.DarkTrackingRecordId;
import org.lareferencia.contrib.dark.domain.DarkTrackingState;
import org.lareferencia.contrib.dark.repositories.DarkTrackingRepository;
import org.lareferencia.contrib.dark.services.DarkLevel1MetadataService;
import org.lareferencia.contrib.dark.services.DarkNetworkSettingsResolver;
import org.lareferencia.contrib.dark.services.DarkProperties;
import org.lareferencia.contrib.dark.services.DarkStagePayloadService;
import org.lareferencia.contrib.dark.services.DarkL1TransformerService;
import org.lareferencia.contrib.dark.client.StageArkRequest;
import org.lareferencia.contrib.dark.services.UrlExtractionService;
import org.lareferencia.core.domain.Network;
import org.lareferencia.core.metadata.IMetadataStore;
import org.lareferencia.core.metadata.SnapshotMetadata;
import org.lareferencia.core.repository.catalog.CatalogDatabaseManager;
import org.lareferencia.core.repository.catalog.OAIRecord;
import org.lareferencia.core.worker.NetworkRunningContext;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;

@ExtendWith(MockitoExtension.class)
@DisplayName("DarkStageWorker tests")
class DarkStageWorkerTest {

    @Mock
    private IMetadataStore metadataStore;

    @Mock
    private UrlExtractionService urlExtractionService;

    @Mock
    private DarkLevel1MetadataService level1MetadataService;

    @Mock
    private DarkTrackingRepository darkTrackingRepository;

    @Mock
    private DarkMinterClient darkMinterClient;

    @Mock
    private DarkNetworkSettingsResolver darkNetworkSettingsResolver;

    @Mock
    private CatalogDatabaseManager catalogDatabaseManager;

    @InjectMocks
    private DarkStageWorker worker;

    private final DarkProperties properties = new DarkProperties();

    @BeforeEach
    void setUp() {
        worker.configureAttemptTransactions(mock(org.springframework.transaction.PlatformTransactionManager.class));
        properties.setAuthorityId("authority-1");
        properties.setReserveBatchSize(100);
        ReflectionTestUtils.setField(worker, "darkProperties", properties);
        ReflectionTestUtils.setField(worker, "l1Profile", new DarkStagePayloadService.Profile(mock(org.lareferencia.core.worker.validation.ITransformer.class), null));
        ReflectionTestUtils.setField(worker, "payloads", new DarkStagePayloadService(properties,
                urlExtractionService, level1MetadataService,
                mock(DarkL1TransformerService.class)));
        ReflectionTestUtils.setField(worker, "snapshotMetadata", mockSnapshot());
        ReflectionTestUtils.setField(worker, "currentArkNaan", "12345");
        ReflectionTestUtils.setField(worker, "currentSourceMetadataSchema", "xoai");
        ReflectionTestUtils.setField(worker, "runningContext", new NetworkRunningContext(mockNetwork()));
    }

    private DarkTrackingRecord confirmed(OAIRecord source, DarkTrackingState state) {
        var row = new DarkTrackingRecord();
        row.setArkNaan("12345");
        row.setOaiId(source.getIdentifier());
        row.setArk("ark:12345/test");
        row.setSourceNetworkId(42L);
        row.setSourceMetadataHash(source.getOriginalMetadataHash());
        row.setStagePayloadHash("confirmed");
        row.setLastStagedAt(LocalDateTime.now());
        row.setState(state);
        return row;
    }

    @Test
    void incrementalRunLoadsTrackingOncePerPageAndSkipsBeforeReadingXml() throws Exception {
        var first = OAIRecord.create("first", null, "A", false);
        var second = OAIRecord.create("second", null, "B", false);
        var third = OAIRecord.create("third", null, "C", false);
        var pages = mock(CatalogRecordPaginator.class);
        when(pages.getStartingPage()).thenReturn(1);
        when(pages.getTotalPages()).thenReturn(2);
        when(pages.nextPage()).thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(first, second)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(third)));
        when(darkTrackingRepository.findByIdArkNaanAndIdOaiIdIn("12345", List.of("first", "second")))
                .thenReturn(List.of(confirmed(second, DarkTrackingState.PUBLISHED), confirmed(first, DarkTrackingState.DRAFT)));
        when(darkTrackingRepository.findByIdArkNaanAndIdOaiIdIn("12345", List.of("third")))
                .thenReturn(List.of(confirmed(third, DarkTrackingState.PUBLISHED)));

        var stage = spy(worker);
        doNothing().when(stage).preRun();
        ReflectionTestUtils.setField(stage, "transactionManager", mock(org.springframework.transaction.PlatformTransactionManager.class));
        stage.setPaginator(pages);
        stage.setIncremental(true);
        stage.run();

        assertEquals(3, stage.getManualProgress().skipped());
        verify(darkTrackingRepository, times(2)).findByIdArkNaanAndIdOaiIdIn(eq("12345"), any());
        verify(darkTrackingRepository, never()).findById(any());
        verify(darkTrackingRepository, never()).save(any());
        verifyNoInteractions(metadataStore, urlExtractionService, level1MetadataService, darkMinterClient);
    }

    @Test
    void incrementalPagePreparesNewChangedPendingAndUnconfirmedRecords() throws Exception {
        worker.setIncremental(true);
        var records = new java.util.ArrayList<OAIRecord>();
        var rows = new java.util.ArrayList<DarkTrackingRecord>();
        for (String id : List.of("new", "changed", "reserved", "update", "error", "otherNetwork",
                "missingReceipt", "missingDigest", "failed", "blank")) {
            var record = OAIRecord.create(id, null, id.equals("blank") ? "" : "hash", false);
            records.add(record);
            if (id.equals("new")) continue;
            var row = confirmed(record, DarkTrackingState.PUBLISHED);
            switch (id) {
                case "changed" -> row.setSourceMetadataHash("old");
                case "reserved" -> row.setState(DarkTrackingState.RESERVED);
                case "update" -> row.setState(DarkTrackingState.UPDATE);
                case "error" -> row.setState(DarkTrackingState.ERROR);
                case "otherNetwork" -> row.setSourceNetworkId(99L);
                case "missingReceipt" -> row.setLastStagedAt(null);
                case "missingDigest" -> row.setStagePayloadHash(null);
                case "failed" -> row.setLastError("failed attempt");
            }
            rows.add(row);
        }
        when(darkTrackingRepository.findByIdArkNaanAndIdOaiIdIn(eq("12345"), any())).thenReturn(rows);
        when(metadataStore.getMetadata(any(), any())).thenReturn("<metadata/>");
        when(urlExtractionService.read(any())).thenReturn(new UrlExtractionService.Selection("https://example.org", UrlExtractionService.Source.OTHER));
        when(level1MetadataService.readTransformedMetadata(any())).thenReturn(Map.of("title", "Test"));
        worker.prePage();
        worker.preparePageItems(records);
        records.forEach(worker::processItem);
        verify(metadataStore, times(records.size())).getMetadata(any(), any());
        verify(darkTrackingRepository, never()).findById(any());
        assertEquals(0, worker.getManualProgress().skipped());
    }

    @Test
    void fullRunSendsChangedMappingOnceAndRefreshesEquivalentSourceWithoutAnotherPut() throws Exception {
        var item = OAIRecord.create("mapped", null, "source", false);
        var row = confirmed(item, DarkTrackingState.PUBLISHED);
        String target = "https://example.org/mapped";
        row.setStagePayloadHash(hashFor(Map.of("title", "Previous"), target));
        when(darkTrackingRepository.findByIdArkNaanAndIdOaiIdIn("12345", List.of("mapped"))).thenReturn(List.of(row));
        when(darkTrackingRepository.findById(row.getId())).thenReturn(Optional.of(row));
        when(metadataStore.getMetadata(any(), any())).thenReturn("<metadata/>");
        when(urlExtractionService.read(any())).thenReturn(new UrlExtractionService.Selection(target, UrlExtractionService.Source.OTHER));
        when(level1MetadataService.readTransformedMetadata(any())).thenReturn(Map.of("title", "Revised"));
        var response = new ARKResponse();
        response.setArk(row.getArk());
        response.setState(DarkRemoteState.PUBLISHED);
        when(darkMinterClient.stageArk(eq(row.getArk()), any(), any())).thenReturn(response);

        worker.setIncremental(false);
        worker.prePage();
        worker.preparePageItems(List.of(item));
        worker.processItem(item);
        worker.postPage();
        assertEquals(hashFor(Map.of("title", "Revised"), target), row.getStagePayloadHash());

        worker.setIncremental(true);
        var equivalent = OAIRecord.create("mapped", null, "other-source", false);
        for (int pass = 0; pass < 2; pass++) {
            worker.prePage();
            worker.preparePageItems(List.of(equivalent));
            worker.processItem(equivalent);
            worker.postPage();
        }
        assertEquals("other-source", row.getSourceMetadataHash());
        verify(metadataStore).getMetadata(any(), eq("other-source"));
        verify(darkMinterClient).stageArk(eq(row.getArk()), any(), any());
    }

    @Test
    void manualSelectionAlwaysChecksRemoteStateEvenWithMatchingSource() throws Exception {
        var item = OAIRecord.create("manual", null, "hash", false);
        var row = confirmed(item, DarkTrackingState.PUBLISHED);
        worker.setRunningContext(new DarkManualRunningContext(mockNetwork(), "admin",
                DarkManualRunningContext.Action.STAGE, List.of("manual")));
        worker.setIncremental(true);
        when(darkTrackingRepository.findByIdArkNaanAndIdOaiIdIn("12345", List.of("manual"))).thenReturn(List.of(row));
        when(metadataStore.getMetadata(any(), any())).thenReturn("<metadata/>");
        when(urlExtractionService.read(any())).thenReturn(new UrlExtractionService.Selection("https://example.org", UrlExtractionService.Source.OTHER));
        when(level1MetadataService.readTransformedMetadata(any())).thenReturn(Map.of("title", "Test"));
        var remote = new ARKResponse();
        remote.setState(DarkRemoteState.DRAFT);
        when(darkMinterClient.getArk(row.getArk())).thenReturn(remote);
        when(darkTrackingRepository.findById(row.getId())).thenReturn(Optional.of(row));
        worker.prePage();
        worker.preparePageItems(List.of(item));
        worker.processItem(item);
        worker.postPage();
        verify(darkMinterClient).getArk(row.getArk());
        verify(darkMinterClient, never()).stageArk(any(), any(), any());
    }

    @Test
    void doesNotAutomaticallyResendAnUnknownStageOutcome() throws Exception {
        OAIRecord record = OAIRecord.create("oai:test:unknown", null, "new-hash", false);
        var tracked = new DarkTrackingRecord(); tracked.setArkNaan("12345"); tracked.setOaiId(record.getIdentifier());
        tracked.setArk("ark:12345/unknown"); tracked.setState(DarkTrackingState.UPDATE);
        tracked.setStagePayloadHash("confirmed-hash");
        tracked.setLastError(new org.lareferencia.contrib.dark.services.DarkErrorCodec().encode(
                new DarkMinterClientException(503, DarkMinterClientException.MODIFICATION_OUTCOME_UNKNOWN, true, "response lost"), "STAGE"));
        when(darkTrackingRepository.findById(DarkTrackingRecordId.of("12345", record.getIdentifier()))).thenReturn(Optional.of(tracked));
        worker.prePage(); worker.processItem(record); worker.postPage();
        verify(darkMinterClient, never()).stageArk(any(), any(), any());
        verify(metadataStore, never()).getMetadata(any(), any());
        assertEquals("confirmed-hash", tracked.getStagePayloadHash());
    }

    @Test
    @DisplayName("Reserve and stage a new record to draft")
    void reservesAndStagesNewRecord() throws Exception {
        OAIRecord record = OAIRecord.create("oai:test:1", null, "hash-1", false);
        when(metadataStore.getMetadata(any(), eq("hash-1"))).thenReturn("<metadata/>");
        when(urlExtractionService.read(any())).thenReturn(new UrlExtractionService.Selection("https://example.org/resource/1", UrlExtractionService.Source.OTHER));
        when(level1MetadataService.readTransformedMetadata(any()))
                .thenReturn(Map.of("title", "Demo", "authors", List.of("Ada"), "year", 2026));
        when(darkTrackingRepository.findById(DarkTrackingRecordId.of("12345", "oai:test:1"))).thenReturn(Optional.empty());

        ReserveBatchResponse reserveResponse = new ReserveBatchResponse();
        ARKResponse reserveItem = new ARKResponse();
        reserveItem.setArk("ark:12345/abc");
        reserveItem.setState(DarkRemoteState.RESERVED);
        reserveItem.setClientItemId("oai:test:1");
        reserveResponse.setResults(List.of(reserveItem));
        when(darkMinterClient.reserveBatch(eq("authority-1"), org.mockito.ArgumentMatchers.argThat(batch -> batch.items().size() == 1 && batch.items().get(0).oaiId().equals("oai:test:1"))))
                .thenReturn(reserveResponse);

        ARKResponse stageResponse = new ARKResponse();
        stageResponse.setArk("ark:12345/abc");
        stageResponse.setState(DarkRemoteState.DRAFT);
        when(darkMinterClient.stageArk(eq("ark:12345/abc"), any(), any())).thenReturn(stageResponse);

        worker.prePage();
        worker.processItem(record);
        worker.postPage();

        ArgumentCaptor<DarkTrackingRecord> captor = ArgumentCaptor.forClass(DarkTrackingRecord.class);
        verify(darkTrackingRepository, times(2)).save(captor.capture());
        DarkTrackingRecord reserved = captor.getAllValues().get(0);
        assertEquals("12345", reserved.getArkNaan());
        assertEquals("oai:test:1", reserved.getOaiId());
        assertEquals("ark:12345/abc", reserved.getArk());
        assertEquals(DarkTrackingState.RESERVED, reserved.getState());
        assertEquals("hash-1", reserved.getSourceMetadataHash());
        org.junit.jupiter.api.Assertions.assertNull(reserved.getStagePayloadHash());
        assertEquals("https://example.org/resource/1", reserved.getTargetUrl());

        DarkTrackingRecord saved = captor.getAllValues().get(1);
        assertEquals("12345", saved.getArkNaan());
        assertEquals("oai:test:1", saved.getOaiId());
        assertEquals("ark:12345/abc", saved.getArk());
        assertEquals("hash-1", saved.getSourceMetadataHash());
        assertEquals("https://example.org/resource/1", saved.getTargetUrl());
        assertEquals(DarkTrackingState.DRAFT, saved.getState());
    }

    @Test
    void scheduledPassResumesDeferredBatchWithOriginalIds() throws Exception {
        var id = "oai:deferred:1";
        var item = OAIRecord.create(id, null, "hash", false);
        var rows = new java.util.HashMap<DarkTrackingRecordId, DarkTrackingRecord>();
        when(darkTrackingRepository.findById(any())).thenAnswer(call -> Optional.ofNullable(rows.get(call.getArgument(0))));
        when(darkTrackingRepository.save(any())).thenAnswer(call -> {
            DarkTrackingRecord row = call.getArgument(0);
            rows.put(row.getId(), row);
            return row;
        });
        when(metadataStore.getMetadata(any(), any())).thenReturn("<metadata/>");
        when(urlExtractionService.read(any())).thenReturn(new UrlExtractionService.Selection("https://example.org/1", UrlExtractionService.Source.OTHER));
        when(level1MetadataService.readTransformedMetadata(any())).thenReturn(Map.of("title", "Test"));
        var deferred = mock(org.lareferencia.contrib.dark.client.ReservationDeferred.class);
        var deadline = java.time.Instant.now().plusSeconds(60);
        when(deferred.getRetryAt()).thenReturn(deadline);
        when(deferred.getAuthority()).thenReturn("authority-1");
        when(deferred.getBaseUrl()).thenReturn(properties.getMinter().getBaseUrl());
        var ark = new ARKResponse();
        ark.setArk("ark:12345/example");
        ark.setState(DarkRemoteState.DRAFT);
        ark.setClientItemId(id);
        var reserved = new ReserveBatchResponse();
        reserved.setResults(List.of(ark));
        when(darkMinterClient.reserveBatch(eq("authority-1"), org.mockito.ArgumentMatchers.argThat(batch -> batch.items().size() == 1 && batch.items().get(0).oaiId().equals(id)))).thenThrow(deferred).thenReturn(reserved);
        when(darkMinterClient.stageArk(eq(ark.getArk()), any(), any())).thenReturn(ark);

        worker.prePage(); worker.processItem(item); worker.postPage();
        var row = rows.get(DarkTrackingRecordId.of("12345", id));
        assertTrue(row.getLastError().contains("RESERVATION_PENDING"));
        assertEquals(1, rows.size());
        worker.prePage(); worker.processItem(item); worker.postPage();
        verify(darkMinterClient, times(1)).reserveBatch(any(), any());
        // Advance the persisted deadline, as on a later scheduled pass.
        row.setLastError(row.getLastError().replace(deadline.toString(), java.time.Instant.EPOCH.toString()));
        worker.prePage(); worker.processItem(item); worker.postPage();
        verify(darkMinterClient, times(2)).reserveBatch(eq("authority-1"), org.mockito.ArgumentMatchers.argThat(batch -> batch.items().size() == 1 && batch.items().get(0).oaiId().equals(id)));
        verify(darkMinterClient, times(1)).stageArk(eq(ark.getArk()), any(), any());
        assertEquals(1, rows.size());
        assertEquals(DarkTrackingState.DRAFT, row.getState());
        org.junit.jupiter.api.Assertions.assertNull(row.getLastError());
    }

    @Test
    @DisplayName("Skip remote calls when tracking payload is unchanged")
    void skipsUnchangedTrackedRecord() throws Exception {
        OAIRecord record = OAIRecord.create("oai:test:2", null, "hash-2", false);
        Map<String, Object> minimalMetadata = Map.of("title", "Demo", "authors", List.of("Ada"), "year", 2026);
        when(metadataStore.getMetadata(any(), eq("hash-2"))).thenReturn("<metadata/>");
        when(urlExtractionService.read(any())).thenReturn(new UrlExtractionService.Selection("https://example.org/resource/2", UrlExtractionService.Source.OTHER));
        when(level1MetadataService.readTransformedMetadata(any()))
                .thenReturn(minimalMetadata);
        DarkTrackingRecord trackingRecord = new DarkTrackingRecord();
        trackingRecord.setOaiId("oai:test:2");
        trackingRecord.setArkNaan("12345");
        trackingRecord.setArk("ark:12345/existing");
        worker.setIncremental(false);
        trackingRecord.setSourceNetworkId(42L);
        trackingRecord.setLastStagedAt(LocalDateTime.now());
        trackingRecord.setSourceMetadataHash("hash-2");
        trackingRecord.setStagePayloadHash(hashFor(minimalMetadata, "https://example.org/resource/2"));
        trackingRecord.setTargetUrl("https://example.org/resource/2");
        trackingRecord.setState(DarkTrackingState.DRAFT);

        when(darkTrackingRepository.findById(DarkTrackingRecordId.of("12345", "oai:test:2"))).thenReturn(Optional.of(trackingRecord));

        worker.prePage();
        worker.processItem(record);
        worker.postPage();

        verify(metadataStore).getMetadata(any(), eq("hash-2"));
        verify(urlExtractionService).read(any());
        verify(level1MetadataService).readTransformedMetadata(any());
        verify(darkMinterClient, never()).reserveBatch(any(), any());
        verify(darkMinterClient, never()).stageArk(any(), any(), any());
        verify(darkTrackingRepository, never()).save(any(DarkTrackingRecord.class));
    }

    @Test
    @DisplayName("Stop on systemic minter reservation failure")
    void stopsOnSystemicReservationFailure() throws Exception {
        OAIRecord record = OAIRecord.create("oai:test:3", null, "hash-3", false);
        when(metadataStore.getMetadata(any(), eq("hash-3"))).thenReturn("<metadata/>");
        when(urlExtractionService.read(any())).thenReturn(new UrlExtractionService.Selection("https://example.org/resource/3", UrlExtractionService.Source.OTHER));
        when(level1MetadataService.readTransformedMetadata(any()))
                .thenReturn(Map.of("title", "Demo", "authors", List.of("Ada"), "year", 2026));
        when(darkTrackingRepository.findById(DarkTrackingRecordId.of("12345", "oai:test:3"))).thenReturn(Optional.empty());

        ReserveBatchResponse reserveResponse = new ReserveBatchResponse();
        ReserveBatchResponse.BatchError batchError = new ReserveBatchResponse.BatchError();
        batchError.setClientItemId("oai:test:3");
        batchError.setError("(psycopg2.errors.InFailedSqlTransaction) current transaction is aborted, commands ignored until end of transaction block");
        reserveResponse.setErrors(List.of(batchError));
        when(darkMinterClient.reserveBatch(eq("authority-1"), org.mockito.ArgumentMatchers.argThat(batch -> batch.items().size() == 1 && batch.items().get(0).oaiId().equals("oai:test:3"))))
                .thenReturn(reserveResponse);

        worker.prePage();
        worker.processItem(record);

        assertThrows(DarkMinterClientException.class, () -> worker.postPage());
        verify(darkMinterClient, never()).stageArk(any(), any(), any());
        verify(darkTrackingRepository).save(org.mockito.ArgumentMatchers.argThat(row ->
                row.getLastError().contains("RESERVATION_FAILED")));
    }

    @Test
    @DisplayName("Stop on systemic stage failure and keep reserved ARK retryable")
    void stopsOnSystemicStageFailureAfterReservation() throws Exception {
        OAIRecord record = OAIRecord.create("oai:test:4", null, "hash-4", false);
        when(metadataStore.getMetadata(any(), eq("hash-4"))).thenReturn("<metadata/>");
        when(urlExtractionService.read(any())).thenReturn(new UrlExtractionService.Selection("https://example.org/resource/4", UrlExtractionService.Source.OTHER));
        when(level1MetadataService.readTransformedMetadata(any()))
                .thenReturn(Map.of("title", "Demo", "authors", List.of("Ada"), "year", 2026));
        when(darkTrackingRepository.findById(DarkTrackingRecordId.of("12345", "oai:test:4"))).thenReturn(Optional.empty());

        ReserveBatchResponse reserveResponse = new ReserveBatchResponse();
        ARKResponse reserveItem = new ARKResponse();
        reserveItem.setArk("ark:12345/retry");
        reserveItem.setState(DarkRemoteState.RESERVED);
        reserveItem.setClientItemId("oai:test:4");
        reserveResponse.setResults(List.of(reserveItem));
        when(darkMinterClient.reserveBatch(eq("authority-1"), org.mockito.ArgumentMatchers.argThat(batch -> batch.items().size() == 1 && batch.items().get(0).oaiId().equals("oai:test:4"))))
                .thenReturn(reserveResponse);
        when(darkMinterClient.stageArk(eq("ark:12345/retry"), any(), any()))
                .thenThrow(new DarkMinterClientException(500, "Internal server error"));

        worker.prePage();
        worker.processItem(record);
        worker.postPage();

        ArgumentCaptor<DarkTrackingRecord> captor = ArgumentCaptor.forClass(DarkTrackingRecord.class);
        verify(darkTrackingRepository, times(2)).save(captor.capture());
        DarkTrackingRecord reserved = captor.getAllValues().get(0);
        assertEquals("oai:test:4", reserved.getOaiId());
        assertEquals("ark:12345/retry", reserved.getArk());
        assertEquals(DarkTrackingState.RESERVED, reserved.getState());
        assertEquals("hash-4", reserved.getSourceMetadataHash());
        assertEquals("https://example.org/resource/4", reserved.getTargetUrl());

        DarkTrackingRecord saved = captor.getAllValues().get(1);
        assertEquals("oai:test:4", saved.getOaiId());
        assertEquals("ark:12345/retry", saved.getArk());
        assertEquals(DarkTrackingState.RESERVED, saved.getState());
        assertEquals("hash-4", saved.getSourceMetadataHash());
        org.junit.jupiter.api.Assertions.assertNull(saved.getStagePayloadHash());
        assertEquals("https://example.org/resource/4", saved.getTargetUrl());
        assertTrue(saved.getLastError().contains("\"category\":\"REMOTE_TRANSIENT\""));
        assertTrue(saved.getLastError().contains("\"phase\":\"STAGE\""));
    }

    @Test
    @DisplayName("Keep confirmed hash when retryable update fails")
    void keepsConfirmedHashWhenRetryableUpdateFails() throws Exception {
        OAIRecord record = OAIRecord.create("oai:test:5", null, "hash-5-new", false);
        DarkTrackingRecord trackingRecord = new DarkTrackingRecord();
        trackingRecord.setOaiId("oai:test:5");
        trackingRecord.setArkNaan("12345");
        trackingRecord.setArk("ark:12345/update");
        worker.setIncremental(true);
        trackingRecord.setSourceNetworkId(42L);
        trackingRecord.setLastStagedAt(LocalDateTime.now());
        trackingRecord.setSourceMetadataHash("hash-5-old");
        trackingRecord.setStagePayloadHash("confirmed-A");
        trackingRecord.setTargetUrl("https://example.org/resource/5/old");
        trackingRecord.setState(DarkTrackingState.PUBLISHED);

        when(metadataStore.getMetadata(any(), eq("hash-5-new"))).thenReturn("<metadata/>");
        when(urlExtractionService.read(any())).thenReturn(new UrlExtractionService.Selection("https://example.org/resource/5/new", UrlExtractionService.Source.OTHER));
        when(level1MetadataService.readTransformedMetadata(any()))
                .thenReturn(Map.of("title", "Demo", "authors", List.of("Ada"), "year", 2026));
        when(darkTrackingRepository.findById(DarkTrackingRecordId.of("12345", "oai:test:5"))).thenReturn(Optional.of(trackingRecord));
        properties.getMinter().getAuthentication().setMode("dark2");
        ARKResponse published = new ARKResponse();
        published.setArk(trackingRecord.getArk());
        published.setState(DarkRemoteState.PUBLISHED);
        when(darkMinterClient.getArk(trackingRecord.getArk()))
                .thenThrow(new DarkMinterClientException(503, "Preflight unavailable"))
                .thenReturn(published);

        worker.prePage();
        worker.processItem(record);
        worker.postPage();

        ArgumentCaptor<DarkTrackingRecord> captor = ArgumentCaptor.forClass(DarkTrackingRecord.class);
        verify(darkTrackingRepository).save(captor.capture());
        DarkTrackingRecord saved = captor.getValue();
        assertEquals(DarkTrackingState.UPDATE, saved.getState());
        assertEquals("hash-5-new", saved.getSourceMetadataHash());
        assertEquals("confirmed-A", saved.getStagePayloadHash());
        assertEquals("https://example.org/resource/5/new", saved.getTargetUrl());
        assertTrue(saved.getLastError().contains("\"category\":\"REMOTE_TRANSIENT\""));
        assertTrue(saved.getLastError().contains("\"phase\":\"STAGE\""));

        verify(darkMinterClient, never()).stageArk(any(), any(), any());
        DarkReconcileWorker reconciliation = new DarkReconcileWorker();
        ReflectionTestUtils.setField(reconciliation, "darkTrackingRepository", darkTrackingRepository);
        ReflectionTestUtils.invokeMethod(reconciliation, "applyRemoteStatus", saved, published);
        assertEquals("confirmed-A", saved.getStagePayloadHash());

        when(darkMinterClient.stageArk(eq(saved.getArk()), any(), any())).thenReturn(published);
        worker.prePage();
        worker.processItem(record);
        worker.postPage();
        verify(darkMinterClient).stageArk(eq(saved.getArk()), any(), any());
        assertNotEquals("confirmed-A", saved.getStagePayloadHash());
    }

    @Test
    @DisplayName("Update confirmed hash only after successful stage")
    void updatesConfirmedHashOnlyAfterSuccessfulStage() throws Exception {
        OAIRecord record = OAIRecord.create("oai:test:6", null, "hash-6-new", false);
        DarkTrackingRecord trackingRecord = new DarkTrackingRecord();
        trackingRecord.setOaiId("oai:test:6");
        trackingRecord.setArkNaan("12345");
        trackingRecord.setArk("ark:12345/update-success");
        trackingRecord.setSourceMetadataHash("hash-6-old");
        trackingRecord.setTargetUrl("https://example.org/resource/6/old");
        trackingRecord.setState(DarkTrackingState.PUBLISHED);

        when(metadataStore.getMetadata(any(), eq("hash-6-new"))).thenReturn("<metadata/>");
        when(urlExtractionService.read(any())).thenReturn(new UrlExtractionService.Selection("https://example.org/resource/6/new", UrlExtractionService.Source.OTHER));
        when(level1MetadataService.readTransformedMetadata(any()))
                .thenReturn(Map.of("title", "Demo", "authors", List.of("Ada"), "year", 2026));
        when(darkTrackingRepository.findById(DarkTrackingRecordId.of("12345", "oai:test:6"))).thenReturn(Optional.of(trackingRecord));

        ARKResponse stageResponse = new ARKResponse();
        stageResponse.setArk("ark:12345/update-success");
        stageResponse.setState(DarkRemoteState.DRAFT);
        when(darkMinterClient.stageArk(eq("ark:12345/update-success"), any(), any())).thenReturn(stageResponse);

        worker.prePage();
        worker.processItem(record);
        worker.postPage();

        ArgumentCaptor<DarkTrackingRecord> captor = ArgumentCaptor.forClass(DarkTrackingRecord.class);
        verify(darkTrackingRepository).save(captor.capture());
        DarkTrackingRecord saved = captor.getValue();
        assertEquals(DarkTrackingState.DRAFT, saved.getState());
        assertEquals("hash-6-new", saved.getSourceMetadataHash());
        assertEquals("https://example.org/resource/6/new", saved.getTargetUrl());
        assertEquals(null, saved.getLastError());
    }

    @Test
    @DisplayName("Stage update state even when confirmed hash matches snapshot")
    void stagesUpdateStateEvenWhenHashMatches() throws Exception {
        OAIRecord record = OAIRecord.create("oai:test:7", null, "hash-7", false);
        DarkTrackingRecord trackingRecord = new DarkTrackingRecord();
        trackingRecord.setOaiId("oai:test:7");
        trackingRecord.setArkNaan("12345");
        trackingRecord.setArk("ark:12345/update-state");
        trackingRecord.setSourceMetadataHash("hash-7");
        trackingRecord.setTargetUrl("https://example.org/resource/7");
        trackingRecord.setState(DarkTrackingState.UPDATE);

        when(metadataStore.getMetadata(any(), eq("hash-7"))).thenReturn("<metadata/>");
        when(urlExtractionService.read(any())).thenReturn(new UrlExtractionService.Selection("https://example.org/resource/7", UrlExtractionService.Source.OTHER));
        when(level1MetadataService.readTransformedMetadata(any()))
                .thenReturn(Map.of("title", "Demo", "authors", List.of("Ada"), "year", 2026));
        when(darkTrackingRepository.findById(DarkTrackingRecordId.of("12345", "oai:test:7"))).thenReturn(Optional.of(trackingRecord));

        ARKResponse stageResponse = new ARKResponse();
        stageResponse.setArk("ark:12345/update-state");
        stageResponse.setState(DarkRemoteState.DRAFT);
        when(darkMinterClient.stageArk(eq("ark:12345/update-state"), any(), any())).thenReturn(stageResponse);

        worker.prePage();
        worker.processItem(record);
        worker.postPage();

        verify(metadataStore).getMetadata(any(), eq("hash-7"));
        verify(darkMinterClient).stageArk(eq("ark:12345/update-state"), any(), any());
        verify(darkTrackingRepository).save(trackingRecord);
        assertEquals(DarkTrackingState.DRAFT, trackingRecord.getState());
    }

    @Test
    @DisplayName("Persist and retry preparation errors on subsequent pages")
    void retriesPreparationErrors() throws Exception {
        OAIRecord record = OAIRecord.create("oai:test:no-title", null, "hash-no-title", false);
        when(metadataStore.getMetadata(any(), eq("hash-no-title"))).thenReturn("<metadata/>");
        when(urlExtractionService.read(any())).thenReturn(new UrlExtractionService.Selection("https://example.org/no-title", UrlExtractionService.Source.OTHER));
        when(level1MetadataService.readTransformedMetadata(any()))
                .thenThrow(new IllegalArgumentException("Missing dc.title"));
        when(darkTrackingRepository.findById(DarkTrackingRecordId.of("12345", "oai:test:no-title")))
                .thenReturn(Optional.empty());

        worker.prePage();
        worker.processItem(record);
        worker.postPage();
        worker.prePage();
        worker.processItem(record);
        worker.postPage();

        verify(level1MetadataService, times(2)).readTransformedMetadata(any());
        verify(darkTrackingRepository, times(2)).save(any(DarkTrackingRecord.class));
        verify(darkMinterClient, never()).reserveBatch(any(), any());
    }

    @Test
    @DisplayName("Count a batch reservation error only once")
    void countsBatchReservationErrorOnce() throws Exception {
        OAIRecord record = OAIRecord.create("oai:test:batch-error", null, "hash-batch", false);
        when(metadataStore.getMetadata(any(), eq("hash-batch"))).thenReturn("<metadata/>");
        when(urlExtractionService.read(any())).thenReturn(new UrlExtractionService.Selection("https://example.org/batch-error", UrlExtractionService.Source.OTHER));
        when(level1MetadataService.readTransformedMetadata(any()))
                .thenReturn(Map.of("title", "Demo", "authors", List.of("Ada"), "year", 2026));
        when(darkTrackingRepository.findById(DarkTrackingRecordId.of("12345", "oai:test:batch-error")))
                .thenReturn(Optional.empty());

        ReserveBatchResponse response = new ReserveBatchResponse();
        ReserveBatchResponse.BatchError error = new ReserveBatchResponse.BatchError();
        error.setClientItemId("oai:test:batch-error");
        error.setError("Record validation failed");
        response.setErrors(List.of(error));
        when(darkMinterClient.reserveBatch(eq("authority-1"), org.mockito.ArgumentMatchers.argThat(batch -> batch.items().size() == 1 && batch.items().get(0).oaiId().equals("oai:test:batch-error"))))
                .thenReturn(response);

        worker.prePage();
        worker.processItem(record);
        worker.postPage();

        verify(darkTrackingRepository, times(1)).save(any(DarkTrackingRecord.class));
        verify(darkMinterClient, never()).stageArk(any(), any(), any());
    }

    @Test
    void stageHashIgnoresObjectKeyOrderAtEveryDepthButPreservesListOrder() {
        var identifier = new LinkedHashMap<String, String>();
        identifier.put("schema", "handle");
        identifier.put("value", "123/456");
        var reversedIdentifier = new LinkedHashMap<String, String>();
        reversedIdentifier.put("value", "123/456");
        reversedIdentifier.put("schema", "handle");

        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("alternate_identifiers", List.of(identifier));
        metadata.put("authors", List.of("Ada", "Sam"));
        var reordered = new LinkedHashMap<String, Object>();
        reordered.put("authors", List.of("Ada", "Sam"));
        reordered.put("alternate_identifiers", List.of(reversedIdentifier));

        String url = "https://example.org/item";
        String hash = hashFor(metadata, url);
        assertEquals(hash, hashFor(reordered, url));
        reordered.put("authors", List.of("Sam", "Ada"));
        assertNotEquals(hash, hashFor(reordered, url));
    }

    @Test
    void stageHashUsesPublishedValuesAcrossSourceSchemas() {
        var request = StageArkRequest.builder()
                .target("https://example.org/item").minimalMetadata(Map.of("title", "One"))
                .originalMetadata("<record/>").metadataSchema("xoai").metadataMediaType("application/xml").build();
        String hash = hashFor(request);
        ReflectionTestUtils.setField(worker, "currentSourceMetadataSchema", "other-source");
        assertEquals(hash, hashFor(request));

        request.setOriginalMetadata("<record />");
        assertNotEquals(hash, hashFor(request));
        request.setOriginalMetadata("<record/>");
        request.setMetadataSchema("xoai_openaire");
        assertNotEquals(hash, hashFor(request));
        request.setMetadataSchema("xoai");
        request.setMetadataMediaType("text/xml");
        assertNotEquals(hash, hashFor(request));
    }

    @Test
    @DisplayName("Stage payload hash changes when derived target changes")
    void payloadHashIncludesDerivedTarget() {
        Map<String, Object> metadata = Map.of("title", "Demo", "authors", List.of("Ada"), "year", 2026);
        String first = hashFor(metadata, "https://example.org/one");
        String second = hashFor(metadata, "https://example.org/two");

        assertNotEquals(first, second);
    }

    @Test
    @DisplayName("Halt a page when the same preparation error reaches ninety percent")
    void haltsOnSystemicPreparationFailure() throws Exception {
        when(metadataStore.getMetadata(any(), any())).thenReturn("<metadata/>");
        when(urlExtractionService.read(any())).thenReturn(new UrlExtractionService.Selection("https://example.org/systemic", UrlExtractionService.Source.OTHER));
        when(level1MetadataService.readTransformedMetadata(any()))
                .thenThrow(new IllegalArgumentException("Missing dc.title"));
        when(darkTrackingRepository.findById(any(DarkTrackingRecordId.class))).thenReturn(Optional.empty());

        worker.prePage();
        for (int index = 0; index < 20; index++) {
            worker.processItem(OAIRecord.create("oai:test:systemic:" + index, null, "hash-" + index, false));
        }
        worker.postPage();

        assertTrue((Boolean) ReflectionTestUtils.getField(worker, "pageHaltedBySystemicError"));
        verify(darkMinterClient, never()).reserveBatch(any(), any());
        verify(darkMinterClient, never()).stageArk(any(), any(), any());
        verify(darkTrackingRepository, times(20)).save(any(DarkTrackingRecord.class));
    }

    private String hashFor(Map<String, Object> metadata, String target) {
        var request = StageArkRequest.builder().originalMetadata("<metadata/>").minimalMetadata(metadata)
                .target(target).metadataSchema("xoai").metadataMediaType(properties.getMetadataMediaType()).build();
        return hashFor(request);
    }

    private String hashFor(StageArkRequest request) {
        return ReflectionTestUtils.invokeMethod(worker, "calculateStagePayloadHash", request);
    }

    private SnapshotMetadata mockSnapshot() {
        return mock(SnapshotMetadata.class);
    }

    private Network mockNetwork() {
        Network network = new Network();
        network.setAcronym("TEST");
        ReflectionTestUtils.setField(network, "id", 42L);
        return network;
    }
}
