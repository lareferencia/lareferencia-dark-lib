package org.lareferencia.contrib.dark.services;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.lareferencia.core.metadata.OAIRecordMetadata;
import org.springframework.stereotype.Service;

/** Serialize the transformer output without inspecting the source vocabulary. */
@Service
public class DarkLevel1MetadataService {
    public Map<String, Object> readTransformedMetadata(OAIRecordMetadata metadata) {
        var result = new LinkedHashMap<String, Object>();
        String title = first(metadata, "dark.title");
        if (title == null) throw new DarkPreparationException(DarkPreparationException.Reason.MISSING_TITLE,
                "L1 transformer produced no dark.title");
        result.put("title", title);
        var authors = values(metadata, "dark.author");
        if (!authors.isEmpty()) result.put("authors", authors);
        String year = first(metadata, "dark.year");
        if (year != null && year.matches("[0-9]{4}") && Integer.parseInt(year) > 0)
            result.put("year", Integer.parseInt(year));
        put(result, "resource_type", first(metadata, "dark.type"));
        for (String field : List.of("language", "publisher", "rights"))
            put(result, field, first(metadata, "dark." + field));
        var identifiers = new ArrayList<Map<String, String>>();
        for (String schema : List.of("doi", "handle", "ark", "urn"))
            for (String value : values(metadata, "dark.identifier." + schema))
                identifiers.add(Map.of("schema", schema, "value", value));
        if (!identifiers.isEmpty()) result.put("alternate_identifiers", identifiers);
        return result;
    }

    private static void put(Map<String, Object> result, String name, String value) {
        if (value != null) result.put(name, value);
    }

    private static String first(OAIRecordMetadata metadata, String field) {
        return values(metadata, field).stream().findFirst().orElse(null);
    }

    private static List<String> values(OAIRecordMetadata metadata, String field) {
        // Intermediate values such as dark.year.issued are never final L1 output.
        return metadata.getFieldOcurrences(field + ":value").stream().map(String::trim).filter(v -> !v.isEmpty()).toList();
    }
}
