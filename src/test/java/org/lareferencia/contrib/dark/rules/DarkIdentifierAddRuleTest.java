package org.lareferencia.contrib.dark.rules;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.lareferencia.contrib.dark.domain.DarkTrackingRecordId;
import org.lareferencia.contrib.dark.domain.DarkTrackingRecord;
import org.lareferencia.contrib.dark.domain.DarkTrackingState;
import org.lareferencia.contrib.dark.repositories.DarkTrackingRepository;
import org.lareferencia.contrib.dark.services.DarkNetworkSettingsResolver;
import org.lareferencia.core.domain.Network;
import org.lareferencia.core.domain.IOAIRecord;
import org.lareferencia.core.metadata.OAIRecordMetadata;
import org.lareferencia.core.metadata.SnapshotMetadata;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("DarkIdentifierAddRule tests")
class DarkIdentifierAddRuleTest {

    @Mock
    private DarkTrackingRepository darkTrackingRepository;

    @Mock
    private IOAIRecord record;

    @Mock
    private DarkNetworkSettingsResolver darkNetworkSettingsResolver;

    @InjectMocks
    private DarkIdentifierAddRule rule;

    @Test
    void cachesPublishedAndMissingArksOnlyForTheCurrentBatch() throws Exception {
        var snapshot = snapshotMetadata();
        var ids = List.of("published", "draft", "missing");
        var published = new DarkTrackingRecord();
        published.setOaiId("published");
        published.setArk("ark:12345/abc");
        published.setState(DarkTrackingState.PUBLISHED);
        var draft = new DarkTrackingRecord();
        draft.setOaiId("draft");
        draft.setArk("ark:12345/def");
        draft.setState(DarkTrackingState.DRAFT);
        when(darkNetworkSettingsResolver.resolveArkNaan(anyMap(), eq("TEST(id:1)"))).thenReturn("12345");
        when(darkTrackingRepository.findByIdArkNaanAndIdOaiIdIn("12345", ids)).thenReturn(List.of(published, draft));
        rule.prepareBatch(snapshot, ids);
        when(record.getIdentifier()).thenReturn("published");
        var metadata = new OAIRecordMetadata("published");
        assertTrue(rule.transform(snapshot, record, metadata));
        assertFalse(rule.transform(snapshot, record, metadata));
        assertEquals(List.of("ark:12345/abc"), metadata.getFieldOcurrences("dc.identifier.dark"));
        for (String id : List.of("draft", "missing")) {
            when(record.getIdentifier()).thenReturn(id);
            assertFalse(rule.transform(snapshot, record, new OAIRecordMetadata(id)));
        }
        verify(darkTrackingRepository).findByIdArkNaanAndIdOaiIdIn("12345", ids);
        verifyNoMoreInteractions(darkTrackingRepository);

        when(record.getIdentifier()).thenReturn("published");
        rule.prepareBatch(snapshot, List.of("published"));
        assertFalse(rule.transform(snapshot, record, new OAIRecordMetadata("published")));
        verify(darkTrackingRepository).findByIdArkNaanAndIdOaiIdIn("12345", List.of("published"));
        rule.clearBatch();
        when(darkTrackingRepository.findById(DarkTrackingRecordId.of("12345", "published")))
                .thenReturn(Optional.of(published));
        assertTrue(rule.transform(snapshot, record, new OAIRecordMetadata("published")));
    }

    @Test
    void looksUpIdentifierRewrittenByAnEarlierRule() throws Exception {
        var snapshot = snapshotMetadata();
        var published = new DarkTrackingRecord();
        published.setArk("ark:12345/abc");
        published.setState(DarkTrackingState.PUBLISHED);
        when(darkNetworkSettingsResolver.resolveArkNaan(anyMap(), eq("TEST(id:1)"))).thenReturn("12345");
        rule.prepareBatch(snapshot, List.of("old"));
        when(record.getIdentifier()).thenReturn("new");
        when(darkTrackingRepository.findById(DarkTrackingRecordId.of("12345", "new")))
                .thenReturn(Optional.of(published));
        assertTrue(rule.transform(snapshot, record, new OAIRecordMetadata("new")));
    }

    @Test
    @DisplayName("Inject ARK only when record is published")
    void injectsPublishedArk() throws Exception {
        DarkTrackingRecord trackingRecord = new DarkTrackingRecord();
        trackingRecord.setOaiId("oai:test:1");
        trackingRecord.setArkNaan("12345");
        trackingRecord.setArk("ark:12345/abc");
        trackingRecord.setState(DarkTrackingState.PUBLISHED);

        when(record.getIdentifier()).thenReturn("oai:test:1");
        when(darkNetworkSettingsResolver.resolveArkNaan(anyMap(), eq("TEST(id:1)"))).thenReturn("12345");
        when(darkTrackingRepository.findById(DarkTrackingRecordId.of("12345", "oai:test:1"))).thenReturn(Optional.of(trackingRecord));

        OAIRecordMetadata metadata = new OAIRecordMetadata("oai:test:1");
        boolean transformed = rule.transform(snapshotMetadata(), record, metadata);

        assertTrue(transformed);
        assertEquals(List.of("ark:12345/abc"), metadata.getFieldOcurrences("dc.identifier.dark"));
        verify(darkTrackingRepository).findById(DarkTrackingRecordId.of("12345", "oai:test:1"));
    }

