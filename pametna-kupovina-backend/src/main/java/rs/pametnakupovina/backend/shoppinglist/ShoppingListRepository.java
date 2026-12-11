package rs.pametnakupovina.backend.shoppinglist;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import rs.pametnakupovina.backend.market.MarketRepository;
import rs.pametnakupovina.backend.matching.ProductNameNormalizer;
import rs.pametnakupovina.backend.matching.SameWords;
import rs.pametnakupovina.backend.product.CatalogMemo;

import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
public class ShoppingListRepository {

    private static final RowMapper<ShoppingListSummary>
            SUMMARY_ROW_MAPPER = (resultSet, rowNumber) ->
            new ShoppingListSummary(
                    resultSet.getLong("id"),
                    resultSet.getObject("public_id", UUID.class),
                    resultSet.getString("name"),
                    resultSet.getObject(
                            "created_at",
                            OffsetDateTime.class
                    ),
                    resultSet.getObject(
                            "updated_at",
                            OffsetDateTime.class
                    ),
                    resultSet.getInt("item_count")
            );

    private static final RowMapper<ShoppingListItemResponse>
            ITEM_ROW_MAPPER = (resultSet, rowNumber) -> {
        ShoppingItemRule matchingRule = ShoppingItemRule.valueOf(
                resultSet.getString("matching_rule")
        );

        FlexibleItemConstraints flexibleConstraints =
                matchingRule == ShoppingItemRule.FLEXIBLE_CATEGORY
                        ? new FlexibleItemConstraints(
                        resultSet.getString("flexible_category"),
                        resultSet.getString("required_brand"),
                        resultSet.getBigDecimal(
                                "min_package_quantity"
                        ),
                        resultSet.getBigDecimal(
                                "max_package_quantity"
                        ),
                        resultSet.getString("required_base_unit"),
                        resultSet.getBigDecimal("target_quantity")
                )
                        : null;

        return new ShoppingListItemResponse(
                    resultSet.getLong("id"),
                    resultSet.getString("name"),
                    resultSet.getString("raw_input"),
                    resultSet.getString("barcode"),
                    resultSet.getBigDecimal("quantity"),
                    matchingRule,
                    ShoppingItemMatchingStatus.valueOf(
                            resultSet.getString("matching_status")
                    ),
                    resultSet.getObject(
                            "matched_canonical_product_id",
                            Long.class
                    ),
                    resultSet.getObject(
                            "matched_product_family_id",
                            Long.class
                    ),
                    resultSet.getObject(
                            "matching_decision_id",
                            Long.class
                    ),
                    resultSet.getBigDecimal("matching_score"),
                    resultSet.getString(
                            "matching_algorithm_version"
                    ),
                    flexibleConstraints,
                    resultSet.getObject(
                            "created_at",
                            OffsetDateTime.class
                    ),
                    resultSet.getObject(
                            "updated_at",
                            OffsetDateTime.class
                    ),
                    resultSet.getBigDecimal("piece_grams")
            );
    };

    /**
     * What one counted piece of the item weighs, for "3 kom (≈0,3 kg)" on
     * the list: the same app.piece_grams (V156) the plan weighs pieces with,
     * in the market of the list's account. Only where the item counts pieces.
     */
    private static final String PIECE_GRAMS = """
            CASE WHEN shopping_list_item.required_base_unit = 'piece'
                  AND shopping_list_item.target_quantity IS NOT NULL
                  AND shopping_list_item.flexible_category_normalized IS NOT NULL
                 THEN app.piece_grams(
                     COALESCE((SELECT account.market_id
                               FROM app.shopping_list AS list
                               JOIN app.account AS account ON account.id = list.account_id
                               WHERE list.id = shopping_list_item.shopping_list_id),
                              app.default_market_id())::INTEGER,
                     NULL,
                     shopping_list_item.shopping_intent_id,
                     shopping_list_item.flexible_category_normalized)
            END AS piece_grams,
            """;

    private final JdbcClient jdbcClient;

    private final ProductNameNormalizer normalizer;

    private final CatalogMemo memo;

    private final SameWords sameWords;

    private final MarketRepository markets;

    public ShoppingListRepository(
            JdbcClient jdbcClient,
            ProductNameNormalizer normalizer,
            CatalogMemo memo,
            SameWords sameWords,
            MarketRepository markets
    ) {
        this.jdbcClient = jdbcClient;
        this.normalizer = normalizer;
        this.memo = memo;
        this.sameWords = sameWords;
        this.markets = markets;
    }

