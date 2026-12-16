package org.lareferencia.contrib.dark.services;

import org.lareferencia.contrib.dark.client.StageArkRequest;
import org.lareferencia.core.metadata.OAIRecordMetadata;
import org.lareferencia.core.metadata.OAIRecordMetadataParseException;
import org.lareferencia.core.metadata.SnapshotMetadata;
import org.lareferencia.core.repository.catalog.OAIRecord;
import org.lareferencia.core.worker.validation.ITransformer;
import org.lareferencia.core.worker.validation.ValidationException;
import org.springframework.stereotype.Service;

/** Shared deposit preparation for previews, collection evaluations and submissions. */
@Service
public class DarkStagePayloadService {
    @org.springframework.beans.factory.annotation.Autowired
    private DarkCrosswalks crosswalks;
    private final DarkProperties properties;
    private final UrlExtractionService urls;
    private final DarkLevel1MetadataService output;
    private final DarkL1TransformerService profiles;

    public DarkStagePayloadService(DarkProperties properties,
            UrlExtractionService urls, DarkLevel1MetadataService output, DarkL1TransformerService profiles) {
        this.properties = properties;
        this.urls = urls;
        this.output = output;
        this.profiles = profiles;
    }

    public record Profile(ITransformer main, ITransformer targetFallback, String targetSchema) {
        public Profile(ITransformer main, ITransformer targetFallback) {
            this(main, targetFallback, null);
        }
    }

    public Profile loadProfile(Long id, String source) {
        String target = properties.resolveL2Format(source);
        if (!source.equals(target) && !crosswalks.supports(source, target))
            throw new IllegalStateException("L2 crosswalk unavailable: " + source + " -> " + target);
        if (id == null) return new Profile(profiles.packaged(source), null, target);
        var fallback = "xoai".equals(source) || "xoai_openaire".equals(source) ? profiles.packaged(source) : null;
        return new Profile(profiles.load(id), fallback, target);
    }

    record DepositFormat(String source, String mediaType) {}

    DepositFormat depositFormat(String source) {
        if (source == null || source.isBlank() || source.codePointCount(0, source.length()) > 50) {
            throw new IllegalStateException("A source schema of up to 50 characters is required");
        }
        String mediaType = properties.getMetadataMediaType();
        String baseType = mediaType == null ? "" : mediaType.split(";", 2)[0].trim();
        if (baseType.isBlank() || baseType.codePointCount(0, baseType.length()) > 255) {
            throw new IllegalStateException("The base MIME type must contain 1 to 255 characters");
        }
        return new DepositFormat(source, mediaType);
    }

    public StageArkRequest prepare(Profile profile, SnapshotMetadata snapshot, OAIRecord record,
            String original, String sourceSchema) throws OAIRecordMetadataParseException, ValidationException {
        return prepare(profile, snapshot, record, original, depositFormat(sourceSchema)).request();
    }

    record Prepared(StageArkRequest request, UrlExtractionService.Source source) {}

    Prepared prepare(Profile profile, SnapshotMetadata snapshot, OAIRecord record, String original,
            DepositFormat format) throws OAIRecordMetadataParseException, ValidationException {
        String id = record.getIdentifier();
        if (original == null || original.isBlank()) {
            throw new DarkPreparationException(DarkPreparationException.Reason.TRANSFORMATION, "Empty deposit metadata");
        }
        var metadata = new OAIRecordMetadata(id, original);
        profiles.apply(profile.main(), snapshot, record, metadata);
        var selection = urls.read(metadata);
        if (selection == null && profile.targetFallback() != null) {
            // Custom rules may move identifiers. Resolve a missing URL on a fresh copy.
            var fallback = new OAIRecordMetadata(id, original);
            profiles.apply(profile.targetFallback(), snapshot, record, fallback);
            selection = urls.read(fallback);
        }
        if (selection == null) {
            throw new DarkPreparationException(DarkPreparationException.Reason.MISSING_TARGET, "No target URL could be extracted");
        }
        String target = selection.url();
        var level1 = output.readTransformedMetadata(metadata);
        String schema = profile.targetSchema() == null ? format.source() : profile.targetSchema();
        String level2 = format.source().equals(schema) ? original
                : crosswalks.convert(format.source(), schema, id, original);
        var request = StageArkRequest.builder()
                .authorityId(properties.getAuthorityId())
                .target(target)
                .minimalMetadata(level1)
                .originalMetadata(level2)
                .metadataSchema(schema)
                .metadataMediaType(format.mediaType())
                .build();
        return new Prepared(request, selection.source());
    }
}
