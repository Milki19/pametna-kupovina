package rs.pametnakupovina.backend.shoppinglist;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Every price of every product in the newest lists, held in memory: a copy
 * of one build of {@code app.plan_price_source} (V172). The plan picks each
 * shop's price and each line's best offer from it in Java
 * ({@link PlanOfferChooser}) instead of in the offer query.
 *
 * <p>A copy is used only for the build it was made from: a plan that finds
 * the tables fresh but built later works its prices out in SQL, as before,
 * while a new copy loads in the background.
 */
@Component
public class PlanPriceCatalog {

    private static final Logger log = LoggerFactory.getLogger(PlanPriceCatalog.class);

    /** One price of a product, as one row of {@code app.plan_price_source}. */
    public record Price(
            boolean observed,
            Long sourceStoreId,
            String scopeType,
            String formatKey,
            LocalDate priceDate,
            BigDecimal regularPrice,
            BigDecimal discountedPrice,
            BigDecimal effectivePrice,
            String priceScope,
            int sourcePriority,
            long id
    ) {
    }

    /**
     * The prices of one build, by product; and every product, when the plan
     * finds its candidates in Java ({@link PlanCandidateFinder}), else null.
     */
    public record Snapshot(
            PlanFacts.Stamp stamp,
            Map<Long, Price[]> byProduct,
            int prices,
            PlanProducts products,
            java.util.concurrent.ConcurrentHashMap<Long, PlanOfferChooser.PriceIndex> indexes
    ) {

        private static final Price[] NONE = new Price[0];

        public Snapshot(PlanFacts.Stamp stamp, Map<Long, Price[]> byProduct, int prices, PlanProducts products) {
            this(stamp, byProduct, prices, products, new java.util.concurrent.ConcurrentHashMap<>());
        }

        public Snapshot(PlanFacts.Stamp stamp, Map<Long, Price[]> byProduct, int prices) {
            this(stamp, byProduct, prices, null);
        }

        /**
         * A product's prices by where they count, worked out once per copy
         * and kept for every later plan: a MAXI product has a list of its own
         * in each of 600 shops, and sorting them again on every plan was most
         * of the choice's time on the server.
         */
        PlanOfferChooser.PriceIndex indexOf(long retailerProductId) {
            PlanOfferChooser.PriceIndex index = indexes.get(retailerProductId);
            if (index == null) {
                index = PlanOfferChooser.PriceIndex.of(pricesOf(retailerProductId));
                PlanOfferChooser.PriceIndex raced = indexes.putIfAbsent(retailerProductId, index);
                if (raced != null) {
                    index = raced;
                }
            }
            return index;
        }

        public Price[] pricesOf(long retailerProductId) {
            return byProduct.getOrDefault(retailerProductId, NONE);
        }
    }