    /**
     * A word most of a kind's products say is the kind itself ("pivo",
     * "jaja"); a word fewer say narrows it.
     */
    private static final double NARROWER_WORD_SHARE = 0.5;

    /** What a flexible item asks for beyond its kind, kept with it (V140). */
    private String wantedPattern(
            Long listId,
            ShoppingItemRule matchingRule,
            String flexibleCategory,
            String flexibleCategoryNormalized,
            Long shoppingIntentId,
            java.math.BigDecimal targetQuantity
    ) {
        if (matchingRule != ShoppingItemRule.FLEXIBLE_CATEGORY) {
            return null;
        }
        // A litre or kilogram left in the words, with nothing to buy by it,
        // is a size the names say: the line interpreter keeps "60 l" so for
        // bags (V166). A line with an amount to buy has it apart.
        boolean sizesAreNamed = targetQuantity == null;
        // The words of the list's market that shops write otherwise (V168).
        Map<String, String> otherNames = sameWords.of(markets.forShoppingList(listId));
        String beyondKind = WantedWords.pattern(
                flexibleCategory,
                shoppingIntentId == null ? null : flexibleCategoryNormalized,
                normalizer,
                otherNames,
                sizesAreNamed
        );
        if (beyondKind != null || shoppingIntentId == null) {
            return beyondKind;
        }
        // The dictionary's word can be narrower than its kind: "kajmak" is
        // one of the creams, "špagete" one of the pastas (proba V140: kajmak
        // bought as sour cream, špagete as fusilli). Where only some of the
        // kind's products say the word, the plan looks for those.
        // "puter" is said by fewer than half of the butter, "puter" or
        // "maslac" by most of it: the word and its other names are
        // the whole kind (V168).
        String narrower = WantedWords.pattern(flexibleCategory, null, normalizer, otherNames, sizesAreNamed);
        if (narrower == null || namesTheWholeKind(flexibleCategoryNormalized)) {
            return null;
        }
        Double share = memo.remember(List.of("narrowerWordShare", narrower, shoppingIntentId), () -> jdbcClient.sql("""
                        SELECT AVG(CASE WHEN product.normalized_name ~ ? THEN 1.0 ELSE 0.0 END)
                        FROM app.shopping_intent_product_type AS allowed
                        JOIN app.retailer_product_type AS assignment
                          ON assignment.product_type_id = allowed.product_type_id
                        JOIN app.retailer_product AS product
                          ON product.id = assignment.retailer_product_id
                        WHERE allowed.shopping_intent_id = ?
                          AND allowed.enabled_by_default = TRUE
                        """)
                .param(1, narrower)
                .param(2, shoppingIntentId)
                .query(Double.class)
                .optional()
                .orElse(null));
        return share != null && share > 0 && share < NARROWER_WORD_SHARE ? narrower : null;
    }

    /**
     * "riba" is the whole kind, though few fish are named so: a shop writes
     * "brancin" or "oslić". Read as narrower, "riba 4" lost the limit of a
     * plain line and bought four sea bass for 12.520 RSD (S18, V165).
     */
    private boolean namesTheWholeKind(String normalizedAlias) {
        if (normalizedAlias == null) {
            return false;
        }
        return memo.remember(List.of("namesTheWholeKind", normalizedAlias), () -> jdbcClient.sql("""
                        SELECT names_the_whole_kind
                        FROM app.shopping_intent_alias
                        WHERE normalized_alias = ?
                        """)
                .param(1, normalizedAlias)
                .query(Boolean.class)
                .optional()
                .orElse(false));
    }

    public ShoppingListSummary create(
            String name,
            long accountId
    ) {
        return jdbcClient.sql("""
                        INSERT INTO app.shopping_list(
                            name,
                            account_id
                        )
                        VALUES (?, ?)
                        RETURNING id,
                                  public_id,
                                  name,
                                  created_at,
                                  updated_at,
                                  0 AS item_count
                        """)
                .param(1, name)
                .param(2, accountId)
                .query(SUMMARY_ROW_MAPPER)
                .single();
    }

