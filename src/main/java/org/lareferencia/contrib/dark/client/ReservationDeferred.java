package org.lareferencia.contrib.dark.client;

import java.time.Instant;

/** The minter explicitly rejected this reservation before allocating identifiers. */
public class ReservationDeferred extends DarkMinterClientException {
    public static final String AUTHORITY_STATUS_UNAVAILABLE = "AUTHORITY_STATUS_UNAVAILABLE";
    private final Instant retryAt;

    private final String authority;
    private final String baseUrl;

    ReservationDeferred(Instant retryAt, String authority, String baseUrl) {
        super(503, AUTHORITY_STATUS_UNAVAILABLE, true, "Reservation deferred until " + retryAt);
        this.retryAt = retryAt;
        this.authority = authority;
        this.baseUrl = baseUrl;
    }

    public String getAuthority() { return authority; }
    public String getBaseUrl() { return baseUrl; }

    public Instant getRetryAt() {
        return retryAt;
    }
}
