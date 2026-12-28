package org.lareferencia.contrib.dark.services;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.lareferencia.core.metadata.OAIRecordMetadata;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("UrlExtractionService tests")
class UrlExtractionServiceTest {

    private final UrlExtractionService service = new UrlExtractionService();

    @Test
    void ignoresIntermediateUrlsAndLabels() throws Exception {
        var metadata = new OAIRecordMetadata("id");
        metadata.addFieldOcurrence("dark.target.raw", "https://example.org/raw");
        metadata.addFieldOcurrence("dark.targetSource.raw", "OTHER");
        metadata.addFieldOcurrence("dark.target", "https://example.org/final");
        metadata.addFieldOcurrence("dark.targetSource", "DOI");
        assertEquals(new UrlExtractionService.Selection("https://example.org/final",
                UrlExtractionService.Source.DOI), service.read(metadata));
    }

    private String target(OAIRecordMetadata metadata) throws Exception {
        DarkLevel1MetadataServiceTest.apply(metadata, null);
        return service.read(metadata).url();
    }

    @Test
    @DisplayName("Prefer DOI URL when present")
    void prefersDoi() throws Exception {
        OAIRecordMetadata metadata = new OAIRecordMetadata("oai:test:1");
        metadata.addFieldOcurrence("dc.identifier", "https://repository.example.org/item/1");
        metadata.addFieldOcurrence("dc.identifier", "https://doi.org/10.1234/example");

        assertEquals("https://doi.org/10.1234/example", target(metadata));
    }

    @Test
    @DisplayName("Prefer Handle before an unrelated URL")
    void prefersHandleBeforeUnrelatedUrl() throws Exception {
        OAIRecordMetadata metadata = new OAIRecordMetadata("oai:test:2");
        metadata.addFieldOcurrence("dc.identifier", "https://repository.example.org/very/long/path");
        metadata.addFieldOcurrence("dc.identifier", "https://hdl.handle.net/12345/abc");

        assertEquals("https://hdl.handle.net/12345/abc", target(metadata));
    }

    @Test
    @DisplayName("Prefer first regular URL when DOI and Handle are absent")
    void prefersFirstRegularUrl() throws Exception {
        OAIRecordMetadata metadata = new OAIRecordMetadata("oai:test:3");
        metadata.addFieldOcurrence("dc.identifier", "https://short.example.org");
        metadata.addFieldOcurrence("dc.identifier", "https://repository.example.org/resources/document/123");

        assertEquals("https://short.example.org", target(metadata));
    }

    @Test
    @DisplayName("Fallback to Handle when it is the only candidate")
    void fallsBackToHandle() throws Exception {
        OAIRecordMetadata metadata = new OAIRecordMetadata("oai:test:4");
        metadata.addFieldOcurrence("dc.identifier", "https://hdl.handle.net/12345/abc");

        assertEquals("https://hdl.handle.net/12345/abc", target(metadata));
    }

    @Test
    void selectsLandingPageThenHostAndIgnoresUnrelatedFields() throws Exception {
        var metadata = new OAIRecordMetadata("id");
        metadata.addFieldOcurrence("dc.relation", "https://other.org/items/1");
        metadata.addFieldOcurrence("dc.identifier.uri", "https://");
        String origin = "https://repo.org/oai";
        DarkLevel1MetadataServiceTest.apply(metadata, origin);
        assertEquals(null, service.read(metadata));
        metadata.addFieldOcurrence("dc.identifier.doi", "https://doi.org/10.1234/abc");
        metadata.addFieldOcurrence("dc.identifier", "http://repo.org/view/1");
        DarkLevel1MetadataServiceTest.apply(metadata, origin);
        assertEquals(UrlExtractionService.Source.OAI_HOST, service.read(metadata).source());
        metadata.addFieldOcurrence("dc.identifier.uri", "https://library.org/handle/1/2");
        assertEquals("https://library.org/handle/1/2", target(metadata));
    }
}
