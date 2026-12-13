package org.lareferencia.contrib.dark.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lareferencia.contrib.dark.services.DarkProperties;
import org.lareferencia.contrib.dark.services.DarkAttemptTracking;
import org.lareferencia.contrib.dark.services.DarkAttemptTracking.Batch;
import org.lareferencia.contrib.dark.services.DarkArkIdentifier;
import org.lareferencia.contrib.dark.services.DarkCredentialService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Set;

/**
 * HTTP client for the new dARK minter API.
 */
@Component
public class DarkMinterClient {

    private static final Logger logger = LogManager.getLogger(DarkMinterClient.class);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(90);
    private static final String DARK_ERROR_CODE_HEADER = "X-DARK-Error-Code";
    private static final String DARK_RETRYABLE_HEADER = "X-DARK-Retryable";
    private static final Set<String> PRE_RESERVATION_CODES = Set.of(
            ReservationDeferred.AUTHORITY_STATUS_UNAVAILABLE, "AUTHORIZATION_CHECK_UNAVAILABLE");

    /** A reservation refusal with both dARK headers explicitly confirmed. */
    private static class PreReservationRefusal extends DarkMinterClientException {
        PreReservationRefusal(HttpRequest request, String code, String message, String body) {
            super(503, request.method(), request.uri(), code, true, message, body);
        }
    }

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final DarkProperties properties;
    private final DarkCredentialService credentials;

    private final DarkAttemptTracking tracking;

    private record ReservationTarget(URI uri, String authority) {}
    // Access is serialized with credential changes and mutation sends.
    private final Map<ReservationTarget, Instant> reservationPauses = new HashMap<>();