    public List<ShoppingListSummary> findAll(
            long accountId
    ) {
        return jdbcClient.sql("""
                        SELECT sl.id,
                               sl.public_id,
                               sl.name,
                               sl.created_at,
                               sl.updated_at,
                               COUNT(sli.id)::INTEGER AS item_count
                        FROM app.shopping_list sl
                        LEFT JOIN app.shopping_list_item sli
                          ON sli.shopping_list_id = sl.id
                        WHERE sl.account_id = ?
                          AND sl.active = TRUE
                        GROUP BY sl.id,
                                 sl.public_id,
                                 sl.name,
                                 sl.created_at,
                                 sl.updated_at
                        ORDER BY sl.updated_at DESC,
                                 sl.id DESC
                        """)
                .param(1, accountId)
                .query(SUMMARY_ROW_MAPPER)
                .list();
    }

    public Optional<ShoppingListResponse> findById(Long listId) {
        Optional<ShoppingListHeader> header =
                jdbcClient.sql("""
                                SELECT id,
                                       public_id,
                                       name,
                                       created_at,
                                       updated_at
                                FROM app.shopping_list
                                WHERE id = ?
                                  AND active = TRUE
                                """)
                        .param(1, listId)
                        .query((resultSet, rowNumber) ->
                                new ShoppingListHeader(
                                        resultSet.getLong("id"),
                                        resultSet.getObject("public_id", UUID.class),
                                        resultSet.getString("name"),
                                        resultSet.getObject(
                                                "created_at",
                                                OffsetDateTime.class
                                        ),
                                        resultSet.getObject(
                                                "updated_at",
                                                OffsetDateTime.class
                                        )
                                ))
                        .optional();

        return responseForHeader(header, listId);
    }

    public Optional<ShoppingListResponse> findById(
            Long listId,
            long accountId
    ) {
        Optional<ShoppingListHeader> header =
                jdbcClient.sql("""
                                SELECT id,
                                       public_id,
                                       name,
                                       created_at,
                                       updated_at
                                FROM app.shopping_list
                                WHERE id = ?
                                  AND account_id = ?
                                  AND active = TRUE
                                """)
                        .param(1, listId)
                        .param(2, accountId)
                        .query((resultSet, rowNumber) ->
                                new ShoppingListHeader(
                                        resultSet.getLong("id"),
                                        resultSet.getObject("public_id", UUID.class),
                                        resultSet.getString("name"),
                                        resultSet.getObject(
                                                "created_at",
                                                OffsetDateTime.class
                                        ),
                                        resultSet.getObject(
                                                "updated_at",
                                                OffsetDateTime.class
                                        )
                                ))
                        .optional();

        return responseForHeader(header, listId);
    }

    private Optional<ShoppingListResponse> responseForHeader(
            Optional<ShoppingListHeader> header,
            Long listId
    ) {
        if (header.isEmpty()) {
            return Optional.empty();
        }

        List<ShoppingListItemResponse> items =
                jdbcClient.sql("""
                                SELECT id,
                                       name,
                                       raw_input,
                                       barcode,
                                       quantity,
                                       matching_rule,
                                       matching_status,
                                       matched_canonical_product_id,
                                       matched_product_family_id,
                                       matching_decision_id,
                                       matching_score,
                                       matching_algorithm_version,
                                       flexible_category,
                                       required_brand,
                                       min_package_quantity,
                                       max_package_quantity,
                                       required_base_unit, target_quantity,
""" + PIECE_GRAMS + """
                                       created_at,
                                       updated_at
                                FROM app.shopping_list_item
                                WHERE shopping_list_id = ?
                                ORDER BY created_at ASC,
                                         id ASC
                                """)
                        .param(1, listId)
                        .query(ITEM_ROW_MAPPER)
                        .list();

        ShoppingListHeader value = header.get();

        return Optional.of(
                new ShoppingListResponse(
                        value.id(),
                        value.publicId(),
                        value.name(),
                        value.createdAt(),
                        value.updatedAt(),
                        items
                )
        );
    }

    /**
     * The number of the caller's own list behind a random id. Someone else's
     * list is not found, the same as one that does not exist, so its number
     * never comes back in a refusal.
     */
    public Optional<Long> idForPublicId(UUID publicId, long accountId) {
        return jdbcClient.sql("""
                        SELECT id
                        FROM app.shopping_list
                        WHERE public_id = ?
                          AND account_id = ?
                          AND active = TRUE
                        """)
                .param(1, publicId)
                .param(2, accountId)
                .query(Long.class)
                .optional();
    }

