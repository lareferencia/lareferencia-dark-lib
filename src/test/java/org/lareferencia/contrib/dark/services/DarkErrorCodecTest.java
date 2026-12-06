package org.lareferencia.contrib.dark.services;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.lareferencia.contrib.dark.client.DarkMinterClientException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class DarkErrorCodecTest {

    private final DarkErrorCodec codec = new DarkErrorCodec();
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void encodesPayloadTooLargeAsStructuredError() throws Exception {
        String json = codec.encode(new DarkMinterClientException(413, "PAYLOAD_TOO_LARGE", false, "Payload exceeds limit"), "STAGE");
        JsonNode result = mapper.readTree(json);

        assertEquals(1, result.path("version").asInt());
        assertEquals("PAYLOAD_TOO_LARGE", result.path("category").asText());
        assertEquals(413, result.path("httpStatus").asInt());
        assertFalse(result.path("retryable").asBoolean());
    }

    @Test
    void retriesOnlyDueReservationsForTheConfiguredWriter() {
        var properties = new DarkProperties();
        properties.setAuthorityId("test-authority");
        properties.getMinter().setBaseUrl("http://minter.test");
        var deadline = java.time.Instant.parse("2026-01-01T00:00:00Z");
        var encoded = codec.encode("REMOTE_TRANSIENT", "RESERVATION_PENDING", "RESERVE", 503, true, "deferred",
                java.util.Map.of("retryAt", deadline.toString(), "authority", "test-authority", "baseUrl", "http://minter.test"));
        var pending = codec.readPendingReservation(encoded);
        assertFalse(pending.due(deadline.minusMillis(1), properties));
        org.junit.jupiter.api.Assertions.assertTrue(pending.due(deadline, properties));
        properties.setAuthorityId("different");
        assertFalse(pending.due(deadline, properties));
        properties.setAuthorityId("test-authority");
        properties.getMinter().setBaseUrl("http://other.test");
        assertFalse(pending.due(deadline, properties));
        org.junit.jupiter.api.Assertions.assertNull(codec.readPendingReservation(
                encoded.replace("RESERVATION_PENDING", "MODIFICATION_OUTCOME_UNKNOWN")));
        org.junit.jupiter.api.Assertions.assertNull(codec.readPendingReservation(encoded.replace(deadline.toString(), "bad")));
        var legacy = codec.encode("REMOTE_TRANSIENT", "RESERVATION_PENDING", "RESERVE", 503, true,
                "deferred", java.util.Map.of("retryAt", deadline.toString()));
        org.junit.jupiter.api.Assertions.assertTrue(codec.readPendingReservation(legacy).due(deadline, properties));
    }

    @Test
    void encodesValidationErrors() throws Exception {
        JsonNode result = mapper.readTree(codec.encode(new IllegalArgumentException("Missing dc.title"), "BUILD_L1"));

        assertEquals("VALIDATION", result.path("category").asText());
        assertEquals("BUILD_L1", result.path("phase").asText());
    }
}