    @Autowired
    public DarkMinterClient(DarkProperties properties, DarkCredentialService credentials, DarkAttemptTracking tracking) {
        this(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(REQUEST_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build(), new ObjectMapper(), properties, credentials, tracking);
    }

    DarkMinterClient(HttpClient httpClient, ObjectMapper objectMapper, DarkProperties properties,
            DarkCredentialService credentials, DarkAttemptTracking tracking) {
        this.tracking = java.util.Objects.requireNonNull(tracking);
        this.httpClient = httpClient;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.credentials = credentials;
    }

    public ReserveBatchResponse reserveBatch(String authorityId, Batch batch) {
        String normalizedAuthorityId = normalizeRequired(authorityId, "authorityId");
        var ids = batch.items().stream().map(DarkAttemptTracking.Item::oaiId).toList();
        var request = ReserveBatchRequest.fromClientItemIds(normalizedAuthorityId, batch.naan(), ids);
        return sendModification("POST", "/api/v1/arks/batch", normalizedAuthorityId, request, ReserveBatchResponse.class, batch);
    }

    public ARKResponse stageArk(String ark, StageArkRequest request, Batch batch) {
        if (batch.items().size() != 1 || !java.util.Objects.equals(ark, batch.items().get(0).ark()))
            throw new IllegalArgumentException("Stage requires one tracking record matching the ARK");
        String normalizedAuthorityId = normalizeRequired(request.getAuthorityId(), "authorityId");
        request.setAuthorityId(normalizedAuthorityId);
        return sendModification("PUT", "/api/v1/arks/" + DarkArkIdentifier.normalize(ark), normalizedAuthorityId, request, ARKResponse.class, batch);
    }

    private <T> T sendModification(String method, String path, String authority, Object payload, Class<T> responseType, Batch batch) {
        synchronized (properties) {
            requireModificationsEnabled();
            URI uri = buildUri(path);
            byte[] body;
            try { body = objectMapper.writeValueAsBytes(payload); }
            catch (IOException e) { throw new DarkMinterClientException(500, "Unable to serialize dARK request", e); }
            HttpRequest.Builder builder = HttpRequest.newBuilder(uri).timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json").header("Accept", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofByteArray(body));
            if (method.equals("POST") && path.equals("/api/v1/arks/batch")) {
                return sendReservation(uri, authority, body, builder, responseType, batch);
            }
            return sendMutationOnce(method, uri, authority, body, builder, responseType, false, batch);
        }
    }

    private <T> T sendReservation(URI uri, String authority, byte[] body,
            HttpRequest.Builder builder, Class<T> responseType, Batch batch) {
        var target = new ReservationTarget(uri, authority);
        Instant retryAt = reservationPauses.get(target);
        if (retryAt != null && Instant.now().isBefore(retryAt)) {
            throw new ReservationDeferred(retryAt, authority, properties.getMinter().getBaseUrl());
        }
        reservationPauses.remove(target);
        for (int attempt = 0; ; attempt++) {
            try {
                return sendMutationOnce("POST", uri, authority, body, builder, responseType, true, batch);
            } catch (PreReservationRefusal e) {
                if (attempt == 0 && properties.getMinter().getRetry().getMaxRetries() > 0) {
                    // Keep the page transaction short. Longer waits belong to scheduled staging.
                    Duration delay = Duration.ofSeconds(Math.min(1, retryDelay(0).toSeconds()));
                    sleepBeforeRetry(delay, builder.build());
                    continue;
                }
                retryAt = Instant.now().plusSeconds(Math.max(1, retryDelay(attempt).toSeconds()));
                reservationPauses.put(target, retryAt);
                throw new ReservationDeferred(retryAt, authority, properties.getMinter().getBaseUrl());
            }
        }
    }

    private <T> T sendMutationOnce(String method, URI uri, String authority, byte[] body,
            HttpRequest.Builder builder, Class<T> responseType, boolean reservation, Batch batch) {
        if ("dark2".equals(properties.getMinter().getAuthentication().getMode())) {
            if (credentials == null) throw new DarkMinterClientException(503, "DARK_CREDENTIAL_UNAVAILABLE", false, "Signing service unavailable");
            // Each permitted reservation retry needs a new signature and nonce.
            credentials.headers(method, uri, authority, body).forEach(builder::setHeader);
            builder.setHeader("X-Authority-Id", authority);
        } else {
            builder.setHeader(authHeaderName(), authority);
        }
        HttpRequest request = builder.build();
        tracking.markPending(reservation ? "RESERVE" : "STAGE", batch);
        try {
            return sendJsonRequestOnce(request, responseType, reservation);
        } catch (DarkMinterClientException e) {
            if (reservation && e instanceof PreReservationRefusal) throw e;
            if (e.isRetryable() || "CLIENT_INTERRUPTED".equals(e.getErrorCode())
                    || "SIGNED_REQUEST_REPLAY".equals(e.getErrorCode())) {
                throw new DarkMinterClientException(e.getStatusCode(), method, uri,
                        DarkMinterClientException.MODIFICATION_OUTCOME_UNKNOWN, true,
                        "Modification outcome is unknown; reconcile before resending (" + e.getErrorCode() + ")",
                        e.getResponseBody(), e);
            }
            throw e;
        }
    }

    public void requireModificationsEnabled() {
        synchronized (properties) {
            var auth = properties.getMinter().getAuthentication();
            if ("pending_registration".equals(auth.getRegistrationStatus())
                    || ("dark2".equals(auth.getMode()) && !"enabled".equals(auth.getRegistrationStatus())))
                throw new DarkMinterClientException(503, "DARK_AUTHENTICATION_PAUSED", false,
                        "Minter modifications are paused pending public key registration");
            if (!java.util.Set.of("legacy", "dark2").contains(auth.getMode()))
                throw new DarkMinterClientException(503, "DARK_AUTHENTICATION_MODE_INVALID", false, "Unsupported authentication mode");
        }
    }

    public ARKResponse getArk(String ark) {
        return sendJsonRequest(
                HttpRequest.newBuilder(buildUri("/api/v1/arks/" + DarkArkIdentifier.normalize(ark)))
                        .GET(),
                ARKResponse.class);
    }

    /** Request only lifecycle state. Older Minters return the full v1 status. */
    public ArkStatusBatchResponse getArkStatuses(List<String> arks) {
        if (arks == null || arks.isEmpty() || arks.size() > 100) {
            throw new IllegalArgumentException("dARK status batch requires between 1 and 100 ARKs");
        }
        ArkStatusBatchRequest request = ArkStatusBatchRequest.fromArks(arks);
        return sendJsonRequest(
                HttpRequest.newBuilder(buildUri("/api/v1/arks/status/batch?view=state"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(writeJson(request))),
                ArkStatusBatchResponse.class);
    }

    private <T> T sendJsonRequest(HttpRequest.Builder builder, Class<T> responseType) {
        HttpRequest request = builder.timeout(REQUEST_TIMEOUT).build();
        int maxRetries = properties.getMinter().getRetry().getMaxRetries();
        DarkMinterClientException lastException = null;

        for (int retry = 0; retry <= maxRetries; retry++) {
            try {
                return sendJsonRequestOnce(request, responseType, false);
            } catch (DarkMinterClientException e) {
                lastException = e;
                if (!shouldRetry(e, retry, maxRetries)) {
                    throw e;
                }

                Duration delay = retryDelay(retry);
                logger.warn(
                        "dARK minter retryable error on [{} {}] | status={} | errorCode={} | retry={}/{} | retryInSeconds={} | message={}",
                        request.method(),
                        request.uri(),
                        e.getStatusCode(),
                        e.getErrorCode(),
                        retry + 1,
                        maxRetries,
                        delay.toSeconds(),
                        e.getMessage());
                sleepBeforeRetry(delay, request);
            }
        }

        throw lastException;
    }

    private <T> T sendJsonRequestOnce(HttpRequest request, Class<T> responseType, boolean reservation) {
        logger.debug("Calling dARK minter [{} {}]", request.method(), request.uri());

        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            String body = response.body();
            logger.debug("dARK minter responded [{}] {}", response.statusCode(), body);

            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                String errorMessage = extractErrorMessage(body);
                String errorCode = extractErrorCode(response);
                var retryableHeader = response.headers().firstValue(DARK_RETRYABLE_HEADER)
                        .filter(value -> "true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value))
                        .map(Boolean::parseBoolean);
                boolean retryable = retryableHeader.orElse(response.statusCode() >= 500) && !errorCode.startsWith("SIGNED_")
                        && !errorCode.equals("AUTHORITY_MISMATCH");
                logger.warn("dARK minter rejected request [{} {}] with status {}, errorCode={}, retryable={} and body {}",
                        request.method(), request.uri(), response.statusCode(), errorCode, retryable, body);
                if (reservation && response.statusCode() == 503 && retryableHeader.orElse(false)
                        && PRE_RESERVATION_CODES.contains(errorCode)) {
                    throw new PreReservationRefusal(request, errorCode, errorMessage, body);
                }
                throw new DarkMinterClientException(
                        response.statusCode(),
                        request.method(),
                        request.uri(),
                        errorCode,
                        retryable,
                        errorMessage,
                        body);
            }

            if (body == null || body.isBlank()) {
                throw new DarkMinterClientException(
                        502,
                        request.method(),
                        request.uri(),
                        "EMPTY_RESPONSE",
                        true,
                        "Empty success response from dARK minter",
                        body);
            }
            T parsed = objectMapper.readValue(body, responseType);
            if (parsed == null) {
                throw new DarkMinterClientException(
                        502,
                        request.method(),
                        request.uri(),
                        "INVALID_RESPONSE",
                        true,
                        "Null JSON response from dARK minter",
                        body);
            }
            return parsed;
        } catch (IOException e) {
            throw new DarkMinterClientException(
                    500,
                    request.method(),
                    request.uri(),
                    "CLIENT_IO_ERROR",
                    true,
                    "I/O error calling dARK minter",
                    null,
                    e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DarkMinterClientException(
                    500,
                    request.method(),
                    request.uri(),
                    "CLIENT_INTERRUPTED",
                    true,
                    "Interrupted while calling dARK minter",
                    null,
                    e);
        }
    }

    private URI buildUri(String path) {
        String baseUrl = properties.getMinter().getBaseUrl();
        String normalizedBase = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return URI.create(normalizedBase + path);
    }

    private String authHeaderName() {
        return normalizeRequired(properties.getAuthHeaderName(), "authHeaderName");
    }

    private String normalizeRequired(String value, String label) {
        String normalized = value == null ? "" : value.trim();
        if (normalized.isBlank()) {
            throw new DarkMinterClientException(500, label + " must not be blank");
        }
        return normalized;
    }

    private String writeJson(Object payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (IOException e) {
            throw new DarkMinterClientException(500, "Unable to serialize dARK request", e);
        }
    }

    private boolean shouldRetry(DarkMinterClientException e, int retry, int maxRetries) {
        return e.isRetryable()
                && retry < maxRetries
                && !Thread.currentThread().isInterrupted();
    }

    private Duration retryDelay(int retry) {
        List<Long> backoffSeconds = properties.getMinter().getRetry().getBackoffSeconds();
        int delayIndex = Math.min(retry, backoffSeconds.size() - 1);
        return Duration.ofSeconds(Math.max(0L, backoffSeconds.get(delayIndex)));
    }

    private void sleepBeforeRetry(Duration delay, HttpRequest request) {
        if (delay.isZero() || delay.isNegative()) {
            return;
        }

        try {
            Thread.sleep(delay.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DarkMinterClientException(
                    500,
                    request.method(),
                    request.uri(),
                    "CLIENT_INTERRUPTED",
                    true,
                    "Interrupted while waiting to retry dARK minter request",
                    null,
                    e);
        }
    }

    private String extractErrorMessage(String body) {
        if (body == null || body.isBlank()) {
            return "Empty error response from dARK minter";
        }

        try {
            return objectMapper.readTree(body).path("detail").asText(body);
        } catch (IOException e) {
            return body;
        }
    }

    private String extractErrorCode(HttpResponse<String> response) {
        return response.headers()
                .firstValue(DARK_ERROR_CODE_HEADER)
                .map(String::trim)
                .filter(value -> !value.isBlank())
                .orElse(DarkMinterClientException.UNKNOWN_ERROR_CODE);
    }

}