    public boolean existsByIdAndAccount(
            Long listId,
            long accountId
    ) {
        return jdbcClient.sql("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM app.shopping_list
                            WHERE id = ?
                              AND account_id = ?
                              AND active = TRUE
                        )
                        """)
                .param(1, listId)
                .param(2, accountId)
                .query(Boolean.class)
                .single();
    }

    public boolean updateName(
            Long listId,
            long accountId,
            String name
    ) {
        int updatedRows = jdbcClient.sql("""
                        UPDATE app.shopping_list
                        SET name = ?,
                            updated_at = NOW()
                        WHERE id = ?
                          AND account_id = ?
                          AND active = TRUE
                        """)
                .param(1, name)
                .param(2, listId)
                .param(3, accountId)
                .update();

        return updatedRows > 0;
    }

    public ShoppingListItemResponse addItem(
            Long listId,
            String name,
            String rawInput,
            String barcode,
            Long selectedCanonicalProductId,
            Long selectedProductFamilyId,
            java.math.BigDecimal quantity,
            ShoppingItemRule matchingRule,
            String flexibleCategory,
            String flexibleCategoryNormalized,
            Long shoppingIntentId,
            String requiredBrand,
            java.math.BigDecimal minPackageQuantity,
            java.math.BigDecimal maxPackageQuantity,
            String requiredBaseUnit
    ) {
        return addItem(listId, name, rawInput, barcode, selectedCanonicalProductId, selectedProductFamilyId, quantity, matchingRule, flexibleCategory, flexibleCategoryNormalized, shoppingIntentId, requiredBrand, minPackageQuantity, maxPackageQuantity, requiredBaseUnit, null);
    }

    public ShoppingListItemResponse addItem(
            Long listId,
            String name,
            String rawInput,
            String barcode,
            Long selectedCanonicalProductId,
            Long selectedProductFamilyId,
            java.math.BigDecimal quantity,
            ShoppingItemRule matchingRule,
            String flexibleCategory,
            String flexibleCategoryNormalized,
            Long shoppingIntentId,
            String requiredBrand,
            java.math.BigDecimal minPackageQuantity,
            java.math.BigDecimal maxPackageQuantity,
            String requiredBaseUnit,
            java.math.BigDecimal targetQuantity
    ) {
        Long matchedCanonicalProductId =
                matchingRule == ShoppingItemRule.EXACT_PRODUCT
                        && selectedCanonicalProductId != null
                        ? selectedCanonicalProductId
                        : matchingRule == ShoppingItemRule.EXACT_PRODUCT
                        ? findCanonicalProductIdByBarcode(barcode)
                                .orElse(null)
                        : null;

        ShoppingItemMatchingStatus matchingStatus =
                matchingRule == ShoppingItemRule.PRODUCT_FAMILY
                        && selectedProductFamilyId != null
                        ? ShoppingItemMatchingStatus.CONFIRMED
                        : matchingRule == ShoppingItemRule.FLEXIBLE_CATEGORY
                        && shoppingIntentId != null
                        ? ShoppingItemMatchingStatus.CONFIRMED
                        : matchedCanonicalProductId == null
                        ? ShoppingItemMatchingStatus.PENDING
                        : ShoppingItemMatchingStatus.CONFIRMED;

        String wanted = wantedPattern(listId, matchingRule, flexibleCategory,
                flexibleCategoryNormalized, shoppingIntentId, targetQuantity);

        return jdbcClient.sql("""
                        INSERT INTO app.shopping_list_item (
                            shopping_list_id,
                            name,
                            raw_input,
                            barcode,
                            quantity,
                            matching_rule,
                            matching_status,
                            matched_canonical_product_id,
                            matched_product_family_id,
                            flexible_category,
                            flexible_category_normalized,
                            shopping_intent_id,
                            required_brand,
                            min_package_quantity,
                            max_package_quantity,
                            required_base_unit, target_quantity,
                            wanted_name_pattern, wanted_name_hint
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        RETURNING id,
                                  name,
                                  raw_input,
                                  barcode,
                                  quantity,
                                  matching_rule,
                                  matching_status,
                                  matched_canonical_product_id,
                                  matched_product_family_id,
                                  matching_decision_id,
                                  matching_score,
                                  matching_algorithm_version,
                                  flexible_category,
                                  required_brand,
                                  min_package_quantity,
                                  max_package_quantity,
                                  required_base_unit, target_quantity,
""" + PIECE_GRAMS + """
                                  created_at,
                                  updated_at
                        """)
                .param(1, listId)
                .param(2, name)
                .param(3, rawInput)
                .param(4, barcode, Types.VARCHAR)
                .param(5, quantity, Types.NUMERIC)
                .param(6, matchingRule.name())
                .param(7, matchingStatus.name())
                .param(
                        8,
                        matchedCanonicalProductId,
                        Types.BIGINT
                )
                .param(9, selectedProductFamilyId, Types.BIGINT)
                .param(10, flexibleCategory, Types.VARCHAR)
                .param(
                        11,
                        flexibleCategoryNormalized,
                        Types.VARCHAR
                )
                .param(12, shoppingIntentId, Types.BIGINT)
                .param(13, requiredBrand, Types.VARCHAR)
                .param(14, minPackageQuantity, Types.NUMERIC)
                .param(15, maxPackageQuantity, Types.NUMERIC)
                .param(16, requiredBaseUnit, Types.VARCHAR)
                .param(17, targetQuantity, Types.NUMERIC)
                .param(18, wanted, Types.VARCHAR)
                .param(19, WantedWords.hint(wanted), Types.VARCHAR)
                .query(ITEM_ROW_MAPPER)
                .single();
    }

    public boolean deleteItem(Long listId, Long itemId) {
        int deletedRows = jdbcClient.sql("""
                        DELETE FROM app.shopping_list_item
                        WHERE id = ?
                          AND shopping_list_id = ?
                        """)
                .param(1, itemId)
                .param(2, listId)
                .update();

        return deletedRows > 0;
    }

    /** Ceo spisak odjednom; sam spisak ostaje, pa ga uređaj i ukućani i dalje otvaraju. */
    public void deleteAllItems(Long listId) {
        jdbcClient.sql("""
                        DELETE FROM app.shopping_list_item
                        WHERE shopping_list_id = ?
                        """)
                .param(1, listId)
                .update();
    }

    public boolean deactivateList(
            Long listId,
            long accountId
    ) {
        // Brisanje je brisanje: spisak i njegove stavke (ON DELETE CASCADE)
        // nestaju iz baze, kako politika privatnosti kaže. Do 10.12.2026 je
        // spisak samo sakrivan (active = FALSE); takve briše PersonalDataCleanup.
        int updatedRows = jdbcClient.sql("""
                        DELETE FROM app.shopping_list
                        WHERE id = ?
                          AND account_id = ?
                          AND active = TRUE
                        """)
                .param(1, listId)
                .param(2, accountId)
                .update();

        return updatedRows > 0;
    }

    public void touch(Long listId) {
        jdbcClient.sql("""
                        UPDATE app.shopping_list
                        SET updated_at = NOW()
                        WHERE id = ?
                          AND active = TRUE
                        """)
                .param(1, listId)
                .update();
    }

    public Optional<ShoppingListItemResponse> updateItem(
            Long listId,
            Long itemId,
            String name,
            String rawInput,
            String barcode,
            Long selectedCanonicalProductId,
            Long selectedProductFamilyId,
            java.math.BigDecimal quantity,
            ShoppingItemRule matchingRule,
            String flexibleCategory,
            String flexibleCategoryNormalized,
            Long shoppingIntentId,
            String requiredBrand,
            java.math.BigDecimal minPackageQuantity,
            java.math.BigDecimal maxPackageQuantity,
            String requiredBaseUnit
    ) {
        return updateItem(listId, itemId, name, rawInput, barcode, selectedCanonicalProductId, selectedProductFamilyId, quantity, matchingRule, flexibleCategory, flexibleCategoryNormalized, shoppingIntentId, requiredBrand, minPackageQuantity, maxPackageQuantity, requiredBaseUnit, null);
    }

    public Optional<ShoppingListItemResponse> updateItem(
            Long listId,
            Long itemId,
            String name,
            String rawInput,
            String barcode,
            Long selectedCanonicalProductId,
            Long selectedProductFamilyId,
            java.math.BigDecimal quantity,
            ShoppingItemRule matchingRule,
            String flexibleCategory,
            String flexibleCategoryNormalized,
            Long shoppingIntentId,
            String requiredBrand,
            java.math.BigDecimal minPackageQuantity,
            java.math.BigDecimal maxPackageQuantity,
            String requiredBaseUnit,
            java.math.BigDecimal targetQuantity
    ) {
        Long matchedCanonicalProductId =
                matchingRule == ShoppingItemRule.EXACT_PRODUCT
                        && selectedCanonicalProductId != null
                        ? selectedCanonicalProductId
                        : matchingRule == ShoppingItemRule.EXACT_PRODUCT
                        ? findCanonicalProductIdByBarcode(barcode)
                                .orElse(null)
                        : null;

        ShoppingItemMatchingStatus matchingStatus =
                matchingRule == ShoppingItemRule.PRODUCT_FAMILY
                        && selectedProductFamilyId != null
                        ? ShoppingItemMatchingStatus.CONFIRMED
                        : matchingRule == ShoppingItemRule.FLEXIBLE_CATEGORY
                        && shoppingIntentId != null
                        ? ShoppingItemMatchingStatus.CONFIRMED
                        : matchedCanonicalProductId == null
                        ? ShoppingItemMatchingStatus.PENDING
                        : ShoppingItemMatchingStatus.CONFIRMED;

        String wanted = wantedPattern(listId, matchingRule, flexibleCategory,
                flexibleCategoryNormalized, shoppingIntentId, targetQuantity);

        return jdbcClient.sql("""
                    UPDATE app.shopping_list_item
                    SET name = ?,
                        raw_input = ?,
                        barcode = ?,
                        quantity = ?,
                        matching_rule = ?,
                        matching_status = ?,
                        matched_canonical_product_id = ?,
                        matched_product_family_id = ?,
                        matching_decision_id = NULL,
                        matching_score = NULL,
                        matching_algorithm_version = NULL,
                        flexible_category = ?,
                        flexible_category_normalized = ?,
                        shopping_intent_id = ?,
                        required_brand = ?,
                        min_package_quantity = ?,
                        max_package_quantity = ?,
                        required_base_unit = ?,
                        target_quantity = ?,
                        wanted_name_pattern = ?,
                        wanted_name_hint = ?,
                        updated_at = NOW()
                    WHERE id = ?
                      AND shopping_list_id = ?
                    RETURNING id,
                              name,
                              raw_input,
                              barcode,
                              quantity,
                              matching_rule,
                              matching_status,
                              matched_canonical_product_id,
                              matched_product_family_id,
                              matching_decision_id,
                              matching_score,
                              matching_algorithm_version,
                              flexible_category,
                              required_brand,
                              min_package_quantity,
                              max_package_quantity,
                              required_base_unit, target_quantity,
""" + PIECE_GRAMS + """
                              created_at,
                              updated_at
                    """)
                .param(1, name)
                .param(2, rawInput)
                .param(3, barcode, Types.VARCHAR)
                .param(4, quantity, Types.NUMERIC)
                .param(5, matchingRule.name())
                .param(6, matchingStatus.name())
                .param(
                        7,
                        matchedCanonicalProductId,
                        Types.BIGINT
                )
                .param(8, selectedProductFamilyId, Types.BIGINT)
                .param(9, flexibleCategory, Types.VARCHAR)
                .param(
                        10,
                        flexibleCategoryNormalized,
                        Types.VARCHAR
                )
                .param(11, shoppingIntentId, Types.BIGINT)
                .param(12, requiredBrand, Types.VARCHAR)
                .param(13, minPackageQuantity, Types.NUMERIC)
                .param(14, maxPackageQuantity, Types.NUMERIC)
                .param(15, requiredBaseUnit, Types.VARCHAR)
                .param(16, targetQuantity, Types.NUMERIC)
                .param(17, wanted, Types.VARCHAR)
                .param(18, WantedWords.hint(wanted), Types.VARCHAR)
                .param(19, itemId)
                .param(20, listId)
                .query(ITEM_ROW_MAPPER)
                .optional();
    }

    /**
     * Whether the plan could price a kind of product nobody taught us: the
     * same rule the store offers use, a product whose name says the item's
     * words (an older item: of no known type, named the words or starting
     * with them), in a chain of the list's market.
     */
    public boolean hasProductsNamed(Long listId, Long itemId, String normalizedCategory) {
        if (normalizedCategory == null || normalizedCategory.isBlank()) {
            return false;
        }
        // What the line asks, read once; whether products are named so is
        // the same for every line asking it in the market, so it is kept
        // until the catalogue changes: asked on every check of every list,
        // it was the database's second biggest cost (stres test 04.12.2026).
        List<Object[]> asked = jdbcClient.sql("""
                        SELECT account.market_id,
                               item.wanted_name_hint,
                               item.wanted_name_pattern
                        FROM app.shopping_list AS list
                        JOIN app.shopping_list_item AS item
                          ON item.shopping_list_id = list.id
                         AND item.id = :itemId
                        JOIN app.account AS account
                          ON account.id = list.account_id
                        WHERE list.id = :listId
                        """)
                .param("listId", listId)
                .param("itemId", itemId)
                .query((row, number) -> new Object[] {
                        row.getLong("market_id"),
                        row.getString("wanted_name_hint"),
                        row.getString("wanted_name_pattern")
                })
                .list();
        if (asked.isEmpty()) {
            return false;
        }
        Long marketId = (Long) asked.getFirst()[0];
        String hint = (String) asked.getFirst()[1];
        String pattern = (String) asked.getFirst()[2];
        Boolean named = memo.remember(
                java.util.Arrays.asList("productsNamed", marketId, hint, pattern, normalizedCategory),
                () -> productsNamed(marketId, hint, pattern, normalizedCategory));
        return Boolean.TRUE.equals(named);
    }

    private boolean productsNamed(Long marketId, String hint, String pattern, String normalizedCategory) {
        return jdbcClient.sql("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM (
                                SELECT CAST(:hint AS TEXT) AS wanted_name_hint,
                                       CAST(:pattern AS TEXT) AS wanted_name_pattern
                            ) AS item
                            JOIN app.retailer AS retailer
                              ON retailer.market_id = :marketId
                            -- The names that can say the words, found by the
                            -- index (V142): read chain by chain, every product
                            -- of the market was read (0.3 s, profil 31.10.).
                            CROSS JOIN LATERAL (
                                SELECT named.id
                                FROM app.retailer_product AS named
                                WHERE item.wanted_name_hint IS NOT NULL
                                  AND named.retailer_id = retailer.id
                                  AND named.normalized_name ~ item.wanted_name_hint
                                UNION ALL
                                SELECT any_product.id
                                FROM app.retailer_product AS any_product
                                WHERE item.wanted_name_pattern IS NOT NULL
                                  AND item.wanted_name_hint IS NULL
                                  AND any_product.retailer_id = retailer.id
                                UNION ALL
                                SELECT named.id
                                FROM app.retailer_product AS named
                                WHERE item.wanted_name_pattern IS NULL
                                  AND named.retailer_id = retailer.id
                                  AND (named.normalized_name = :category
                                       OR named.normalized_name LIKE :category || ' %')
                                UNION ALL
                                SELECT unnamed.id
                                FROM app.retailer_product AS unnamed
                                WHERE item.wanted_name_pattern IS NULL
                                  AND unnamed.retailer_id = retailer.id
                                  AND unnamed.normalized_name IS NULL
                            ) AS found
                            JOIN app.retailer_product AS product
                              ON product.id = found.id
                            WHERE CASE
                                      -- The words a line asks for, wherever in
                                      -- the name and whatever the type (V140).
                                      WHEN item.wanted_name_pattern IS NOT NULL
                                          THEN product.normalized_name ~ item.wanted_name_pattern
                                      ELSE NOT EXISTS (
                                               SELECT 1
                                               FROM app.retailer_product_type AS known_type
                                               WHERE known_type.retailer_product_id = product.id
                                           )
                                           AND (
                                               COALESCE(product.normalized_name, LOWER(product.name))
                                                   = :category
                                               OR COALESCE(product.normalized_name, LOWER(product.name))
                                                   LIKE :category || ' %'
                                           )
                                  END
                        )
                        """)
                .param("marketId", marketId)
                .param("hint", hint, java.sql.Types.VARCHAR)
                .param("pattern", pattern, java.sql.Types.VARCHAR)
                .param("category", normalizedCategory)
                .query(Boolean.class)
                .single();
    }

