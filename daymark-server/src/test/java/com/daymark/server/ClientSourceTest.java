package com.daymark.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ClientSourceTest {
    private static final String HEADER = "X-Forwarded-For";

    @Test
    void noTrustedHopUsesOnlyTheSocketPeer() {
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("192.0.2.1");
        request.addHeader(HEADER, "198.51.100.1");

        assertEquals("192.0.2.1", ClientSource.resolve(request, 0));
    }

    @Test
    void rejectsSeveralHeaderLinesBecauseTheRoutersLineIsAmbiguous() {
        var request = new MockHttpServletRequest();
        request.addHeader(HEADER, "spoofed.example, 192.0.2.1");
        request.addHeader(HEADER, "198.51.100.1, \t203.0.113.1 \t");

        ApiException rejected = assertThrows(ApiException.class, () -> ClientSource.resolve(request, 1));
        assertEquals(HttpStatus.BAD_REQUEST, rejected.status);
        assertEquals("invalid_client_address", rejected.error.code());
    }

    @Test
    void trustsOnlyTheRightMostEntryOfASingleHeaderLine() {
        var request = new MockHttpServletRequest();
        request.addHeader(HEADER, "spoofed.example, 198.51.100.1, \t203.0.113.1 \t");

        assertEquals("203.0.113.1", ClientSource.resolve(request, 1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2001:DB8::1", "2001:0db8:0:0:0:0:0:1"})
    void equivalentIpv6LiteralsHaveOneQuotaKey(String address) {
        var request = new MockHttpServletRequest();
        request.addHeader(HEADER, "192.0.2.1, " + address);

        assertEquals("2001:db8:0:0:0:0:0:1", ClientSource.resolve(request, 1));
    }

    @Test
    void ipv4MappedIpv6UsesTheSameQuotaKeyAsIpv4() {
        var request = new MockHttpServletRequest();
        request.addHeader(HEADER, "::FFFF:192.0.2.1");

        assertEquals("192.0.2.1", ClientSource.resolve(request, 1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " \t", "192.0.2.1,", "localhost", "127.1", "256.0.0.1", "192.0.02.1",
            "192.0.2.1:443", "[2001:db8::1]:443", "2001:::1", "fe80::1%eth0", "::ffff:192.0.02.1"})
    void rejectsAnInvalidFinalEntryEvenAfterAValidHeader(String header) {
        var request = new MockHttpServletRequest();
        request.addHeader(HEADER, "192.0.2.1");
        request.addHeader(HEADER, header);

        assertInvalid(request);
    }

    @Test
    void rejectsMissingForwardedHeaders() {
        assertInvalid(new MockHttpServletRequest());
    }

    private static void assertInvalid(MockHttpServletRequest request) {
        var failure = assertThrows(ApiException.class, () -> ClientSource.resolve(request, 1));
        assertEquals(HttpStatus.BAD_REQUEST, failure.status);
        assertEquals("invalid_client_address", failure.error.code());
    }
}
