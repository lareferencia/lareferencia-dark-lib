package org.lareferencia.contrib.dark.services;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.lareferencia.core.metadata.OAIRecordMetadata;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("DarkLevel1MetadataService tests")
class DarkLevel1MetadataServiceTest {

    private final DarkLevel1MetadataService service = new DarkLevel1MetadataService();

    static DarkL1TransformerService profiles() {
        var validation = new org.lareferencia.core.service.validation.ValidationService();
        org.springframework.test.util.ReflectionTestUtils.setField(validation, "serializer",
                new org.lareferencia.core.worker.validation.RuleSerializer());
        return new DarkL1TransformerService(null, validation, new DarkLevel1MetadataService());
    }

    static void apply(OAIRecordMetadata metadata, String origin) throws Exception {
        apply(metadata, origin, "xoai");
    }

    private static void apply(OAIRecordMetadata metadata, String origin, String schema) throws Exception {
        var profile = profiles();
        var network = new org.lareferencia.core.domain.Network();
        network.setOriginURL(origin);
        var snapshot = new org.lareferencia.core.metadata.SnapshotMetadata(1L);
        snapshot.setNetwork(network);
        var record = org.lareferencia.core.repository.catalog.OAIRecord.create(metadata.getIdentifier(), null, "hash", false);
        profile.apply(profile.packaged(schema), snapshot, record, metadata);
    }

    private Map<String, Object> transform(OAIRecordMetadata metadata) throws Exception {
        apply(metadata, null);
        return service.readTransformedMetadata(metadata);
    }


    @ParameterizedTest
    @CsvSource({
            "xoai,          dc.title.none,          spa, es, es",
            "xoai_openaire, datacite.titles.title, spa, es, es",
            "xoai,          dc.title.none,          por, pt, pt",
            "xoai_openaire, datacite.titles.title, und, es, und"
    })
    void normalizesTheFirstLanguageEvenWhenItsTranslationIsAlsoInTheSource(
            String schema, String titleField, String first, String second, String expected) throws Exception {
        var metadata = new OAIRecordMetadata("oai:languages");
        metadata.addFieldOcurrence(titleField, "Atlas");
        metadata.addFieldOcurrence("dc.language", first);
        metadata.addFieldOcurrence("dc.language", second);

        apply(metadata, null, schema);

        assertEquals(List.of(first, second), metadata.getFieldOcurrences("dark.language.raw:value"));
        assertEquals(List.of(expected), metadata.getFieldOcurrences("dark.language:value"));
        assertEquals(expected, service.readTransformedMetadata(metadata).get("language"));
    }

    @Test
    void prefersCoarAndSkipsUnknownTypesAndLocalIdentifiers() throws Exception {
        var metadata = new OAIRecordMetadata("oai:1");
        metadata.addFieldOcurrence("dc.title", "Atlas");
        metadata.addFieldOcurrence("dc.type", "Local");
        metadata.addFieldOcurrence("dc.identifier", "internal-37");
        assertEquals(Map.of("title", "Atlas"), transform(metadata));
        metadata = new OAIRecordMetadata("oai:1");
        metadata.addFieldOcurrence("dc.title", "Atlas");
        metadata.addFieldOcurrence("dc.type", "article");
        metadata.addFieldOcurrence("dc.type.coar", "https://purl.org/coar/resource_type/c_2f33");
        metadata.addFieldOcurrence("dc.rights", "CC-BY");
        metadata.addFieldOcurrence("dc.rights", "Acesso aberto");
        var result = transform(metadata);
        assertEquals("http://purl.org/coar/resource_type/c_2f33", result.get("resource_type"));
        assertEquals("http://purl.org/coar/access_right/c_abf2", result.get("rights"));
    }

