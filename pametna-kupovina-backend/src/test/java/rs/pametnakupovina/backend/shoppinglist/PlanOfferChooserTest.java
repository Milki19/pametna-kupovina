package rs.pametnakupovina.backend.shoppinglist;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The shop's price and the line's best offer picked in Java follow the offer
 * query's rules: the shop's own list, then its format's, then the chain's;
 * the newest; a current offer before an old observation; a missing rank
 * last; a price to check and a product shoppers said is missing left out.
 */
class PlanOfferChooserTest {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 24);
    private static final PlanOfferChooser.PricingStore SHOP =
            new PlanOfferChooser.PricingStore(10, 1, "hiper", "h");

    private static PlanPriceCatalog.Price price(
            long id, boolean observed, Long store, String scope, String format, LocalDate day, String effective) {
        BigDecimal value = new BigDecimal(effective);
        return new PlanPriceCatalog.Price(observed, store, scope, format, day, value, null, value,
                scope == null ? "STORE" : scope, observed ? 1 : 0, id);
    }

    private static PlanOfferChooser.Candidate candidate(long item, long product, Integer wanted, String packWeight) {
        return new PlanOfferChooser.Candidate(item, 1, product, new BigDecimal("1"), "l", BigDecimal.ONE,
                BigDecimal.ONE, 1, 0, wanted, 0, 0, 0, packWeight == null ? null : new BigDecimal(packWeight),
                1, null);
    }

    @Test
    void theShopsOwnPriceComesBeforeItsFormatsAndTheChains() {
        PlanPriceCatalog.Price chain = price(1, false, null, "RETAILER", null, DAY, "90");
        PlanPriceCatalog.Price format = price(2, false, null, "STORE_FORMAT", "hiper", DAY.minusDays(1), "95");
        PlanPriceCatalog.Price own = price(3, false, 10L, "STORE", null, DAY.minusDays(2), "99");
        PlanPriceCatalog.Price otherShop = price(4, false, 11L, "STORE", null, DAY, "10");
        PlanPriceCatalog.Price otherFormat = price(5, false, null, "STORE_FORMAT", "market", DAY, "10");

        assertThat(PlanOfferChooser.storePrice(SHOP, new PlanPriceCatalog.Price[]{chain, format, own, otherShop}))
                .isEqualTo(own);
        assertThat(PlanOfferChooser.storePrice(SHOP, new PlanPriceCatalog.Price[]{chain, format, otherFormat}))
                .isEqualTo(format);
        assertThat(PlanOfferChooser.storePrice(SHOP, new PlanPriceCatalog.Price[]{otherShop, otherFormat, chain}))
                .isEqualTo(chain);
        assertThat(PlanOfferChooser.storePrice(SHOP, new PlanPriceCatalog.Price[]{otherShop, otherFormat}))
                .isNull();
    }

    @Test
    void theNewestCurrentOfferWinsWithinOneList() {
        PlanPriceCatalog.Price older = price(1, false, null, "RETAILER", null, DAY.minusDays(1), "90");
        PlanPriceCatalog.Price newer = price(2, false, null, "RETAILER", null, DAY, "95");
        PlanPriceCatalog.Price observed = price(3, true, null, null, null, DAY, "80");
        assertThat(PlanOfferChooser.storePrice(SHOP, new PlanPriceCatalog.Price[]{older, observed, newer}))
                .isEqualTo(newer);
        // A format code matches as the name does.
        PlanPriceCatalog.Price byCode = price(4, false, null, "STORE_FORMAT", "h", DAY.minusDays(3), "70");
        assertThat(PlanOfferChooser.storePrice(SHOP, new PlanPriceCatalog.Price[]{newer, byCode}))
                .isEqualTo(byCode);
    }

    @Test
    void theBestOfferFollowsTheRanksThenThePriceAndLeavesOutWhatCannotCount() {
        PlanPriceCatalog.Snapshot catalog = new PlanPriceCatalog.Snapshot(null, Map.of(
                100L, new PlanPriceCatalog.Price[]{price(1, false, null, "RETAILER", null, DAY, "120")},
                101L, new PlanPriceCatalog.Price[]{price(2, false, null, "RETAILER", null, DAY, "100")},
                102L, new PlanPriceCatalog.Price[]{price(3, false, null, "RETAILER", null, DAY, "50")},
                103L, new PlanPriceCatalog.Price[]{price(4, false, null, "RETAILER", null, DAY, "40")}), 4);
        List<PlanOfferChooser.Candidate> candidates = List.of(
                candidate(7, 100, 0, "1"),
                candidate(7, 101, 0, "1"),
                // Cheaper, but the line's word is missing: after both.
                candidate(7, 102, 1, "1"),
                // Cheapest, but shoppers said the shop has none.
                candidate(7, 103, 0, "1"),
                // A missing rank sorts last, as in SQL.
                candidate(8, 100, null, "1"),
                candidate(8, 101, 3, "1"));

        List<PlanOfferChooser.Chosen> chosen = PlanOfferChooser.choose(
                candidates, List.of(SHOP), Set.of(new PlanOfferChooser.Missing(10, 103)), catalog);

        assertThat(chosen).hasSize(2);
        assertThat(chosen.get(0).candidate().retailerProductId()).isEqualTo(101);
        assertThat(chosen.get(0).usualChoice()).isTrue();
        assertThat(chosen.get(1).candidate().retailerProductId()).isEqualTo(101);
        assertThat(chosen.get(1).usualChoice()).isFalse();
    }

    @Test
    void aPriceToCheckIsLikeTheFunctionInTheDatabase() {
        BigDecimal typical = new BigDecimal("200");
        // Far below what other chains charge.
        assertThat(PlanOfferChooser.priceNeedsCheck(new BigDecimal("99"), null, typical)).isTrue();
        assertThat(PlanOfferChooser.priceNeedsCheck(new BigDecimal("100"), null, typical)).isFalse();
        // A regular price of 0 reads the sale price.
        assertThat(PlanOfferChooser.priceNeedsCheck(BigDecimal.ZERO, new BigDecimal("90"), typical)).isTrue();
        // A sale too deep: below a fifth of the regular price, but not below a tenth.
        assertThat(PlanOfferChooser.priceNeedsCheck(new BigDecimal("1000"), new BigDecimal("150"), null)).isTrue();
        assertThat(PlanOfferChooser.priceNeedsCheck(new BigDecimal("1000"), new BigDecimal("90"), null)).isFalse();
        assertThat(PlanOfferChooser.priceNeedsCheck(new BigDecimal("1000"), new BigDecimal("250"), null)).isFalse();
        // Below half the typical price on sale.
        assertThat(PlanOfferChooser.priceNeedsCheck(new BigDecimal("300"), new BigDecimal("99"), typical)).isTrue();
        // Nothing known, nothing to check.
        assertThat(PlanOfferChooser.priceNeedsCheck(null, null, null)).isFalse();
    }
}
