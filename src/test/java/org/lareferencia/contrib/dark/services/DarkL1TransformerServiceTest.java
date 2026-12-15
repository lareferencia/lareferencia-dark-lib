package org.lareferencia.contrib.dark.services;

import org.junit.jupiter.api.Test;
import org.lareferencia.core.metadata.OAIRecordMetadata;
import org.lareferencia.core.metadata.SnapshotMetadata;
import org.lareferencia.core.repository.catalog.OAIRecord;
import org.lareferencia.core.repository.jpa.TransformerRepository;
import org.lareferencia.core.service.validation.ValidationService;
import org.lareferencia.core.worker.validation.ITransformer;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DarkL1TransformerServiceTest {
    private final DarkLevel1MetadataService reader = new DarkLevel1MetadataService();

    @Test
    void isolatesRuleChangesFromTheCatalogueRecordAndSourceXml() throws Exception {
        var service = new DarkL1TransformerService(mock(TransformerRepository.class),
                mock(ValidationService.class), reader);
        var transformer = mock(ITransformer.class);
        var record = OAIRecord.create("oai:1", null, "hash", false);
        var snapshot = new SnapshotMetadata();
        String xml = "<metadata><element name='dc'><element name='title'><field name='value'>Título</field></element></element></metadata>";
        when(transformer.transform(same(snapshot), any(), any())).thenAnswer(invocation -> {
            OAIRecord copy = invocation.getArgument(1);
            copy.setIdentifier("changed-by-rule");
            OAIRecordMetadata metadata = invocation.getArgument(2);
            metadata.addFieldOcurrence("dark.title", metadata.getFieldOcurrences("dc.title").get(0));
            return true;
        });

        var workingMetadata = new OAIRecordMetadata("oai:1", xml);
        assertEquals(Map.of("title", "Título"), service.transform(transformer, snapshot, record, workingMetadata));
        assertEquals(List.of("Título"), workingMetadata.getFieldOcurrences("dark.title"));
        assertEquals("oai:1", record.getIdentifier());
        assertTrue(new OAIRecordMetadata("oai:1", xml).getFieldOcurrences("dark.title").isEmpty());
    }

    @Test
    void onlyAPreparedNonblankTitleIsRequired() throws Exception {
        var metadata = new OAIRecordMetadata("oai:1");
        metadata.addFieldOcurrence("dc.title", "Original");
        metadata.addFieldOcurrence("dark.title", " ");
        assertThrows(IllegalArgumentException.class, () -> reader.readTransformedMetadata(metadata));
        metadata.addFieldOcurrence("dark.title", "Título preparado");
        assertEquals(Map.of("title", "Título preparado"), reader.readTransformedMetadata(metadata));
    }

    @Test
    void serializesOnlyFinalFieldsWithoutInferringSourceValues() throws Exception {
        var metadata = new OAIRecordMetadata("oai:1");
        metadata.addFieldOcurrence("dark.title", "Atlas");
        metadata.addFieldOcurrence("dark.type.literal", "article");
        metadata.addFieldOcurrence("dark.year.issued", "2018");
        metadata.addFieldOcurrence("dc.language", "spa");
        metadata.addFieldOcurrence("dc.publisher", "Press");
        metadata.addFieldOcurrence("dc.identifier", "10.1234/atlas");
        metadata.addFieldOcurrence("dark.rights", "openAccess");
        assertEquals(Map.of("title", "Atlas", "rights", "openAccess"), reader.readTransformedMetadata(metadata));
        metadata.addFieldOcurrence("dark.type", "custom");
        metadata.addFieldOcurrence("dark.year", "2019");
        metadata.addFieldOcurrence("dark.identifier.doi", "10.1234/demo");
        var result = reader.readTransformedMetadata(metadata);
        assertEquals("custom", result.get("resource_type"));
        assertEquals(2019, result.get("year"));
        assertEquals(List.of(Map.of("schema", "doi", "value", "10.1234/demo")), result.get("alternate_identifiers"));
    }

    @Test
    void distinguishesMissingProfilesFromAnUnconfiguredSelection() {
        var profiles = mock(TransformerRepository.class);
        var service = new DarkL1TransformerService(profiles, mock(ValidationService.class), reader);
        assertThrows(IllegalArgumentException.class, () -> service.load(null));
        verifyNoInteractions(profiles);
        assertThrows(IllegalStateException.class, () -> service.load(40L));
    }
}