    @Test
    @DisplayName("Build canonical minimal metadata from original XML")
    void buildsCanonicalMetadata() throws Exception {
        OAIRecordMetadata metadata = new OAIRecordMetadata("oai:test:1");
        metadata.addFieldOcurrence("dc.title", "Documento demo");
        metadata.addFieldOcurrence("dc.creator", "Ada Lovelace");
        metadata.addFieldOcurrence("dc.creator.por", "Grace Hopper");
        metadata.addFieldOcurrence("dc.creator.Lattes.pt_BR", "http://lattes.cnpq.br/1");
        metadata.addFieldOcurrence("dc.creator.ID", "1234");
        metadata.addFieldOcurrence("dc.date", "2026-03-24");
        metadata.addFieldOcurrence("dc.publisher", "LA Referencia");
        metadata.addFieldOcurrence("dc.type", "article");
        metadata.addFieldOcurrence("dc.language", "es_AR");
        metadata.addFieldOcurrence("dc.description", "Resumen corto");
        metadata.addFieldOcurrence("dc.subject", "Open Science");
        metadata.addFieldOcurrence("dc.rights", "CC-BY");
        metadata.addFieldOcurrence("dc.identifier", "oai:test:1");
        metadata.addFieldOcurrence("dc.identifier", "10.1234/demo");
        metadata.addFieldOcurrence("dc.identifier", "https://example.org/resource/1");
        metadata.addFieldOcurrence("dc.identifier", "https://alt.example.org/resource/1");

        Map<String, Object> result = transform(metadata);

        assertEquals(8, result.size());
        assertEquals("Documento demo", result.get("title"));
        assertEquals(List.of("Ada Lovelace", "Grace Hopper"), result.get("authors"));
        assertEquals(2026, result.get("year"));
        assertEquals("LA Referencia", result.get("publisher"));
        assertEquals("http://purl.org/coar/resource_type/c_6501", result.get("resource_type"));
        assertEquals("es", result.get("language"));
        assertFalse(result.containsKey("abstract"));
        assertFalse(result.containsKey("subjects"));
        assertEquals("CC-BY", result.get("rights"));
        assertEquals(List.of(
                Map.of("schema", "doi", "value", "10.1234/demo")), result.get("alternate_identifiers"));
        assertFalse(result.containsKey("alternate_urls"));
    }

    @Test
    @DisplayName("Read qualified XOAI creator fields from harvested XML")
    void readsQualifiedXoaiCreator() throws Exception {
        String xml = """
                <metadata>
                  <element name="dc">
                    <element name="title"><element name="none"><field name="value">Documento BR</field></element></element>
                    <element name="creator"><element name="none"><field name="value">Pessoa, Exemplo|||0000-0001</field></element></element>
                    <element name="date"><element name="issued"><field name="value">1897-04-03</field></element></element>
                    <element name="identifier">
                      <element name="doi"><field name="value">https://doi.org/10.5555/example</field></element>
                      <element name="uri"><field name="value">https://repository.example/item/1</field></element>
                    </element>
                  </element>
                </metadata>
                """;

        Map<String, Object> result = transform(new OAIRecordMetadata("oai:test:xoai", xml));

        assertEquals(List.of("Pessoa, Exemplo"), result.get("authors"));
        assertEquals(1897, result.get("year"));
        assertEquals(List.of(
                Map.of("schema", "doi", "value", "10.5555/example")), result.get("alternate_identifiers"));
        assertFalse(result.containsKey("alternate_urls"));
    }

    @Test
    @DisplayName("Collect creator and explicit contributor authors")
    void collectsExplicitAuthors() throws Exception {
        OAIRecordMetadata fallback = baseMetadata("oai:test:fallback");
        fallback.addFieldOcurrence("dc.contributor.author", "Autora Alternativa|||0000-0002");
        fallback.addFieldOcurrence("dc.contributor.editor", "Editor Ignorado");
        assertEquals(List.of("Autora Alternativa"),
                transform(fallback).get("authors"));

        OAIRecordMetadata preferred = baseMetadata("oai:test:preferred");
        preferred.addFieldOcurrence("dc.creator", "Creadora Principal");
        preferred.addFieldOcurrence("dc.contributor.author", "Autora Alternativa");
        assertEquals(List.of("Creadora Principal", "Autora Alternativa"),
                transform(preferred).get("authors"));
    }

