package rs.pametnakupovina.backend.shoppinglist;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Every product of every chain, with what the plan's candidates read of it,
 * in memory (arhitektura, faza 3). What depends on the product alone and on
 * the database's own functions (sold by the kilogram, by the piece, brand
 * keys, the count in a name, a smaller piece of the family, the typical
 * price) is worked out by the database once while loading, in the same
 * state of it as the prices; everything that depends on a line is worked
 * out in Java ({@link PlanCandidateFinder}).
 */
final class PlanProducts {

    /** One product, as the candidate query reads it. */
    record Product(
            long id,
            long retailerId,
            String name,
            String normalizedName,
            String nameOrLower,
            Long canonicalProductId,
            Long productFamilyId,
            String barcode,
            BigDecimal quantityValue,
            String baseUnit,
            Integer packageCount,
            boolean soldByTheKilogram,
            boolean soldByThePiece,
            Boolean looseWord,
            String countInName,
            String brandText,
            String canonicalBrandKey,
            String brandKey,
            boolean hasSmallerPiece,
            BigDecimal typicalPrice,
            Long productTypeId,
            Long typeRetailerId
    ) {
    }

    /** A chain's products, by what the query finds them by. */
    static final class Chain {
        final List<Product> all = new ArrayList<>();
        final Map<Long, List<Product>> byType = new HashMap<>();
        final Map<Long, List<Product>> byCanonical = new HashMap<>();
        final Map<Long, List<Product>> byFamily = new HashMap<>();
        final Map<String, List<Product>> byBarcode = new HashMap<>();
        /** By the normalized name, sorted, for "the name" and "the name and more". */
        final TreeMap<String, List<Product>> byName = new TreeMap<>();
        final List<Product> unnamed = new ArrayList<>();
        /** Three letters in a row, as the trigram index of the names: the products saying them. */
        final Map<String, List<Product>> byTrigram = new HashMap<>();
    }

    final Map<Long, Product> byId;
    final Map<Long, Chain> chains;
    /** Types whose products must say an attribute (V160), by type. */
    final Map<Long, java.util.Set<Long>> requiredAttributes;
    /** Attribute definitions, by code. */
    final Map<String, Long> attributeIds;
    /** Each chain's market. */
    final Map<Long, Long> marketOfChain;

    private PlanProducts(Map<Long, Product> byId, Map<Long, Chain> chains,
                         Map<Long, java.util.Set<Long>> requiredAttributes, Map<String, Long> attributeIds,
                         Map<Long, Long> marketOfChain) {
        this.byId = byId;
        this.chains = chains;
        this.requiredAttributes = requiredAttributes;
        this.attributeIds = attributeIds;
        this.marketOfChain = marketOfChain;
    }

    static final String PRODUCTS_SQL = """
            SELECT product.id,
                   product.retailer_id,
                   product.name,
                   product.normalized_name,
                   COALESCE(product.normalized_name, LOWER(product.name)) AS name_or_lower,
                   product.canonical_product_id,
                   product.product_family_id,
                   product.barcode,
                   product.quantity_value,
                   product.base_unit,
                   product.package_count,
                   CASE WHEN product.quantity_value IS NULL
                         AND UPPER(BTRIM(product.unit)) IN ('KG', 'KGR')
                        THEN app.sold_by_the_kilogram(product.id)
                        ELSE FALSE
                   END AS sold_by_the_kilogram,
                   COALESCE(product.base_unit, 'piece') = 'piece'
                   AND COALESCE(
                       app.sale_mode_of(product.sale_mode, product.sale_unit,
                                        product.quantity_value, product.base_unit) = 'PIECE',
                       product.quantity_value IS NULL
                       AND (UPPER(BTRIM(product.unit)) IN ('KOM', 'KOMAD', 'KO', 'PCS', 'PC')
                            OR product.normalized_name ~ '\\m(kom|komad)\\M'),
                       FALSE) AS sold_by_the_piece,
                   product.name ~* '\\m(rinfuz|cca)\\M' AS loose_word,
                   SUBSTRING(product.name FROM '(?:^|\\D)(\\d{1,3}) ?/ ?1(?:\\D|$)') AS count_in_name,
                   LOWER(BTRIM(COALESCE(canonical.brand, product.brand, ''))) AS brand_text,
                   app.product_match_brand_key(canonical.brand) AS canonical_brand_key,
                   app.product_match_brand_key(product.brand) AS brand_key,
                   COALESCE(product.product_family_id IS NOT NULL
                            AND product.package_count > MIN(product.package_count)
                                OVER (PARTITION BY product.product_family_id), FALSE) AS has_smaller_piece,
                   (
                       SELECT typical.typical_price
                       FROM app.retailer AS chain
                       JOIN app.product_family_typical_price AS typical
                         ON typical.market_id = chain.market_id
                       WHERE chain.id = product.retailer_id
                         AND typical.product_family_id = product.product_family_id
                   ) AS typical_price,
                   assignment.product_type_id,
                   assignment.retailer_id AS type_retailer_id
            FROM app.retailer_product AS product
            LEFT JOIN app.canonical_product AS canonical
              ON canonical.id = product.canonical_product_id
            LEFT JOIN app.retailer_product_type AS assignment
              ON assignment.retailer_product_id = product.id
            """;

