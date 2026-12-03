package rs.pametnakupovina.backend.receipt;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import rs.pametnakupovina.backend.matching.FuzzyProductCandidate;
import rs.pametnakupovina.backend.matching.FuzzyProductCandidateService;
import rs.pametnakupovina.backend.matching.ProductMatchScore;
import rs.pametnakupovina.backend.matching.ProductMatchThresholdPolicy;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Kandidat iz pretrage nosi proizvod, a porodicu nikad (uvek null). Do
 * 03.12.2026 je zato nijedna stavka sa računa nije bila spojena: na kopiji
 * baze 0 od 408. Porodica se sada traži po članstvu proizvoda.
 */
class ReceiptItemMatcherTest {

    private final FuzzyProductCandidateService candidates = mock(FuzzyProductCandidateService.class);
    private final JdbcClient jdbcClient = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    private final ReceiptItemMatcher matcher =
            new ReceiptItemMatcher(candidates, new ProductMatchThresholdPolicy(), jdbcClient);

    @Test
    void aSureCandidateWithoutFamilyGetsItsProductsFamily() {
        when(candidates.findCandidates(anyString(), anyInt()))
                .thenReturn(List.of(candidate(55L, "0.9500")));
        when(jdbcClient.sql(anyString())
                .param(eq("canonicalProductId"), eq(55L))
                .query(Long.class)
                .optional())
                .thenReturn(Optional.of(7L));

        assertThat(matcher.productFamilyFor("Spanac Frikom 450g/KOM")).contains(7L);
    }

    @Test
    void anUnsureCandidateStaysUnmatched() {
        when(candidates.findCandidates(anyString(), anyInt()))
                .thenReturn(List.of(candidate(55L, "0.8000")));

        assertThat(matcher.productFamilyFor("Paradajz pasirani")).isEmpty();
    }

    private static FuzzyProductCandidate candidate(long canonicalProductId, String score) {
        return new FuzzyProductCandidate(
                canonicalProductId, "x", null, null, null, null, new BigDecimal(score),
                new ProductMatchScore(new BigDecimal(score), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, List.of()),
                null, 1);
    }
}
