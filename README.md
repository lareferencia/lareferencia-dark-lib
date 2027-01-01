# LA Referencia DARK Library

DARK (decentralized ARK) library for persistent identifier minting and management.

## 🎯 Functionality

Provides integration with the dARK v1 service for reserving ARKs, staging Level 1
and original metadata, reconciling remote state, and publishing confirmed ARKs
into harvested records.

The bundled templates prepare Level 1 metadata from a copy of the stored XML.
Only the title is required among the bibliographic fields. Custom profiles
control author selection and formatting.

### Añadir el ARK publicado al XML cosechado

En **Transformadores**, añade la regla **Agregar identificador ARK publicado** al perfil de transformación de la red. También puedes importar el [perfil de una sola regla](src/main/resources/transformers/dark-published-ark.json). El campo XOAI de destino es `dc.identifier.dark` por defecto. Puedes elegir otro, por ejemplo `dc.identifier.uri`.

La regla consulta `dark_tracking_record` por el atributo `ark_naan` de la red y el identificador OAI-PMH del registro. Si el perfil también reescribe ese identificador, coloca primero la regla de ARK para que consulte el identificador de origen. Cuando el seguimiento indica `PUBLISHED`, añade el ARK y conserva los demás valores del campo. Si el mismo ARK ya está allí, omite la escritura. Puedes usar **Probar esta regla** para ver el resultado en un registro cosechado. La incorporación al XML se produce al ejecutar la transformación después de que el seguimiento refleje la publicación.

### Elegir el transformador L1

Cuando no hay un perfil seleccionado, dARK ejecuta la plantilla incluida para el formato almacenado de la red. Usa [dARK L1 XOAI](src/main/resources/transformers/dark-l1-base-v1.json) para `xoai` y [dARK L1 XOAI-OpenAIRE](src/main/resources/transformers/dark-l1-xoai-openaire.json) para `xoai_openaire`. Ambos formatos usan el mismo motor que los perfiles importados.

En **Identificadores dARK → Configuración → Plantillas incluidas** puedes descargar el JSON o elegir **Abrir en Transformadores**. El editor abre una copia en otra pestaña. **Guardar** crea el perfil con todas sus reglas y **Cancelar** descarta el borrador. Asígnala por formato o como excepción de una red. La excepción tiene prioridad sobre el perfil del formato, la selección general de **Configuración avanzada** y la plantilla incluida, en ese orden. Elegir la configuración del formato elimina la excepción. La evaluación permite probar otro perfil sin guardar cambios.

Debajo de **Formato de salida de L2**, la sección **Agregar el ARK publicado a los registros** ofrece la plantilla **dARK Enrichment**. Guarda una copia en Transformadores y asígnala como transformador principal o secundario en cada fuente que quieras enriquecer. La regla añade el ARK publicado a `dc.identifier.dark` por defecto, sin duplicarlo. Si se publica después, ejecuta una validación y transformación completa para incluir los registros cuyo XML no cambió.

Durante la validación, la regla consulta el seguimiento local una vez por página con el NAAN de la fuente y los identificadores OAI de la página. La vista previa mantiene la consulta individual. También se consulta individualmente un identificador que una regla anterior haya cambiado por otro que no figuraba en la página.

### Salida de L2

La conexión, L1, L2 y la configuración avanzada se editan por separado. Pulsa **Editar** en el bloque correspondiente y elige **Guardar** o **Cancelar** antes de editar otro bloque.

En **Formato de salida de L2**, cada fila muestra el formato de origen, el formato de envío y las conversiones disponibles para todas las fuentes de ese origen. Si no hay conversiones disponibles, se muestra el formato original sin selector. **Conservar original** mantiene el XML almacenado y su esquema. Puedes elegir un crosswalk bibliográfico directo instalado para cada formato de origen. La conversión parte del XML almacenado, independientemente de las reglas L1. El campo `metadata_schema` identifica el formato enviado. El antiguo ajuste `dark.metadata.schema` se ignora.

