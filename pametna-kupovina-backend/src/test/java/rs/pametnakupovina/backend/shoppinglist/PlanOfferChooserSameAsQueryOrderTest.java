package rs.pametnakupovina.backend.shoppinglist;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The quick way of picking (prices sorted by place once, candidates sorted
 * by their ranks once) gives the same offers as looking through every price
 * and every candidate in every shop, the way {@code store_price} and
 * {@code best_offer} read: over many random catalogs with missing values,
 * equal ranks, shops' own lists, formats, old observations and prices to check.
 */
class PlanOfferChooserSameAsQueryOrderTest {

    private static final String[] SCOPES = {"RETAILER", "STORE_FORMAT", "STORE"};
    private static final String[] FORMATS = {null, "maxi", "mini", "m"};

    @Test
    void theQuickWayPicksWhatLookingThroughEverythingPicks() {
        Random random = new Random(20261129);
        for (int round = 0; round < 400; round++) {
            List<PlanOfferChooser.PricingStore> stores = new ArrayList<>();
            int shops = 1 + random.nextInt(6);
            for (int shop = 0; shop < shops; shop++) {
                stores.add(new PlanOfferChooser.PricingStore(shop, 1 + random.nextInt(2),
                        FORMATS[1 + random.nextInt(2)], random.nextBoolean() ? "m" : null));
            }
            Map<Long, PlanPriceCatalog.Price[]> prices = new HashMap<>();
            List<PlanOfferChooser.Candidate> candidates = new ArrayList<>();
            long id = 1;
            int products = 1 + random.nextInt(12);
            for (long product = 1; product <= products; product++) {
                List<PlanPriceCatalog.Price> of = new ArrayList<>();
                int count = random.nextInt(5);
                for (int p = 0; p < count; p++) {
                    BigDecimal regular = random.nextInt(8) == 0 ? null : new BigDecimal(10 + random.nextInt(5) * 10);
                    BigDecimal discounted = random.nextInt(3) == 0 ? new BigDecimal(1 + random.nextInt(4) * 5) : null;
                    of.add(new PlanPriceCatalog.Price(random.nextBoolean(),
                            random.nextInt(3) == 0 ? null : (long) random.nextInt(shops + 1),
                            SCOPES[random.nextInt(SCOPES.length)], FORMATS[random.nextInt(FORMATS.length)],
                            LocalDate.of(2026, 11, 1 + random.nextInt(3)), regular, discounted,
                            discounted != null ? discounted : regular == null ? BigDecimal.ONE : regular,
                            "S", random.nextInt(2), id++));
                }
                prices.put(product, of.toArray(PlanPriceCatalog.Price[]::new));
            }
            int rows = 1 + random.nextInt(20);
            for (int row = 0; row < rows; row++) {
                candidates.add(new PlanOfferChooser.Candidate(
                        random.nextInt(4), 1 + random.nextInt(2), 1 + random.nextInt(products),
                        maybe(random, new BigDecimal(random.nextInt(3) + 1)), "kom",
                        maybe(random, new BigDecimal(random.nextInt(2) + 1)), BigDecimal.ONE,
                        rank(random), rank(random), rank(random), rank(random), rank(random), rank(random),
                        maybe(random, new BigDecimal(random.nextInt(2) + 1)), rank(random),
                        maybe(random, new BigDecimal(20 + random.nextInt(4) * 10))));
            }
            Set<PlanOfferChooser.Missing> missing = new HashSet<>();
            if (random.nextBoolean()) {
                missing.add(new PlanOfferChooser.Missing(random.nextInt(shops), 1 + random.nextInt(products)));
            }
            PlanPriceCatalog.Snapshot catalog = new PlanPriceCatalog.Snapshot(null, prices, 0);

            assertThat(sorted(PlanOfferChooser.choose(candidates, stores, missing, catalog)))
                    .as("round %d", round)
                    .isEqualTo(sorted(lookingThroughEverything(candidates, stores, missing, catalog)));
        }
    }

    private static Integer rank(Random random) {
        return random.nextInt(6) == 0 ? null : random.nextInt(3);
    }

    private static BigDecimal maybe(Random random, BigDecimal value) {
        return random.nextInt(6) == 0 ? null : value;
    }

    private static List<PlanOfferChooser.Chosen> sorted(List<PlanOfferChooser.Chosen> chosen) {
        List<PlanOfferChooser.Chosen> copy = new ArrayList<>(chosen);
        copy.sort(Comparator.comparingLong(PlanOfferChooser.Chosen::storeId)
                .thenComparingLong(offer -> offer.candidate().itemId()));
        return copy;
    }

    /** Every price of every candidate in every shop, as the query reads them. */
    private static List<PlanOfferChooser.Chosen> lookingThroughEverything(
            List<PlanOfferChooser.Candidate> candidates,
            List<PlanOfferChooser.PricingStore> stores,
            Set<PlanOfferChooser.Missing> missing,
            PlanPriceCatalog.Snapshot catalog
    ) {
        List<PlanOfferChooser.Chosen> chosen = new ArrayList<>();
        for (PlanOfferChooser.PricingStore store : stores) {
            Map<Long, PlanOfferChooser.Chosen> best = new HashMap<>();
            for (PlanOfferChooser.Candidate candidate : candidates) {
                if (candidate.retailerId() != store.retailerId()) {
                    continue;
                }
                PlanPriceCatalog.Price price =
                        PlanOfferChooser.storePrice(store, catalog.pricesOf(candidate.retailerProductId()));
                if (price == null
                        || missing.contains(new PlanOfferChooser.Missing(store.storeId(), candidate.retailerProductId()))
                        || PlanOfferChooser.priceNeedsCheck(
                                price.regularPrice(), price.discountedPrice(), candidate.typicalPrice())) {
                    continue;
                }
                PlanOfferChooser.Chosen offer = new PlanOfferChooser.Chosen(
                        store.storeId(), candidate, price, PlanOfferChooser.usualChoice(candidate));
                best.merge(candidate.itemId(), offer,
                        (before, now) -> PlanOfferChooser.BEST_FIRST.compare(now, before) < 0 ? now : before);
            }
            chosen.addAll(best.values());
        }
        return chosen;
    }
}