    @Test
    @DisplayName("Apply date language and persistent identifier precedence")
    void normalizesOptionalMetadata() throws Exception {
        OAIRecordMetadata metadata = baseMetadata("oai:test:normalized");
        metadata.addFieldOcurrence("dc.creator", "Ada");
        metadata.addFieldOcurrence("dc.date.available", "2025-01-01");
        metadata.addFieldOcurrence("dc.date.created", "2001");
        metadata.addFieldOcurrence("dc.date.issued", "1999-05-01");
        metadata.addFieldOcurrence("dc.language", "spa");
        metadata.addFieldOcurrence("dc.description.tableofcontents", "No es un resumen");
        metadata.addFieldOcurrence("dc.description", "Resumen general");
        metadata.addFieldOcurrence("dc.description.abstract", "Resumen preferido");
        metadata.addFieldOcurrence("dc.identifier", "https://hdl.handle.net/1234/5678");
        metadata.addFieldOcurrence("dc.identifier", "https://example.org/alternate");

        Map<String, Object> result = transform(metadata);

        assertEquals(1999, result.get("year"));
        assertEquals("es", result.get("language"));
        assertFalse(result.containsKey("abstract"));
        assertEquals(List.of(
                Map.of("schema", "handle", "value", "hdl:1234/5678")), result.get("alternate_identifiers"));
        assertFalse(result.containsKey("alternate_urls"));
    }

    @Test
    @DisplayName("Keep the author when no publication year can be extracted")
    void omitsUnparseableYear() throws Exception {
        var metadata = new OAIRecordMetadata("oai:test:undated");
        metadata.addFieldOcurrence("dc.title", "Sin fecha");
        metadata.addFieldOcurrence("dc.creator", "Ada");
        metadata.addFieldOcurrence("dc.date.issued", "s. f.");

        var result = transform(metadata);

        assertEquals(List.of("Ada"), result.get("authors"));
        assertFalse(result.containsKey("year"));
    }

    @Test
    @DisplayName("Keep the publication year when authors are absent")
    void omitsMissingAuthors() throws Exception {
        var metadata = baseMetadata("oai:test:anonymous");
        var result = transform(metadata);

        assertEquals(2026, result.get("year"));
        assertFalse(result.containsKey("authors"));
    }

    @Test
    void rejectsSpoofedOutputAndOmitsAmbiguousYears() throws Exception {
        var metadata = new OAIRecordMetadata("id");
        metadata.addFieldOcurrence("dark.title", "Untrusted");
        metadata.addFieldOcurrence("dc.title", "Real");
        metadata.addFieldOcurrence("dc.date.issued", "2010");
        metadata.addFieldOcurrence("dc.date.issued", "2020");
        metadata.addFieldOcurrence("dc.date.created", "2008");
        assertEquals(Map.of("title", "Real"), transform(metadata));
    }

    @ParameterizedTest
    @CsvSource({
            "dc.relation.citationedition,    Año 2022,       dark.year.edition",
            "dc.relation.citationedition.es, Año 2022,       dark.year.edition",
            "dc.identifier.citation,         Revista (2022), dark.year.citation",
            "dc.identifier.citation.es,      Revista (2022), dark.year.citation"
    })
    void aBareYearInTheSourceDoesNotSuppressAnExtractedYear(
            String source, String text, String destination) throws Exception {
        var metadata = new OAIRecordMetadata("oai:year");
        metadata.addFieldOcurrence("dc.title", "Atlas");
        metadata.addFieldOcurrence(source, text);
        metadata.addFieldOcurrence(source, "2022");

        assertEquals(2022, transform(metadata).get("year"));
        assertEquals(List.of("2022"), metadata.getFieldOcurrences(destination));
    }

    @Test
    void extractsEachYearOnceAndPrefersEditionOverCitation() throws Exception {
        var metadata = new OAIRecordMetadata("oai:edition");
        metadata.addFieldOcurrence("dc.title", "Atlas");
        metadata.addFieldOcurrence("dc.relation.citationedition", "Año 2022");
        metadata.addFieldOcurrence("dc.relation.citationedition.es", "Año 2022");
        metadata.addFieldOcurrence("dc.identifier.citation.es", "Revista (2020)");

        assertEquals(2022, transform(metadata).get("year"));
        assertEquals(List.of("2022"), metadata.getFieldOcurrences("dark.year.edition"));
        assertEquals(List.of("2020"), metadata.getFieldOcurrences("dark.year.citation"));
    }

