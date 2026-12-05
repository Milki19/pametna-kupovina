package rs.pametnakupovina.backend.product;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.text.Collator;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Today's sales, worked out in memory instead of by the database.
 *
 * <p>Stres test 04.12.2026: "Akcije u blizini" was the costliest query on the
 * server, ~100 ms of a core each time and 733 ms under load, because every
 * place (rounded to a kilometre) went through the whole sale list (38k rows)
 * again. The list only changes when {@link SaleListRefresher} reads it, so it
 * is read once into memory here (a few MB), and each page is worked out from
 * it. Only the shops near the shopper are still asked of the database
 * (a tiny query on the store index), so distances stay exactly PostGIS's.
 *
 * <p>Answers the same as {@link SaleRepository} (SaleCatalogTest compares the
 * two); it can be turned off with {@code sale-catalog.enabled=false}.
 */
@Component
public class SaleCatalog {

    /** The copy is read again at least this often (names, review status). */
    static final Duration MAX_AGE = Duration.ofMinutes(5);

    /**
     * Places whose nearby shops are kept with the copy. The first page of
     * sales asks three times (items, categories, chains) for the same place,
     * and a place rounded to a kilometre comes back often; shops change
     * weekly, so a place's shops live as long as the copy does.
     */
    static final int MAX_PLACES = 2_000;

    private static final String SALES_SQL = """
            WITH package AS (
                SELECT member.product_family_id,
                       MAX(member.package_count) AS package_count,
                       member.quantity_value
                FROM app.retailer_product AS member
                WHERE member.product_family_id IN (
                    SELECT product_family_id FROM app.current_sale_list
                )
                GROUP BY member.product_family_id, member.quantity_value
            )
            SELECT sale.offer_id,
                   sale.product_family_id,
                   sale.canonical_product_id,
                   sale.retailer_id,
                   retailer.code AS retailer_code,
                   retailer.name AS retailer_name,
                   sale.market_id,
                   sale.scope_type,
                   sale.store_id,
                   sale.regular_price,
                   sale.sale_price,
                   sale.discount_percent,
                   sale.discount_end,
                   family.review_status,
                   family.normalized_name,
                   COALESCE(family.composed_name, family.display_name) AS name,
                   brand.display_name AS brand,
                   family.quantity_value,
                   family.base_unit,
                   COALESCE(package.package_count, 1) AS package_count,
                   category.code AS category_code,
                   category.name AS category_name
            FROM app.current_sale_list AS sale
            JOIN app.retailer AS retailer
              ON retailer.id = sale.retailer_id
            JOIN app.product_family AS family
              ON family.id = sale.product_family_id
            LEFT JOIN app.brand AS brand
              ON brand.id = family.brand_id
            LEFT JOIN app.product_category AS category
              ON category.id = family.product_category_id
            LEFT JOIN package
              ON package.product_family_id = family.id
             AND package.quantity_value = family.quantity_value
            ORDER BY sale.offer_id
            """;

    private static final String NEARBY_SQL = """
            WITH here AS (
                SELECT ST_SetSRID(
                           ST_MakePoint(CAST(:longitude AS DOUBLE PRECISION),
                                        CAST(:latitude AS DOUBLE PRECISION)),
                           4326
                       )::geography AS location
            )
            SELECT store.id,
                   store.retailer_id,
                   ST_Distance(store.location, here.location) AS meters
            FROM app.store AS store
            CROSS JOIN here
            WHERE store.active = TRUE
              AND store.pricing_eligible = TRUE
              AND store.location IS NOT NULL
              AND store.geocoding_status IN ('AUTO_VERIFIED', 'MANUALLY_VERIFIED')
              AND ST_DWithin(store.location, here.location, :radius)
            """;

    /** Ties in names fall like the database's: case and marks count last. */
    private static final Comparator<String> NAMES = nullsLast(Collator.getInstance(Locale.ROOT));

    private final JdbcClient jdbcClient;
    private final CatalogMemo memo;
    private final Clock clock;
    private final ReentrantLock loading = new ReentrantLock();
    private volatile Snapshot snapshot;
    private final Map<List<Object>, Nearby> places = new ConcurrentHashMap<>();

    @Autowired
    public SaleCatalog(JdbcClient jdbcClient, CatalogMemo memo) {
        this(jdbcClient, memo, Clock.systemUTC());
    }

    SaleCatalog(JdbcClient jdbcClient, CatalogMemo memo, Clock clock) {
        this.jdbcClient = jdbcClient;
        this.memo = memo;
        this.clock = clock;
    }