El crosswalk `xoai_openaire2xoai.xsl` convierte XOAI-OpenAIRE a XOAI de DSpace mediante `dim2xoai.xsl`. Conserva las etiquetas de idioma y las repeticiones. Los valores sin equivalente DC se almacenan en campos planos del esquema local, por ejemplo `local.creator.identifier`. Las dos estructuras de archivo usan `dc.relation.haspart`, `dc.format.mimetype` y `dc.rights.access`. La fuente y sus datos de paginación se guardan en `dc.source` y sus calificadores, el financiador en `dc.description.sponsorship`, la URI del proyecto en `dc.relation.project` y el tipo general en `dc.type.general`. OAI-DC exporta los campos DC sin sus calificadores y omite el esquema local. Los campos desconocidos conservan la ruta original aplanada. Se pierde la asociación entre los identificadores y cada autor, y también entre los datos de cada archivo o financiación. Para conservar esas relaciones, elige el original.

Al elegir una conversión, compara los dos XML en la vista previa y evalúa la colección antes del envío. Una conversión puede omitir campos y cambiar el hash del depósito. Si falla, la preparación del registro falla. Para volver al XML almacenado selecciona **Conservar original**.

### Salida del transformador

Desde RC7, las rutas simples de origen incluyen valores directos y descendientes. La plantilla **dARK L1 XOAI** usa `dc.title:value`, `dc.date:value` y `dc.type:value` para los valores directos. Así prioriza el título principal, evita usar la fecha de ingreso como año de publicación y deja las versiones fuera del tipo documental. Las rutas específicas conservan su prioridad.

Las copias de la plantilla guardadas en Transformadores no se actualizan automáticamente. Si usas una copia anterior, revisa los tres orígenes generales en las reglas 10, 50 y 70 y comprueba la vista previa de L1 antes de reanudar los depósitos.

La salida de L1 y la URL de destino se leen solo en sus campos finales. Un valor de trabajo como `dark.author.raw` no impide escribir `dark.author` ni se envía como autor. Lo mismo se aplica a `dark.year.issued` frente a `dark.year` y a los campos intermedios de `dark.target` y `dark.targetSource`.

Los perfiles guardados antes de este cambio conservan sus reglas. Antes de volver a enviar, verifica que produzcan los campos finales indicados abajo. Si utilizan únicamente campos intermedios como `dark.year.issued` o `dark.type.literal`, importa las nuevas plantillas y adapta las reglas locales, o selecciona la plantilla predeterminada. Se descartan los valores del grupo `dark` que ya existan en el XML de entrada.

| Salida | Contenido |
| --- | --- |
| `dark.title` | Título obligatorio |
| `dark.author` | Una ocurrencia por autor |
| `dark.year` | Año de cuatro dígitos |
| `dark.type` | URI del tipo documental COAR |
| `dark.language` | Código de idioma |
| `dark.publisher` | Editorial |
| `dark.rights` | Derechos, preferentemente URI de acceso COAR |
| `dark.identifier.doi`, `dark.identifier.handle`, `dark.identifier.ark`, `dark.identifier.urn` | Identificadores alternativos por esquema |
| `dark.target` | URL de destino, fuera de los ocho campos bibliográficos |

La regla **Seleccionar valores por prioridad** recorre los campos separados por comas hasta encontrar valores válidos. Solo escribe en un destino vacío. Las plantillas dan prioridad a la fecha de publicación, luego a la de creación y después a la genérica. Las fechas administrativas y los derechos no determinan el año de publicación.

#### Año de edición y de cita en XOAI

Cuando faltan esas fechas, la plantilla L1 de XOAI busca primero el año de
edición y después el año de la cita. Las reglas 51 y 52 extraen todos los años
distintos que coinciden con sus expresiones, tanto en valores directos como
bajo un idioma. La regla 55 elige el primer grupo con años válidos. Si ese
grupo contiene años contradictorios, L1 omite `year` y detiene la búsqueda.

