package org.lareferencia.contrib.dark.services;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.lareferencia.core.metadata.MDFormatTransformerService;
import org.lareferencia.core.metadata.MDFormatTranformationException;
import org.lareferencia.core.metadata.OAIRecordMetadata;
import org.springframework.stereotype.Service;

/** Restrict the installed direct crosswalks to XML formats understood by the resolver. */
@Service
public class DarkCrosswalks {
    private static final List<String> TARGETS = List.of("xoai", "xoai_openaire", "dim", "mods", "oai_dc", "openaire4", "datacite");
    private final MDFormatTransformerService formats;

    public DarkCrosswalks(MDFormatTransformerService formats) {
        this.formats = formats;
    }

    public Map<String, List<String>> available() {
        var result = new LinkedHashMap<String, List<String>>();
        for (String source : formats.getSourceMetadataFormats()) {
            var targets = TARGETS.stream().filter(target -> supports(source, target)).toList();
            if (!targets.isEmpty()) result.put(source, targets);
        }
        return result;
    }

    public boolean supports(String source, String target) {
        if (source.equals(target) || !TARGETS.contains(target)) return false;
        try {
            return formats.getMDTransformer(source, target) != null;
        } catch (MDFormatTranformationException missing) {
            return false;
        }
    }

    public String convert(String source, String target, String id, String original) {
        try {
            var input = new OAIRecordMetadata(id, original);
            var crosswalk = formats.getMDTransformer(source, target);
            // Evaluation, preview and deposit share the same stateful XSLT transformer.
            String xml;
            synchronized (crosswalk) {
                xml = crosswalk.transformToString(input.getDOMDocument());
            }
            if (xml == null || xml.isBlank()) throw new IllegalStateException("Empty crosswalk result");
            new OAIRecordMetadata(id, xml);
            return xml;
        } catch (Exception failure) {
            throw new DarkPreparationException(DarkPreparationException.Reason.TRANSFORMATION,
                    "L2 conversion failed for " + source + " -> " + target + ": " + failure.getMessage());
        }
    }
}
