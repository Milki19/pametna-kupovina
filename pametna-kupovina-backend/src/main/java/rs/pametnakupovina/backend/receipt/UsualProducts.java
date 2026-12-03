package rs.pametnakupovina.backend.receipt;

import org.springframework.stereotype.Component;
import rs.pametnakupovina.backend.privacy.PreciseLocation;
import rs.pametnakupovina.backend.product.CanonicalProductSearchItem;
import rs.pametnakupovina.backend.product.CanonicalProductSearchService;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * „Obično kupuješ" iznad rezultata pretrage: proizvodi sa kupčevih računa
 * koje bi i sama pretraga našla za te reči. Kupac koji traži „spanać" vidi
 * svoj spanać prvi (Cale, 03.12.2026).
 *
 * <p>Granica: ovo je poseban, označen red. Rezultati pretrage, cene i plan
 * ostaju isti za sve. Pretraga se pita kao i svaka druga (deljeni keš), a tek
 * se ovde, posle nje, gleda kupčeva istorija.
 */
@Component
public class UsualProducts {

    /** Kupljeno na bar dva različita računa: tek to je navika. */
    static final int TIMES_TO_BE_USUAL = 2;
    private static final int MOST = 5;
    private static final int HISTORY = 200;
    /** Koliko rezultata pretrage se gleda; više ni pretraga ne daje odjednom. */
    static final int SEARCHED = 100;
    /** Kao pretraga: jedno slovo nađe pola kataloga. */
    private static final int MIN_LETTERS = 2;

    private final ReceiptRepository receiptRepository;
    private final CanonicalProductSearchService searchService;

    public UsualProducts(
            ReceiptRepository receiptRepository,
            CanonicalProductSearchService searchService
    ) {
        this.receiptRepository = receiptRepository;
        this.searchService = searchService;
    }

    /**
     * @param near zaokružena lokacija, kao za pretragu; null bez nje
     */
    public List<UsualProduct> matching(long accountId, String query, int limit, PreciseLocation near) {
        if (query == null
                || query.codePoints().filter(Character::isLetterOrDigit).count() < MIN_LETTERS) {
            return List.of();
        }
        Map<Long, ReceiptRepository.Habit> usual = receiptRepository.whatTheyBuy(accountId, HISTORY)
                .stream()
                .filter(habit -> habit.times() >= TIMES_TO_BE_USUAL)
                .collect(Collectors.toMap(
                        ReceiptRepository.Habit::productFamilyId, Function.identity(), (a, b) -> a));
        if (usual.isEmpty()) {
            // Bez računa nema ni pitanja pretrazi.
            return List.of();
        }
        List<CanonicalProductSearchItem> found;
        try {
            found = searchService.search(query, 0, SEARCHED, false, near, false).items();
        } catch (IllegalArgumentException unsearchable) {
            return List.of();
        }
        return found.stream()
                .filter(item -> item.productFamilyId() != null && usual.containsKey(item.productFamilyId()))
                .map(item -> {
                    ReceiptRepository.Habit habit = usual.get(item.productFamilyId());
                    return new UsualProduct(item, habit.times(), habit.lastBought());
                })
                .sorted(Comparator.comparingInt(UsualProduct::times).reversed()
                        .thenComparing(UsualProduct::lastBought, Comparator.reverseOrder()))
                .limit(Math.clamp(limit, 1, MOST))
                .toList();
    }

    /**
     * @param product isti zapis kao u pretrazi, pa ga aplikacija prikazuje i
     *                bira kao i svaki drugi rezultat
     * @param times   na koliko različitih računa
     */
    public record UsualProduct(
            CanonicalProductSearchItem product,
            int times,
            Instant lastBought
    ) {
        public UsualProduct {
            Objects.requireNonNull(product);
        }
    }
}