| Edición | Cita | Año en L1 |
|---|---|---|
| `Año 2022`, `2022` | `Revista (2020)` | `2022` |
| `Año 2022`, `Año 2019` | `Revista (2020)` | Se omite por ambigüedad |
| `2022` | `Revista (2020)` | `2020`. Un número aislado no cumple el patrón de edición. |

Si usas una copia guardada de la plantilla XOAI, compara las reglas con la
versión incluida antes de editar el perfil. En las reglas 51 y 52 usa
**Seleccionar valores por prioridad** con `selection = all`. Conserva los
orígenes `dc.relation.citationedition` y `dc.identifier.citation`, los
destinos `dark.year.edition` y `dark.year.citation`, las expresiones y
el reemplazo `$1`. Retira las reglas 53 y 54 si solo repiten esas búsquedas
con `.*`. Conserva la regla 55 con `selection = unique` y verifica la vista
previa de L1. Las copias guardadas no se actualizan automáticamente.

#### Tipos, derechos e idiomas

Las reglas de equivalencia de tipos, derechos e idiomas se editan en cada plantilla. Los tipos locales completan las equivalencias comunes. Se conserva el tipo COAR declarado si es inequívoco. Las reglas de idioma convierten los códigos de tres letras cuando hay una equivalencia de dos letras.

En las dos plantillas L1, la regla 132 selecciona el primer idioma y la 133
escribe su equivalencia en `dark.language:value`. Si la fuente contiene
`spa` y después `es`, el valor intermedio `dark.language.raw = es` ya no
impide que L1 publique `"language": "es"`. La regla 134 conserva el primer
código cuando no hay equivalencia, por ejemplo `und`.

Si usas una copia guardada de XOAI o XOAI-OpenAIRE, revisa la regla 133
**Normalizar códigos ISO 639 de tres letras**. Para aplicar la corrección,
cambia solo el destino de `dark.language` a `dark.language:value` y comprueba
el idioma en la vista previa de L1. El XML de L2 conserva su configuración.

La petición al minter también requiere autoridad, URL de destino y XML L2. Para publicar un L1 sin autor o año, el minter y el resolver de destino deben admitir esos campos ausentes. La vista previa puede comprobarse antes de habilitar la publicación en ese destino.

### Selección de la URL de destino

El perfil L1 puede escribir una o más URL en `dark.target`. Se utiliza la primera URL HTTP o HTTPS válida con host. Cuando un perfil personalizado no produce una URL válida, la plantilla del formato recupera el destino en otra copia del XML original.

Si falta un destino válido, la vista previa, la evaluación y el envío recuperan las URL originales de `dc.identifier` y sus calificadores o de los identificadores DataCite de OpenAIRE, incluso si las reglas movieron esos campos. Se priorizan las rutas de registro (`/handle/`, `/items/`, `/article/view/`, `/id/eprint/`, `/record/`), luego el host de la fuente OAI, los resolutores Handle, DOI y finalmente cualquier otra URL HTTP o HTTPS. En cada grupo gana la primera coincidencia. La ruta es una heurística y puede corresponder a otro dominio. La selección se realiza localmente, sin consultar los enlaces.

La evaluación cuenta un criterio por registro apto. Los registros sin destino se incluyen en los motivos de fallo. Un cambio de destino puede producir una actualización en el próximo envío.

### Evaluar una colección antes del minting

En **Identificadores dARK → Evaluación de colecciones**, elige una red para ver su última cosecha terminada y el número de registros activos. Puedes probar la plantilla predeterminada del formato o elegir un transformador distinto del guardado en **Configuración**. La evaluación usa la preparación del envío sobre el catálogo completo, incluidos registros sin seguimiento. Se ejecuta en segundo plano y no reserva ARKs ni modifica la configuración.

