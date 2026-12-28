package org.lareferencia.contrib.dark.services;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import org.lareferencia.core.domain.Transformer;
import org.lareferencia.core.domain.TransformerRule;
import org.lareferencia.core.metadata.OAIRecordMetadata;
import org.lareferencia.core.metadata.SnapshotMetadata;
import org.lareferencia.core.repository.catalog.OAIRecord;
import org.lareferencia.core.repository.jpa.TransformerRepository;
import org.lareferencia.core.service.validation.ValidationService;
import org.lareferencia.core.worker.validation.ITransformer;
import org.lareferencia.core.worker.validation.ValidationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

@Service
public class DarkL1TransformerService {
    private final TransformerRepository transformers;
    private final ValidationService validation;
    private final DarkLevel1MetadataService level1;

    public DarkL1TransformerService(TransformerRepository transformers, ValidationService validation,
            DarkLevel1MetadataService level1) {
        this.transformers = transformers;
        this.validation = validation;
        this.level1 = level1;
    }

    public static com.fasterxml.jackson.databind.JsonNode template(String schema) {
        String filename = switch (schema) {
            case "xoai" -> "dark-l1-base-v1.json";
            case "xoai_openaire" -> "dark-l1-xoai-openaire.json";
            case "enrichment" -> "dark-published-ark.json";
            default -> throw new IllegalArgumentException("No packaged L1 transformer for " + schema);
        };
        try (var input = DarkL1TransformerService.class.getResourceAsStream("/transformers/" + filename)) {
            if (input == null) throw new IllegalStateException("Missing L1 template " + filename);
            return new ObjectMapper().readTree(input);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read template " + filename, e);
        }
    }

    /** Use the same rule deserialization and ordering as a stored profile. */
    public ITransformer packaged(String schema) {
        try {
            var configuration = template(schema).path("configuration");
            var model = new Transformer();
            model.setName(configuration.path("name").asText());
            for (var entry : configuration.path("rules")) {
                var rule = new TransformerRule();
                rule.setName(entry.path("name").asText());
                rule.setRunorder(entry.path("runOrder").asInt());
                var config = (ObjectNode) entry.get("configuration");
                config.put("@class", entry.path("className").asText());
                rule.setJsonserialization(config.toString());
                model.getRules().add(rule);
            }
            return validation.createTransformerFromModel(model);
        } catch (ValidationException e) {
            throw new IllegalStateException("Cannot load L1 template " + schema, e);
        }
    }

    /** Materialize the ordered rules once per run while the persistent rule collection is available. */
    @Transactional(readOnly = true)
    public ITransformer load(Long id) {
        if (id == null) throw new IllegalArgumentException("Missing transformer ID");
        var profile = transformers.findById(id)
                .orElseThrow(() -> new IllegalStateException("L1 transformer " + id + " was not found"));
        try {
            return validation.createTransformerFromModel(profile);
        } catch (ValidationException e) {
            throw new IllegalStateException("Could not load L1 transformer " + id + ": " + e.getMessage(), e);
        }
    }

    /** Applies rules to the caller's per-record working DOM; L2 remains the original XML string. */
    public Map<String, Object> transform(ITransformer transformer, SnapshotMetadata snapshot, OAIRecord record,
            OAIRecordMetadata workingMetadata) throws ValidationException {
        apply(transformer, snapshot, record, workingMetadata);
        return level1.readTransformedMetadata(workingMetadata);
    }

    void apply(ITransformer transformer, SnapshotMetadata snapshot, OAIRecord record,
            OAIRecordMetadata workingMetadata) throws ValidationException {
        // Source records must not supply their own prepared output.
        for (var node : workingMetadata.getFieldNodesByXPath("/*/*[@name='dark']//*[@name='value']"))
            workingMetadata.removeNode(node);
        // A rule may also rewrite the catalogue identifier.
        var workingRecord = new OAIRecord(record.getId(), record.getIdentifier(), record.getDatestamp(),
                record.getOriginalMetadataHash(), record.isDeleted());
        workingRecord.setChangeType(record.getChangeType());
        transformer.transform(snapshot, workingRecord, workingMetadata);
    }
}