    private final JdbcClient jdbcClient;
    private final TransactionTemplate repeatableRead;
    private final ExecutorService loader = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "plan-price-catalog");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean loading = new AtomicBoolean();
    private volatile Snapshot snapshot;

    private final boolean withProducts;

    public PlanPriceCatalog(
            JdbcClient jdbcClient,
            PlatformTransactionManager transactionManager,
            @Value("${plan-catalog.java-candidates:false}") boolean withProducts
    ) {
        this.jdbcClient = jdbcClient;
        this.withProducts = withProducts;
        this.repeatableRead = new TransactionTemplate(transactionManager);
        // The build row and the table are read in the same state of the database.
        this.repeatableRead.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.repeatableRead.setReadOnly(true);
    }

    /**
     * The copy of this build, or null. Null starts loading it in the
     * background, so a later plan finds it.
     */
    public Snapshot snapshotFor(PlanFacts.Stamp stamp) {
        if (stamp == null) {
            return null;
        }
        Snapshot current = snapshot;
        if (current != null && sameCopy(current.stamp(), stamp)) {
            return current;
        }
        if (loading.compareAndSet(false, true)) {
            loader.execute(() -> {
                try {
                    load();
                } catch (RuntimeException failure) {
                    log.warn("Plan price catalog not loaded, the plan works its prices out in SQL", failure);
                } finally {
                    loading.set(false);
                }
            });
        }
        return null;
    }

    /**
     * Whether a copy serves a plan: of the same build, and, where it holds
     * the products too, with none of them changed since.
     */
    private boolean sameCopy(PlanFacts.Stamp copy, PlanFacts.Stamp wanted) {
        return copy.asOfDate().equals(wanted.asOfDate()) && copy.builtAt().equals(wanted.builtAt())
                && (!withProducts || copy.productChanges() == wanted.productChanges());
    }

    /** Loads the newest build now; the copy that stands until then stays in use. */
    Snapshot load() {
        long started = System.nanoTime();
        Snapshot loaded = repeatableRead.execute(status -> {
            List<PlanFacts.Stamp> stamps = jdbcClient.sql(
                            "SELECT as_of_date, built_at, app.plan_product_changes() AS product_changes"
                                    + " FROM app.plan_fact_build")
                    .query((resultSet, rowNumber) -> new PlanFacts.Stamp(
                            resultSet.getObject("as_of_date", LocalDate.class),
                            resultSet.getObject("built_at", OffsetDateTime.class).toInstant(),
                            resultSet.getLong("product_changes")))
                    .list();
            if (stamps.isEmpty()) {
                return null;
            }
            Map<Long, List<Price>> rows = new HashMap<>();
            // Few distinct values: one object each instead of one per row.
            Map<Object, Object> shared = new HashMap<>();
            int[] count = {0};
            jdbcClient.sql("""
                            SELECT retailer_product_id, observed, source_store_id, scope_type,
                                   format_key, price_date, regular_price, discounted_price,
                                   effective_price, price_scope, source_priority, id
                            FROM app.plan_price_source
                            """)
                    .query(resultSet -> {
                        long productId = resultSet.getLong("retailer_product_id");
                        Price price = new Price(
                                resultSet.getBoolean("observed"),
                                resultSet.getObject("source_store_id", Long.class),
                                share(shared, resultSet.getString("scope_type")),
                                share(shared, resultSet.getString("format_key")),
                                share(shared, resultSet.getObject("price_date", LocalDate.class)),
                                share(shared, resultSet.getBigDecimal("regular_price")),
                                share(shared, resultSet.getBigDecimal("discounted_price")),
                                share(shared, resultSet.getBigDecimal("effective_price")),
                                share(shared, resultSet.getString("price_scope")),
                                resultSet.getInt("source_priority"),
                                resultSet.getLong("id"));
                        rows.computeIfAbsent(productId, ignored -> new ArrayList<>(2)).add(price);
                        count[0]++;
                    });
            Map<Long, Price[]> byProduct = new HashMap<>(rows.size() * 2);
            rows.forEach((productId, prices) -> byProduct.put(productId, prices.toArray(Price[]::new)));
            return new Snapshot(stamps.getFirst(), Map.copyOf(byProduct), count[0],
                    withProducts ? PlanProducts.load(jdbcClient) : null);
        });
        if (loaded != null && loaded.products() != null) {
            // Every product's prices by where they count, before the copy
            // is used, so no plan waits for them.
            for (Long productId : loaded.byProduct().keySet()) {
                loaded.indexOf(productId);
            }
        }
        if (loaded != null) {
            snapshot = loaded;
            log.info("Plan price catalog loaded for {} (built {}, product changes {}): {} prices of {} products, {} in {} ms",
                    loaded.stamp().asOfDate(), loaded.stamp().builtAt(), loaded.stamp().productChanges(),
                    loaded.prices(), loaded.byProduct().size(),
                    loaded.products() == null ? "no products" : loaded.products().size() + " products in all",
                    (System.nanoTime() - started) / 1_000_000);
            if (loaded.products() != null) {
                Runtime runtime = Runtime.getRuntime();
                log.info("Plan catalog heap after loading: {} MB used of {} MB",
                        (runtime.totalMemory() - runtime.freeMemory()) >> 20, runtime.maxMemory() >> 20);
            }
        }
        foldProductChanges();
        return loaded;
    }

    /**
     * Folds the rows counting product changes into their total (V174), which
     * leaves the count as it is: the table stays small.
     */
    private void foldProductChanges() {
        try {
            jdbcClient.sql("SELECT app.fold_plan_product_changes()").query(Long.class).single();
        } catch (RuntimeException failure) {
            log.warn("Plan product changes not folded: {}", failure.getMessage());
        }
    }

    /** The copy in use, whatever build it is of; for the logs and the tests. */
    Snapshot current() {
        return snapshot;
    }

    @SuppressWarnings("unchecked")
    private static <T> T share(Map<Object, Object> shared, T value) {
        return value == null ? null : (T) shared.computeIfAbsent(value, ignored -> value);
    }
}