El resultado incluye el porcentaje preparable, el primer motivo de fallo de cada registro y hasta cinco identificadores OAI por motivo. La cobertura de los ocho campos bibliográficos se calcula sobre los preparables. **Gestión de ARKs** reúne las acciones sobre ARKs existentes. El enlace de una evaluación permite volver a su resultado mientras siga en la memoria del cosechador.

The worker settings use nested configuration:

```properties
dark.minter.base-url=http://localhost:8001
dark.stage.page-size=100
dark.stage.max-pages-per-run=0
dark.reserve.batch-size=100
dark.reconcile.page-size=100
```

Set `dark.stage.max-pages-per-run=1` for a bounded first deployment; `0` means
unlimited. See [`tools/README.md`](tools/README.md) for the current mock API.

### Incremental and full staging

The supplied `dark.actions.xml` enables incremental scheduled runs for
`DARK_STAGE_ACTION`. Both modes read tracking rows by NAAN and OAI identifiers
once per catalog page. Reservations, retries and individual sends still
record their own attempts and results.

Incremental staging skips XML retrieval and L1/L2 preparation for a confirmed
`DRAFT` or `PUBLISHED` deposit from the same network with a matching source
hash, an ARK, a staging timestamp, a payload hash and no outstanding error.
The final log reports these skips in `skippedBySource`. Reconciliation still
checks pending remote states separately. A remote status alone cannot confirm
the payload of a failed attempt.

Run the network action with **Incremental** unchecked after changing L1 rules,
URL selection, L2 conversion or the deposit format. Set `dark.stage.max-pages-per-run`
to `0` for the whole collection. A full pass prepares the output again and
compares the stored SHA-256 with the digest of the target URL, L1, outgoing L2,
schema and media type. It does not force a new PUT for an unchanged confirmed
deposit. Selecting individual ARKs in the admin still performs remote preflight.

The hash uses UTF-8 JSON with object keys sorted at every depth. List order
and L2 text are significant. Run a full pass when upgrading from a previous
hash algorithm or when the source hashes of historical attempts are uncertain.
See the [local IBICT pilot evidence](docs/evidence/ibict-stage-fingerprint-20261128.json).

## Importing legacy ARK mappings

The administrative shell exposes `import-dark-legacy-csv` for mappings created
by the legacy integration. The command is part of this module and is available
from `lareferencia-shell` in every build profile.

The input must be a UTF-8 comma-separated CSV with this header row:

```csv
darkidentifier,oaiidentifier,datestamp,itemurl,lastmodified
```

Example:

```csv
ark:41046/001300001kq89,oai:repositorio.ufrn.br:123456789/46761,2025-07-31 12:28:05.320471,https://repositorio.ufrn.br/handle/123456789/46761,2025-09-27 00:18:26.628545
```

```text
import-dark-legacy-csv --path /data/legacy-dark.csv
import-dark-legacy-csv --path /data/legacy-dark.csv --apply
```

Without `--apply`, the command only validates the input and reports the rows it
would import. Imported rows preserve their existing ARK and enter `UPDATE`
state with no payload hash, so their first `DARK_STAGE_ACTION` sends the full
metadata to dARK without reserving a new ARK.

The importer extracts `ark_naan` from the ARK, maps the legacy dates to
`created_at` and `updated_at`, and preserves `itemurl` as `target_url`. It
rejects duplicate CSV mappings and stops on conflicts with an existing local
dARK record; an identical existing mapping is skipped, making a completed
import safe to run again.

Run the import before the first stage action for the affected network. Do not
run reconciliation first, because its purpose is to synchronize records that
have already been staged. The platform-level runbook is available at
[`docs/DARK_LEGACY_ARK_IMPORT.md`](../docs/DARK_LEGACY_ARK_IMPORT.md).

## 📄 License

Licensed under the **GNU Affero General Public License v3.0 (AGPL-3.0)**.  
See [LICENSE.txt](../LICENSE.txt) for complete terms.

## 📧 Support

**Email**: soporte@lareferencia.redclara.net

---

