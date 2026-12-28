package org.lareferencia.contrib.dark.services;

import java.net.URI;
import org.lareferencia.core.metadata.OAIRecordMetadata;
import org.springframework.stereotype.Service;

/** Validate the selected destination and expose the rule's label for evaluation. */
@Service
public class UrlExtractionService {
    public enum Source { TRANSFORMER, LANDING_PAGE, OAI_HOST, HANDLE, DOI, OTHER }
    public record Selection(String url, Source source) {}

    public Selection read(OAIRecordMetadata metadata) {
        for (String value : metadata.getFieldOcurrences("dark.target:value")) {
            try {
                URI uri = URI.create(value.trim());
                if (uri.getHost() != null && ("https".equalsIgnoreCase(uri.getScheme())
                        || "http".equalsIgnoreCase(uri.getScheme()))) {
                    return new Selection(uri.toString(), source(metadata));
                }
            } catch (IllegalArgumentException ignored) {
                // Ignore malformed values from custom profiles.
            }
        }
        return null;
    }

    private Source source(OAIRecordMetadata metadata) {
        for (String label : metadata.getFieldOcurrences("dark.targetSource:value"))
            for (Source source : Source.values()) if (source.name().equals(label)) return source;
        return Source.TRANSFORMER;
    }
}