    /** Same as {@link SaleRepository#findSales}. */
    List<SaleRepository.SaleRow> findSales(SaleRepository.SaleFilter filter, SaleSort sort, int limit, long offset) {
        List<Pick> listed = listed(filter).stream()
                .filter(pick -> filter.categoryCode() == null
                        || filter.categoryCode().equals(pick.sale().categoryCode()))
                .sorted(order(sort).thenComparingLong(pick -> pick.sale().familyId()))
                .toList();
        long total = listed.size();
        return listed.stream()
                .skip(offset)
                .limit(limit)
                .map(pick -> new SaleRepository.SaleRow(pick.item(), total))
                .toList();
    }

    /** Same as {@link SaleRepository#findCategories}. */
    List<SaleCategory> findCategories(SaleRepository.SaleFilter filter) {
        Map<List<String>, Integer> counts = new LinkedHashMap<>();
        for (Pick pick : listed(filter)) {
            if (pick.sale().categoryCode() != null) {
                counts.merge(List.of(pick.sale().categoryCode(), nullToEmpty(pick.sale().categoryName())), 1, Integer::sum);
            }
        }
        return counts.entrySet().stream()
                .map(entry -> new SaleCategory(entry.getKey().get(0), emptyToNull(entry.getKey().get(1)), entry.getValue()))
                .sorted(Comparator.comparingInt(SaleCategory::productCount).reversed()
                        .thenComparing(SaleCategory::name, NAMES))
                .toList();
    }

    /** Same as {@link SaleRepository#findRetailers}: every chain's best, not only the overall best. */
    List<SaleRetailer> findRetailers(SaleRepository.SaleFilter filter) {
        Snapshot sales = current();
        Located located = locate(sales, filter);
        Map<String, SaleRetailer> byChain = new LinkedHashMap<>();
        for (Pick pick : chainBest(sales, filter, located)) {
            Sale sale = pick.sale();
            if (!listedFamily(sale, filter)
                    || (filter.categoryCode() != null && !filter.categoryCode().equals(sale.categoryCode()))) {
                continue;
            }
            byChain.merge(sale.retailerCode(),
                    new SaleRetailer(sale.retailerCode(), sale.retailerName(), 1, pick.meters()),
                    (old, one) -> new SaleRetailer(old.code(), old.name(), old.productCount() + 1,
                            minimum(old.nearestStoreMeters(), one.nearestStoreMeters())));
        }
        return byChain.values().stream()
                .sorted(Comparator.comparingInt(SaleRetailer::productCount).reversed()
                        .thenComparing(SaleRetailer::name, NAMES))
                .toList();
    }

    /** The list is read again: the next page reads it anew. */
    public void forget() {
        snapshot = null;
        places.clear();
    }

    // --- what SaleRepository.BEST_SALES does ---

    /** {@code listed}: the best sale of each product, with how many chains have it. */
    private List<Pick> listed(SaleRepository.SaleFilter filter) {
        Snapshot sales = current();
        List<Pick> chainBest = chainBest(sales, filter, locate(sales, filter));
        Map<Long, Integer> chains = new HashMap<>();
        Map<Long, Pick> best = new LinkedHashMap<>();
        for (Pick pick : chainBest) {
            chains.merge(pick.sale().familyId(), 1, Integer::sum);
            best.merge(pick.sale().familyId(), pick, (old, one) -> BEST.compare(one, old) < 0 ? one : old);
        }
        List<Pick> listed = new ArrayList<>();
        for (Pick pick : best.values()) {
            if (listedFamily(pick.sale(), filter)) {
                listed.add(pick.withChains(chains.get(pick.sale().familyId())));
            }
        }
        return listed;
    }

