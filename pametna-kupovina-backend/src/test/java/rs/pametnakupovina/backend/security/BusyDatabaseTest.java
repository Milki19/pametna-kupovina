package rs.pametnakupovina.backend.security;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.CannotCreateTransactionException;
import rs.pametnakupovina.backend.ClientErrorResponses;

import java.sql.SQLTransientConnectionException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Stres test 04.12.2026: with the pool exhausted, checking a token failed and
 * the phone heard 401 "Sesija je istekla", so it renewed its session and
 * asked again, adding to the load. A busy database is 503, not a bad token.
 */
class BusyDatabaseTest {

    private static final CannotGetJdbcConnectionException NO_CONNECTION = new CannotGetJdbcConnectionException(
            "Failed to obtain JDBC Connection",
            new SQLTransientConnectionException("HikariPool-1 - Connection is not available, request timed out after 5000ms"));

    @Test
    void aTokenThatCouldNotBeCheckedIsNotCalledExpired() throws Exception {
        DeviceSessionService sessions = mock(DeviceSessionService.class);
        when(sessions.callerForAccessToken(anyString())).thenThrow(NO_CONNECTION);
        CredentialsFilter filter = new CredentialsFilter(sessions, "k".repeat(40));

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/shopping-lists");
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer pk_at_nesto");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean();

        filter.doFilter(request, response, (in, out) -> passed.set(true));

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader(HttpHeaders.RETRY_AFTER)).isEqualTo("5");
        assertThat(response.getHeader(HttpHeaders.WWW_AUTHENTICATE)).isNull();
        assertThat(response.getContentAsString()).contains("preopterećen");
        assertThat(passed).isFalse();
    }

    @Test
    void aRequestThatGotNoConnectionIsBusyNotBroken() {
        ClientErrorResponses responses = new ClientErrorResponses();

        for (RuntimeException failure : new RuntimeException[] {
                NO_CONNECTION,
                new CannotCreateTransactionException("Could not open JDBC Connection for transaction", NO_CONNECTION)}) {
            var answer = responses.busy(failure);
            assertThat(answer.getStatusCode().value()).isEqualTo(503);
            assertThat(answer.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("5");
            assertThat(answer.getBody()).containsEntry("message", ClientErrorResponses.BUSY_MESSAGE);
        }
    }
}
