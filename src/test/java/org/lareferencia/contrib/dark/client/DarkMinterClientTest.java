package org.lareferencia.contrib.dark.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.lareferencia.contrib.dark.services.DarkProperties;
import org.mockito.ArgumentCaptor;
import org.lareferencia.contrib.dark.services.DarkAttemptTracking;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DarkMinterClient tests")
class DarkMinterClientTest {

    private static DarkAttemptTracking.Batch batch(String id) {
        return new DarkAttemptTracking.Batch("12345", List.of(new DarkAttemptTracking.Item(id, null, null, null, null, null, null)));
    }

    static byte[] requestBody(HttpRequest request) throws Exception {
        var subscriber = HttpResponse.BodySubscribers.ofByteArray();
        request.bodyPublisher().orElseThrow().subscribe(new java.util.concurrent.Flow.Subscriber<java.nio.ByteBuffer>() {
            public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) { subscriber.onSubscribe(subscription); }
            public void onNext(java.nio.ByteBuffer item) { subscriber.onNext(List.of(item)); }
            public void onError(Throwable error) { subscriber.onError(error); }
            public void onComplete() { subscriber.onComplete(); }
        });
        return subscriber.getBody().toCompletableFuture().get();
    }

    @Test
    void trackingFailurePreventsSendingTheMutation() {
        var http = mock(HttpClient.class);
        var tracking = mock(DarkAttemptTracking.class);
        org.mockito.Mockito.doThrow(new IllegalStateException("Database unavailable")).when(tracking).markPending(any(), any());
        var client = new DarkMinterClient(http, new ObjectMapper(), properties(), null, tracking);
        assertThrows(IllegalStateException.class, () -> client.reserveBatch("authority-1", batch("oai:test")));
        org.mockito.Mockito.verifyNoInteractions(http);
    }

    @Test
    void dark2SignsTheExactSentBytesAndEachSendHasANewNonce() throws Exception {
        var pair = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String keyId = org.lareferencia.contrib.dark.services.DarkRequestSigner.sha256(
                org.lareferencia.contrib.dark.services.DarkKeyStorage.rawPublicKey(pair.getPublic()));
        var credentials = mock(org.lareferencia.contrib.dark.services.DarkCredentialService.class);
        when(credentials.headers(any(), any(), any(), any())).thenAnswer(call ->
                org.lareferencia.contrib.dark.services.DarkRequestSigner.sign(pair.getPrivate(), keyId,
                        call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3),
                        java.time.Instant.now().getEpochSecond(), java.util.UUID.randomUUID()));
        var properties = properties(); properties.getMinter().setBaseUrl("https://minter.example.org/prefix");
        properties.getMinter().getAuthentication().setMode("dark2");
        properties.getMinter().getAuthentication().setRegistrationStatus("enabled");
        var http = mock(HttpClient.class);
        var refused = mockResponse(503, "{}", Map.of(
                "X-DARK-Error-Code", List.of("AUTHORITY_STATUS_UNAVAILABLE"), "X-DARK-Retryable", List.of("true")));
        var accepted = mockResponse(200, "{\"results\":[],\"errors\":[]}");
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(refused, accepted);
        var client = new DarkMinterClient(http, new ObjectMapper(), properties, credentials, mock(DarkAttemptTracking.class));
        client.reserveBatch("authority-1", batch("oai:áñ:1"));
        ArgumentCaptor<HttpRequest> requests = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http, times(2)).send(requests.capture(), any(HttpResponse.BodyHandler.class));
        var first = requests.getAllValues().get(0);
        assertEquals("authority-1", first.headers().firstValue("X-Authority-Id").orElseThrow());
        assertEquals(first.headers().firstValue("X-DARK-Authority-Id"), first.headers().firstValue("X-Authority-Id"));
        assertFalse(first.headers().firstValue("X-DARK-Nonce").equals(requests.getAllValues().get(1).headers().firstValue("X-DARK-Nonce")));
        byte[] sent = requestBody(first);
        assertEquals(org.lareferencia.contrib.dark.services.DarkRequestSigner.sha256(sent), first.headers().firstValue("X-DARK-Content-SHA256").orElseThrow());
        assertTrue(new String(sent, java.nio.charset.StandardCharsets.UTF_8).contains("oai:áñ:1"));
        String canonical = String.join("\n", "DARK2", "POST", "/prefix/api/v1/arks/batch", "authority-1", keyId,
                first.headers().firstValue("X-DARK-Timestamp").orElseThrow(), first.headers().firstValue("X-DARK-Nonce").orElseThrow(),
                first.headers().firstValue("X-DARK-Content-SHA256").orElseThrow());
        var verifier = java.security.Signature.getInstance("Ed25519"); verifier.initVerify(pair.getPublic());
        verifier.update(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(verifier.verify(java.util.Base64.getDecoder().decode(first.headers().firstValue("X-DARK-Signature").orElseThrow())));
    }

    @Test
    void dark2DoesNotRetryLostModificationResponsesAndStillAllowsPausedReads() throws Exception {
        var properties = properties(); properties.getMinter().getRetry().setMaxRetries(5);
        properties.getMinter().getAuthentication().setMode("dark2");
        properties.getMinter().getAuthentication().setRegistrationStatus("enabled");
        var credentials = mock(org.lareferencia.contrib.dark.services.DarkCredentialService.class);
        when(credentials.headers(any(), any(), any(), any())).thenReturn(Map.of());
        var http = mock(HttpClient.class);
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenThrow(new java.io.IOException("response lost"));
        var client = new DarkMinterClient(http, new ObjectMapper(), properties, credentials, mock(DarkAttemptTracking.class));
        assertEquals(DarkMinterClientException.MODIFICATION_OUTCOME_UNKNOWN, assertThrows(DarkMinterClientException.class,
                () -> client.reserveBatch("authority-1", batch("oai:1"))).getErrorCode());
        verify(http, times(1)).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        properties.getMinter().getAuthentication().setRegistrationStatus("pending_registration");
        assertEquals("DARK_AUTHENTICATION_PAUSED", assertThrows(DarkMinterClientException.class,
                () -> client.reserveBatch("authority-1", batch("oai:1"))).getErrorCode());
        verify(http, times(1)).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        var readResponse = mockResponse(200, "{\"version\":\"v1\",\"results\":[]}");
        org.mockito.Mockito.doReturn(readResponse).when(http).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        client.getArkStatuses(List.of("ark:12345/abc"));
        verify(credentials, times(1)).headers(any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"AUTHORITY_STATUS_UNAVAILABLE", "AUTHORIZATION_CHECK_UNAVAILABLE"})
    void persistentAuthorityFailurePausesOnlyThatAuthoritysReservations(String code) throws Exception {
        var config = properties();
        config.getMinter().getAuthentication().setMode("dark2");
        config.getMinter().getAuthentication().setRegistrationStatus("enabled");
        config.getMinter().getRetry().setBackoffSeconds(List.of(0L, 60L));
        var credentials = mock(org.lareferencia.contrib.dark.services.DarkCredentialService.class);
        when(credentials.headers(any(), any(), any(), any())).thenReturn(Map.of());
        var http = mock(HttpClient.class);
        var refused = mockResponse(503, "{}", Map.of("X-DARK-Error-Code", List.of(code),
                "X-DARK-Retryable", List.of("true")));
        var success = mockResponse(200, "{\"results\":[]}");
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(refused, refused, success);
        var client = new DarkMinterClient(http, new ObjectMapper(), config, credentials, mock(DarkAttemptTracking.class));
        var paused = assertThrows(ReservationDeferred.class, () -> client.reserveBatch("a", batch("id")));
        var later = assertThrows(ReservationDeferred.class, () -> client.reserveBatch("a", batch("different")));
        assertEquals(paused.getRetryAt(), later.getRetryAt());
        client.reserveBatch("b", batch("id"));
        verify(http, times(3)).send(any(), any());
    }

    @Test
    void unmarkedGateway503RemainsUnknownEvenWithMatchingDetail() throws Exception {
        var config = properties();
        config.getMinter().getAuthentication().setMode("dark2");
        config.getMinter().getAuthentication().setRegistrationStatus("enabled");
        var credentials = mock(org.lareferencia.contrib.dark.services.DarkCredentialService.class);
        var http = mock(HttpClient.class);
        var response = mockResponse(503, "{\"detail\":\"AUTHORITY_STATUS_UNAVAILABLE\"}");
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(response);
        var client = new DarkMinterClient(http, new ObjectMapper(), config, credentials, mock(DarkAttemptTracking.class));
        var error = assertThrows(DarkMinterClientException.class,
                () -> client.reserveBatch("a", batch("id")));
        assertEquals(DarkMinterClientException.MODIFICATION_OUTCOME_UNKNOWN, error.getErrorCode());
        verify(http).send(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"AUTHORITY_STATUS_UNAVAILABLE", "AUTHORIZATION_CHECK_UNAVAILABLE"})
    void aCodeWithoutTheRetryableHeaderDoesNotPermitResending(String code) throws Exception {
        var http = mock(HttpClient.class);
        var response = mockResponse(503, "{}", Map.of("X-DARK-Error-Code", List.of(code)));
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(response);
        var client = new DarkMinterClient(http, new ObjectMapper(), properties(), null, mock(DarkAttemptTracking.class));

        var error = assertThrows(DarkMinterClientException.class,
                () -> client.reserveBatch("a", batch("id")));
        assertEquals(DarkMinterClientException.MODIFICATION_OUTCOME_UNKNOWN, error.getErrorCode());
        verify(http).send(any(), any());
    }

    @Test
    void explicitlyNonRetryableAuthorityFailureStopsWithoutResending() throws Exception {
        var http = mock(HttpClient.class);
        var response = mockResponse(503, "{}", Map.of(
                "X-DARK-Error-Code", List.of("AUTHORITY_STATUS_UNAVAILABLE"),
                "X-DARK-Retryable", List.of("false")));
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(response);
        var client = new DarkMinterClient(http, new ObjectMapper(), properties(), null, mock(DarkAttemptTracking.class));

        var error = assertThrows(DarkMinterClientException.class,
                () -> client.reserveBatch("a", batch("id")));
        assertEquals("AUTHORITY_STATUS_UNAVAILABLE", error.getErrorCode());
        assertFalse(error.isRetryable());
        verify(http).send(any(), any());
    }

    @Test
    @DisplayName("Reserve batch uses authority header and parses results")
    void reserveBatchParsesResults() throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<String> response = mockResponse(200, """
                {"results":[{"ark":"ark:12345/abc","state":"R","client_item_id":"oai:1"}]}
                """);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(response);

        DarkMinterClient client = new DarkMinterClient(httpClient, new ObjectMapper(), properties(), null, mock(DarkAttemptTracking.class));
        ReserveBatchResponse batchResponse = client.reserveBatch("authority-1", batch("oai:1"));

        assertEquals(1, batchResponse.getResults().size());
        assertEquals("ark:12345/abc", batchResponse.getResults().get(0).getArk());
        assertEquals(DarkRemoteState.RESERVED, batchResponse.getResults().get(0).getState());
    }

    @Test
    @DisplayName("Reserve batch normalizes authority and NAAN")
    void reserveBatchNormalizesAuthorityAndNaan() {
        ReserveBatchRequest request = ReserveBatchRequest.fromClientItemIds(
                " resolver-e2e-1779799552\t",
                " 12345 ",
                List.of("oai:1"));

        assertEquals("resolver-e2e-1779799552", request.getAuthorityId());
        assertEquals("12345", request.getNaan());
    }

    @Test
    @DisplayName("Get ARK parses remote state")
    void getArkParsesState() throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<String> response = mockResponse(200, """
                {"ark":"ark:12345/abc","state":"P","target":"https://example.org/resource"}
                """);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(response);

        DarkMinterClient client = new DarkMinterClient(httpClient, new ObjectMapper(), properties(), null, mock(DarkAttemptTracking.class));
        ARKResponse ark = client.getArk("ark:12345/abc");

        assertEquals(DarkRemoteState.PUBLISHED, ark.getState());
        assertEquals("https://example.org/resource", ark.getTarget());
    }

    @Test
    @DisplayName("Status batch posts canonical ARKs and requests only lifecycle state")
    void statusBatchRequestsStateAndCanonicalArk() throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<String> response = mockResponse(200, """
                {"version":"v1","results":[{"ark":"ark:12345/abc","status":{"ark":"ark:12345/abc","state":"P"}}]}
                """);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(response);

        DarkMinterClient client = new DarkMinterClient(httpClient, new ObjectMapper(), properties(), null, mock(DarkAttemptTracking.class));
        ArkStatusBatchResponse batch = client.getArkStatuses(List.of("ark:/12345/abc"));

        ArgumentCaptor<HttpRequest> request = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient).send(request.capture(), any(HttpResponse.BodyHandler.class));
        assertEquals(URI.create("http://localhost:8001/api/v1/arks/status/batch?view=state"), request.getValue().uri());
        assertEquals("POST", request.getValue().method());
        assertEquals("ark:12345/abc", batch.getResults().get(0).getArk());
        assertEquals(DarkRemoteState.PUBLISHED, batch.getResults().get(0).getStatus().getState());
    }

    @Test
    @DisplayName("Raise client exception on HTTP errors")
    void raisesClientExceptionOnHttpError() throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<String> response = mockResponse(404, "{\"detail\":\"ARK not found\"}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(response);

        DarkMinterClient client = new DarkMinterClient(httpClient, new ObjectMapper(), properties(), null, mock(DarkAttemptTracking.class));

        DarkMinterClientException error = assertThrows(DarkMinterClientException.class,
                () -> client.getArk("ark:12345/missing"));
        assertEquals(404, error.getStatusCode());
        assertEquals("GET", error.getMethod());
        assertEquals(URI.create("http://localhost:8001/api/v1/arks/ark:12345/missing"), error.getUri());
        assertEquals(DarkMinterClientException.UNKNOWN_ERROR_CODE, error.getErrorCode());
        assertFalse(error.isRetryable());
        assertEquals("{\"detail\":\"ARK not found\"}", error.getResponseBody());
        assertEquals("dARK minter error 404 on GET http://localhost:8001/api/v1/arks/ark:12345/missing: ARK not found", error.getMessage());
    }

    @Test
    @DisplayName("HTTP errors preserve dARK error headers")
    void preservesDarkErrorHeaders() throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<String> response = mockResponse(
                503,
                "{\"detail\":\"Authorization check unavailable\"}",
                Map.of(
                        "X-DARK-Error-Code", List.of("AUTHORIZATION_CHECK_UNAVAILABLE"),
                        "X-DARK-Retryable", List.of("true")));
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(response);

        DarkMinterClient client = new DarkMinterClient(httpClient, new ObjectMapper(), properties(), null, mock(DarkAttemptTracking.class));

        DarkMinterClientException error = assertThrows(DarkMinterClientException.class,
                () -> client.getArk("ark:12345/pending"));
        assertEquals(503, error.getStatusCode());
        assertEquals("AUTHORIZATION_CHECK_UNAVAILABLE", error.getErrorCode());
        assertTrue(error.isRetryable());
        assertTrue(error.isSystemic());
        assertEquals("Authorization check unavailable", error.getMessage().substring(error.getMessage().lastIndexOf(": ") + 2));
    }

    @Test
    @DisplayName("Retryable falls back to HTTP status when header is absent")
    void retryableFallsBackToStatusWhenHeaderIsAbsent() throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<String> response = mockResponse(500, "{\"detail\":\"Internal server error\"}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(response);

        DarkMinterClient client = new DarkMinterClient(httpClient, new ObjectMapper(), properties(), null, mock(DarkAttemptTracking.class));

        DarkMinterClientException error = assertThrows(DarkMinterClientException.class,
                () -> client.getArk("ark:12345/pending"));
        assertEquals(DarkMinterClientException.UNKNOWN_ERROR_CODE, error.getErrorCode());
        assertTrue(error.isRetryable());
    }

    @Test
    @DisplayName("Retryable errors are retried before returning success")
    void retryableErrorsAreRetriedBeforeSuccess() throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<String> retryableResponse = mockResponse(
                503,
                "{\"detail\":\"Authorization check unavailable\"}",
                Map.of(
                        "X-DARK-Error-Code", List.of("AUTHORIZATION_CHECK_UNAVAILABLE"),
                        "X-DARK-Retryable", List.of("true")));
        HttpResponse<String> successResponse = mockResponse(200, """
                {"ark":"ark:12345/abc","state":"P","target":"https://example.org/resource"}
                """);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(retryableResponse, retryableResponse, successResponse);

        DarkMinterClient client = new DarkMinterClient(httpClient, new ObjectMapper(), properties(), null, mock(DarkAttemptTracking.class));
        ARKResponse ark = client.getArk("ark:12345/abc");

        assertEquals(DarkRemoteState.PUBLISHED, ark.getState());
        verify(httpClient, times(3)).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test
    @DisplayName("Authorization failure can be non retryable")
    void authorizationFailureCanBeNonRetryable() throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<String> response = mockResponse(
                403,
                "{\"detail\":\"Authority not authorized for NAAN\"}",
                Map.of(
                        "X-DARK-Error-Code", List.of("AUTHORIZATION_FAILED"),
                        "X-DARK-Retryable", List.of("false")));
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(response);

        DarkMinterClient client = new DarkMinterClient(httpClient, new ObjectMapper(), properties(), null, mock(DarkAttemptTracking.class));

        DarkMinterClientException error = assertThrows(DarkMinterClientException.class,
                () -> client.getArk("ark:12345/pending"));
        assertEquals("AUTHORIZATION_FAILED", error.getErrorCode());
        assertFalse(error.isRetryable());
        assertTrue(error.isSystemic());
    }

    @Test
    @DisplayName("Reject redirects instead of parsing them as successful JSON")
    void rejectsRedirectResponse() throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<String> response = mockResponse(302, "{\"detail\":\"Moved\"}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response);
        DarkProperties properties = properties();
        properties.getMinter().getRetry().setMaxRetries(0);

        DarkMinterClientException error = assertThrows(
                DarkMinterClientException.class,
                () -> new DarkMinterClient(httpClient, new ObjectMapper(), properties, null, mock(DarkAttemptTracking.class)).getArk("ark:12345/moved"));

        assertEquals(302, error.getStatusCode());
    }

    @Test
    @DisplayName("Reject empty successful responses")
    void rejectsEmptySuccessResponse() throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<String> response = mockResponse(200, "");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(response);
        DarkProperties properties = properties();
        properties.getMinter().getRetry().setMaxRetries(0);

        DarkMinterClientException error = assertThrows(
                DarkMinterClientException.class,
                () -> new DarkMinterClient(httpClient, new ObjectMapper(), properties, null, mock(DarkAttemptTracking.class)).getArk("ark:12345/empty"));

        assertEquals("EMPTY_RESPONSE", error.getErrorCode());
    }

    private DarkProperties properties() {
        DarkProperties properties = new DarkProperties();
        properties.setAuthorityId(" authority-1\t");
        properties.setAuthHeaderName(" X-Authority-Id ");
        properties.getMinter().setBaseUrl(" http://localhost:8001 ");
        properties.getMinter().getRetry().setBackoffSeconds(List.of(0L, 0L, 0L));
        assertEquals("authority-1", properties.getAuthorityId());
        assertEquals("X-Authority-Id", properties.getAuthHeaderName());
        assertEquals("http://localhost:8001", properties.getMinter().getBaseUrl());
        return properties;
    }

    @SuppressWarnings("unchecked")
    private HttpResponse<String> mockResponse(int statusCode, String body) {
        return mockResponse(statusCode, body, Map.of());
    }

    @SuppressWarnings("unchecked")
    private HttpResponse<String> mockResponse(int statusCode, String body, Map<String, List<String>> headers) {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(statusCode);
        when(response.body()).thenReturn(body);
        when(response.uri()).thenReturn(URI.create("http://localhost:8001/api/v1/arks"));
        when(response.headers()).thenReturn(HttpHeaders.of(headers, (a, b) -> true));
        return response;
    }
}