**LA Referencia** - Red Latinoamericana y de España de Ciencia Abierta  
Part of the LA Referencia Platform; Maven version inherited from `lareferencia-parent`.


## Autenticación DARK2 y gestión de claves

El módulo dARK del Admin del cosechador integra conexión, claves y activación en **Configuración del minter**. El administrador del cosechador y el del minter pueden ser personas distintas.

1. Guardar la URL HTTP o HTTPS del minter y el modo DARK2. El ID de autoridad puede quedar vacío durante el registro inicial.
2. Generar el par Ed25519, copiar la pública o descargar `dark-minter.pub`. La privada permanece en el servidor.
3. Enviar esa pública al administrador del minter para que registre la instalación y proporcione el ID de autoridad. La huella DARK2 está disponible en «Detalles de la clave».
4. Introducir y guardar el ID recibido. El par generado se conserva.
5. Pulsar **Confirmar registro y reanudar** después de recibir la confirmación del administrador del minter para esa clave, autoridad y destino. Esto habilita los envíos; no representa una prueba remota de la firma.

Los parámetros operativos se agrupan en **Configuración avanzada**.

Regenerar reemplaza el único par vigente y pausa las reservas y los envíos de metadatos hasta completar nuevamente el registro externo. La pausa se guarda en la base de datos y sobrevive a reinicios. Las lecturas y consultas de estado continúan disponibles. Cambiar la autoridad o el destino también exige confirmar de nuevo el registro correspondiente.

### Almacenamiento del servidor

Las claves se guardan automáticamente en `${store.basepath}/keys`, usando la misma propiedad `store.basepath` que el harvester emplea para el catálogo y los metadatos. La interfaz muestra una nota breve indicando que se almacenan en el directorio `keys` del almacenamiento de la aplicación. La ubicación es fija y la API rechaza cambios.

```properties
# Almacenamiento existente del harvester. Las claves quedarán en /srv/lareferencia/data/keys.
store.basepath=/srv/lareferencia/data
```

No hay una propiedad independiente para la ubicación de las claves. Si ya se habían generado con la ubicación anterior, trasladar su directorio de credencial (conservando el ID y los permisos) al nuevo subdirectorio `keys` antes de reanudar. El sistema mantiene la referencia vigente y señala archivos no disponibles si todavía no se han trasladado.

El directorio de claves debe tener permisos 0700. El backend crea cada privada PKCS#8 con permisos 0600 y exporta la pública como OpenSSH Ed25519 y raw base64. La huella DARK2 es SHA-256 hexadecimal de los 32 bytes públicos raw; no es la huella de `ssh-keygen -lf`.

Esta implementación usa permisos POSIX y está prevista para una única instancia administrativa/firmante. Mantener el volumen fuera de las rutas HTTP públicas y de los repositorios, incluirlo en las copias de seguridad junto con la base de datos y conservarlo al recrear contenedores. No se genera una clave nueva automáticamente si falta un archivo. Las credenciales anteriores pueden permanecer como archivos de recuperación; la aplicación solo utiliza la referencia vigente.

### Peticiones y recuperación

Las reservas batch y los PUT de metadatos llevan firma DARK2. El cuerpo JSON se serializa una sola vez y se firma el buffer enviado. Las lecturas conservan el backoff configurado. Para una reserva firmada, el cliente admite un segundo envío únicamente cuando Minter responde 503 con el código `AUTHORITY_STATUS_UNAVAILABLE` o `AUTHORIZATION_CHECK_UNAVAILABLE` en la cabecera `X-DARK-Error-Code` y con `X-DARK-Retryable: true` explícito. Usa los mismos OAI IDs y firma de nuevo con otro nonce. El proxy debe preservar path y query y el reloj del servidor debe estar sincronizado.

