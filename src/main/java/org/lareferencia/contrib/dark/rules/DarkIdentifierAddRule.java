package org.lareferencia.contrib.dark.rules;

import java.util.Optional;

import org.lareferencia.contrib.dark.domain.DarkTrackingRecord;
import org.lareferencia.contrib.dark.domain.DarkTrackingRecordId;
import org.lareferencia.contrib.dark.domain.DarkTrackingState;
import org.lareferencia.contrib.dark.repositories.DarkTrackingRepository;
import org.lareferencia.contrib.dark.services.DarkNetworkSettingsResolver;
import org.lareferencia.core.domain.IOAIRecord;
import org.lareferencia.core.metadata.OAIRecordMetadata;
import org.lareferencia.core.metadata.SnapshotMetadata;
import org.lareferencia.core.worker.validation.AbstractTransformerRule;
import org.lareferencia.core.worker.validation.ValidatorRuleMeta;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Transformation rule that adds the DARK identifier to the metadata if it exists in the local repository.
 */
@Component
@ValidatorRuleMeta(
        category = "enrichment",
        documentation = {
            @ValidatorRuleMeta.Documentation(language = "es",
                    usage = "Usá esta regla en una red con NAAN configurado y seguimiento local de dARK. Busca el identificador OAI-PMH del registro en ese contexto y añade el ARK cuando figura como publicado. Si ese ARK ya está presente, la regla evita añadirlo de nuevo.",
                    example = "Si el seguimiento local indica ark:/12345/abc como PUBLISHED, el registro recibe ese valor en dc.identifier.dark. Con una asignación todavía pendiente, el XML se conserva sin cambios."),
            @ValidatorRuleMeta.Documentation(language = "en",
                    usage = "Use this rule on a network with a configured NAAN and local dARK tracking. It looks up the record’s OAI-PMH identifier in that context and adds the ARK once its state is published. An identical ARK already present is not appended again.",
                    example = "If tracking lists ark:/12345/abc as PUBLISHED, the record receives that value in dc.identifier.dark. With a pending assignment the XML stays as it was."),
            @ValidatorRuleMeta.Documentation(language = "pt",
                    usage = "Use esta regra numa rede com um NAAN configurado e com registos locais de atribuição de ARK pelo dARK. A regra procura o identificador OAI-PMH do registo nesse contexto e acrescenta o ARK quando está publicado. Um ARK idêntico já presente não é acrescentado novamente.",
                    example = "Se o registo local indicar ark:/12345/abc como PUBLISHED, o registo recebe esse valor em dc.identifier.dark. Se a atribuição estiver pendente, o XML mantém-se.")
        },
        name = "Agregar identificador ARK publicado",
        help = "Agrega dc.identifier.dark con el ARK publicado cuando el tracking local ya está en estado PUBLISHED.")
public class DarkIdentifierAddRule extends AbstractTransformerRule {

    public static final String DC_IDENTIFIER_DARK = "dc.identifier.dark";

    @Autowired
    private DarkTrackingRepository darkTrackingRepository;

    @Autowired
    private DarkNetworkSettingsResolver darkNetworkSettingsResolver;

    public DarkIdentifierAddRule() {
    }

    @Override
    public boolean transform(SnapshotMetadata snapshotMetadata, IOAIRecord record, OAIRecordMetadata metadata) {
        if (snapshotMetadata == null || snapshotMetadata.getNetwork() == null) {
            return false;
        }

        String arkNaan;
        try {
            arkNaan = darkNetworkSettingsResolver.resolveArkNaan(
                    snapshotMetadata.getNetwork().getAttributes(),
                    snapshotMetadata.getNetwork().getAcronym() + "(id:" + snapshotMetadata.getNetwork().getId() + ")");
        } catch (IllegalStateException e) {
            return false;
        }

        Optional<DarkTrackingRecord> darkOptional = darkTrackingRepository.findById(
                DarkTrackingRecordId.of(arkNaan, record.getIdentifier()));

        if (darkOptional.isPresent()
                && darkOptional.get().getState() == DarkTrackingState.PUBLISHED
                && darkOptional.get().getArk() != null
                && !darkOptional.get().getArk().isBlank()) {
            String ark = darkOptional.get().getArk();
            if (metadata.getFieldOcurrences(DC_IDENTIFIER_DARK).contains(ark)) {
                return false;
            }
            metadata.addFieldOcurrence(DC_IDENTIFIER_DARK, ark);
            return true;
        }

        return false;
    }
}