    public Optional<ShoppingListItemResponse> findItemById(
            Long listId,
            Long itemId
    ) {
        return jdbcClient.sql("""
                        SELECT id,
                               name,
                               raw_input,
                               barcode,
                               quantity,
                               matching_rule,
                               matching_status,
                               matched_canonical_product_id,
                               matched_product_family_id,
                               matching_decision_id,
                               matching_score,
                               matching_algorithm_version,
                               flexible_category,
                               required_brand,
                               min_package_quantity,
                               max_package_quantity,
                               required_base_unit, target_quantity,
""" + PIECE_GRAMS + """
                               created_at,
                               updated_at
                        FROM app.shopping_list_item
                        WHERE shopping_list_id = ?
                          AND id = ?
                        """)
                .param(1, listId)
                .param(2, itemId)
                .query(ITEM_ROW_MAPPER)
                .optional();
    }

    public Optional<ShoppingListItemResponse> updateMatchingResult(
            Long listId,
            Long itemId,
            ShoppingItemMatchingStatus status,
            Long matchedCanonicalProductId,
            Long matchingDecisionId,
            java.math.BigDecimal matchingScore,
            String matchingAlgorithmVersion
    ) {
        return jdbcClient.sql("""
                        UPDATE app.shopping_list_item
                        SET matching_status = ?,
                            matched_canonical_product_id = ?,
                            matching_decision_id = ?,
                            matching_score = ?,
                            matching_algorithm_version = ?,
                            updated_at = NOW()
                        WHERE shopping_list_id = ?
                          AND id = ?
                        RETURNING id,
                                  name,
                                  raw_input,
                                  barcode,
                                  quantity,
                                  matching_rule,
                                  matching_status,
                                  matched_canonical_product_id,
                                  matched_product_family_id,
                                  matching_decision_id,
                                  matching_score,
                                  matching_algorithm_version,
                                  flexible_category,
                                  required_brand,
                                  min_package_quantity,
                                  max_package_quantity,
                                  required_base_unit, target_quantity,
""" + PIECE_GRAMS + """
                                  created_at,
                                  updated_at
                        """)
                .param(1, status.name())
                .param(
                        2,
                        matchedCanonicalProductId,
                        Types.BIGINT
                )
                .param(3, matchingDecisionId, Types.BIGINT)
                .param(4, matchingScore, Types.NUMERIC)
                .param(
                        5,
                        matchingAlgorithmVersion,
                        Types.VARCHAR
                )
                .param(6, listId)
                .param(7, itemId)
                .query(ITEM_ROW_MAPPER)
                .optional();
    }

