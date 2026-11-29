package rs.pametnakupovina.backend.shoppinglist;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Each shop's price of each candidate and each line's best offer in each
 * shop, picked in Java from the price catalog in memory: the same rules, in
 * the same order, as {@code store_price} and {@code best_offer} in the offer
 * query ({@link StoreShoppingOfferRepository#OFFERS_SQL}). Every comparison
 * follows SQL: a missing value sorts last and never equals anything.
 */
final class PlanOfferChooser {

    private PlanOfferChooser() {
    }

    /** One row of {@code candidate_row}: a product that can answer a line in a chain, with its ranks. */
    record Candidate(
            long itemId,
            long retailerId,
            long retailerProductId,
            BigDecimal packageSize,
            String packageUnit,
            BigDecimal packages,
            BigDecimal targetAmount,
            Integer kindRank,
            Integer uncommonRank,
            Integer wantedRank,
            Integer looseRank,
            Integer oversizeRank,
            Integer sizeRank,
            BigDecimal packWeight,
            Integer boughtRank,
            BigDecimal typicalPrice
    ) {
    }

    /** One row of {@code pricing_store}: a shop priced, with what its lists are matched by. */
    record PricingStore(long storeId, long retailerId, String formatNameKey, String formatCodeKey) {
    }

    /** A line's best offer in a shop: one row of {@code best_offer}. */
    record Chosen(
            long storeId,
            Candidate candidate,
            PlanPriceCatalog.Price price,
            Boolean usualChoice
    ) {
    }

    /** A product shoppers said a shop lacks (V121). */
    record Missing(long storeId, long retailerProductId) {
    }

    static List<Chosen> choose(
            List<Candidate> candidates,
            List<PricingStore> stores,
            Set<Missing> missing,
            PlanPriceCatalog.Snapshot catalog
    ) {
        // Each chain's lines, each with its candidates in the order of their
        // ranks, sorted once instead of again in every shop. A shop's best
        // offer for a line is then among the first candidates it prices:
        // those of the first ranks any of them has there.
        Map<Long, Map<Long, List<Candidate>>> byRetailer = new HashMap<>();
        for (Candidate candidate : candidates) {
            byRetailer.computeIfAbsent(candidate.retailerId(), ignored -> new java.util.LinkedHashMap<>())
                    .computeIfAbsent(candidate.itemId(), ignored -> new ArrayList<>())
                    .add(candidate);
        }
        for (Map<Long, List<Candidate>> lines : byRetailer.values()) {
            for (List<Candidate> ofLine : lines.values()) {
                ofLine.sort(BY_RANKS);
            }
        }
        Map<Long, Set<Long>> missingByStore = new HashMap<>();
        for (Missing lacks : missing) {
            missingByStore.computeIfAbsent(lacks.storeId(), ignored -> new HashSet<>())
                    .add(lacks.retailerProductId());
        }
        // A product's prices sorted once by where they count: a chain such
        // as MAXI has a list of its own for each of 600 shops.
        Map<Long, PriceIndex> indexes = new HashMap<>();
        Map<PlanPriceCatalog.Price, Map<Object, Boolean>> checked = new java.util.IdentityHashMap<>();

        List<Chosen> chosen = new ArrayList<>();
        for (PricingStore store : stores) {
            Map<Long, List<Candidate>> lines = byRetailer.get(store.retailerId());
            if (lines == null) {
                continue;
            }
            Set<Long> lacks = missingByStore.getOrDefault(store.storeId(), Set.of());
            for (List<Candidate> ofLine : lines.values()) {
                Candidate best = null;
                PlanPriceCatalog.Price bestPrice = null;
                BigDecimal bestWeighted = null;
                for (Candidate candidate : ofLine) {
                    if (best != null && BY_RANKS.compare(candidate, best) != 0) {
                        break;
                    }
                    long productId = candidate.retailerProductId();
                    PlanPriceCatalog.Price price = indexes
                            .computeIfAbsent(productId, id -> PriceIndex.of(catalog.pricesOf(id)))
                            .priceIn(store);
                    if (price == null || lacks.contains(productId)
                            || checked.computeIfAbsent(price, ignored -> new HashMap<>())
                                    .computeIfAbsent(candidate.typicalPrice() == null ? NO_TYPICAL : candidate.typicalPrice(),
                                            typical -> priceNeedsCheck(price.regularPrice(), price.discountedPrice(),
                                                    candidate.typicalPrice()))) {
                        continue;
                    }
                    BigDecimal weighted = weightedPrice(price, candidate);
                    if (best == null || afterTheRanks(candidate, weighted, best, bestWeighted) < 0) {
                        best = candidate;
                        bestPrice = price;
                        bestWeighted = weighted;
                    }
                }
                if (best != null) {
                    chosen.add(new Chosen(store.storeId(), best, bestPrice, usualChoice(best)));
                }
            }
        }
        return chosen;
    }

    /** No typical price: a key of its own, since a map holds no null key here. */
    private static final Object NO_TYPICAL = new Object();

    /** The ranks of {@code best_offer}'s ORDER BY, which come before the price. */
    private static final Comparator<Candidate> BY_RANKS = Comparator
            .comparing(Candidate::wantedRank, NULLS_LAST())
            .thenComparing(Candidate::kindRank, NULLS_LAST())
            .thenComparing(Candidate::uncommonRank, NULLS_LAST())
            .thenComparing(Candidate::looseRank, NULLS_LAST())
            .thenComparing(Candidate::oversizeRank, NULLS_LAST())
            .thenComparing(Candidate::sizeRank, NULLS_LAST());

    /** The rest of that ORDER BY, for two candidates of the same ranks. */
    private static int afterTheRanks(Candidate left, BigDecimal leftWeighted, Candidate right, BigDecimal rightWeighted) {
        int order = nullsLast(leftWeighted, rightWeighted);
        if (order == 0) {
            order = nullsLast(left.boughtRank(), right.boughtRank());
        }
        if (order == 0) {
            order = nullsLast(times(left.packages(), left.packageSize()), times(right.packages(), right.packageSize()));
        }
        return order != 0 ? order : Long.compare(left.retailerProductId(), right.retailerProductId());
    }

    private static <T extends Comparable<? super T>> int nullsLast(T left, T right) {
        if (left == null || right == null) {
            return left == null ? (right == null ? 0 : 1) : -1;
        }
        return left.compareTo(right);
    }

    /**
     * The shop's own price first, then its format's, then the chain's; the
     * newest; a current offer before an old observation.
     */
    static PlanPriceCatalog.Price storePrice(PricingStore store, PlanPriceCatalog.Price[] prices) {
        PlanPriceCatalog.Price best = null;
        int bestPriority = 0;
        for (PlanPriceCatalog.Price price : prices) {
            if (!applies(store, price)) {
                continue;
            }
            int priority = scopePriority(store, price);
            if (best == null || isBefore(priority, price, bestPriority, best)) {
                best = price;
                bestPriority = priority;
            }
        }
        return best;
    }

    /**
     * One product's prices by where they count, each place holding its best
     * price by date, source and id: the shop's own, its format's (by the
     * format's key) and the chain's. {@link #priceIn} gives what
     * {@link #storePrice} gives, without looking through every price.
     */
    record PriceIndex(
            Map<Long, PlanPriceCatalog.Price> own,
            Map<String, PlanPriceCatalog.Price> format,
            PlanPriceCatalog.Price chain
    ) {

        static PriceIndex of(PlanPriceCatalog.Price[] prices) {
            Map<Long, PlanPriceCatalog.Price> own = new HashMap<>();
            Map<String, PlanPriceCatalog.Price> format = new HashMap<>();
            PlanPriceCatalog.Price chain = null;
            for (PlanPriceCatalog.Price price : prices) {
                if (price.sourceStoreId() != null) {
                    own.merge(price.sourceStoreId(), price, PriceIndex::newer);
                }
                if (price.formatKey() != null
                        && (price.observed() ? price.sourceStoreId() == null
                        : "STORE_FORMAT".equals(price.scopeType()))) {
                    format.merge(price.formatKey(), price, PriceIndex::newer);
                }
                if (price.observed()
                        ? price.sourceStoreId() == null && price.formatKey() == null
                        : "RETAILER".equals(price.scopeType())) {
                    chain = chain == null ? price : newer(chain, price);
                }
            }
            return new PriceIndex(own, format, chain);
        }

        PlanPriceCatalog.Price priceIn(PricingStore store) {
            PlanPriceCatalog.Price best = own.get(store.storeId());
            if (best != null) {
                return best;
            }
            PlanPriceCatalog.Price byName = store.formatNameKey() == null ? null : format.get(store.formatNameKey());
            PlanPriceCatalog.Price byCode = store.formatCodeKey() == null ? null : format.get(store.formatCodeKey());
            best = byName == null ? byCode : byCode == null ? byName : newer(byName, byCode);
            return best != null ? best : chain;
        }

        private static PlanPriceCatalog.Price newer(PlanPriceCatalog.Price left, PlanPriceCatalog.Price right) {
            return isBefore(0, right, 0, left) ? right : left;
        }
    }

    private static boolean isBefore(int priority, PlanPriceCatalog.Price price,
                                    int bestPriority, PlanPriceCatalog.Price best) {
        if (priority != bestPriority) {
            return priority < bestPriority;
        }
        int byDate = price.priceDate().compareTo(best.priceDate());
        if (byDate != 0) {
            return byDate > 0;
        }
        if (price.sourcePriority() != best.sourcePriority()) {
            return price.sourcePriority() < best.sourcePriority();
        }
        return price.id() > best.id();
    }

    /** The WHERE of {@code store_price}. */
    private static boolean applies(PricingStore store, PlanPriceCatalog.Price price) {
        if (ownShop(store, price)) {
            return true;
        }
        if (!price.observed()) {
            return ("STORE_FORMAT".equals(price.scopeType()) && sameFormat(store, price.formatKey()))
                    || "RETAILER".equals(price.scopeType());
        }
        return price.sourceStoreId() == null
                && (price.formatKey() == null || sameFormat(store, price.formatKey()));
    }

    /** The {@code scope_priority} of {@code store_price}. */
    private static int scopePriority(PricingStore store, PlanPriceCatalog.Price price) {
        if (ownShop(store, price)) {
            return 1;
        }
        boolean formatList = (!price.observed() && "STORE_FORMAT".equals(price.scopeType()))
                || (price.observed() && price.sourceStoreId() == null && price.formatKey() != null);
        return formatList && sameFormat(store, price.formatKey()) ? 2 : 3;
    }

    private static boolean ownShop(PricingStore store, PlanPriceCatalog.Price price) {
        return price.sourceStoreId() != null && price.sourceStoreId() == store.storeId();
    }

    private static boolean sameFormat(PricingStore store, String formatKey) {
        return formatKey != null
                && (formatKey.equals(store.formatNameKey()) || formatKey.equals(store.formatCodeKey()));
    }

    /**
     * {@code usual_choice}: the usual kind in the usual size. Null, as in
     * SQL, when a rank is missing; the offer then counts it as usual.
     */
    static Boolean usualChoice(Candidate candidate) {
        Integer wanted = candidate.wantedRank();
        if (wanted == null || candidate.uncommonRank() == null || candidate.looseRank() == null
                || candidate.oversizeRank() == null || candidate.sizeRank() == null) {
            return null;
        }
        int sum = (wanted == 2 ? 0 : wanted) + candidate.uncommonRank() + candidate.looseRank()
                + candidate.oversizeRank() + candidate.sizeRank();
        return sum == 0;
    }

    /** The ORDER BY of {@code best_offer}, after the shop and the line. */
    static final Comparator<Chosen> BEST_FIRST = Comparator
            .comparing((Chosen offer) -> offer.candidate().wantedRank(), NULLS_LAST())
            .thenComparing(offer -> offer.candidate().kindRank(), NULLS_LAST())
            .thenComparing(offer -> offer.candidate().uncommonRank(), NULLS_LAST())
            .thenComparing(offer -> offer.candidate().looseRank(), NULLS_LAST())
            .thenComparing(offer -> offer.candidate().oversizeRank(), NULLS_LAST())
            .thenComparing(offer -> offer.candidate().sizeRank(), NULLS_LAST())
            .thenComparing(PlanOfferChooser::weightedPrice, NULLS_LAST())
            .thenComparing(offer -> offer.candidate().boughtRank(), NULLS_LAST())
            .thenComparing(PlanOfferChooser::offeredAmount, NULLS_LAST())
            .thenComparing(offer -> offer.candidate().retailerProductId());

    private static <T extends Comparable<? super T>> Comparator<T> NULLS_LAST() {
        return Comparator.nullsLast(Comparator.naturalOrder());
    }

    private static BigDecimal weightedPrice(Chosen offer) {
        return weightedPrice(offer.price(), offer.candidate());
    }

    private static BigDecimal weightedPrice(PlanPriceCatalog.Price price, Candidate candidate) {
        return times(times(price.effectivePrice(), candidate.packages()), candidate.packWeight());
    }

    private static BigDecimal offeredAmount(Chosen offer) {
        return times(offer.candidate().packages(), offer.candidate().packageSize());
    }

    private static BigDecimal times(BigDecimal left, BigDecimal right) {
        return left == null || right == null ? null : left.multiply(right);
    }

    /**
     * {@code app.price_needs_check} (V123): far below what other chains
     * charge, or a sale too deep to be true. Unknown counts as no.
     */
    static boolean priceNeedsCheck(BigDecimal regular, BigDecimal discounted, BigDecimal typical) {
        BigDecimal shown = regular != null && regular.signum() == 0 ? discounted
                : regular != null ? regular : discounted;
        Boolean belowTypical = less(shown, times(typical, HALF));
        if (Boolean.TRUE.equals(belowTypical)) {
            return true;
        }
        Boolean deepSale = and(
                greater(discounted, BigDecimal.ZERO),
                greater(regular, discounted),
                not(less(discounted, times(regular, TENTH))),
                or(less(discounted, times(regular, FIFTH)), less(discounted, times(typical, HALF))));
        return Boolean.TRUE.equals(deepSale);
    }

    private static final BigDecimal HALF = new BigDecimal("0.5");
    private static final BigDecimal TENTH = new BigDecimal("0.1");
    private static final BigDecimal FIFTH = new BigDecimal("0.2");

    private static Boolean less(BigDecimal left, BigDecimal right) {
        return left == null || right == null ? null : left.compareTo(right) < 0;
    }

    private static Boolean greater(BigDecimal left, BigDecimal right) {
        return left == null || right == null ? null : left.compareTo(right) > 0;
    }

    private static Boolean not(Boolean value) {
        return value == null ? null : !value;
    }

    private static Boolean and(Boolean... values) {
        boolean unknown = false;
        for (Boolean value : values) {
            if (Boolean.FALSE.equals(value)) {
                return false;
            }
            unknown |= value == null;
        }
        return unknown ? null : true;
    }

    private static Boolean or(Boolean... values) {
        boolean unknown = false;
        for (Boolean value : values) {
            if (Boolean.TRUE.equals(value)) {
                return true;
            }
            unknown |= value == null;
        }
        return unknown ? null : false;
    }
}