    @ParameterizedTest
    @EnumSource(value = DarkTrackingState.class, names = "PUBLISHED", mode = EnumSource.Mode.EXCLUDE)
    void skipsNonPublishedArk(DarkTrackingState state) throws Exception {
        DarkTrackingRecord trackingRecord = new DarkTrackingRecord();
        trackingRecord.setOaiId("oai:test:2");
        trackingRecord.setArkNaan("12345");
        trackingRecord.setArk("ark:12345/def");
        trackingRecord.setState(state);

        when(record.getIdentifier()).thenReturn("oai:test:2");
        when(darkNetworkSettingsResolver.resolveArkNaan(anyMap(), eq("TEST(id:1)"))).thenReturn("12345");
        when(darkTrackingRepository.findById(DarkTrackingRecordId.of("12345", "oai:test:2"))).thenReturn(Optional.of(trackingRecord));

        OAIRecordMetadata metadata = new OAIRecordMetadata("oai:test:2");
        boolean transformed = rule.transform(snapshotMetadata(), record, metadata);

        assertFalse(transformed);
        assertTrue(metadata.getFieldOcurrences("dc.identifier.dark").isEmpty());
    }

    @Test
    @DisplayName("Do not inject duplicated ARK when metadata already contains it")
    void skipsDuplicatedPublishedArk() throws Exception {
        DarkTrackingRecord trackingRecord = new DarkTrackingRecord();
        trackingRecord.setOaiId("oai:test:3");
        trackingRecord.setArkNaan("12345");
        trackingRecord.setArk("ark:12345/ghi");
        trackingRecord.setState(DarkTrackingState.PUBLISHED);

        when(record.getIdentifier()).thenReturn("oai:test:3");
        when(darkNetworkSettingsResolver.resolveArkNaan(anyMap(), eq("TEST(id:1)"))).thenReturn("12345");
        when(darkTrackingRepository.findById(DarkTrackingRecordId.of("12345", "oai:test:3"))).thenReturn(Optional.of(trackingRecord));

        OAIRecordMetadata metadata = new OAIRecordMetadata("oai:test:3");
        metadata.addFieldOcurrence(DarkIdentifierAddRule.DC_IDENTIFIER_DARK, "ark:12345/ghi");

        boolean transformed = rule.transform(snapshotMetadata(), record, metadata);

        assertFalse(transformed);
        assertEquals(1, metadata.getFieldOcurrences(DarkIdentifierAddRule.DC_IDENTIFIER_DARK).size());
        assertEquals("ark:12345/ghi", metadata.getFieldOcurrences(DarkIdentifierAddRule.DC_IDENTIFIER_DARK).get(0));
    }

    @Test
    void appendsOnlyOnceToConfiguredFieldAndPreservesOtherIdentifiers() throws Exception {
        rule.setTargetFieldName("dc.identifier.uri");
        rule.validateConfiguration();
        var tracking = new DarkTrackingRecord();
        tracking.setArk("ark:12345/abc");
        tracking.setState(DarkTrackingState.PUBLISHED);
        when(record.getIdentifier()).thenReturn("oai:test:1");
        when(darkNetworkSettingsResolver.resolveArkNaan(anyMap(), eq("TEST(id:1)"))).thenReturn("12345");
        when(darkTrackingRepository.findById(DarkTrackingRecordId.of("12345", "oai:test:1")))
                .thenReturn(Optional.of(tracking));

        var metadata = new OAIRecordMetadata("oai:test:1");
        metadata.addFieldOcurrence("dc.identifier.uri", "https://example.org/item");
        assertTrue(rule.transform(snapshotMetadata(), record, metadata));
        assertFalse(rule.transform(snapshotMetadata(), record, metadata));
        assertEquals(List.of("https://example.org/item", "ark:12345/abc"), metadata.getFieldOcurrences("dc.identifier.uri"));
        assertTrue(metadata.getFieldOcurrences("dc.identifier.dark").isEmpty());
    }

    @Test
    void skipsRecordWithoutLocalTracking() throws Exception {
        when(record.getIdentifier()).thenReturn("oai:test:absent");
        when(darkNetworkSettingsResolver.resolveArkNaan(anyMap(), eq("TEST(id:1)"))).thenReturn("12345");
        var metadata = new OAIRecordMetadata("oai:test:absent");
        assertFalse(rule.transform(snapshotMetadata(), record, metadata));
        assertTrue(metadata.getFieldOcurrences("dc.identifier.dark").isEmpty());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"dc.identifier.*", "dc..identifier", "dc.identifier:", "dc identifier"})
    void rejectsInvalidDestination(String field) {
        rule.setTargetFieldName(field);
        assertThrows(IllegalArgumentException.class, rule::validateConfiguration);
    }

    private SnapshotMetadata snapshotMetadata() {
        Network network = new Network();
        network.setAcronym("TEST");
        org.springframework.test.util.ReflectionTestUtils.setField(network, "id", 1L);
        network.setAttributes(java.util.Map.of("ark_naan", "12345"));

        SnapshotMetadata snapshotMetadata = new SnapshotMetadata();
        snapshotMetadata.setNetwork(network);
        return snapshotMetadata;
    }
}