    // A product sold without a barcode is confirmed as the merged product, so
    // the item follows every chain that sells it.
    public Optional<ShoppingListItemResponse> confirmProductFamilyMatch(
            Long listId,
            Long itemId,
            Long productFamilyId,
            Long matchingDecisionId
    ) {
        return jdbcClient.sql("""
                        UPDATE app.shopping_list_item
                        SET matching_rule = 'PRODUCT_FAMILY',
                            matching_status = 'CONFIRMED',
                            matched_canonical_product_id = NULL,
                            matched_product_family_id = ?,
                            barcode = NULL,
                            matching_decision_id = ?,
                            matching_score = 1.0000,
                            matching_algorithm_version =
                                'user-confirmation-v1',
                            updated_at = NOW()
                        WHERE shopping_list_id = ?
                          AND id = ?
                          AND matching_rule = 'EXACT_PRODUCT'
                        RETURNING id,
                                  name,
                                  raw_input,
                                  barcode,
                                  quantity,
                                  matching_rule,
                                  matching_status,
                                  matched_canonical_product_id,
                                  matched_product_family_id,
                                  matching_decision_id,
                                  matching_score,
                                  matching_algorithm_version,
                                  flexible_category,
                                  required_brand,
                                  min_package_quantity,
                                  max_package_quantity,
                                  required_base_unit, target_quantity,
""" + PIECE_GRAMS + """
                                  created_at,
                                  updated_at
                        """)
                .param(1, productFamilyId)
                .param(2, matchingDecisionId, Types.BIGINT)
                .param(3, listId)
                .param(4, itemId)
                .query(ITEM_ROW_MAPPER)
                .optional();
    }