Si ese rechazo persiste, el cliente pausa las reservas de esa autoridad y ese Minter. El seguimiento conserva cada OAI ID afectado con `RESERVATION_PENDING` y la hora UTC `retryAt`. La pasada de stage puede continuar con los registros que ya tienen ARK. Al arrancar, el cosechador busca reservas vencidas. Repite la búsqueda diez segundos después de terminar cada barrido, incluso si la última página ya terminó y no hay otra cosecha programada. Recupera los OAI IDs desde el snapshot registrado, comprueba el hash de origen y usa el mismo candado por NAAN que stage y reconcile. Si otro proceso ya completó el registro, lo omite. Los pendientes nuevos identifican también el Minter y la autoridad. Un cambio de destino deja esos registros pendientes. Los marcadores de versiones anteriores sólo guardaban el plazo y se recuperan con la configuración vigente si tienen la procedencia del snapshot. El primer reintento usa el primer backoff, limitado a un segundo; la pausa posterior usa el siguiente valor configurado, con un mínimo de un segundo. Con `maxRetries=0` se pasa directamente a la pausa.

Una respuesta perdida de stage se registra como `MODIFICATION_OUTCOME_UNKNOWN`. Ese registro queda excluido de nuevos envíos automáticos hasta una revisión y un envío manual explícitos; leer el estado remoto no confirma qué payload se aceptó. La interfaz advierte antes del envío manual. Las reservas batch conservan los OAI IDs como `client_item_id` para recuperar las reservas activas en una ejecución posterior.

La gestión está disponible bajo `/api/v5/dark/authentication`, con acceso ADMIN. Ningún endpoint devuelve la privada. La implementación se valida offline mediante el vector de la guía DARK2; el despliegue debe completar una operación firmada en su minter autorizado para comprobar la integración real.

DARK2 admite HTTP y HTTPS. Si se utiliza HTTP, la interfaz muestra una advertencia: la firma autentica la petición, pero el transporte no cifra los datos. Se recomienda HTTPS.

Las modificaciones DARK2 envían los seis encabezados de firma y también `X-Authority-Id` con exactamente la misma autoridad. Esto permite la identidad explícita que el minter exige cuando su verificación de firmas está desactivada. En el servidor, `MINTER_SIGNED_AUTH_ENABLED` determina si se verifica la firma.

### Verificación de reintentos de reserva (2026-12-05)

La suite Maven local completó 90 pruebas. Verificó el rechazo temporal explícito
con ambos códigos, la pausa por autoridad y el uso de los mismos IDs con un nuevo
nonce. Cubrió la pérdida de respuesta y el 503 sin ambas cabeceras explícitas,
que conservan el resultado como desconocido.

El ensayo de Omarchy comprobó el contrato HTTP de Minter con Besu y PostgreSQL.
Después de perder la respuesta tras el commit, la recuperación devolvió el
mismo ARK y dejó una sola fila. Al revocar el NAAN, Besu revirtió la publicación
y Minter denegó la siguiente reserva tras caducar la caché.
[Resultados del ensayo de Omarchy](https://github.com/LA-Referencia-IOI/dark-core-minter-api/blob/97d8208a990ee730e316c07873f5090f652135ad/README.md#reservation-authorization-validation-2026-12-05)

SHA-256 del log Maven
`cdd365c28d22c7aeffc34491ead345b68252d3b60df7e168b9e003bfdae12a29`.

### Recuperación tras una caída

Antes de cada petición de reserva o envío de metadatos, el cosechador confirma una marca pendiente en `last_error` de cada fila de `dark_tracking_record`. Al procesar la respuesta, actualiza esa misma fila. Una reserva confirmada conserva su ARK. Solo una respuesta de stage válida actualiza `stage_payload_hash`.

Si el proceso se interrumpe antes de guardar la respuesta, la siguiente ejecución reutiliza el OAI ID para recuperar una reserva que el minter aún mantenga activa. Un stage incierto queda para revisión y reenvío manual. La URL y la autoridad se gestionan desde la configuración dARK. Antes de cambiar de minter, conviene resolver los envíos pendientes contra el destino original.