    @Test
    void aRepeatedEditionYearDoesNotLetAnOlderCitationOverrideIt() throws Exception {
        var metadata = new OAIRecordMetadata("oai:edition-priority");
        metadata.addFieldOcurrence("dc.title", "Atlas");
        metadata.addFieldOcurrence("dc.relation.citationedition", "Año 2022");
        metadata.addFieldOcurrence("dc.relation.citationedition", "2022");
        metadata.addFieldOcurrence("dc.identifier.citation", "Revista (2020)");

        assertEquals(2022, transform(metadata).get("year"));
    }

    @Test
    void conflictingEditionsBlockFallbackToTheCitation() throws Exception {
        var metadata = new OAIRecordMetadata("oai:conflict");
        metadata.addFieldOcurrence("dc.title", "Atlas");
        metadata.addFieldOcurrence("dc.relation.citationedition", "Año 2022");
        metadata.addFieldOcurrence("dc.relation.citationedition", "2022");
        metadata.addFieldOcurrence("dc.relation.citationedition", "Año 2019");
        metadata.addFieldOcurrence("dc.identifier.citation", "Revista (2020)");

        assertFalse(transform(metadata).containsKey("year"));
        assertEquals(List.of("2022", "2019"), metadata.getFieldOcurrences("dark.year.edition"));
    }

    @Test
    void publicationDateStillTakesPrecedenceAndBareNumbersAreNotEditions() throws Exception {
        var metadata = new OAIRecordMetadata("oai:issued");
        metadata.addFieldOcurrence("dc.title", "Atlas");
        metadata.addFieldOcurrence("dc.date.issued", "2017");
        metadata.addFieldOcurrence("dc.relation.citationedition", "2022");
        metadata.addFieldOcurrence("dc.identifier.citation", "Revista (2020)");

        assertEquals(2017, transform(metadata).get("year"));
        assertEquals(List.of(), metadata.getFieldOcurrences("dark.year.edition"));
        assertEquals(List.of("2020"), metadata.getFieldOcurrences("dark.year.citation"));
    }

    @Test
    void declaredConceptsConstrainDisambiguationAndIdentifiersKeepTheirSchemas() throws Exception {
        var metadata = new OAIRecordMetadata("id");
        metadata.addFieldOcurrence("dc.title", "Atlas");
        metadata.addFieldOcurrence("dc.type.coar", "http://purl.org/coar/resource_type/c_6501");
        metadata.addFieldOcurrence("dc.type.coar", "http://purl.org/coar/resource_type/c_2df8fbb1");
        metadata.addFieldOcurrence("dc.type.driver", "info:eu-repo/semantics/article");
        metadata.addFieldOcurrence("dc.identifier", "ark:12345/item");
        metadata.addFieldOcurrence("dc.identifier", "urn:isbn:123");
        var result = transform(metadata);
        assertEquals("http://purl.org/coar/resource_type/c_6501", result.get("resource_type"));
        assertEquals(List.of(Map.of("schema", "ark", "value", "ark:12345/item"),
                Map.of("schema", "urn", "value", "urn:isbn:123")), result.get("alternate_identifiers"));
    }

    @Test
    @DisplayName("Require a title with text")
    void rejectsMissingOrBlankTitle() throws Exception {
        var metadata = new OAIRecordMetadata("oai:test:untitled");
        assertThrows(IllegalArgumentException.class,
                () -> transform(metadata));

        metadata.addFieldOcurrence("dc.title", "  ");
        assertThrows(IllegalArgumentException.class,
                () -> transform(metadata));
    }

    private OAIRecordMetadata baseMetadata(String id) throws Exception {
        OAIRecordMetadata metadata = new OAIRecordMetadata(id);
        metadata.addFieldOcurrence("dc.title", "Título");
        metadata.addFieldOcurrence("dc.date", "2026");
        return metadata;
    }
}