    /** {@code sale} then {@code chain_best}: the best sale of each product in each chain. */
    private List<Pick> chainBest(Snapshot sales, SaleRepository.SaleFilter filter, Located located) {
        Map<Long, LocalDate> today = new HashMap<>();
        Map<List<Long>, Pick> best = new LinkedHashMap<>();
        for (Sale sale : sales.sales()) {
            if (sale.discountPercent() == null || sale.discountPercent() < filter.minDiscount()) {
                continue;
            }
            ZoneId zone = located.zones().get(sale.marketId());
            if (zone == null) {
                // The query joins the market; a sale of no known market is not listed.
                continue;
            }
            if (sale.discountEnd() != null
                    && sale.discountEnd().isBefore(today.computeIfAbsent(sale.marketId(),
                            market -> LocalDate.now(clock.withZone(zone))))) {
                continue;
            }
            if (filter.retailerCode() != null && !filter.retailerCode().equals(sale.retailerCode())) {
                continue;
            }
            Double storeMeters = sale.storeId() == null ? null : located.stores().get(sale.storeId());
            Double chainMeters = located.chains().get(sale.retailerId());
            if (filter.located()) {
                boolean reachable = "STORE".equals(sale.scopeType())
                        ? storeMeters != null
                        : sale.scopeType() != null && chainMeters != null;
                if (!reachable) {
                    continue;
                }
            }
            Pick pick = new Pick(sale, storeMeters != null ? storeMeters : chainMeters, 0);
            best.merge(List.of(sale.familyId(), sale.retailerId()), pick,
                    (old, one) -> BEST.compare(one, old) < 0 ? one : old);
        }
        return new ArrayList<>(best.values());
    }

    private static boolean listedFamily(Sale sale, SaleRepository.SaleFilter filter) {
        return !"REJECTED".equals(sale.reviewStatus())
                && sale.reviewStatus() != null
                && (filter.normalizedQuery() == null
                    || (sale.normalizedName() != null && sale.normalizedName().contains(filter.normalizedQuery())));
    }

    /** discount DESC, price ASC, metres ASC NULLS LAST; the database's other defaults: DESC puts nulls first. */
    private static final Comparator<Pick> BEST =
            Comparator.comparing((Pick pick) -> pick.sale().discountPercent(), descNullsFirst())
                    .thenComparing(pick -> pick.sale().salePrice(), ascNullsLast())
                    .thenComparing(Pick::meters, ascNullsLast());

    private static Comparator<Pick> order(SaleSort sort) {
        Comparator<Pick> discount = Comparator.comparing(pick -> pick.sale().discountPercent(), descNullsFirst());
        Comparator<Pick> saving = Comparator.comparing(pick -> pick.sale().saving(), descNullsFirst());
        return switch (sort) {
            case DISCOUNT -> discount.thenComparing(saving);
            case SAVING -> saving.thenComparing(discount);
            case PRICE -> Comparator.<Pick, BigDecimal>comparing(pick -> pick.sale().salePrice(), ascNullsLast())
                    .thenComparing(discount);
            case NEAREST -> Comparator.<Pick, Double>comparing(Pick::meters, ascNullsLast()).thenComparing(discount);
        };
    }

    // --- the copy ---

    private Snapshot current() {
        if (!memo.enabled()) {
            // Tests write the catalog straight into the database.
            return read();
        }
        Snapshot found = snapshot;
        if (fresh(found)) {
            return found;
        }
        if (found != null && !loading.tryLock()) {
            // Someone is reading it again; the old copy answers meanwhile.
            return found;
        }
        if (found == null) {
            loading.lock();
        }
        try {
            Snapshot again = snapshot;
            if (fresh(again)) {
                return again;
            }
            Snapshot read = read();
            places.clear();
            snapshot = read;
            return read;
        } finally {
            loading.unlock();
        }
    }

    private boolean fresh(Snapshot found) {
        return found != null
                && found.generation() == memo.offersGeneration()
                && !found.readAt().plus(MAX_AGE).isBefore(clock.instant());
    }

    private Snapshot read() {
        long generation = memo.offersGeneration();
        Instant readAt = clock.instant();
        List<Sale> sales = jdbcClient.sql(SALES_SQL)
                .query((rs, row) -> new Sale(
                        rs.getLong("offer_id"),
                        rs.getLong("product_family_id"),
                        rs.getObject("canonical_product_id", Long.class),
                        rs.getLong("retailer_id"),
                        rs.getString("retailer_code"),
                        rs.getString("retailer_name"),
                        rs.getLong("market_id"),
                        rs.getString("scope_type"),
                        rs.getObject("store_id", Long.class),
                        rs.getBigDecimal("regular_price"),
                        rs.getBigDecimal("sale_price"),
                        rs.getObject("discount_percent", Integer.class),
                        rs.getObject("discount_end", LocalDate.class),
                        rs.getString("review_status"),
                        rs.getString("normalized_name"),
                        rs.getString("name"),
                        rs.getString("brand"),
                        rs.getBigDecimal("quantity_value"),
                        rs.getString("base_unit"),
                        rs.getInt("package_count"),
                        rs.getString("category_code"),
                        rs.getString("category_name")))
                .list();
        return new Snapshot(List.copyOf(sales), zones(), generation, readAt);
    }

