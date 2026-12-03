package rs.pametnakupovina.backend.receipt;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import rs.pametnakupovina.backend.matching.FuzzyProductCandidateService;
import rs.pametnakupovina.backend.matching.ProductMatchStatus;
import rs.pametnakupovina.backend.matching.ProductMatchThresholdPolicy;

import java.util.Optional;

/**
 * Kasa piše artikal kako njoj odgovara („Burito sa piletinom"), a cenovnik
 * kako odgovara lancu. Gde se ta dva sigurno poklope, stavka sa računa dobija
 * svoj proizvod iz kataloga — to je jedino po čemu aplikacija kasnije može da
 * zna šta kupac zaista kupuje.
 *
 * <p>Ovde niko ne potvrđuje predlog: spaja se samo ono što bi i inače prošlo
 * bez pitanja. Ostalo ostaje nespojeno, što je na početku većina, i to nije
 * greška — račun i bez toga zna koliko je otišlo.
 */
@Component
public class ReceiptItemMatcher {

    private static final int CANDIDATES = 3;

    private final FuzzyProductCandidateService candidateService;
    private final ProductMatchThresholdPolicy thresholdPolicy;
    private final JdbcClient jdbcClient;

    public ReceiptItemMatcher(
            FuzzyProductCandidateService candidateService,
            ProductMatchThresholdPolicy thresholdPolicy,
            JdbcClient jdbcClient
    ) {
        this.candidateService = candidateService;
        this.thresholdPolicy = thresholdPolicy;
        this.jdbcClient = jdbcClient;
    }

    public Optional<Long> productFamilyFor(String receiptItemName) {
        if (receiptItemName == null || receiptItemName.isBlank()) {
            return Optional.empty();
        }

        try {
            return candidateService
                    .findCandidates(receiptItemName, CANDIDATES)
                    .stream()
                    .findFirst()
                    .filter(candidate -> thresholdPolicy.classify(
                            Optional.of(candidate.score().totalScore())
                    ) == ProductMatchStatus.AUTO_ACCEPTED)
                    // Kandidat zna svoj proizvod, a porodicu ne nosi (uvek
                    // null): zato do 03.12.2026 nijedna stavka nije bila
                    // spojena. Porodica se traži po članstvu proizvoda.
                    .flatMap(candidate -> candidate.productFamilyId() != null
                            ? Optional.of(candidate.productFamilyId())
                            : familyOf(candidate.canonicalProductId()));
        } catch (RuntimeException unmatchable) {
            // Naziv sa kase ume da bude i prazan skup znakova; račun zbog
            // toga ne sme da propadne.
            return Optional.empty();
        }
    }

    private Optional<Long> familyOf(Long canonicalProductId) {
        if (canonicalProductId == null) {
            return Optional.empty();
        }
        return jdbcClient.sql("""
                        SELECT family_id
                        FROM app.product_family_member
                        WHERE canonical_product_id = :canonicalProductId
                        ORDER BY family_id
                        LIMIT 1
                        """)
                .param("canonicalProductId", canonicalProductId)
                .query(Long.class)
                .optional();
    }
}