    static PlanProducts load(JdbcClient jdbcClient) {
        Map<Long, Product> byId = new HashMap<>(500_000);
        Map<Long, Chain> chains = new HashMap<>();
        Map<Object, Object> shared = new HashMap<>();
        jdbcClient.sql(PRODUCTS_SQL).query(resultSet -> {
            Product product = new Product(
                    resultSet.getLong("id"),
                    resultSet.getLong("retailer_id"),
                    resultSet.getString("name"),
                    resultSet.getString("normalized_name"),
                    resultSet.getString("name_or_lower"),
                    resultSet.getObject("canonical_product_id", Long.class),
                    resultSet.getObject("product_family_id", Long.class),
                    resultSet.getString("barcode"),
                    share(shared, resultSet.getBigDecimal("quantity_value")),
                    share(shared, resultSet.getString("base_unit")),
                    share(shared, resultSet.getObject("package_count", Integer.class)),
                    resultSet.getBoolean("sold_by_the_kilogram"),
                    resultSet.getBoolean("sold_by_the_piece"),
                    resultSet.getObject("loose_word", Boolean.class),
                    share(shared, resultSet.getString("count_in_name")),
                    share(shared, resultSet.getString("brand_text")),
                    share(shared, resultSet.getString("canonical_brand_key")),
                    share(shared, resultSet.getString("brand_key")),
                    resultSet.getBoolean("has_smaller_piece"),
                    share(shared, resultSet.getBigDecimal("typical_price")),
                    resultSet.getObject("product_type_id", Long.class),
                    resultSet.getObject("type_retailer_id", Long.class));
            byId.put(product.id(), product);
            Chain chain = chains.computeIfAbsent(product.retailerId(), ignored -> new Chain());
            chain.all.add(product);
            if (product.canonicalProductId() != null) {
                chain.byCanonical.computeIfAbsent(product.canonicalProductId(), ignored -> new ArrayList<>(1)).add(product);
            }
            if (product.productFamilyId() != null) {
                chain.byFamily.computeIfAbsent(product.productFamilyId(), ignored -> new ArrayList<>(1)).add(product);
            }
            if (product.barcode() != null) {
                chain.byBarcode.computeIfAbsent(product.barcode(), ignored -> new ArrayList<>(1)).add(product);
            }
            if (product.normalizedName() == null) {
                chain.unnamed.add(product);
            } else {
                chain.byName.computeIfAbsent(product.normalizedName(), ignored -> new ArrayList<>(1)).add(product);
                String name = product.normalizedName();
                java.util.Set<String> seen = new java.util.HashSet<>();
                for (int index = 0; index + 3 <= name.length(); index++) {
                    String trigram = name.substring(index, index + 3);
                    if (seen.add(trigram)) {
                        chain.byTrigram.computeIfAbsent(trigram.intern(), ignored -> new ArrayList<>()).add(product);
                    }
                }
            }
            if (product.productTypeId() != null && product.typeRetailerId() != null) {
                chains.computeIfAbsent(product.typeRetailerId(), ignored -> new Chain())
                        .byType.computeIfAbsent(product.productTypeId(), ignored -> new ArrayList<>()).add(product);
            }
        });
        Map<Long, java.util.Set<Long>> required = new HashMap<>();
        jdbcClient.sql("SELECT product_type_id, attribute_definition_id FROM app.product_type_required_attribute")
                .query(resultSet -> {
                    required.computeIfAbsent(resultSet.getLong(1), ignored -> new java.util.HashSet<>())
                            .add(resultSet.getLong(2));
                });
        Map<String, Long> attributes = new HashMap<>();
        jdbcClient.sql("SELECT code, id FROM app.product_attribute_definition")
                .query(resultSet -> {
                    attributes.put(resultSet.getString(1), resultSet.getLong(2));
                });
        Map<Long, Long> markets = new HashMap<>();
        jdbcClient.sql("SELECT id, market_id::BIGINT FROM app.retailer")
                .query(resultSet -> {
                    markets.put(resultSet.getLong(1), resultSet.getObject(2, Long.class));
                });
        return new PlanProducts(byId, chains, required, attributes, markets);
    }

    int size() {
        return byId.size();
    }

    @SuppressWarnings("unchecked")
    private static <T> T share(Map<Object, Object> shared, T value) {
        return value == null ? null : (T) shared.computeIfAbsent(value, ignored -> value);
    }
}