    private Map<Long, ZoneId> zones() {
        Map<Long, ZoneId> zones = new HashMap<>();
        jdbcClient.sql("SELECT id, time_zone FROM app.market")
                .query((rs, row) -> zones.put(rs.getLong("id"), ZoneId.of(rs.getString("time_zone"))))
                .list();
        return Map.copyOf(zones);
    }

    /**
     * The shops in the circle (exact PostGIS distances) and the markets' time
     * zones. Zones come with the copy; a place's shops are read once per copy.
     */
    private Located locate(Snapshot sales, SaleRepository.SaleFilter filter) {
        if (!filter.located()) {
            return new Located(Map.of(), Map.of(), sales.zones());
        }
        List<Object> place = List.of(filter.latitude(), filter.longitude(), filter.radiusMeters());
        Nearby nearby = memo.enabled() ? places.get(place) : null;
        if (nearby == null) {
            nearby = nearby(filter);
            if (memo.enabled()) {
                if (places.size() >= MAX_PLACES) {
                    places.clear();
                }
                places.put(place, nearby);
            }
        }
        return new Located(nearby.stores(), nearby.chains(), sales.zones());
    }

    private Nearby nearby(SaleRepository.SaleFilter filter) {
        Map<Long, Double> stores = new HashMap<>();
        Map<Long, Double> chains = new HashMap<>();
        jdbcClient.sql(NEARBY_SQL)
                .param("latitude", filter.latitude())
                .param("longitude", filter.longitude())
                .param("radius", filter.radiusMeters())
                .query((rs, row) -> {
                    double meters = rs.getDouble("meters");
                    stores.put(rs.getLong("id"), meters);
                    chains.merge(rs.getLong("retailer_id"), meters, Math::min);
                    return null;
                })
                .list();
        return new Nearby(Map.copyOf(stores), Map.copyOf(chains));
    }

    private static <T extends Comparable<? super T>> Comparator<T> ascNullsLast() {
        return Comparator.nullsLast(Comparator.<T>naturalOrder());
    }

    private static <T extends Comparable<? super T>> Comparator<T> descNullsFirst() {
        return Comparator.nullsFirst(Comparator.<T>reverseOrder());
    }

    @SuppressWarnings("unchecked")
    private static Comparator<String> nullsLast(Collator collator) {
        Comparator<Object> raw = collator;
        return Comparator.nullsLast((a, b) -> {
            int byCollation = raw.compare(a, b);
            return byCollation != 0 ? byCollation : a.compareTo(b);
        });
    }

    private static Double minimum(Double a, Double b) {
        if (a == null) {
            return b;
        }
        return b == null ? a : Math.min(a, b);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String emptyToNull(String value) {
        return value.isEmpty() ? null : value;
    }

    private record Snapshot(List<Sale> sales, Map<Long, ZoneId> zones, long generation, Instant readAt) {
    }

    private record Nearby(Map<Long, Double> stores, Map<Long, Double> chains) {
    }

    private record Located(Map<Long, Double> stores, Map<Long, Double> chains, Map<Long, ZoneId> zones) {
    }

    private record Sale(
            long offerId,
            long familyId,
            Long canonicalProductId,
            long retailerId,
            String retailerCode,
            String retailerName,
            long marketId,
            String scopeType,
            Long storeId,
            BigDecimal regularPrice,
            BigDecimal salePrice,
            Integer discountPercent,
            LocalDate discountEnd,
            String reviewStatus,
            String normalizedName,
            String name,
            String brand,
            BigDecimal quantityValue,
            String baseUnit,
            int packageCount,
            String categoryCode,
            String categoryName
    ) {
        BigDecimal saving() {
            return regularPrice == null || salePrice == null ? null : regularPrice.subtract(salePrice);
        }
    }

    private record Pick(Sale sale, Double meters, int chains) {
        Pick withChains(int count) {
            return new Pick(sale, meters, count);
        }

        SaleItem item() {
            return new SaleItem(
                    sale.familyId(),
                    sale.canonicalProductId(),
                    sale.name(),
                    sale.brand(),
                    sale.quantityValue(),
                    sale.baseUnit(),
                    sale.packageCount(),
                    sale.categoryCode(),
                    sale.categoryName(),
                    sale.retailerCode(),
                    sale.retailerName(),
                    sale.salePrice(),
                    sale.regularPrice(),
                    sale.discountPercent() == null ? 0 : sale.discountPercent(),
                    sale.discountEnd(),
                    chains - 1,
                    meters == null ? null : (double) Math.round(meters));
        }
    }
}
