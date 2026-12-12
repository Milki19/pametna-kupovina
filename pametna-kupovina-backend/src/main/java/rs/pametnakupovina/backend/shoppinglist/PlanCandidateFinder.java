package rs.pametnakupovina.backend.shoppinglist;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Every candidate of every line with its ranks, worked out in Java from the
 * products in memory ({@link PlanProducts}): the same rows, by the same
 * rules in the same order, as {@code candidate} and {@code candidate_row} in
 * the offer query ({@link StoreShoppingOfferRepository#OFFERS_SQL}), the
 * first half for lines with a kind (intent), the second for the rest. Names
 * are read by {@link PgRegex} and amounts divided by {@link PgNumeric}, as
 * the database reads and divides them.
 */
final class PlanCandidateFinder {

    private static final BigDecimal TWO = new BigDecimal("2");
    private static final BigDecimal QUARTER_OVER = new BigDecimal("1.25");
    private static final BigDecimal KILOGRAM = new BigDecimal("1000");
    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final BigDecimal THREE = new BigDecimal("3");
    private static final BigDecimal FIVE_PERCENT = new BigDecimal("0.05");
    private static final int NO_KIND = 32767;
    private static final String HEAD = "^(?=([^ ]+ ){0,2}";

    private PlanCandidateFinder() {
    }

    /** A line, as the candidate query reads it, with its kind. */
    record Line(
            long id,
            String matchingRule,
            String matchingStatus,
            BigDecimal quantity,
            BigDecimal targetQuantity,
            String requiredBaseUnit,
            BigDecimal minPackageQuantity,
            BigDecimal maxPackageQuantity,
            String requiredBrand,
            String requiredBrandText,
            String requiredBrandKey,
            String wantedNamePattern,
            String wantedNameHint,
            String category,
            Long matchedCanonicalProductId,
            Long matchedProductFamilyId,
            String barcode,
            Long intentId,
            BigDecimal defaultMinPackageQuantity,
            BigDecimal defaultMaxPackageQuantity,
            String defaultBaseUnit,
            Boolean weighedOut,
            String requiredNamePattern,
            String uncommonNamePattern,
            Set<Long> memberFamilies
    ) {
    }

    /** A type the line's kind is found by, with its rank. */
    record KindType(long intentId, long productTypeId, int matchPriority) {
    }

    /** What a plan's lines and shops ask, read once from the database. */
    record Asked(
            List<Line> lines,
            Map<Long, List<KindType>> typesOfKind,
            List<Long> chains,
            Map<Long, Map<Long, BigDecimal>> pieceGrams,
            Map<Long, List<String>> variantPatterns
    ) {
    }

    static final String LINES_SQL = """
            SELECT item.id,
                   item.matching_rule,
                   item.matching_status,
                   item.quantity,
                   item.target_quantity,
                   item.required_base_unit,
                   item.min_package_quantity,
                   item.max_package_quantity,
                   item.required_brand,
                   LOWER(BTRIM(item.required_brand)) AS required_brand_text,
                   app.product_match_brand_key(item.required_brand) AS required_brand_key,
                   item.wanted_name_pattern,
                   item.wanted_name_hint,
                   item.flexible_category_normalized,
                   item.matched_canonical_product_id,
                   item.matched_product_family_id,
                   item.barcode,
                   requested_intent.shopping_intent_id AS intent_id,
                   requested_intent.default_min_package_quantity,
                   requested_intent.default_max_package_quantity,
                   requested_intent.default_base_unit,
                   requested_intent.weighed_out,
                   requested_intent.required_name_pattern,
                   requested_intent.uncommon_name_pattern,
                   ARRAY(
                       SELECT member.family_id
                       FROM app.product_family_member AS member
                       WHERE member.canonical_product_id = item.matched_canonical_product_id
                   ) AS member_families
            FROM app.shopping_list_item AS item
            LEFT JOIN LATERAL (
                SELECT intent.id AS shopping_intent_id,
                       intent.default_min_package_quantity,
                       intent.default_max_package_quantity,
                       intent.default_base_unit,
                       intent.weighed_out,
                       alias.required_name_pattern,
                       alias.uncommon_name_pattern
                FROM app.shopping_intent AS intent
                LEFT JOIN app.shopping_intent_alias AS alias
                  ON alias.shopping_intent_id = intent.id
                 AND alias.normalized_alias = item.flexible_category_normalized
                WHERE item.matching_rule = 'FLEXIBLE_CATEGORY'
                  AND intent.id = item.shopping_intent_id
                  AND intent.active = TRUE
            ) AS requested_intent ON TRUE
            WHERE item.id IN (:itemIds)
            """;

    static final String CHAINS_SQL = """
            SELECT 'CHAIN' AS kind, chain.retailer_id AS a, NULL::BIGINT AS b, NULL::INTEGER AS c, NULL::NUMERIC AS d
            FROM (SELECT DISTINCT store.retailer_id FROM app.store AS store WHERE store.id IN (:storeIds)) AS chain
            UNION ALL
            SELECT 'TYPE', kind.shopping_intent_id, kind.product_type_id, kind.match_priority, NULL
            FROM app.shopping_intent_product_type AS kind
            WHERE kind.enabled_by_default = TRUE
              AND kind.shopping_intent_id IN (
                  SELECT item.shopping_intent_id FROM app.shopping_list_item AS item WHERE item.id IN (:itemIds))
            UNION ALL
            SELECT 'GRAMS', item.id, market.market_id, NULL,
                   app.piece_grams(market.market_id::INTEGER, NULL, item.shopping_intent_id,
                                   item.flexible_category_normalized)
            FROM app.shopping_list_item AS item
            CROSS JOIN (
                SELECT DISTINCT chain.market_id
                FROM app.store AS store
                JOIN app.retailer AS chain ON chain.id = store.retailer_id
                WHERE store.id IN (:storeIds)
            ) AS market
            WHERE item.id IN (:itemIds)
              AND item.required_base_unit = 'piece'
              AND item.target_quantity IS NOT NULL
            """;

    /** {@code variant_rule} of the plan's query, per chain (V177). */
    static final String VARIANT_RULES_SQL = """
            SELECT chain.id AS retailer_id,
                   rule.name_pattern
            FROM app.retailer AS chain
            JOIN app.market AS market ON market.id = chain.market_id
            JOIN app.variant_name_rule AS rule
              ON rule.active
             AND (rule.market_id = market.id
                  OR (rule.market_id IS NULL AND rule.language = market.default_language))
            WHERE chain.id IN (
                SELECT plan_store.retailer_id FROM app.store AS plan_store
                WHERE plan_store.id IN (:storeIds))
            """;

    static Asked ask(JdbcClient jdbcClient, Map<String, Object> params) {
        List<Line> lines = jdbcClient.sql(LINES_SQL).params(params).query((resultSet, row) -> {
            java.sql.Array families = resultSet.getArray("member_families");
            Set<Long> members = new HashSet<>();
            if (families != null) {
                for (Object family : (Object[]) families.getArray()) {
                    members.add(((Number) family).longValue());
                }
            }
            return new Line(
                    resultSet.getLong("id"),
                    resultSet.getString("matching_rule"),
                    resultSet.getString("matching_status"),
                    resultSet.getBigDecimal("quantity"),
                    resultSet.getBigDecimal("target_quantity"),
                    resultSet.getString("required_base_unit"),
                    resultSet.getBigDecimal("min_package_quantity"),
                    resultSet.getBigDecimal("max_package_quantity"),
                    resultSet.getString("required_brand"),
                    resultSet.getString("required_brand_text"),
                    resultSet.getString("required_brand_key"),
                    resultSet.getString("wanted_name_pattern"),
                    resultSet.getString("wanted_name_hint"),
                    resultSet.getString("flexible_category_normalized"),
                    resultSet.getObject("matched_canonical_product_id", Long.class),
                    resultSet.getObject("matched_product_family_id", Long.class),
                    resultSet.getString("barcode"),
                    resultSet.getObject("intent_id", Long.class),
                    resultSet.getBigDecimal("default_min_package_quantity"),
                    resultSet.getBigDecimal("default_max_package_quantity"),
                    resultSet.getString("default_base_unit"),
                    resultSet.getObject("weighed_out", Boolean.class),
                    resultSet.getString("required_name_pattern"),
                    resultSet.getString("uncommon_name_pattern"),
                    members);
        }).list();
        Map<Long, List<KindType>> types = new HashMap<>();
        List<Long> chains = new ArrayList<>();
        Map<Long, Map<Long, BigDecimal>> grams = new HashMap<>();
        jdbcClient.sql(CHAINS_SQL).params(params).query(resultSet -> {
            switch (resultSet.getString("kind")) {
                case "CHAIN" -> chains.add(resultSet.getLong("a"));
                case "TYPE" -> types.computeIfAbsent(resultSet.getLong("a"), ignored -> new ArrayList<>())
                        .add(new KindType(resultSet.getLong("a"), resultSet.getLong("b"), resultSet.getInt("c")));
                default -> grams.computeIfAbsent(resultSet.getLong("a"), ignored -> new HashMap<>())
                        .put(resultSet.getLong("b"), resultSet.getBigDecimal("d"));
            }
        });
        Map<Long, List<String>> variants = new HashMap<>();
        jdbcClient.sql(VARIANT_RULES_SQL).params(params).query(resultSet -> {
            variants.computeIfAbsent(resultSet.getLong("retailer_id"), ignored -> new ArrayList<>())
                    .add(resultSet.getString("name_pattern"));
        });
        return new Asked(lines, types, chains, grams, variants);
    }

    /**
     * The candidates of {@code candidate}, before the variants a line names
     * ({@link #withoutOtherVariants}).
     */
    static List<PlanOfferChooser.Candidate> find(PlanProducts products, Asked asked, Set<Long> boughtFamilies) {
        List<PlanOfferChooser.Candidate> found = new ArrayList<>();
        List<Free> free = new ArrayList<>();
        for (Line line : asked.lines()) {
            boolean flexible = "FLEXIBLE_CATEGORY".equals(line.matchingRule());
            if (flexible && line.intentId() != null) {
                withAKind(products, asked, line, boughtFamilies, found, free);
            } else if (flexible
                    || ("EXACT_PRODUCT".equals(line.matchingRule())
                        && ("AUTO_MATCHED".equals(line.matchingStatus()) || "CONFIRMED".equals(line.matchingStatus())))
                    || ("PRODUCT_FAMILY".equals(line.matchingRule()) && "CONFIRMED".equals(line.matchingStatus()))) {
                withoutAKind(products, asked, line, boughtFamilies, found, free);
            }
        }
        usualSizes(found, free);
        return found;
    }

    /**
     * 1 for a product with a variant word the flexible line does not name
     * ({@code variant_rule}, V177): "coca cola" ranks Coca Cola Lime after
     * the plain one.
     */
    static int unnamedVariant(Asked asked, Line line, PlanProducts.Product product) {
        if (!"FLEXIBLE_CATEGORY".equals(line.matchingRule()) || asked.variantPatterns() == null) {
            return 0;
        }
        String said = line.category() == null ? "" : line.category();
        for (String pattern : asked.variantPatterns().getOrDefault(product.retailerId(), List.of())) {
            if (Boolean.TRUE.equals(PgRegex.matches(product.normalizedName(), pattern))
                    && !Boolean.TRUE.equals(PgRegex.matches(said, pattern))) {
                return 1;
            }
        }
        return 0;
    }

    /** A candidate's own pack size where neither its line nor its kind says one ({@code free_size}). */
    private record Free(int index, long itemId, BigDecimal size, String unit) {
    }

    /**
     * {@code free_size}: the pack's own size for a flexible line with no
     * amount, no bounds and a kind with no usual size or loose weight.
     */
    static BigDecimal freeSize(Line line, boolean byTheKilogram, BigDecimal oneSize, String oneUnit) {
        boolean free = "FLEXIBLE_CATEGORY".equals(line.matchingRule())
                && line.targetQuantity() == null
                && line.minPackageQuantity() == null
                && line.maxPackageQuantity() == null
                && line.defaultMinPackageQuantity() == null
                && line.defaultMaxPackageQuantity() == null
                && line.defaultBaseUnit() == null
                && !Boolean.TRUE.equals(line.weighedOut())
                && !byTheKilogram
                && oneSize != null && oneSize.signum() > 0
                && oneUnit != null;
        return free ? oneSize : null;
    }

    /**
     * {@code usual_size} and the {@code size_rank} of {@code candidate_row}:
     * a pack under a third of the lower middle size of its line's packs (in
     * the same unit) ranks as the wrong size, so "med" is a jar, not a 15 g
     * sachet (test 11.12.2026). PERCENTILE_DISC(0.5) is the value at
     * position ceil(n / 2).
     */
    static void usualSizes(List<PlanOfferChooser.Candidate> found, List<Free> free) {
        Map<String, List<BigDecimal>> sizes = new HashMap<>();
        for (Free one : free) {
            sizes.computeIfAbsent(one.itemId() + "|" + one.unit(), ignored -> new ArrayList<>()).add(one.size());
        }
        Map<String, BigDecimal> middle = new HashMap<>();
        sizes.forEach((key, list) -> {
            list.sort(BigDecimal::compareTo);
            middle.put(key, list.get((list.size() - 1) / 2));
        });
        for (Free one : free) {
            BigDecimal usual = middle.get(one.itemId() + "|" + one.unit());
            if (usual != null && one.size().multiply(THREE).compareTo(usual) < 0) {
                PlanOfferChooser.Candidate c = found.get(one.index());
                found.set(one.index(), new PlanOfferChooser.Candidate(
                        c.itemId(), c.retailerId(), c.retailerProductId(), c.packageSize(), c.packageUnit(),
                        c.packages(), c.targetAmount(), c.kindRank(), c.uncommonRank(), c.wantedRank(),
                        c.looseRank(), c.oversizeRank(), 2, c.packWeight(), c.boughtRank(), c.typicalPrice()));
            }
        }
    }

    /** The first half: a line with an active kind, by the products of its types. */
    private static void withAKind(PlanProducts products, Asked asked, Line line, Set<Long> bought,
                                  List<PlanOfferChooser.Candidate> found, List<Free> free) {
        List<KindType> types = asked.typesOfKind().getOrDefault(line.intentId(), List.of());
        Map<Long, BigDecimal> gramsByMarket = asked.pieceGrams().getOrDefault(line.id(), Map.of());
        boolean askedForPieces = "piece".equals(line.requiredBaseUnit()) && line.targetQuantity() != null;
        for (KindType type : types) {
            for (Long chainId : asked.chains()) {
                PlanProducts.Chain chain = products.chains.get(chainId);
                List<PlanProducts.Product> typed = chain == null ? null : chain.byType.get(type.productTypeId());
                if (typed == null) {
                    continue;
                }
                for (PlanProducts.Product product : typed) {
                    // app.asked_in_shop: "limun 3" is three pieces, or 3 × 100 g where weighed (V156).
                    BigDecimal grams = askedForPieces
                            ? gramsByMarket.get(products.marketOfChain.get(product.retailerId()))
                            : null;
                    boolean byThePiece = grams != null && product.soldByThePiece();
                    BigDecimal askedTarget = grams == null || byThePiece
                            ? line.targetQuantity() : line.targetQuantity().multiply(grams);
                    String askedUnit = grams == null || byThePiece ? line.requiredBaseUnit() : "g";

                    boolean byPiece = "piece".equals(askedUnit) && !byThePiece
                            && grams(product.baseUnit())
                            && !"piece".equals(line.defaultBaseUnit())
                            && Boolean.FALSE.equals(product.looseWord());
                    boolean byTheKilogram;
                    if (askedTarget != null && "g".equals(askedUnit) && product.quantityValue() == null) {
                        byTheKilogram = product.soldByTheKilogram();
                    } else if (line.targetQuantity() == null && line.requiredBaseUnit() == null
                            && Boolean.TRUE.equals(line.weighedOut()) && product.quantityValue() == null) {
                        byTheKilogram = product.soldByTheKilogram();
                    } else {
                        byTheKilogram = false;
                    }
                    BigDecimal size;
                    if (byThePiece) {
                        size = product.quantityValue() != null ? product.quantityValue() : BigDecimal.ONE;
                    } else if (byPiece) {
                        size = number(product.packageCount());
                    } else if (byTheKilogram) {
                        size = KILOGRAM;
                    } else {
                        size = product.quantityValue();
                    }
                    String unit = byThePiece || byPiece ? "piece" : byTheKilogram ? "g" : product.baseUnit();
                    BigDecimal oneSize = byPiece
                            ? PgNumeric.divide(product.quantityValue(), number(product.packageCount()))
                            : product.quantityValue();
                    BigDecimal wanted = PgNumeric.times(askedTarget, line.quantity());
                    BigDecimal packages = packages(line, byTheKilogram, wanted, size);

                    if (line.targetQuantity() != null && !fits(size, unit, askedUnit, packages, wanted)) {
                        continue;
                    }
                    if (line.requiredNamePattern() != null
                            && !Boolean.TRUE.equals(PgRegex.matches(product.normalizedName(), line.requiredNamePattern()))) {
                        continue;
                    }
                    if (!brandFits(line, product) || !unitAndBounds(askedUnit, unit, size, line)) {
                        continue;
                    }
                    int uncommon = line.uncommonNamePattern() != null
                            && Boolean.TRUE.equals(PgRegex.matches(product.normalizedName(), line.uncommonNamePattern()))
                            ? 1 : unnamedVariant(asked, line, product);
                    int loose = Boolean.TRUE.equals(line.weighedOut()) && line.targetQuantity() == null
                            && !byTheKilogram ? 1 : 0;
                    int oversize = oversize(line, packages, size, wanted,
                            "piece".equals(line.defaultBaseUnit()) ? TWO : QUARTER_OVER);
                    BigDecimal freeSize = freeSize(line, byTheKilogram, oneSize, product.baseUnit());
                    if (freeSize != null) {
                        free.add(new Free(found.size(), line.id(), freeSize, product.baseUnit()));
                    }
                    found.add(new PlanOfferChooser.Candidate(
                            line.id(), product.retailerId(), product.id(), size, unit, packages, wanted,
                            type.matchPriority(), uncommon, wantedRank(line.wantedNamePattern(), product.normalizedName()),
                            loose, oversize,
                            sizeRank(line, byPiece, oneSize, product),
                            packWeight(line, byPiece, byTheKilogram, packages),
                            boughtRank(product, bought), product.typicalPrice()));
                }
            }
        }
    }

    /** The second half: an exact product, a family, or a category without an active kind. */
    private static void withoutAKind(PlanProducts products, Asked asked, Line line, Set<Long> bought,
                                     List<PlanOfferChooser.Candidate> found, List<Free> free) {
        boolean flexible = "FLEXIBLE_CATEGORY".equals(line.matchingRule());
        for (Long chainId : asked.chains()) {
            PlanProducts.Chain chain = products.chains.get(chainId);
            if (chain == null) {
                continue;
            }
            for (PlanProducts.Product product : foundIn(chain, line)) {
                boolean byPiece = "piece".equals(line.requiredBaseUnit())
                        && grams(product.baseUnit())
                        && Boolean.FALSE.equals(product.looseWord());
                boolean byTheKilogram = line.targetQuantity() != null && "g".equals(line.requiredBaseUnit())
                        && product.quantityValue() == null && product.soldByTheKilogram();
                BigDecimal size = byPiece ? number(product.packageCount())
                        : byTheKilogram ? KILOGRAM : product.quantityValue();
                String unit = byPiece ? "piece" : byTheKilogram ? "g" : product.baseUnit();
                BigDecimal oneSize = byPiece
                        ? PgNumeric.divide(product.quantityValue(), number(product.packageCount()))
                        : product.quantityValue();
                BigDecimal wanted = PgNumeric.times(line.targetQuantity(), line.quantity());
                BigDecimal packages = packages(line, byTheKilogram, wanted, size);

                if (line.targetQuantity() != null && !fits(size, unit, line.requiredBaseUnit(), packages, wanted)) {
                    continue;
                }
                if (!ruleAllows(line, product)) {
                    continue;
                }
                if (flexible && (!brandFits(line, product) || !unitAndBounds(line.requiredBaseUnit(), unit, size, line))) {
                    continue;
                }
                int sizeRank = 0;
                if (flexible) {
                    if (!byPiece && (line.targetQuantity() != null || line.minPackageQuantity() != null
                            || line.maxPackageQuantity() != null)) {
                        sizeRank = 0;
                    } else {
                        sizeRank = oneSize == null ? 1 : 0;
                    }
                }
                BigDecimal freeSize = freeSize(line, byTheKilogram, oneSize, product.baseUnit());
                if (freeSize != null) {
                    free.add(new Free(found.size(), line.id(), freeSize, product.baseUnit()));
                }
                found.add(new PlanOfferChooser.Candidate(
                        line.id(), product.retailerId(), product.id(), size, unit, packages, wanted,
                        flexible ? NO_KIND : 0, flexible ? unnamedVariant(asked, line, product) : 0, wantedRank(line.wantedNamePattern(), product.normalizedName()),
                        0, oversize(line, packages, size, wanted, QUARTER_OVER), sizeRank,
                        packWeight(line, byPiece, byTheKilogram, packages),
                        boughtRank(product, bought), product.typicalPrice()));
            }
        }
    }

    /** The chain's products that can answer the line, each once ({@code found}). */
    private static Set<PlanProducts.Product> foundIn(PlanProducts.Chain chain, Line line) {
        Set<PlanProducts.Product> found = new LinkedHashSet<>();
        switch (line.matchingRule()) {
            case "EXACT_PRODUCT" -> {
                if (line.matchedCanonicalProductId() != null) {
                    found.addAll(chain.byCanonical.getOrDefault(line.matchedCanonicalProductId(), List.of()));
                }
                for (Long family : line.memberFamilies()) {
                    found.addAll(chain.byFamily.getOrDefault(family, List.of()));
                }
                if (line.barcode() != null) {
                    found.addAll(chain.byBarcode.getOrDefault(line.barcode(), List.of()));
                }
            }
            case "PRODUCT_FAMILY" -> {
                if (line.matchedProductFamilyId() != null) {
                    found.addAll(chain.byFamily.getOrDefault(line.matchedProductFamilyId(), List.of()));
                }
            }
            case "FLEXIBLE_CATEGORY" -> {
                if (line.wantedNameHint() != null) {
                    found.addAll(namedBy(chain, line.wantedNameHint()));
                }
                if (line.wantedNamePattern() != null && line.wantedNameHint() == null) {
                    found.addAll(chain.all);
                }
                if (line.wantedNamePattern() == null) {
                    String category = line.category();
                    if (category != null) {
                        if (plainForLike(category)) {
                            found.addAll(chain.byName.getOrDefault(category, List.of()));
                            String prefix = category + " ";
                            for (Map.Entry<String, List<PlanProducts.Product>> named
                                    : chain.byName.tailMap(prefix, true).entrySet()) {
                                if (!named.getKey().startsWith(prefix)) {
                                    break;
                                }
                                found.addAll(named.getValue());
                            }
                        } else {
                            for (Map.Entry<String, List<PlanProducts.Product>> named : chain.byName.entrySet()) {
                                if (named.getKey().equals(category) || like(named.getKey(), category + " %")) {
                                    found.addAll(named.getValue());
                                }
                            }
                        }
                    }
                    found.addAll(chain.unnamed);
                }
            }
            default -> {
            }
        }
        return found;
    }

    /** The products whose names the hint matches, looked up by its letters as the trigram index would. */
    private static List<PlanProducts.Product> namedBy(PlanProducts.Chain chain, String hint) {
        List<String> literals = literals(hint);
        Set<PlanProducts.Product> maybe = new LinkedHashSet<>();
        if (literals == null) {
            maybe.addAll(chain.all);
        } else {
            for (String literal : literals) {
                List<PlanProducts.Product> fewest = null;
                for (int index = 0; index + 3 <= literal.length(); index++) {
                    List<PlanProducts.Product> with = chain.byTrigram.getOrDefault(literal.substring(index, index + 3), List.of());
                    if (fewest == null || with.size() < fewest.size()) {
                        fewest = with;
                    }
                }
                if (fewest != null) {
                    maybe.addAll(fewest);
                }
            }
        }
        List<PlanProducts.Product> named = new ArrayList<>();
        for (PlanProducts.Product product : maybe) {
            if (Boolean.TRUE.equals(PgRegex.matches(product.normalizedName(), hint))) {
                named.add(product);
            }
        }
        return named;
    }

    /** "pesak" or "(mac|cat)": the letters every match says; null for anything else. */
    static List<String> literals(String hint) {
        if (hint.matches("[a-z0-9]{3,}")) {
            return List.of(hint);
        }
        if (hint.matches("\\(([a-z0-9]{3,}\\|)*[a-z0-9]{3,}\\)")) {
            return Arrays.asList(hint.substring(1, hint.length() - 1).split("\\|"));
        }
        return null;
    }

    private static boolean ruleAllows(Line line, PlanProducts.Product product) {
        return switch (line.matchingRule()) {
            case "EXACT_PRODUCT" -> ("AUTO_MATCHED".equals(line.matchingStatus()) || "CONFIRMED".equals(line.matchingStatus()))
                    && !product.hasSmallerPiece()
                    && ((product.canonicalProductId() != null
                         && product.canonicalProductId().equals(line.matchedCanonicalProductId()))
                        || (product.productFamilyId() != null && line.memberFamilies().contains(product.productFamilyId()))
                        || (line.barcode() != null && line.barcode().equals(product.barcode())));
            case "PRODUCT_FAMILY" -> "CONFIRMED".equals(line.matchingStatus())
                    && product.productFamilyId() != null
                    && product.productFamilyId().equals(line.matchedProductFamilyId())
                    && !product.hasSmallerPiece();
            case "FLEXIBLE_CATEGORY" -> line.wantedNamePattern() != null
                    ? Boolean.TRUE.equals(PgRegex.matches(product.normalizedName(), line.wantedNamePattern()))
                    : product.productTypeId() == null
                      && product.nameOrLower() != null && line.category() != null
                      && (product.nameOrLower().equals(line.category())
                          || like(product.nameOrLower(), line.category() + " %"));
            default -> false;
        };
    }

    private static boolean fits(BigDecimal size, String unit, String askedUnit, BigDecimal packages, BigDecimal wanted) {
        return size != null && size.signum() > 0
                && unit != null && unit.equals(askedUnit)
                && packages != null && wanted != null
                && packages.multiply(size).compareTo(wanted.multiply(TWO)) <= 0;
    }

    private static boolean brandFits(Line line, PlanProducts.Product product) {
        if (line.requiredBrand() == null) {
            return true;
        }
        if (Objects.equals(product.brandText(), line.requiredBrandText()) && product.brandText() != null) {
            return true;
        }
        String key = line.requiredBrandKey();
        return key != null && !key.isEmpty()
                && (key.equals(product.canonicalBrandKey()) || key.equals(product.brandKey()));
    }

    private static boolean unitAndBounds(String askedUnit, String unit, BigDecimal size, Line line) {
        if (askedUnit != null && !askedUnit.equals(unit)) {
            return false;
        }
        if (line.minPackageQuantity() != null && (size == null || size.compareTo(line.minPackageQuantity()) < 0)) {
            return false;
        }
        return line.maxPackageQuantity() == null || (size != null && size.compareTo(line.maxPackageQuantity()) <= 0);
    }

    private static BigDecimal packages(Line line, boolean byTheKilogram, BigDecimal wanted, BigDecimal size) {
        if (line.targetQuantity() == null) {
            return line.quantity();
        }
        BigDecimal share = PgNumeric.divide(wanted, size);
        return byTheKilogram ? PgNumeric.round(share, 3) : PgNumeric.ceil(share);
    }

    private static int oversize(Line line, BigDecimal packages, BigDecimal size, BigDecimal wanted, BigDecimal over) {
        if (line.targetQuantity() == null || packages == null || size == null || wanted == null) {
            return 0;
        }
        return packages.multiply(size).compareTo(wanted.multiply(over)) > 0 ? 1 : 0;
    }

    private static int sizeRank(Line line, boolean byPiece, BigDecimal oneSize, PlanProducts.Product product) {
        if (!byPiece && (line.targetQuantity() != null || line.minPackageQuantity() != null
                || line.maxPackageQuantity() != null)) {
            return 0;
        }
        BigDecimal min = line.defaultMinPackageQuantity();
        BigDecimal max = line.defaultMaxPackageQuantity();
        if (oneSize == null && line.defaultBaseUnit() == null && max != null && max.compareTo(HUNDRED) < 0
                && product.countInName() != null) {
            BigDecimal count = new BigDecimal(product.countInName());
            return min != null && count.compareTo(min) >= 0 && count.compareTo(max) <= 0 ? 0 : 2;
        }
        if (oneSize == null) {
            return 1;
        }
        boolean fits = (min == null || oneSize.compareTo(min) >= 0)
                && (max == null || oneSize.compareTo(max) <= 0)
                && (line.defaultBaseUnit() == null || line.defaultBaseUnit().equals(product.baseUnit()));
        return fits ? 0 : 2;
    }

    private static BigDecimal packWeight(Line line, boolean byPiece, boolean byTheKilogram, BigDecimal packages) {
        if (line.targetQuantity() == null || byPiece || byTheKilogram) {
            return BigDecimal.ONE;
        }
        BigDecimal floor = line.quantity() == null ? THREE : THREE.max(line.quantity());
        BigDecimal beyond = packages == null ? null : packages.subtract(floor);
        BigDecimal counted = beyond == null ? BigDecimal.ZERO : BigDecimal.ZERO.max(beyond);
        return BigDecimal.ONE.add(FIVE_PERCENT.multiply(counted));
    }

    private static int boughtRank(PlanProducts.Product product, Set<Long> bought) {
        return product.productFamilyId() != null && bought.contains(product.productFamilyId()) ? 0 : 1;
    }

    /** {@code wanted_rank}. */
    static int wantedRank(String pattern, String name) {
        if (pattern == null) {
            return 0;
        }
        if (pattern.startsWith(HEAD)) {
            if (Boolean.TRUE.equals(PgRegex.matches(name, pattern.replace("([^ ]+ ){0,2}", "")))) {
                return 0;
            }
            return Boolean.TRUE.equals(PgRegex.matches(name, pattern)) ? 2 : 3;
        }
        return Boolean.FALSE.equals(PgRegex.matches(name, pattern)) ? 1 : 0;
    }

    private static boolean grams(String baseUnit) {
        return "g".equals(baseUnit) || "ml".equals(baseUnit);
    }

    private static BigDecimal number(Integer value) {
        return value == null ? null : BigDecimal.valueOf(value);
    }

    /** Whether {@code LIKE} reads the words as themselves. */
    private static boolean plainForLike(String words) {
        return words.indexOf('%') < 0 && words.indexOf('_') < 0 && words.indexOf('\\') < 0;
    }

    /** {@code text LIKE pattern}, with {@code \} escaping, as in PostgreSQL. */
    static boolean like(String text, String pattern) {
        return likeFrom(text, 0, pattern, 0);
    }

    private static boolean likeFrom(String text, int at, String pattern, int from) {
        while (from < pattern.length()) {
            char c = pattern.charAt(from);
            if (c == '%') {
                for (int rest = at; rest <= text.length(); rest++) {
                    if (likeFrom(text, rest, pattern, from + 1)) {
                        return true;
                    }
                }
                return false;
            }
            if (at >= text.length()) {
                return false;
            }
            if (c == '\\' && from + 1 < pattern.length()) {
                from++;
                c = pattern.charAt(from);
                if (text.charAt(at) != c) {
                    return false;
                }
            } else if (c != '_' && text.charAt(at) != c) {
                return false;
            }
            at++;
            from++;
        }
        return at == text.length();
    }

    /**
     * {@code candidate_row}: a variant the line names is a filter (V160). A
     * product with another value is no choice, nor one whose kind must say
     * it and does not.
     */
    static List<PlanOfferChooser.Candidate> withoutOtherVariants(
            JdbcClient jdbcClient,
            PlanProducts products,
            List<PlanOfferChooser.Candidate> candidates,
            Long[] variantItemIds,
            String[] variantCodes,
            String[] variantValues
    ) {
        if (variantItemIds.length == 0) {
            return candidates;
        }
        Map<Long, List<long[]>> askedByItem = new HashMap<>();
        Map<Long, List<String>> valuesByItem = new HashMap<>();
        Set<Long> definitions = new HashSet<>();
        for (int index = 0; index < variantItemIds.length; index++) {
            Long definition = products.attributeIds.get(variantCodes[index]);
            if (definition == null) {
                continue;
            }
            definitions.add(definition);
            askedByItem.computeIfAbsent(variantItemIds[index], ignored -> new ArrayList<>()).add(new long[]{definition});
            valuesByItem.computeIfAbsent(variantItemIds[index], ignored -> new ArrayList<>()).add(variantValues[index]);
        }
        if (definitions.isEmpty()) {
            return candidates;
        }
        Set<Long> productIds = new HashSet<>();
        for (PlanOfferChooser.Candidate candidate : candidates) {
            if (askedByItem.containsKey(candidate.itemId())) {
                productIds.add(candidate.retailerProductId());
            }
        }
        // What each such product says: its row (maybe a value of another kind), by definition.
        Map<Long, Map<Long, String[]>> said = new HashMap<>();
        if (!productIds.isEmpty()) {
            jdbcClient.sql("""
                            SELECT said.retailer_product_id, said.attribute_definition_id, said.text_value
                            FROM app.retailer_product_attribute AS said
                            WHERE said.attribute_definition_id = ANY (CAST(:definitions AS BIGINT[]))
                              AND said.retailer_product_id = ANY (CAST(:products AS BIGINT[]))
                            """)
                    .param("definitions", definitions.toArray(Long[]::new))
                    .param("products", productIds.toArray(Long[]::new))
                    .query(resultSet -> {
                        said.computeIfAbsent(resultSet.getLong(1), ignored -> new HashMap<>())
                                .put(resultSet.getLong(2), new String[]{resultSet.getString(3)});
                    });
        }
        List<PlanOfferChooser.Candidate> kept = new ArrayList<>(candidates.size());
        for (PlanOfferChooser.Candidate candidate : candidates) {
            List<long[]> asked = askedByItem.get(candidate.itemId());
            boolean other = false;
            if (asked != null) {
                List<String> values = valuesByItem.get(candidate.itemId());
                Map<Long, String[]> ofProduct = said.getOrDefault(candidate.retailerProductId(), Map.of());
                PlanProducts.Product product = products.byId.get(candidate.retailerProductId());
                Set<Long> required = product == null || product.productTypeId() == null
                        ? Set.of() : products.requiredAttributes.getOrDefault(product.productTypeId(), Set.of());
                for (int index = 0; index < asked.size() && !other; index++) {
                    long definition = asked.get(index)[0];
                    String[] row = ofProduct.get(definition);
                    String text = row == null ? null : row[0];
                    String value = values.get(index);
                    boolean distinct = !Objects.equals(text, value);
                    other = distinct && (row != null || required.contains(definition));
                }
            }
            if (!other) {
                kept.add(candidate);
            }
        }
        return kept;
    }
}