    private Optional<Long> findCanonicalProductIdByBarcode(
            String barcode
    ) {
        if (barcode == null) {
            return Optional.empty();
        }

        return jdbcClient.sql("""
                        SELECT id
                        FROM app.canonical_product
                        WHERE barcode = ?
                        """)
                .param(1, barcode)
                .query(Long.class)
                .optional();
    }

    public Optional<CanonicalProductReference> findCanonicalProductById(
            Long canonicalProductId
    ) {
        if (canonicalProductId == null) {
            return Optional.empty();
        }

        return jdbcClient.sql("""
                        SELECT id, barcode
                        FROM app.canonical_product
                        WHERE id = ?
                        """)
                .param(1, canonicalProductId)
                .query((resultSet, rowNumber) ->
                        new CanonicalProductReference(
                                resultSet.getLong("id"),
                                resultSet.getString("barcode")
                        )
                )
                .optional();
    }

    public boolean productFamilyExists(Long productFamilyId) {
        if (productFamilyId == null) {
            return false;
        }

        return jdbcClient.sql("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM app.product_family
                            WHERE id = ?
                              AND review_status <> 'REJECTED'
                        )
                        """)
                .param(1, productFamilyId)
                .query(Boolean.class)
                .single();
    }

    private record ShoppingListHeader(
            Long id,
            UUID publicId,
            String name,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {
    }
}
