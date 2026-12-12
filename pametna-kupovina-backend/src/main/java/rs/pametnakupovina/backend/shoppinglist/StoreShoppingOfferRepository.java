package rs.pametnakupovina.backend.shoppinglist;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import rs.pametnakupovina.backend.market.Market;
import rs.pametnakupovina.backend.market.MarketRepository;
import rs.pametnakupovina.backend.matching.KindTaxonomy;
import rs.pametnakupovina.backend.matching.ProductNameNormalizer;
import rs.pametnakupovina.backend.matching.VariantWord;
import rs.pametnakupovina.backend.product.CatalogMemo;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

@Repository
public class StoreShoppingOfferRepository {

    /**
     * The offers of each item in each shop. {@link #OFFERS_FROM_FACTS_SQL} is
     * the same query reading what V172 worked out after the last import.
     */
    static final String OFFERS_SQL = """
                        -- Which products can answer each item in each chain, worked
                        -- out once per chain instead of once per store: twenty
                        -- stores of a few chains asked the same question twenty
                        -- times, 5.7 s of a 6.5 s query. An item with an intent
                        -- starts from the products of its types. The offer below
                        -- still checks every condition.
                        WITH variant_rule AS MATERIALIZED (
                            -- Words of a variant a plain line does not want
                            -- (V177): per chain, from its market or language.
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
                        ),
                        candidate AS MATERIALIZED (
                            SELECT item.id AS item_id,
                                   product.id AS retailer_product_id,
                                   product.retailer_id,
                                   pack.by_the_kilogram,
                                   pack.size AS package_size,
                                   pack.unit AS package_unit,
                                   need.packages,
                                   asked.target_quantity * item.quantity AS target_amount,
                                   -- Everything the offer below ranks by but the price
                                   -- is the same in every shop of the chain: worked out
                                   -- here once, not again for every shop.
                                   -- A product has one type, the one it was found by
                                   -- here, so that type's priority is its rank: no need
                                   -- to look it up again for each candidate.
                                     candidate_type.match_priority::INTEGER AS kind_rank,
                                     -- The usual kind before an unusual one: white
                                     -- sugar before powdered, plain bananas before
                                     -- red ones. Ranked, not filtered: a shop that
                                     -- has only the unusual kind still offers it
                                     -- (V125).
                                     CASE
                                         WHEN requested_intent.uncommon_name_pattern IS NOT NULL
                                          AND product.normalized_name ~ requested_intent.uncommon_name_pattern
                                             THEN 1
                                         -- A variant the line does not name:
                                         -- "coca cola" before Coca Cola Lime,
                                         -- "nutella" before Nutella Biscuits
                                         -- (V177).
                                         WHEN item.matching_rule = 'FLEXIBLE_CATEGORY'
                                          AND EXISTS (
                                              SELECT 1
                                              FROM variant_rule
                                              WHERE variant_rule.retailer_id = product.retailer_id
                                                AND product.normalized_name ~ variant_rule.name_pattern
                                                AND COALESCE(item.flexible_category_normalized, '')
                                                    !~ variant_rule.name_pattern
                                          )
                                             THEN 1
                                         ELSE 0
                                     END AS uncommon_rank,
                                     -- What the line asks for beyond the kind:
                                     -- "feta sir", "mleko 3,2%". A product that
                                     -- does not say it comes after every one that
                                     -- does, and the plan names it a substitute
                                     -- (V140).
                                     -- A dictionary word narrower than its kind
                                     -- ("kajmak") and a line without a kind only
                                     -- order: "kisela voda" is mineral water too,
                                     -- "pečurke" šampinjoni, so another name is no
                                     -- substitute (proba V140).
                                     -- Such a word opening the name comes before
                                     -- the same word after a brand or another
                                     -- thing: "LOSOS DIMLJENI" before "PAŠTETA
                                     -- PATELINA LOSOS", "KAKAO PRAH" before
                                     -- "KROASAN MONSTER KAKAO" (provera uživo V140).
                                     CASE
                                         WHEN item.wanted_name_pattern IS NULL
                                             THEN 0
                                         WHEN STARTS_WITH(item.wanted_name_pattern, '^(?=([^ ]+ ){0,2}')
                                             THEN CASE
                                                 WHEN product.normalized_name
                                                      ~ REPLACE(item.wanted_name_pattern, '([^ ]+ ){0,2}', '')
                                                     THEN 0
                                                 WHEN product.normalized_name ~ item.wanted_name_pattern
                                                     THEN 2
                                                 ELSE 3
                                             END
                                         WHEN product.normalized_name !~ item.wanted_name_pattern
                                             THEN 1
                                         ELSE 0
                                     END AS wanted_rank,
                                     -- Fruit and vegetables with no amount are a
                                     -- kilogram weighed out, not the smallest
                                     -- bag: "paradajz" is loose tomatoes before
                                     -- a 500 g mix (V137).
                                     CASE
                                         WHEN requested_intent.weighed_out
                                          AND item.target_quantity IS NULL
                                          AND NOT pack.by_the_kilogram
                                             THEN 1
                                         ELSE 0
                                     END AS loose_rank,
                                     -- A pack bigger than a quarter over the amount
                                     -- only where nothing fits better.
                                     CASE
                                         WHEN item.target_quantity IS NOT NULL
                                          AND need.packages * pack.size > asked.target_quantity * item.quantity
                                              * CASE WHEN requested_intent.default_base_unit = 'piece'
                                                     THEN 2 ELSE 1.25 END
                                             THEN 1
                                         ELSE 0
                                     END AS oversize_rank,
                                     -- Someone who writes only "mleko" means a
                                     -- litre of it, not the cheapest 200ml cup.
                                     -- Ranked, not filtered: a store that only
                                     -- stocks small packs still offers milk
                                     -- instead of dropping out of the basket.
                                     -- Once an amount is actually stated, the
                                     -- cheapest way to supply it wins again:
                                     -- five 200g cups may beat one 1kg tub.
                                     CASE
                                         WHEN item.matching_rule <>
                                              'FLEXIBLE_CATEGORY'
                                             THEN 0
                                         -- A number of bottles or cans still
                                         -- prefers the usual size of one.
                                         WHEN NOT pack.by_piece AND (
                                             item.target_quantity IS NOT NULL
                                             OR item.min_package_quantity
                                                 IS NOT NULL
                                             OR item.max_package_quantity
                                                 IS NOT NULL
                                         )
                                             THEN 0
                                         -- "Toalet papir 10/1" is ten rolls; an
                                         -- intent counted in pieces reads the
                                         -- count from the name (V126).
                                         WHEN pack.one_size IS NULL
                                          AND requested_intent.default_base_unit IS NULL
                                          AND requested_intent.default_max_package_quantity < 100
                                          AND SUBSTRING(product.name FROM '(?:^|\\D)(\\d{1,3}) ?/ ?1(?:\\D|$)')
                                              IS NOT NULL
                                             THEN CASE
                                                      WHEN SUBSTRING(product.name FROM '(?:^|\\D)(\\d{1,3}) ?/ ?1(?:\\D|$)')::NUMERIC
                                                           BETWEEN requested_intent.default_min_package_quantity
                                                               AND requested_intent.default_max_package_quantity
                                                          THEN 0
                                                      ELSE 2
                                                  END
                                         -- A size we cannot read comes before one
                                         -- we know is wrong: one roll of toilet
                                         -- paper is not the usual pack (V126).
                                         WHEN pack.one_size IS NULL
                                             THEN 1
                                         WHEN (
                                             requested_intent.default_min_package_quantity
                                                 IS NULL
                                             OR pack.one_size >=
                                                requested_intent.default_min_package_quantity
                                         ) AND (
                                             requested_intent.default_max_package_quantity
                                                 IS NULL
                                             OR pack.one_size <=
                                                requested_intent.default_max_package_quantity
                                         ) AND (
                                             requested_intent.default_base_unit
                                                 IS NULL
                                             OR pack.one_unit =
                                                requested_intent.default_base_unit
                                         ) THEN 0
                                         ELSE 2
                                     END AS size_rank,
                                     -- A line with no amount and a kind with no
                                     -- usual size: the pack's own size, to tell a
                                     -- 15 g honey sachet from a jar (usual_size).
                                     CASE
                                         WHEN item.matching_rule = 'FLEXIBLE_CATEGORY'
                                          AND item.target_quantity IS NULL
                                          AND item.min_package_quantity IS NULL
                                          AND item.max_package_quantity IS NULL
                                          AND requested_intent.default_min_package_quantity IS NULL
                                          AND requested_intent.default_max_package_quantity IS NULL
                                          AND requested_intent.default_base_unit IS NULL
                                          AND requested_intent.weighed_out IS NOT TRUE
                                          AND NOT pack.by_the_kilogram
                                          AND pack.one_size > 0
                                          AND pack.one_unit IS NOT NULL
                                             THEN pack.one_size
                                     END AS free_size,
                                     pack.one_unit AS free_unit,
                                     -- Thirteen 16 g sachets for "kafa 200 g" cost more
                                     -- than the shelf price says: every pack beyond
                                     -- three, or beyond the count asked for, weighs 5%
                                     -- more. Relative, so it reads the same in any
                                     -- currency (V125).
                                     CASE
                                               WHEN item.target_quantity IS NULL
                                                 OR pack.by_piece
                                                 OR pack.by_the_kilogram
                                                   THEN 1
                                               ELSE 1 + 0.05 * GREATEST(
                                                   0,
                                                   need.packages - GREATEST(3, item.quantity)
                                               )
                                           END AS pack_weight,
                                     -- Dve ponude koje koštaju isto: bira se
                                     -- ona koju kupac zaista kupuje, po
                                     -- skeniranim računima. Stoji tek posle
                                     -- cene, jer plan ostaje najjeftiniji —
                                     -- navika ne sme da košta ni dinar. Bez
                                     -- ijednog računa lista je prazna i ovaj
                                     -- red ne razlikuje ništa.
                                     CASE
                                         WHEN product.product_family_id =
                                              ANY (:boughtFamilyIds)
                                             THEN 0
                                         ELSE 1
                                     END AS bought_rank,
                                     (
                                         SELECT typical.typical_price
                                         FROM app.retailer AS chain
                                         JOIN app.product_family_typical_price AS typical
                                           ON typical.market_id = chain.market_id
                                         WHERE chain.id = product.retailer_id
                                           AND typical.product_family_id = product.product_family_id
                                     ) AS typical_price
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
                            WHERE item.matching_rule =
                                  'FLEXIBLE_CATEGORY'
                              AND intent.id = item.shopping_intent_id
                              AND intent.active = TRUE
                        ) AS requested_intent ON TRUE
                            JOIN app.shopping_intent_product_type AS candidate_type
                              ON candidate_type.shopping_intent_id =
                                 requested_intent.shopping_intent_id
                             AND candidate_type.enabled_by_default = TRUE
                            -- Only the item's types in the chains asked for (V136),
                            -- the chains read once: as a subquery they were asked
                            -- again for each of 60,000 products.
                            JOIN app.retailer_product_type AS candidate_assignment
                              ON candidate_assignment.product_type_id =
                                 candidate_type.product_type_id
                             AND candidate_assignment.retailer_id = ANY (ARRAY(
                                 SELECT requested_store.retailer_id
                                 FROM app.store AS requested_store
                                 WHERE requested_store.id IN (:storeIds)
                             ))
                            -- Each product of the item's types looked up once.
                            -- Started from every chain, the products of each chain
                            -- were gathered again for every item; joined freely,
                            -- the planner tried every typed product against every
                            -- item.
                            CROSS JOIN LATERAL (
                                SELECT typed_product.*
                                FROM app.retailer_product AS typed_product
                                WHERE typed_product.id = candidate_assignment.retailer_product_id
                                OFFSET 0
                            ) AS product
                            -- "limun 3": three pieces, or 3 × 100 g where weighed (V156).
                            CROSS JOIN LATERAL app.asked_in_shop(
                                item.target_quantity, item.required_base_unit,
                                requested_intent.weighed_out, product.id,
                                item.shopping_intent_id, item.flexible_category_normalized
                            ) AS asked
                            CROSS JOIN LATERAL (
                                SELECT CASE WHEN asked.by_the_piece
                                            THEN COALESCE(product.quantity_value, 1)
                                            WHEN counted.by_piece
                                            THEN product.package_count::NUMERIC
                                            WHEN counted.by_the_kilogram
                                            THEN 1000
                                            ELSE product.quantity_value
                                       END AS size,
                                       CASE WHEN asked.by_the_piece OR counted.by_piece
                                            THEN 'piece'
                                            WHEN counted.by_the_kilogram
                                            THEN 'g'
                                            ELSE product.base_unit
                                       END AS unit,
                                       -- One bottle or can, for the usual size.
                                       CASE WHEN counted.by_piece
                                            THEN product.quantity_value
                                                 / product.package_count
                                            ELSE product.quantity_value
                                       END AS one_size,
                                       product.base_unit AS one_unit,
                                       counted.by_piece,
                                       counted.by_the_kilogram
                                FROM (
                                    -- The name is read only for an item counted
                                    -- in pieces: it was read for every product
                                    -- of every item.
                                    SELECT COALESCE(asked.required_base_unit = 'piece', FALSE)
                                           AND NOT asked.by_the_piece
                                           AND COALESCE(
                                               product.base_unit IN ('g', 'ml')
                                               AND requested_intent.default_base_unit
                                                   IS DISTINCT FROM 'piece'
                                               AND product.name !~* '\\m(rinfuz|cca)\\M',
                                               FALSE
                                           ) AS by_piece,
                                           -- "jabuke 2kg" of apples sold loose by
                                           -- the kilogram: each kilogram is a
                                           -- pack (V90).
                                           CASE WHEN asked.target_quantity IS NOT NULL
                                                 AND asked.required_base_unit = 'g'
                                                 AND product.quantity_value IS NULL
                                                THEN app.sold_by_the_kilogram(product.id)
                                                -- With no amount, a kilogram of
                                                -- fruit or vegetables (V137).
                                                WHEN item.target_quantity IS NULL
                                                 AND item.required_base_unit IS NULL
                                                 AND requested_intent.weighed_out
                                                 AND product.quantity_value IS NULL
                                                THEN app.sold_by_the_kilogram(product.id)
                                                ELSE FALSE
                                           END AS by_the_kilogram
                                    -- Worked out once per product. Folded into
                                    -- every condition that reads the pack, the
                                    -- name and the kilogram price were looked
                                    -- up again for each of them.
                                    OFFSET 0
                                ) AS counted
                            ) pack
                            CROSS JOIN LATERAL (
                                SELECT CASE WHEN item.target_quantity IS NULL THEN item.quantity
                                    -- Loose goods are weighed out: "banane 1,5 kg"
                                    -- is 1,5 kg at the price of one (V125).
                                    WHEN pack.by_the_kilogram
                                    THEN ROUND(asked.target_quantity * item.quantity / NULLIF(pack.size, 0), 3)
                                    ELSE CEIL(asked.target_quantity * item.quantity / NULLIF(pack.size, 0))
                                END AS packages
                            ) need
                            WHERE item.id IN (:itemIds)
                              AND item.matching_rule = 'FLEXIBLE_CATEGORY'
                              AND requested_intent.shopping_intent_id IS NOT NULL
                              AND (item.target_quantity IS NULL OR (
                                  pack.size > 0 AND pack.unit = asked.required_base_unit
                                  -- Eggs come in cartons of 6, 10, 15 or 30: twelve
                                  -- from a shop with only cartons of ten are two
                                  -- cartons, not no price. Up to twice what was
                                  -- asked; the cheaper total still wins.
                                  -- Anything more than a quarter over the amount
                                  -- ("šećer 500 g" in a shop with only a kilogram,
                                  -- 2 × 3 kg of powder for 4,5 kg) comes after every
                                  -- pack that fits (oversize_rank), and the plan
                                  -- says so: the nearest pack, not "Nema cene"
                                  -- (test 1.11.).
                                  -- Nine boxes of discs for 4,5 kg of powder are
                                  -- weighed against what other shops ask (PlanRules).
                                  AND need.packages * pack.size <= asked.target_quantity * item.quantity * 2
                              ))
                              -- Found by one of the intent's types, so it is of a kind
                              -- the item allows: asked again, that was 30,000 lookups.
                              AND (requested_intent.required_name_pattern IS NULL
                                   OR product.normalized_name ~ requested_intent.required_name_pattern)
                              -- The product's canonical brand is read only for an item
                              -- with a brand, not for every product of every item.
                              AND (
                                  item.required_brand IS NULL
                                  OR EXISTS (
                                      SELECT 1
                                      FROM (SELECT 1) AS one
                                      LEFT JOIN app.canonical_product AS canonical
                                        ON canonical.id = product.canonical_product_id
                                      WHERE LOWER(BTRIM(COALESCE(
                                                canonical.brand,
                                                product.brand,
                                                ''
                                            ))) = LOWER(BTRIM(
                                                item.required_brand
                                            ))
                                         -- One brand, several spellings:
                                         -- "Zaječarsko", "ZAJEČARSKO",
                                         -- "Zajecarsko".
                                         OR (
                                             app.product_match_brand_key(item.required_brand) <> ''
                                             AND app.product_match_brand_key(item.required_brand) IN (
                                                 app.product_match_brand_key(canonical.brand),
                                                 app.product_match_brand_key(product.brand)
                                             )
                                         )
                                  )
                              )
                              AND (
                                  asked.required_base_unit IS NULL
                                  OR pack.unit = asked.required_base_unit
                              )
                              AND (
                                  item.min_package_quantity IS NULL
                                  OR pack.size >= item.min_package_quantity
                              )
                              AND (
                                  item.max_package_quantity IS NULL
                                  OR pack.size <= item.max_package_quantity
                              )
                            -- The two halves never share an item, so nothing
                            -- needs removing twice.
                            UNION ALL
                            SELECT item.id,
                                   product.id,
                                   product.retailer_id,
                                   pack.by_the_kilogram,
                                   pack.size AS package_size,
                                   pack.unit AS package_unit,
                                   need.packages,
                                   item.target_quantity * item.quantity AS target_amount,
                                   -- Everything the offer below ranks by but the price
                                   -- is the same in every shop of the chain: worked out
                                   -- here once, not again for every shop.
                                     CASE
                                         WHEN item.matching_rule =
                                              'FLEXIBLE_CATEGORY'
                                         THEN COALESCE((
                                             SELECT MIN(
                                                 allowed_type.match_priority
                                             )
                                             FROM app.retailer_product_type
                                                 AS assignment
                                             JOIN app.shopping_intent_product_type
                                                 AS allowed_type
                                               ON allowed_type.product_type_id =
                                                  assignment.product_type_id
                                             WHERE assignment.retailer_product_id =
                                                   product.id
                                               AND allowed_type.shopping_intent_id =
                                                   requested_intent.shopping_intent_id
                                               AND allowed_type.enabled_by_default =
                                                   TRUE
                                         ), 32767)
                                         ELSE 0
                                     END AS kind_rank,
                                     -- The usual kind before an unusual one: white
                                     -- sugar before powdered, plain bananas before
                                     -- red ones. Ranked, not filtered: a shop that
                                     -- has only the unusual kind still offers it
                                     -- (V125).
                                     CASE
                                         WHEN requested_intent.uncommon_name_pattern IS NOT NULL
                                          AND product.normalized_name ~ requested_intent.uncommon_name_pattern
                                             THEN 1
                                         -- A variant the line does not name:
                                         -- "coca cola" before Coca Cola Lime,
                                         -- "nutella" before Nutella Biscuits
                                         -- (V177).
                                         WHEN item.matching_rule = 'FLEXIBLE_CATEGORY'
                                          AND EXISTS (
                                              SELECT 1
                                              FROM variant_rule
                                              WHERE variant_rule.retailer_id = product.retailer_id
                                                AND product.normalized_name ~ variant_rule.name_pattern
                                                AND COALESCE(item.flexible_category_normalized, '')
                                                    !~ variant_rule.name_pattern
                                          )
                                             THEN 1
                                         ELSE 0
                                     END AS uncommon_rank,
                                     -- What the line asks for beyond the kind:
                                     -- "feta sir", "mleko 3,2%". A product that
                                     -- does not say it comes after every one that
                                     -- does, and the plan names it a substitute
                                     -- (V140).
                                     -- A dictionary word narrower than its kind
                                     -- ("kajmak") and a line without a kind only
                                     -- order: "kisela voda" is mineral water too,
                                     -- "pečurke" šampinjoni, so another name is no
                                     -- substitute (proba V140).
                                     -- Such a word opening the name comes before
                                     -- the same word after a brand or another
                                     -- thing: "LOSOS DIMLJENI" before "PAŠTETA
                                     -- PATELINA LOSOS", "KAKAO PRAH" before
                                     -- "KROASAN MONSTER KAKAO" (provera uživo V140).
                                     CASE
                                         WHEN item.wanted_name_pattern IS NULL
                                             THEN 0
                                         WHEN STARTS_WITH(item.wanted_name_pattern, '^(?=([^ ]+ ){0,2}')
                                             THEN CASE
                                                 WHEN product.normalized_name
                                                      ~ REPLACE(item.wanted_name_pattern, '([^ ]+ ){0,2}', '')
                                                     THEN 0
                                                 WHEN product.normalized_name ~ item.wanted_name_pattern
                                                     THEN 2
                                                 ELSE 3
                                             END
                                         WHEN product.normalized_name !~ item.wanted_name_pattern
                                             THEN 1
                                         ELSE 0
                                     END AS wanted_rank,
                                     -- Fruit and vegetables with no amount are a
                                     -- kilogram weighed out, not the smallest
                                     -- bag: "paradajz" is loose tomatoes before
                                     -- a 500 g mix (V137).
                                     CASE
                                         WHEN requested_intent.weighed_out
                                          AND item.target_quantity IS NULL
                                          AND NOT pack.by_the_kilogram
                                             THEN 1
                                         ELSE 0
                                     END AS loose_rank,
                                     -- A pack bigger than a quarter over the amount
                                     -- only where nothing fits better.
                                     CASE
                                         WHEN item.target_quantity IS NOT NULL
                                          AND need.packages * pack.size > item.target_quantity * item.quantity
                                              * CASE WHEN requested_intent.default_base_unit = 'piece'
                                                     THEN 2 ELSE 1.25 END
                                             THEN 1
                                         ELSE 0
                                     END AS oversize_rank,
                                     -- Someone who writes only "mleko" means a
                                     -- litre of it, not the cheapest 200ml cup.
                                     -- Ranked, not filtered: a store that only
                                     -- stocks small packs still offers milk
                                     -- instead of dropping out of the basket.
                                     -- Once an amount is actually stated, the
                                     -- cheapest way to supply it wins again:
                                     -- five 200g cups may beat one 1kg tub.
                                     CASE
                                         WHEN item.matching_rule <>
                                              'FLEXIBLE_CATEGORY'
                                             THEN 0
                                         -- A number of bottles or cans still
                                         -- prefers the usual size of one.
                                         WHEN NOT pack.by_piece AND (
                                             item.target_quantity IS NOT NULL
                                             OR item.min_package_quantity
                                                 IS NOT NULL
                                             OR item.max_package_quantity
                                                 IS NOT NULL
                                         )
                                             THEN 0
                                         -- "Toalet papir 10/1" is ten rolls; an
                                         -- intent counted in pieces reads the
                                         -- count from the name (V126).
                                         WHEN pack.one_size IS NULL
                                          AND requested_intent.default_base_unit IS NULL
                                          AND requested_intent.default_max_package_quantity < 100
                                          AND SUBSTRING(product.name FROM '(?:^|\\D)(\\d{1,3}) ?/ ?1(?:\\D|$)')
                                              IS NOT NULL
                                             THEN CASE
                                                      WHEN SUBSTRING(product.name FROM '(?:^|\\D)(\\d{1,3}) ?/ ?1(?:\\D|$)')::NUMERIC
                                                           BETWEEN requested_intent.default_min_package_quantity
                                                               AND requested_intent.default_max_package_quantity
                                                          THEN 0
                                                      ELSE 2
                                                  END
                                         -- A size we cannot read comes before one
                                         -- we know is wrong: one roll of toilet
                                         -- paper is not the usual pack (V126).
                                         WHEN pack.one_size IS NULL
                                             THEN 1
                                         WHEN (
                                             requested_intent.default_min_package_quantity
                                                 IS NULL
                                             OR pack.one_size >=
                                                requested_intent.default_min_package_quantity
                                         ) AND (
                                             requested_intent.default_max_package_quantity
                                                 IS NULL
                                             OR pack.one_size <=
                                                requested_intent.default_max_package_quantity
                                         ) AND (
                                             requested_intent.default_base_unit
                                                 IS NULL
                                             OR pack.one_unit =
                                                requested_intent.default_base_unit
                                         ) THEN 0
                                         ELSE 2
                                     END AS size_rank,
                                     -- A line with no amount and a kind with no
                                     -- usual size: the pack's own size, to tell a
                                     -- 15 g honey sachet from a jar (usual_size).
                                     CASE
                                         WHEN item.matching_rule = 'FLEXIBLE_CATEGORY'
                                          AND item.target_quantity IS NULL
                                          AND item.min_package_quantity IS NULL
                                          AND item.max_package_quantity IS NULL
                                          AND requested_intent.default_min_package_quantity IS NULL
                                          AND requested_intent.default_max_package_quantity IS NULL
                                          AND requested_intent.default_base_unit IS NULL
                                          AND requested_intent.weighed_out IS NOT TRUE
                                          AND NOT pack.by_the_kilogram
                                          AND pack.one_size > 0
                                          AND pack.one_unit IS NOT NULL
                                             THEN pack.one_size
                                     END AS free_size,
                                     pack.one_unit AS free_unit,
                                     -- Thirteen 16 g sachets for "kafa 200 g" cost more
                                     -- than the shelf price says: every pack beyond
                                     -- three, or beyond the count asked for, weighs 5%
                                     -- more. Relative, so it reads the same in any
                                     -- currency (V125).
                                     CASE
                                               WHEN item.target_quantity IS NULL
                                                 OR pack.by_piece
                                                 OR pack.by_the_kilogram
                                                   THEN 1
                                               ELSE 1 + 0.05 * GREATEST(
                                                   0,
                                                   need.packages - GREATEST(3, item.quantity)
                                               )
                                           END AS pack_weight,
                                     -- Dve ponude koje koštaju isto: bira se
                                     -- ona koju kupac zaista kupuje, po
                                     -- skeniranim računima. Stoji tek posle
                                     -- cene, jer plan ostaje najjeftiniji —
                                     -- navika ne sme da košta ni dinar. Bez
                                     -- ijednog računa lista je prazna i ovaj
                                     -- red ne razlikuje ništa.
                                     CASE
                                         WHEN product.product_family_id =
                                              ANY (:boughtFamilyIds)
                                             THEN 0
                                         ELSE 1
                                     END AS bought_rank,
                                     (
                                         SELECT typical.typical_price
                                         FROM app.retailer AS chain
                                         JOIN app.product_family_typical_price AS typical
                                           ON typical.market_id = chain.market_id
                                         WHERE chain.id = product.retailer_id
                                           AND typical.product_family_id = product.product_family_id
                                     ) AS typical_price
                            FROM (
                                SELECT DISTINCT requested_store.retailer_id
                                FROM app.store AS requested_store
                                WHERE requested_store.id IN (:storeIds)
                            ) AS chain
                            -- Only the items this half is for: an exact product,
                            -- a family, or a category without an intent. Joined
                            -- to every product first, a list of intents built
                            -- 900,000 rows here and threw all of them away
                            -- (0.95 s of a 3.9 s plan).
                            CROSS JOIN (
                                SELECT own_item.*
                                FROM app.shopping_list_item AS own_item
                                WHERE own_item.id IN (:itemIds)
                                  AND NOT (
                                      own_item.matching_rule = 'FLEXIBLE_CATEGORY'
                                      AND EXISTS (
                                          SELECT 1
                                          FROM app.shopping_intent AS own_intent
                                          WHERE own_intent.id = own_item.shopping_intent_id
                                            AND own_intent.active = TRUE
                                      )
                                  )
                                  -- A product or family not yet found has no
                                  -- offer; it was still tried against every
                                  -- product of every chain.
                                  AND (
                                      own_item.matching_rule = 'FLEXIBLE_CATEGORY'
                                      OR (own_item.matching_rule = 'EXACT_PRODUCT'
                                          AND own_item.matching_status IN ('AUTO_MATCHED', 'CONFIRMED'))
                                      OR (own_item.matching_rule = 'PRODUCT_FAMILY'
                                          AND own_item.matching_status = 'CONFIRMED')
                                  )
                            ) AS item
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
                            WHERE item.matching_rule =
                                  'FLEXIBLE_CATEGORY'
                              AND intent.id = item.shopping_intent_id
                              AND intent.active = TRUE
                        ) AS requested_intent ON TRUE
                            -- The chain's products that can answer the item,
                            -- each way by its own index; the conditions below
                            -- still decide. Read whole, the chain's 30,000
                            -- products were tried against every such item
                            -- (0.95 s of a 1.05 s plan, profil 31.10.2026).
                            CROSS JOIN LATERAL (
                                SELECT exact.id
                                FROM app.retailer_product AS exact
                                WHERE item.matching_rule = 'EXACT_PRODUCT'
                                  AND exact.canonical_product_id = item.matched_canonical_product_id
                                  AND exact.retailer_id = chain.retailer_id
                                UNION
                                SELECT same_family.id
                                FROM app.retailer_product AS same_family
                                WHERE item.matching_rule = 'EXACT_PRODUCT'
                                  AND same_family.retailer_id = chain.retailer_id
                                  AND same_family.product_family_id IN (
                                      SELECT member.family_id
                                      FROM app.product_family_member AS member
                                      WHERE member.canonical_product_id =
                                          item.matched_canonical_product_id
                                  )
                                UNION
                                SELECT same_barcode.id
                                FROM app.retailer_product AS same_barcode
                                WHERE item.matching_rule = 'EXACT_PRODUCT'
                                  AND item.barcode IS NOT NULL
                                  AND same_barcode.retailer_id = chain.retailer_id
                                  AND same_barcode.barcode = item.barcode
                                UNION
                                SELECT family_product.id
                                FROM app.retailer_product AS family_product
                                WHERE item.matching_rule = 'PRODUCT_FAMILY'
                                  AND family_product.product_family_id = item.matched_product_family_id
                                  AND family_product.retailer_id = chain.retailer_id
                                UNION
                                SELECT named.id
                                FROM app.retailer_product AS named
                                WHERE item.matching_rule = 'FLEXIBLE_CATEGORY'
                                  AND item.wanted_name_hint IS NOT NULL
                                  AND named.retailer_id = chain.retailer_id
                                  AND named.normalized_name ~ item.wanted_name_hint
                                UNION
                                SELECT any_product.id
                                FROM app.retailer_product AS any_product
                                WHERE item.matching_rule = 'FLEXIBLE_CATEGORY'
                                  AND item.wanted_name_pattern IS NOT NULL
                                  AND item.wanted_name_hint IS NULL
                                  AND any_product.retailer_id = chain.retailer_id
                                UNION
                                SELECT named.id
                                FROM app.retailer_product AS named
                                WHERE item.matching_rule = 'FLEXIBLE_CATEGORY'
                                  AND item.wanted_name_pattern IS NULL
                                  AND named.retailer_id = chain.retailer_id
                                  AND (named.normalized_name = item.flexible_category_normalized
                                       OR named.normalized_name LIKE
                                          item.flexible_category_normalized || ' %')
                                UNION
                                SELECT unnamed.id
                                FROM app.retailer_product AS unnamed
                                WHERE item.matching_rule = 'FLEXIBLE_CATEGORY'
                                  AND item.wanted_name_pattern IS NULL
                                  AND unnamed.retailer_id = chain.retailer_id
                                  AND unnamed.normalized_name IS NULL
                            ) AS found
                            -- Each found product and its canonical brand by their
                            -- keys. Joined freely, the planner hashed all 360,000
                            -- products and 124,000 canonical products for a few
                            -- thousand found (0.19 s of a 1.0 s plan, 13.11.2026).
                            CROSS JOIN LATERAL (
                                SELECT found_product.*
                                FROM app.retailer_product AS found_product
                                WHERE found_product.id = found.id
                                OFFSET 0
                            ) AS product
                            LEFT JOIN LATERAL (
                                SELECT found_canonical.*
                                FROM app.canonical_product AS found_canonical
                                WHERE found_canonical.id = product.canonical_product_id
                                OFFSET 0
                            ) AS canonical ON TRUE
                            CROSS JOIN LATERAL (
                                SELECT CASE WHEN counted.by_piece
                                            THEN product.package_count::NUMERIC
                                            WHEN counted.by_the_kilogram
                                            THEN 1000
                                            ELSE product.quantity_value
                                       END AS size,
                                       CASE WHEN counted.by_piece
                                            THEN 'piece'
                                            WHEN counted.by_the_kilogram
                                            THEN 'g'
                                            ELSE product.base_unit
                                       END AS unit,
                                       -- One bottle or can, for the usual size.
                                       CASE WHEN counted.by_piece
                                            THEN product.quantity_value
                                                 / product.package_count
                                            ELSE product.quantity_value
                                       END AS one_size,
                                       product.base_unit AS one_unit,
                                       counted.by_piece,
                                       counted.by_the_kilogram
                                FROM (
                                    SELECT COALESCE(
                                               item.required_base_unit = 'piece'
                                               AND product.base_unit IN ('g', 'ml')
                                               AND requested_intent.default_base_unit
                                                   IS DISTINCT FROM 'piece'
                                               AND product.name !~* '\\m(rinfuz|cca)\\M',
                                               FALSE
                                           ) AS by_piece,
                                           -- "jabuke 2kg" of apples sold loose by
                                           -- the kilogram: each kilogram is a
                                           -- pack (V90).
                                           CASE WHEN item.target_quantity IS NOT NULL
                                                 AND item.required_base_unit = 'g'
                                                 AND product.quantity_value IS NULL
                                                THEN app.sold_by_the_kilogram(product.id)
                                                -- With no amount, a kilogram of
                                                -- fruit or vegetables (V137).
                                                WHEN item.target_quantity IS NULL
                                                 AND item.required_base_unit IS NULL
                                                 AND requested_intent.weighed_out
                                                 AND product.quantity_value IS NULL
                                                THEN app.sold_by_the_kilogram(product.id)
                                                ELSE FALSE
                                           END AS by_the_kilogram
                                ) AS counted
                            ) pack
                            CROSS JOIN LATERAL (
                                SELECT CASE WHEN item.target_quantity IS NULL THEN item.quantity
                                    -- Loose goods are weighed out: "banane 1,5 kg"
                                    -- is 1,5 kg at the price of one (V125).
                                    WHEN pack.by_the_kilogram
                                    THEN ROUND(item.target_quantity * item.quantity / NULLIF(pack.size, 0), 3)
                                    ELSE CEIL(item.target_quantity * item.quantity / NULLIF(pack.size, 0))
                                END AS packages
                            ) need
                            WHERE item.id IN (:itemIds)
                              AND NOT (
                                  item.matching_rule = 'FLEXIBLE_CATEGORY'
                                  AND requested_intent.shopping_intent_id IS NOT NULL
                              )
                              -- Asked once, before any product is read: a list with
                              -- no such item skips this half. On a fresh copy the
                              -- planner read all 344,000 products first, to keep
                              -- none (0.5 s of a 0.9 s plan).
                              AND EXISTS (
                                  SELECT 1
                                  FROM app.shopping_list_item AS any_item
                                  WHERE any_item.id IN (:itemIds)
                                    AND NOT (
                                        any_item.matching_rule = 'FLEXIBLE_CATEGORY'
                                        AND EXISTS (
                                            SELECT 1
                                            FROM app.shopping_intent AS any_intent
                                            WHERE any_intent.id = any_item.shopping_intent_id
                                              AND any_intent.active = TRUE
                                        )
                                    )
                                    AND (
                                        any_item.matching_rule = 'FLEXIBLE_CATEGORY'
                                        OR (any_item.matching_rule = 'EXACT_PRODUCT'
                                            AND any_item.matching_status IN ('AUTO_MATCHED', 'CONFIRMED'))
                                        OR (any_item.matching_rule = 'PRODUCT_FAMILY'
                                            AND any_item.matching_status = 'CONFIRMED')
                                    )
                              )
                              AND (item.target_quantity IS NULL OR (
                                  pack.size > 0 AND pack.unit = item.required_base_unit
                                  -- Eggs come in cartons of 6, 10, 15 or 30: twelve
                                  -- from a shop with only cartons of ten are two
                                  -- cartons, not no price. Up to twice what was
                                  -- asked; the cheaper total still wins.
                                  -- Anything more than a quarter over the amount
                                  -- ("šećer 500 g" in a shop with only a kilogram,
                                  -- 2 × 3 kg of powder for 4,5 kg) comes after every
                                  -- pack that fits (oversize_rank), and the plan
                                  -- says so: the nearest pack, not "Nema cene"
                                  -- (test 1.11.).
                                  -- Nine boxes of discs for 4,5 kg of powder are
                                  -- weighed against what other shops ask (PlanRules).
                                  AND need.packages * pack.size <= item.target_quantity * item.quantity * 2
                              ))
                              AND (
                                  (
                                      item.matching_rule = 'EXACT_PRODUCT'
                                      AND item.matching_status IN (
                                          'AUTO_MATCHED',
                                          'CONFIRMED'
                                      )
                                      -- A case of twenty sharing the
                                      -- bottle's barcode is not one bottle (V77).
                                      AND NOT EXISTS (
                                          SELECT 1
                                          FROM app.retailer_product AS single_piece
                                          WHERE single_piece.product_family_id =
                                                product.product_family_id
                                            AND single_piece.package_count <
                                                product.package_count
                                      )
                                      AND (
                                          product.canonical_product_id =
                                              item.matched_canonical_product_id
                                          -- The same product under another
                                          -- chain's barcode.
                                          OR product.product_family_id IN (
                                              SELECT member.family_id
                                              FROM app.product_family_member
                                                  AS member
                                              WHERE member.canonical_product_id =
                                                  item.matched_canonical_product_id
                                          )
                                          OR (
                                              item.barcode IS NOT NULL
                                              AND product.barcode = item.barcode
                                          )
                                      )
                                  )
                                  OR
                                  (
                                      item.matching_rule = 'PRODUCT_FAMILY'
                                      AND item.matching_status = 'CONFIRMED'
                                      AND product.product_family_id =
                                          item.matched_product_family_id
                                      -- A case of twenty sharing the
                                      -- bottle's barcode is not one bottle (V77).
                                      AND NOT EXISTS (
                                          SELECT 1
                                          FROM app.retailer_product AS single_piece
                                          WHERE single_piece.product_family_id =
                                                product.product_family_id
                                            AND single_piece.package_count <
                                                product.package_count
                                      )
                                  )
                                  OR
                                  (
                                      item.matching_rule = 'FLEXIBLE_CATEGORY'
                                      AND (
                                          -- Asked per product, by its key. As a
                                          -- hashed list the planner gathered every
                                          -- typed product of every kind first
                                          -- (120,000 rows, 0.07 s, 13.11.2026);
                                          -- here a line has no active kind, so
                                          -- there is never one to find.
                                          (
                                              requested_intent.shopping_intent_id IS NOT NULL
                                              AND EXISTS (
                                                  SELECT 1
                                                  FROM app.retailer_product_type
                                                      AS assignment
                                                  JOIN app.shopping_intent_product_type
                                                      AS allowed_type
                                                    ON allowed_type.product_type_id =
                                                       assignment.product_type_id
                                                  WHERE assignment.retailer_product_id =
                                                        product.id
                                                    AND allowed_type.shopping_intent_id =
                                                        requested_intent.shopping_intent_id
                                                    AND allowed_type.enabled_by_default =
                                                        TRUE
                                                  OFFSET 0
                                              )
                                          )
                                          OR (
                                              requested_intent.shopping_intent_id
                                                  IS NULL
                                              AND CASE
                                                  -- The line's words, wherever in the
                                                  -- name and whatever the type:
                                                  -- "vlažne maramice" are "MARAMICE
                                                  -- VLAŽNE BABY" too (V140).
                                                  WHEN item.wanted_name_pattern IS NOT NULL
                                                      THEN product.normalized_name
                                                           ~ item.wanted_name_pattern
                                                  ELSE NOT EXISTS (
                                                      SELECT 1
                                                      FROM app.retailer_product_type
                                                          AS known_type
                                                      WHERE known_type.retailer_product_id =
                                                            product.id
                                                  )
                                                  AND (
                                                      COALESCE(
                                                          product.normalized_name,
                                                          LOWER(product.name)
                                                      ) = item.flexible_category_normalized
                                                      OR COALESCE(
                                                          product.normalized_name,
                                                          LOWER(product.name)
                                                      ) LIKE
                                                          item.flexible_category_normalized
                                                          || ' %'
                                                  )
                                              END
                                          )
                                      )
                                  )
                              )
                              AND (
                                  item.matching_rule <> 'FLEXIBLE_CATEGORY'
                                  OR (
                                      (requested_intent.required_name_pattern IS NULL
                                       OR product.normalized_name ~ requested_intent.required_name_pattern)
                                      AND
                                      (
                                          item.required_brand IS NULL
                                          OR LOWER(BTRIM(COALESCE(
                                              canonical.brand,
                                              product.brand,
                                              ''
                                          ))) = LOWER(BTRIM(
                                              item.required_brand
                                          ))
                                          -- One brand, several spellings:
                                          -- "Zaječarsko", "ZAJEČARSKO",
                                          -- "Zajecarsko".
                                          OR (
                                              app.product_match_brand_key(item.required_brand) <> ''
                                              AND app.product_match_brand_key(item.required_brand) IN (
                                                  app.product_match_brand_key(canonical.brand),
                                                  app.product_match_brand_key(product.brand)
                                              )
                                          )
                                      )
                                      AND (
                                          item.required_base_unit IS NULL
                                          OR pack.unit = item.required_base_unit
                                      )
                                      AND (
                                          item.min_package_quantity IS NULL
                                          OR pack.size >= item.min_package_quantity
                                      )
                                      AND (
                                          item.max_package_quantity IS NULL
                                          OR pack.size <= item.max_package_quantity
                                      )
                                  )
                              )
                        ),
                        -- Two text blocks: one string constant holds at most 64 KB.
                        """.concat("""
                        -- Products shoppers said twice in two days a shop lacks
                        -- (V121), read once instead of once per shop and product.
                        missing_in_store AS MATERIALIZED (
                            SELECT report.retailer_product_id, report.store_id
                            FROM app.product_report AS report
                            WHERE report.reason = 'NOT_IN_STORE'
                              AND report.store_id IN (:storeIds)
                              AND report.created_at >= (CAST(:asOfDate AS DATE) - 2)::TIMESTAMP AT TIME ZONE 'UTC'
                              AND report.created_at < (CAST(:asOfDate AS DATE) + 1)::TIMESTAMP AT TIME ZONE 'UTC'
                            GROUP BY report.retailer_product_id, report.store_id
                            HAVING COUNT(DISTINCT COALESCE(report.client_token_hash, report.id::TEXT)) >= 2
                        ),
                        -- A shop without a price list or reports of its own pays
                        -- what its chain's list for its format says, the same as
                        -- every other such shop of that format: twenty shops of
                        -- a few chains looked up the same prices twenty times.
                        -- One shop of each such group is priced; the others
                        -- take its offers.
                        requested_store AS MATERIALIZED (
                            SELECT shop.store_id,
                                   MIN(shop.store_id) OVER (PARTITION BY shop.price_key)
                                       AS pricing_store_id
                            FROM (
                                SELECT store.id AS store_id,
                                       CASE
                                           WHEN EXISTS (
                                               SELECT 1
                                               FROM app.store_price_format_mapping AS mapping
                                               WHERE mapping.retailer_id = store.retailer_id
                                                 AND mapping.store_external_code = store.external_code
                                                 AND mapping.active = TRUE
                                                 AND mapping.verification_status = 'VERIFIED'
                                           )
                                           OR EXISTS (
                                               SELECT 1
                                               FROM app.current_price_offer AS own_offer
                                               WHERE own_offer.store_id = store.id
                                           )
                                           OR EXISTS (
                                               SELECT 1
                                               FROM app.price_observation AS own_observation
                                               WHERE own_observation.store_id = store.id
                                           )
                                           OR EXISTS (
                                               SELECT 1
                                               FROM app.product_report AS report
                                               WHERE report.store_id = store.id
                                                 AND report.reason = 'NOT_IN_STORE'
                                           )
                                               THEN 'STORE:' || store.id
                                           ELSE 'FORMAT:' || store.retailer_id
                                               || ':' || LOWER(BTRIM(format.name))
                                               || ':' || LOWER(BTRIM(format.code))
                                       END AS price_key
                                FROM app.store AS store
                                JOIN app.store_format AS format
                                  ON format.id = store.store_format_id
                                WHERE store.id IN (:storeIds)
                                  AND (
                                      store.pricing_eligible = TRUE
                                      OR (:includeUnlocated AND store.location IS NULL)
                                  )
                            ) AS shop
                        ),
                        -- The shops priced, with what their price lists are
                        -- matched by.
                        pricing_store AS MATERIALIZED (
                            SELECT store.id AS store_id,
                                   store.retailer_id,
                                   LOWER(BTRIM(COALESCE(
                                       price_mapping.retailer_format_name,
                                       format.name
                                   ))) AS format_name_key,
                                   CASE
                                       WHEN price_mapping.id IS NULL
                                           THEN LOWER(BTRIM(format.code))
                                   END AS format_code_key
                            FROM requested_store
                            JOIN app.store AS store
                              ON store.id = requested_store.store_id
                            JOIN app.store_format AS format
                              ON format.id = store.store_format_id
                            LEFT JOIN app.store_price_format_mapping
                                AS price_mapping
                              ON price_mapping.retailer_id =
                                 store.retailer_id
                             AND price_mapping.store_external_code =
                                 store.external_code
                             AND price_mapping.active = TRUE
                             AND price_mapping.verification_status = 'VERIFIED'
                            WHERE requested_store.store_id =
                                  requested_store.pricing_store_id
                        ),
                        -- Whether an old observation could still price a
                        -- candidate: one whose list has no current offer of it.
                        -- Asked once per candidate, not again in every shop;
                        -- almost never true, and looking was 1.1 s of a 4.6 s
                        -- plan on the server.
                        -- The middle size of a line's packs, where neither
                        -- the line nor its kind says a size: "med" is a jar
                        -- and "rakija" a bottle, not the 15 g sachet or the
                        -- 0,04 l miniature that cost least (test 11.12.2026).
                        -- The lower middle of all the line's candidates in
                        -- the chains asked; PlanCandidateFinder.usualSizes
                        -- reads the same.
                        usual_size AS MATERIALIZED (
                            SELECT candidate.item_id,
                                   candidate.free_unit,
                                   PERCENTILE_DISC(0.5) WITHIN GROUP (ORDER BY candidate.free_size)
                                       AS middle_size
                            FROM candidate
                            WHERE candidate.free_size IS NOT NULL
                            GROUP BY candidate.item_id, candidate.free_unit
                        ),
                        candidate_row AS MATERIALIZED (
                            SELECT candidate.item_id,
                                   candidate.retailer_id,
                                   candidate.retailer_product_id,
                                   candidate.package_size,
                                   candidate.package_unit,
                                   candidate.packages,
                                   candidate.target_amount,
                                   candidate.kind_rank,
                                   candidate.uncommon_rank,
                                   candidate.wanted_rank,
                                   candidate.loose_rank,
                                   candidate.oversize_rank,
                                   -- A pack under a third of the middle size is
                                   -- the wrong size, as one the kind rules out.
                                   CASE
                                       WHEN candidate.free_size * 3 < (
                                           SELECT usual_size.middle_size
                                           FROM usual_size
                                           WHERE usual_size.item_id = candidate.item_id
                                             AND usual_size.free_unit = candidate.free_unit
                                       )
                                           THEN 2
                                       ELSE candidate.size_rank
                                   END AS size_rank,
                                   candidate.pack_weight,
                                   candidate.bought_rank,
                                   candidate.typical_price,
                                   -- [old prices from here]
                                   EXISTS (
                                       SELECT 1
                                       FROM app.price_observation AS loose
                                       CROSS JOIN LATERAL (
                                           SELECT CASE
                                                      WHEN loose.store_id IS NOT NULL
                                                          THEN 'STORE:' || loose.store_id::TEXT
                                                      WHEN NULLIF(BTRIM(
                                                          loose.retailer_format_name
                                                      ), '') IS NOT NULL
                                                          THEN 'STORE_FORMAT:' ||
                                                               LOWER(BTRIM(
                                                                   loose.retailer_format_name
                                                               ))
                                                      ELSE 'RETAILER'
                                                  END AS scope_key
                                       ) AS loose_scope
                                       -- Only one in its chain's newest list can price
                                       -- anything (V75). Without asking, IDEA's retired
                                       -- zone lists opened the search below for a
                                       -- quarter of the candidates, to find nothing.
                                       LEFT JOIN app.price_list_snapshot AS loose_list
                                         ON loose_list.retailer_id = candidate.retailer_id
                                        AND loose_list.scope_key = loose_scope.scope_key
                                       WHERE loose.retailer_product_id =
                                               candidate.retailer_product_id
                                         AND loose.price_date <= :asOfDate
                                         AND COALESCE(
                                             CASE
                                                 WHEN loose_list.latest_price_date > :asOfDate
                                                     THEN TRUE
                                                 ELSE loose_list.latest_price_date = loose.price_date
                                                      AND NOT loose_list.retired
                                             END,
                                             TRUE
                                         )
                                         AND NOT EXISTS (
                                             SELECT 1
                                             FROM app.current_price_offer
                                                 AS loose_current
                                             WHERE loose_current.retailer_product_id =
                                                   loose.retailer_product_id
                                               AND loose_current.price_date <=
                                                   :asOfDate
                                               AND loose_current.scope_key =
                                                   loose_scope.scope_key
                                         )
                                   )
                                   -- [old prices to here]
                                   AS has_loose_observation
                            FROM candidate
                            -- A variant the line names is a filter, not a hint:
                            -- "Nespresso kapsule" are no ground coffee, "Coca
                            -- Cola zero" no plain Cola (šesti test, 6.11.2026).
                            -- A product with another value is no choice, and so
                            -- is one whose kind must say it and does not (V160).
                            WHERE NOT EXISTS (
                                SELECT 1
                                FROM UNNEST(
                                    CAST(:variantItemIds AS BIGINT[]),
                                    CAST(:variantCodes AS TEXT[]),
                                    CAST(:variantValues AS TEXT[])
                                ) AS asked(item_id, attribute_code, text_value)
                                JOIN app.product_attribute_definition AS definition
                                  ON definition.code = asked.attribute_code
                                LEFT JOIN app.retailer_product_attribute AS said
                                  ON said.retailer_product_id = candidate.retailer_product_id
                                 AND said.attribute_definition_id = definition.id
                                WHERE asked.item_id = candidate.item_id
                                  AND (
                                      said.text_value IS DISTINCT FROM asked.text_value
                                      AND (
                                          said.retailer_product_id IS NOT NULL
                                          OR EXISTS (
                                              SELECT 1
                                              FROM app.retailer_product_type AS typed
                                              JOIN app.product_type_required_attribute AS required
                                                ON required.product_type_id = typed.product_type_id
                                               AND required.attribute_definition_id = definition.id
                                              WHERE typed.retailer_product_id =
                                                    candidate.retailer_product_id
                                          )
                                      )
                                  )
                            )
                        ),
                        -- Every price a candidate has in the newest lists, read
                        -- once per product. Looked up again for every shop of
                        -- the chain, the same offers were read 33,000 times for
                        -- 13,600 products (2.5 s of a 4.6 s plan on the server).
                        price_source AS MATERIALIZED (
                            -- [prices from here]
                            SELECT wanted.retailer_product_id,
                                   source.observed,
                                   source.source_store_id,
                                   source.scope_type,
                                   source.format_key,
                                   source.price_date,
                                   source.regular_price,
                                   source.discounted_price,
                                   source.effective_price,
                                   source.price_scope,
                                   source.source_priority,
                                   source.id
                            FROM (
                                SELECT candidate_row.retailer_product_id,
                                       MIN(candidate_row.retailer_id) AS retailer_id,
                                       BOOL_OR(candidate_row.has_loose_observation)
                                           AS has_loose_observation
                                FROM candidate_row
                                GROUP BY candidate_row.retailer_product_id
                            ) AS wanted
                            CROSS JOIN LATERAL (
                                SELECT FALSE AS observed,
                                       current_offer.store_id AS source_store_id,
                                       current_offer.scope_type,
                                       LOWER(BTRIM(
                                           current_offer.retailer_format_name
                                       )) AS format_key,
                                       current_offer.price_date,
                                       current_offer.regular_price,
                                       current_offer.discounted_price,
                                       -- A sale counts only while it lasts (V115).
                                       app.effective_price(
                                           current_offer.regular_price,
                                           current_offer.discounted_price,
                                           current_offer.discount_start,
                                           current_offer.discount_end,
                                           :asOfDate
                                       ) AS effective_price,
                                       current_offer.scope_type AS price_scope,
                                       0 AS source_priority,
                                       current_offer.id,
                                       current_offer.scope_key
                                FROM app.current_price_offer AS current_offer
                                WHERE current_offer.retailer_product_id =
                                        wanted.retailer_product_id
                                  AND current_offer.price_date <= :asOfDate
                                UNION ALL
                                SELECT TRUE AS observed,
                                       observation.store_id AS source_store_id,
                                       NULL AS scope_type,
                                       LOWER(NULLIF(BTRIM(
                                           observation.retailer_format_name
                                       ), '')) AS format_key,
                                       observation.price_date,
                                       observation.regular_price,
                                       observation.discounted_price,
                                       -- A sale counts only while it lasts (V115).
                                       app.effective_price(
                                           observation.regular_price,
                                           observation.discounted_price,
                                           observation.discount_start,
                                           observation.discount_end,
                                           :asOfDate
                                       ) AS effective_price,
                                       CASE
                                           WHEN observation.store_id IS NOT NULL
                                               THEN 'STORE'
                                           WHEN NULLIF(BTRIM(
                                               observation.retailer_format_name
                                           ), '') IS NOT NULL
                                               THEN 'STORE_FORMAT'
                                           ELSE 'RETAILER'
                                       END AS price_scope,
                                       1 AS source_priority,
                                       observation.id,
                                       observation_scope.scope_key
                                FROM app.price_observation AS observation
                                CROSS JOIN LATERAL (
                                    SELECT CASE
                                               WHEN observation.store_id IS NOT NULL
                                                   THEN 'STORE:' || observation.store_id::TEXT
                                               WHEN NULLIF(BTRIM(observation.retailer_format_name), '') IS NOT NULL
                                                   THEN 'STORE_FORMAT:' || LOWER(BTRIM(observation.retailer_format_name))
                                               ELSE 'RETAILER'
                                           END AS scope_key
                                ) AS observation_scope
                                -- Almost never: see candidate_row above.
                                WHERE wanted.has_loose_observation
                                  AND observation.retailer_product_id =
                                        wanted.retailer_product_id
                                  AND observation.price_date <= :asOfDate
                                  AND NOT EXISTS (
                                      SELECT 1
                                      FROM app.current_price_offer
                                          AS available_current
                                      WHERE available_current.retailer_product_id =
                                            observation.retailer_product_id
                                        AND available_current.price_date <=
                                            :asOfDate
                                        AND available_current.scope_key =
                                            observation_scope.scope_key
                                  )
                            ) AS source
                            -- Only a price in the chain's newest list: a dropped
                            -- product keeps its old price (V75). The same test as
                            -- app.in_latest_price_list, asked once for all offers:
                            -- inside each product's lookup the lists were read
                            -- again for every offer.
                            LEFT JOIN app.price_list_snapshot AS snapshot
                              ON snapshot.retailer_id = wanted.retailer_id
                             AND snapshot.scope_key = source.scope_key
                            WHERE source.effective_price > 0
                              AND COALESCE(
                                  CASE
                                      WHEN snapshot.latest_price_date > :asOfDate
                                          THEN TRUE
                                      ELSE snapshot.latest_price_date = source.price_date
                                           AND NOT snapshot.retired
                                  END,
                                  TRUE
                              )
                            -- [prices to here]
                        ),
                        -- Each shop's price of each candidate: its own price
                        -- first, then its format's, then the chain's; the
                        -- newest, a current offer before an old observation.
                        store_price AS MATERIALIZED (
                            SELECT DISTINCT ON (
                                       matched.store_id,
                                       matched.retailer_product_id
                                   )
                                   matched.*
                            FROM (
                                -- Sorted by, first (see best_offer below).
                                SELECT pricing_store.store_id,
                                       price_source.retailer_product_id,
                                       CASE
                                           WHEN price_source.source_store_id =
                                                pricing_store.store_id
                                               THEN 1
                                           WHEN (
                                                   (NOT price_source.observed
                                                    AND price_source.scope_type =
                                                        'STORE_FORMAT')
                                                   OR (price_source.observed
                                                       AND price_source.source_store_id IS NULL
                                                       AND price_source.format_key IS NOT NULL)
                                                )
                                            AND (
                                                price_source.format_key =
                                                    pricing_store.format_name_key
                                                OR price_source.format_key =
                                                    pricing_store.format_code_key
                                            )
                                               THEN 2
                                           ELSE 3
                                       END AS scope_priority,
                                       price_source.price_date,
                                       price_source.source_priority,
                                       price_source.id,
                                       price_source.observed,
                                       price_source.source_store_id,
                                       price_source.scope_type,
                                       price_source.format_key,
                                       price_source.regular_price,
                                       price_source.discounted_price,
                                       price_source.effective_price,
                                       price_source.price_scope
                                FROM price_source
                                JOIN (
                                    SELECT DISTINCT candidate_row.retailer_id,
                                           candidate_row.retailer_product_id
                                    FROM candidate_row
                                ) AS wanted
                                  ON wanted.retailer_product_id =
                                     price_source.retailer_product_id
                                JOIN pricing_store
                                  ON pricing_store.retailer_id = wanted.retailer_id
                                WHERE price_source.source_store_id =
                                          pricing_store.store_id
                                   OR (
                                       NOT price_source.observed
                                       AND (
                                           (price_source.scope_type = 'STORE_FORMAT'
                                            AND (
                                                price_source.format_key =
                                                    pricing_store.format_name_key
                                                OR price_source.format_key =
                                                    pricing_store.format_code_key
                                            ))
                                           OR price_source.scope_type = 'RETAILER'
                                       )
                                   )
                                   OR (
                                       price_source.observed
                                       AND price_source.source_store_id IS NULL
                                       AND (
                                           price_source.format_key IS NULL
                                           OR price_source.format_key =
                                               pricing_store.format_name_key
                                           OR price_source.format_key =
                                               pricing_store.format_code_key
                                       )
                                   )
                            ) AS matched
                            ORDER BY matched.store_id,
                                     matched.retailer_product_id,
                                     matched.scope_priority ASC,
                                     matched.price_date DESC,
                                     matched.source_priority ASC,
                                     matched.id DESC
                        ),
                        -- For each shop and item, the first candidate by the
                        -- item's ranks, then by what it costs.
                        best_offer AS MATERIALIZED (
                            SELECT DISTINCT ON (
                                       store_price.store_id,
                                       candidate_row.item_id
                                   )
                                   store_price.store_id,
                                   candidate_row.item_id,
                                   -- What it is sorted by comes first, the whole
                                   -- numbers before the prices. Behind the prices,
                                   -- each comparison among an item's fifty or so
                                   -- candidates read along the row to its ranks
                                   -- again: the sort took 40 ms of a 313 ms plan.
                                   candidate_row.wanted_rank,
                                   candidate_row.kind_rank,
                                   candidate_row.uncommon_rank,
                                   candidate_row.loose_rank,
                                   candidate_row.oversize_rank,
                                   candidate_row.size_rank,
                                   candidate_row.bought_rank,
                                   -- The usual kind in the usual size: a plan over
                                   -- several shops takes it before a cheaper
                                   -- 35 g sachet elsewhere, as one shop does.
                                   -- The word as the second or third in the name
                                   -- (wanted_rank 2) is still the thing: "DET
                                   -- PERSIL POW 4,5KG" is Persil as much as
                                   -- "PERSIL PRAŠAK 1,5KG". It only orders within
                                   -- a shop; across shops the price decides
                                   -- (proba 5.11.2026: 3 × 1,5 kg for 2.040 RSD
                                   -- beside 4,5 kg for 1.499 RSD).
                                   (CASE WHEN candidate_row.wanted_rank = 2 THEN 0 ELSE candidate_row.wanted_rank END
                                       + candidate_row.uncommon_rank + candidate_row.loose_rank
                                       + candidate_row.oversize_rank + candidate_row.size_rank = 0)
                                       AS usual_choice,
                                   candidate_row.retailer_product_id,
                                   store_price.effective_price * candidate_row.packages
                                       * candidate_row.pack_weight AS weighted_price,
                                   candidate_row.packages * candidate_row.package_size
                                       AS offered_amount,
                                   candidate_row.package_size,
                                   candidate_row.package_unit,
                                   candidate_row.packages,
                                   candidate_row.target_amount,
                                   store_price.price_date,
                                   store_price.regular_price,
                                   store_price.discounted_price,
                                   store_price.effective_price,
                                   store_price.price_scope
                            FROM candidate_row
                            JOIN store_price
                              ON store_price.retailer_product_id =
                                 candidate_row.retailer_product_id
                            WHERE NOT EXISTS (
                                      -- Kupci su u ovoj radnji javili da ga nema (V121).
                                      SELECT 1
                                      FROM missing_in_store
                                      WHERE missing_in_store.retailer_product_id =
                                            candidate_row.retailer_product_id
                                        AND missing_in_store.store_id =
                                            store_price.store_id
                                  )
                              -- Far below what other chains charge, the price
                              -- is most likely for one piece or one kilogram
                              -- of a bigger pack (V72). The product screen
                              -- shows it to be checked; a plan never counts
                              -- on it.
                              AND NOT app.price_needs_check(
                                  store_price.regular_price,
                                  store_price.discounted_price,
                                  candidate_row.typical_price
                              )
                            ORDER BY store_price.store_id,
                                     candidate_row.item_id,
                                     candidate_row.wanted_rank ASC,
                                     candidate_row.kind_rank ASC,
                                     candidate_row.uncommon_rank ASC,
                                     candidate_row.loose_rank ASC,
                                     candidate_row.oversize_rank ASC,
                                     candidate_row.size_rank ASC,
                                     store_price.effective_price * candidate_row.packages
                                         * candidate_row.pack_weight ASC,
                                     candidate_row.bought_rank ASC,
                                     candidate_row.packages * candidate_row.package_size ASC NULLS LAST,
                                     candidate_row.retailer_product_id ASC
                        ),
                        priced AS MATERIALIZED (
                        SELECT pricing_store.store_id,
                               item.created_at AS item_created_at,
                               item.id AS item_id,
                               item.name AS requested_name,
                               item.quantity AS requested_quantity,
                               item.matching_rule,
                               item.matching_status,
                               offer.retailer_product_id,
                               product.canonical_product_id,
                               product.name AS product_name,
                               COALESCE(
                                   canonical.brand,
                                   product.brand
                               ) AS product_brand,
                               product.barcode AS product_barcode,
                               offer.price_date,
                               offer.regular_price,
                               offer.discounted_price,
                               offer.effective_price,
                               ROUND(
                                   offer.effective_price * offer.packages,
                                   2
                               ) AS line_total,
                               offer.price_scope,
                               COALESCE(offer.usual_choice, TRUE) AS usual_choice,
                               COALESCE(offer.wanted_rank = 1, FALSE) AS wanted_missing,
                               offer.packages, offer.package_size, offer.package_unit,
                               -- In the shop's unit: "limun 3" weighed is 300 g (V156).
                               COALESCE(offer.target_amount, item.target_quantity * item.quantity) AS target_amount,
                               offer.packages * offer.package_size AS supplied_amount,
                               offer.packages * offer.package_size
                                   - COALESCE(offer.target_amount, item.target_quantity * item.quantity) AS extra_amount,
                               ROUND(offer.effective_price / NULLIF(offer.package_size, 0) *
                                   CASE WHEN offer.package_unit IN ('g','ml') THEN 1000 ELSE 1 END, 2) AS unit_price
                        FROM pricing_store
                        CROSS JOIN app.shopping_list_item AS item
                        LEFT JOIN best_offer AS offer
                          ON offer.store_id = pricing_store.store_id
                         AND offer.item_id = item.id
                        LEFT JOIN app.retailer_product AS product
                          ON product.id = offer.retailer_product_id
                        LEFT JOIN app.canonical_product AS canonical
                          ON canonical.id = product.canonical_product_id
                        WHERE item.id IN (:itemIds)
                        )
                        SELECT store.id AS store_id,
                               retailer.code AS retailer_code,
                               retailer.name AS retailer_name,
                               format.code AS store_format_code,
                               format.name AS store_format_name,
                               store.name AS store_name,
                               store.address,
                               -- A city that is only the country ("Srbija" for every IDEA,
                               -- whose locator gives none) says nothing (test 11.12.2026).
                               NULLIF(BTRIM(store.city), (SELECT store_market.name FROM app.market AS store_market
                                                           WHERE store_market.id = retailer.market_id)) AS city,
                               ST_Y(store.location::geometry) AS latitude,
                               ST_X(store.location::geometry) AS longitude,
                               priced.item_id,
                               priced.requested_name,
                               priced.requested_quantity,
                               priced.matching_rule,
                               priced.matching_status,
                               priced.retailer_product_id,
                               priced.canonical_product_id,
                               priced.product_name,
                               priced.product_brand,
                               priced.product_barcode,
                               priced.price_date,
                               priced.regular_price,
                               priced.discounted_price,
                               priced.effective_price,
                               priced.line_total,
                               priced.price_scope,
                               priced.usual_choice,
                               priced.wanted_missing,
                               priced.packages, priced.package_size, priced.package_unit,
                               priced.target_amount,
                               priced.supplied_amount,
                               priced.extra_amount,
                               priced.unit_price
                        FROM requested_store
                        JOIN priced
                          ON priced.store_id = requested_store.pricing_store_id
                        JOIN app.store AS store
                          ON store.id = requested_store.store_id
                        JOIN app.retailer AS retailer
                          ON retailer.id = store.retailer_id
                        JOIN app.store_format AS format
                          ON format.id = store.store_format_id
                        ORDER BY store.id ASC,
                                 priced.item_created_at ASC,
                                 priced.item_id ASC
                        """);

    /**
     * {@link #OFFERS_SQL} with the two things that depend only on a product
     * and the day read from the tables V172 builds after each import: whether
     * an old price of the product can still count, and every price it has in
     * the newest lists. The rest, every rank and condition of a line, is the
     * same text. {@link PlanFacts} says when the tables are fresh.
     */
    static final String OFFERS_FROM_FACTS_SQL = swap(swap(OFFERS_SQL,
            "-- [old prices from here]", "-- [old prices to here]", """
                                   EXISTS (
                                       SELECT 1
                                       FROM app.plan_loose_product AS loose
                                       WHERE loose.retailer_product_id =
                                             candidate.retailer_product_id
                                   )
            """),
            "-- [prices from here]", "-- [prices to here]", """
                            SELECT price.retailer_product_id,
                                   price.observed,
                                   price.source_store_id,
                                   price.scope_type,
                                   price.format_key,
                                   price.price_date,
                                   price.regular_price,
                                   price.discounted_price,
                                   price.effective_price,
                                   price.price_scope,
                                   price.source_priority,
                                   price.id
                            FROM (
                                SELECT DISTINCT candidate_row.retailer_product_id
                                FROM candidate_row
                            ) AS wanted
                            -- Each product's rows by the index, as before: joined
                            -- freely, the planner may read the whole table.
                            CROSS JOIN LATERAL (
                                SELECT own_price.*
                                FROM app.plan_price_source AS own_price
                                WHERE own_price.retailer_product_id = wanted.retailer_product_id
                                OFFSET 0
                            ) AS price
            """);

    /** {@code sql} from the first mark, included, to the second, left out. */
    static String between(String sql, String from, String to) {
        int start = sql.indexOf(from);
        int end = to == null ? sql.length() : sql.indexOf(to, start);
        if (start < 0 || end < start || sql.indexOf(from, start + 1) >= 0) {
            throw new IllegalStateException("The plan's query lost its mark " + from);
        }
        return sql.substring(start, end);
    }

    /** A CTE list's text without the comma after its last CTE. */
    private static String lastCte(String ctes) {
        String text = ctes.stripTrailing();
        if (!text.endsWith("),")) {
            throw new IllegalStateException("The plan's query lost the end of a CTE");
        }
        return text.substring(0, text.length() - 1);
    }

    private static final String CANDIDATE_ROW_END = "-- Every price a candidate has in the newest lists";

    /**
     * The first half of {@link #OFFERS_FROM_FACTS_SQL}, the same text, in one
     * statement: every candidate of every line with its ranks, the shops
     * priced, the products shoppers said a shop lacks, and which shop prices
     * which. The shop's price and the line's best offer are then picked in
     * Java ({@link PlanOfferChooser}). The shops are worked out once, as in
     * the query, and handed to the answer ({@link #CHOSEN_OFFERS_SQL}).
     */
    static final String CANDIDATES_FROM_FACTS_SQL = lastCte(
            OFFERS_FROM_FACTS_SQL.substring(0, OFFERS_FROM_FACTS_SQL.indexOf(CANDIDATE_ROW_END))) + """

                        SELECT 'CANDIDATE' AS kind,
                               candidate_row.item_id,
                               candidate_row.retailer_id,
                               candidate_row.retailer_product_id,
                               candidate_row.package_size,
                               candidate_row.package_unit,
                               candidate_row.packages,
                               candidate_row.target_amount,
                               candidate_row.kind_rank,
                               candidate_row.uncommon_rank,
                               candidate_row.wanted_rank,
                               candidate_row.loose_rank,
                               candidate_row.oversize_rank,
                               candidate_row.size_rank,
                               candidate_row.pack_weight,
                               candidate_row.bought_rank,
                               candidate_row.typical_price,
                               NULL::BIGINT AS store_id,
                               NULL::BIGINT AS pricing_store_id,
                               NULL::TEXT AS format_name_key,
                               NULL::TEXT AS format_code_key
                        FROM candidate_row
                        UNION ALL
                        SELECT 'SHOP', NULL, pricing_store.retailer_id, NULL, NULL, NULL, NULL, NULL,
                               NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL,
                               pricing_store.store_id, NULL,
                               pricing_store.format_name_key, pricing_store.format_code_key
                        FROM pricing_store
                        UNION ALL
                        SELECT 'MISSING', NULL, NULL, missing_in_store.retailer_product_id, NULL, NULL, NULL, NULL,
                               NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL,
                               missing_in_store.store_id, NULL, NULL, NULL
                        FROM missing_in_store
                        UNION ALL
                        SELECT 'REQUESTED', NULL, NULL, NULL, NULL, NULL, NULL, NULL,
                               NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL,
                               requested_store.store_id, requested_store.pricing_store_id, NULL, NULL
                        FROM requested_store
                        """;

    /**
     * The shops priced, the products shoppers said a shop lacks, and which
     * shop prices which, from the same text as {@link #CANDIDATES_FROM_FACTS_SQL},
     * for candidates found in Java ({@link PlanCandidateFinder}). The
     * candidates' CTEs are there but not read, so not run.
     */
    static final String SHOPS_FROM_FACTS_SQL = CANDIDATES_FROM_FACTS_SQL.substring(
            0, CANDIDATES_FROM_FACTS_SQL.indexOf("SELECT 'CANDIDATE' AS kind,")) + """
                        SELECT 'SHOP' AS kind,
                               pricing_store.retailer_id,
                               NULL::BIGINT AS retailer_product_id,
                               pricing_store.store_id,
                               NULL::BIGINT AS pricing_store_id,
                               pricing_store.format_name_key,
                               pricing_store.format_code_key
                        FROM pricing_store
                        UNION ALL
                        SELECT 'MISSING', NULL, missing_in_store.retailer_product_id,
                               missing_in_store.store_id, NULL, NULL, NULL
                        FROM missing_in_store
                        UNION ALL
                        SELECT 'REQUESTED', NULL, NULL,
                               requested_store.store_id, requested_store.pricing_store_id, NULL, NULL
                        FROM requested_store
                        """;

    /**
     * The second half of the offer query, the same text, over the shops and
     * the offers chosen in Java: every line in every shop, with or without
     * an offer, in the same columns, sums and order.
     */
    static final String CHOSEN_OFFERS_SQL = """
                        WITH requested_store AS MATERIALIZED (
                            SELECT *
                            FROM UNNEST(
                                CAST(:requestedStoreIds AS BIGINT[]),
                                CAST(:requestedPricingIds AS BIGINT[])
                            ) AS requested(store_id, pricing_store_id)
                        ),
                        pricing_store AS MATERIALIZED (
                            SELECT *
                            FROM UNNEST(CAST(:pricingStoreIds AS BIGINT[])) AS priced_shop(store_id)
                        ),
                        best_offer AS MATERIALIZED (
                            SELECT *
                            FROM UNNEST(
                                CAST(:chosenStoreIds AS BIGINT[]),
                                CAST(:chosenItemIds AS BIGINT[]),
                                CAST(:chosenProductIds AS BIGINT[]),
                                CAST(:chosenUsual AS BOOLEAN[]),
                                CAST(:chosenWantedRanks AS INTEGER[]),
                                CAST(:chosenPriceDates AS DATE[]),
                                CAST(:chosenRegular AS NUMERIC[]),
                                CAST(:chosenDiscounted AS NUMERIC[]),
                                CAST(:chosenEffective AS NUMERIC[]),
                                CAST(:chosenScopes AS TEXT[]),
                                CAST(:chosenPackages AS NUMERIC[]),
                                CAST(:chosenPackageSizes AS NUMERIC[]),
                                CAST(:chosenPackageUnits AS TEXT[]),
                                CAST(:chosenTargets AS NUMERIC[])
                            ) AS chosen(
                                store_id, item_id, retailer_product_id, usual_choice, wanted_rank,
                                price_date, regular_price, discounted_price, effective_price,
                                price_scope, packages, package_size, package_unit, target_amount
                            )
                        ),
                        """ + between(OFFERS_SQL, "priced AS MATERIALIZED (", null);

    /** {@code sql} with what lies between the two marks, both included, replaced. */
    static String swap(String sql, String from, String to, String replacement) {
        int start = sql.indexOf(from);
        int end = sql.indexOf(to);
        if (start < 0 || end < start
                || sql.indexOf(from, start + 1) >= 0 || sql.indexOf(to, end + 1) >= 0) {
            throw new IllegalStateException("The plan's query lost its mark " + from);
        }
        return sql.substring(0, start) + replacement.strip() + sql.substring(end + to.length());
    }


    private static final RowMapper<StoreItemOffer> ROW_MAPPER =
            (resultSet, rowNumber) -> new StoreItemOffer(
                    resultSet.getLong("store_id"),
                    resultSet.getString("retailer_code"),
                    resultSet.getString("retailer_name"),
                    resultSet.getString("store_format_code"),
                    resultSet.getString("store_format_name"),
                    resultSet.getString("store_name"),
                    resultSet.getString("address"),
                    resultSet.getString("city"),
                    resultSet.getDouble("latitude"),
                    resultSet.getDouble("longitude"),
                    resultSet.getLong("item_id"),
                    resultSet.getString("requested_name"),
                    resultSet.getBigDecimal("requested_quantity"),
                    ShoppingItemRule.valueOf(
                            resultSet.getString("matching_rule")
                    ),
                    ShoppingItemMatchingStatus.valueOf(
                            resultSet.getString("matching_status")
                    ),
                    resultSet.getObject(
                            "retailer_product_id",
                            Long.class
                    ),
                    resultSet.getObject(
                            "canonical_product_id",
                            Long.class
                    ),
                    resultSet.getString("product_name"),
                    resultSet.getString("product_brand"),
                    resultSet.getString("product_barcode"),
                    resultSet.getObject("price_date", LocalDate.class),
                    resultSet.getBigDecimal("regular_price"),
                    resultSet.getBigDecimal("discounted_price"),
                    resultSet.getBigDecimal("effective_price"),
                    resultSet.getBigDecimal("line_total"),
                    resultSet.getString("price_scope"),
                    new PurchaseQuantity(resultSet.getBigDecimal("packages"),
                            resultSet.getBigDecimal("package_size"), resultSet.getString("package_unit"),
                            resultSet.getBigDecimal("target_amount"), resultSet.getBigDecimal("supplied_amount"),
                            resultSet.getBigDecimal("extra_amount"), resultSet.getBigDecimal("unit_price")),
                    resultSet.getBoolean("usual_choice"),
                    resultSet.getBoolean("wanted_missing")
            );

    private final JdbcClient jdbcClient;
    private final CatalogMemo memo;
    private final KindTaxonomy kinds;
    private final MarketRepository markets;
    private final ProductNameNormalizer normalizer;
    private final PlanFacts planFacts;
    private final PlanPriceCatalog priceCatalog;
    private final CatalogMode catalogMode;
    private final boolean checkCandidates;
    // One comparison at a time, beside the plans; more are dropped, not queued.
    private final ThreadPoolExecutor shadow = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(2), runnable -> {
                Thread thread = new Thread(runnable, "plan-catalog-shadow");
                thread.setDaemon(true);
                return thread;
            });

    private static final Logger log = LoggerFactory.getLogger(StoreShoppingOfferRepository.class);

    /**
     * Who picks each shop's price and each line's best offer while the price
     * tables are fresh (V172): {@code off} the offer query, as before;
     * {@code shadow} the query, and the price catalog in memory beside it,
     * whose answer is only compared and logged; {@code on} the catalog.
     * Until its catalog is loaded, and whenever the tables are stale, the
     * query answers.
     */
    enum CatalogMode {
        OFF, SHADOW, ON;

        static CatalogMode of(String value) {
            return valueOf(value.trim().toUpperCase(java.util.Locale.ROOT));
        }
    }

    public StoreShoppingOfferRepository(
            JdbcClient jdbcClient,
            CatalogMemo memo,
            KindTaxonomy kinds,
            MarketRepository markets,
            ProductNameNormalizer normalizer,
            PlanFacts planFacts,
            PlanPriceCatalog priceCatalog,
            @Value("${plan-catalog.mode:off}") String catalogMode,
            @Value("${plan-catalog.check-candidates:false}") boolean checkCandidates
    ) {
        this.jdbcClient = jdbcClient;
        this.memo = memo;
        this.kinds = kinds;
        this.markets = markets;
        this.normalizer = normalizer;
        this.planFacts = planFacts;
        this.priceCatalog = priceCatalog;
        this.catalogMode = CatalogMode.of(catalogMode);
        this.checkCandidates = checkCandidates;
    }

    /**
     * A line of the list as the offer query sees it. {@code spec} is the
     * row without what only names or orders it, so two lines that ask the
     * same, in this list or anyone's, are priced once.
     */
    /**
     * @param variantWords what a flexible line says beyond its kind, its
     *                     brand included: where its variant is named (V160)
     */
    record PlanItem(Long id, String name, String spec, String variantWords) {
    }

    private List<PlanItem> planItems(Long listId) {
        return jdbcClient.sql("""
                        SELECT item.id,
                               item.name,
                               md5((to_jsonb(item) - ARRAY[
                                   'id', 'shopping_list_id', 'name', 'raw_input',
                                   'created_at', 'updated_at',
                                   'matching_decision_id', 'matching_score',
                                   'matching_algorithm_version', 'flexible_category'
                               ])::TEXT) AS spec,
                               -- The words as the line says them: the normalized
                               -- category is the kind's alias alone, "coca cola"
                               -- for "Coca Cola zero".
                               CASE WHEN item.matching_rule = 'FLEXIBLE_CATEGORY'
                                    THEN CONCAT_WS(' ', item.required_brand,
                                                   COALESCE(item.flexible_category,
                                                            item.flexible_category_normalized))
                               END AS variant_words
                        FROM app.shopping_list_item AS item
                        WHERE item.shopping_list_id = :listId
                        ORDER BY item.created_at, item.id
                        """)
                .param("listId", listId)
                // The spec leaves the shown category out, so the variant words
                // are part of it: "coca cola" and "coca cola zero" differ.
                .query((resultSet, rowNumber) -> new PlanItem(
                        resultSet.getLong("id"),
                        resultSet.getString("name"),
                        resultSet.getString("spec") + "|" + Objects.toString(resultSet.getString("variant_words"), ""),
                        resultSet.getString("variant_words")))
                .list();
    }

    /**
     * Proizvodi koje je vlasnik ovog spiska već kupovao, po skeniranim
     * računima. Vraća se kao niz u parametru umesto kao podupit u sortiranju:
     * upit koji se izvršava za svakog kandidata u svakoj prodavnici je ono što
     * je preporuku i usporavalo. Prazan niz ne menja nijedan redosled.
     */
    private Long[] boughtFamilyIds(Long listId) {
        return jdbcClient.sql("""
                        SELECT DISTINCT item.product_family_id
                        FROM app.receipt_item AS item
                        JOIN app.receipt AS receipt
                          ON receipt.id = item.receipt_id
                        JOIN app.shopping_list AS list
                          ON list.account_id = receipt.account_id
                        WHERE list.id = :listId
                          AND item.product_family_id IS NOT NULL
                        """)
                .param("listId", listId)
                .query(Long.class)
                .list()
                .toArray(Long[]::new);
    }

    public List<StoreItemOffer> findOffers(
            Long listId,
            List<Long> storeIds,
            LocalDate asOfDate
    ) {
        return findOffers(listId, storeIds, asOfDate, false);
    }

    /**
     * @param includeUnlocated also prices the published lists whose shop we
     *                         cannot place, so one pass answers both.
     */
    public List<StoreItemOffer> findOffers(
            Long listId,
            List<Long> storeIds,
            LocalDate asOfDate,
            boolean includeUnlocated
    ) {
        if (storeIds == null || storeIds.isEmpty()) {
            return List.of();
        }

        // The same list in the same shops on the same day is priced once:
        // opening the plan again, on foot and then by car, or from a step
        // away, asks nothing (k6, 3.11.2026). The shops stand for the place;
        // no coordinates are kept.
        Long[] bought = boughtFamilyIds(listId);
        List<PlanItem> items = planItems(listId);
        if (items.isEmpty()) {
            return List.of();
        }
        List<Long> shops = storeIds.stream().sorted().toList();
        List<Object> key = java.util.Arrays.asList(
                "planOffers", listId, items, shops, asOfDate, includeUnlocated, List.of(bought));
        return memo.rememberOffers(key, () -> List.copyOf(
                offersByItem(items, shops, asOfDate, includeUnlocated, bought,
                        markets.forShoppingList(listId))));
    }

    /**
     * Each item's offers in these shops are kept on their own, so a list
     * opened for the first time asks only for the lines nobody nearby asked
     * for in the last minutes, and "mleko 1 l" is priced once for everyone.
     * Nothing in the query ties one line to another.
     */
    private List<StoreItemOffer> offersByItem(
            List<PlanItem> items,
            List<Long> shops,
            LocalDate asOfDate,
            boolean includeUnlocated,
            Long[] bought,
            Market market
    ) {
        long generation = memo.offersGeneration();
        Map<String, List<StoreItemOffer>> bySpec = new HashMap<>();
        Map<String, Long> askedFor = new LinkedHashMap<>();
        Map<Long, List<VariantWord>> variants = new HashMap<>();
        for (PlanItem item : items) {
            if (bySpec.containsKey(item.spec()) || askedFor.containsKey(item.spec())) {
                continue;
            }
            List<StoreItemOffer> kept = memo.keptOffers(
                    itemKey(item.spec(), shops, asOfDate, includeUnlocated, bought));
            if (kept != null) {
                bySpec.put(item.spec(), kept);
            } else {
                askedFor.put(item.spec(), item.id());
                List<VariantWord> named = variantsNamed(market, item.variantWords());
                if (!named.isEmpty()) {
                    variants.put(item.id(), named);
                }
            }
        }
        if (!askedFor.isEmpty()) {
            Map<Long, List<StoreItemOffer>> byItem = new HashMap<>();
            for (StoreItemOffer offer : queryOffers(
                    List.copyOf(askedFor.values()), shops, asOfDate, includeUnlocated, bought, variants)) {
                byItem.computeIfAbsent(offer.itemId(), ignored -> new ArrayList<>()).add(offer);
            }
            askedFor.forEach((spec, itemId) -> {
                List<StoreItemOffer> offers = List.copyOf(byItem.getOrDefault(itemId, List.of()));
                bySpec.put(spec, offers);
                memo.keepOffers(itemKey(spec, shops, asOfDate, includeUnlocated, bought), offers, generation);
            });
        }

        // As the query sorted them: by shop, then the list's own order.
        List<StoreItemOffer> offers = new ArrayList<>();
        Map<Long, Integer> position = new HashMap<>();
        for (int index = 0; index < items.size(); index++) {
            PlanItem item = items.get(index);
            position.put(item.id(), index);
            for (StoreItemOffer offer : bySpec.get(item.spec())) {
                offers.add(offer.itemId().equals(item.id()) ? offer : offer.forItem(item.id(), item.name()));
            }
        }
        offers.sort(Comparator.comparing(StoreItemOffer::storeId)
                .thenComparing(offer -> position.get(offer.itemId())));
        return offers;
    }

    /**
     * The variants a line names ("kapsule", "zero", "orasi"), by the one
     * dictionary of them (KindTaxonomy, V155). A product that has another
     * value of such an attribute, or whose kind must say it and does not,
     * is no choice for the line, not a substitute (V160).
     */
    private List<VariantWord> variantsNamed(Market market, String words) {
        if (words == null || words.isBlank()) {
            return List.of();
        }
        return kinds.variantsIn(market, normalizer.normalize(words));
    }

    private static List<Object> itemKey(
            String spec, List<Long> shops, LocalDate asOfDate, boolean includeUnlocated, Long[] bought) {
        return java.util.Arrays.asList(
                "itemOffers", spec, shops, asOfDate, includeUnlocated, List.of(bought));
    }

    private List<StoreItemOffer> queryOffers(
            List<Long> itemIds,
            List<Long> storeIds,
            LocalDate asOfDate,
            boolean includeUnlocated,
            Long[] boughtFamilyIds,
            Map<Long, List<VariantWord>> variants
    ) {
        Map<String, Object> params = offerParams(
                itemIds, storeIds, asOfDate, includeUnlocated, boughtFamilyIds, variants);
        if (checkCandidates) {
            String difference = candidateDifference(params, PlanProducts.load(jdbcClient));
            if (difference != null) {
                throw new IllegalStateException("Plan candidates differ: " + difference);
            }
        }

        PlanFacts.Stamp stamp = planFacts.freshStamp(asOfDate);
        PlanPriceCatalog.Snapshot catalog = stamp != null && catalogMode != CatalogMode.OFF
                ? priceCatalog.snapshotFor(stamp) : null;
        if (catalog != null && catalogMode == CatalogMode.ON) {
            try {
                return offersFromCatalog(params, catalog);
            } catch (RuntimeException failure) {
                log.error("Plan offers from the price catalog failed, the query answers", failure);
            }
        }
        long started = System.nanoTime();
        List<StoreItemOffer> offers = jdbcClient.sql(stamp != null ? OFFERS_FROM_FACTS_SQL : OFFERS_SQL)
                .params(params)
                .query(ROW_MAPPER)
                .list();
        if (catalog != null && catalogMode == CatalogMode.SHADOW) {
            compareInShadow(params, catalog, offers, (System.nanoTime() - started) / 1_000_000);
        }
        return offers;
    }

    private static Map<String, Object> offerParams(
            List<Long> itemIds,
            List<Long> storeIds,
            LocalDate asOfDate,
            boolean includeUnlocated,
            Long[] boughtFamilyIds,
            Map<Long, List<VariantWord>> variants
    ) {
        List<Long> variantItemIds = new ArrayList<>();
        List<String> variantCodes = new ArrayList<>();
        List<String> variantValues = new ArrayList<>();
        variants.forEach((itemId, named) -> named.forEach(variant -> {
            variantItemIds.add(itemId);
            variantCodes.add(variant.attributeCode());
            variantValues.add(variant.value());
        }));
        Map<String, Object> params = new HashMap<>();
        params.put("asOfDate", asOfDate);
        params.put("itemIds", itemIds);
        params.put("storeIds", storeIds);
        params.put("includeUnlocated", includeUnlocated);
        params.put("boughtFamilyIds", boughtFamilyIds);
        params.put("variantItemIds", variantItemIds.toArray(Long[]::new));
        params.put("variantCodes", variantCodes.toArray(String[]::new));
        params.put("variantValues", variantValues.toArray(String[]::new));
        return params;
    }

    /** The query's offers and the catalog's, for the same lines in the same shops. */
    record BothWays(List<StoreItemOffer> fromQuery, List<StoreItemOffer> fromCatalog) {
    }

    /**
     * Prices a whole list both ways, past the memory of offers: for the
     * tests and for comparing on a copy of the database. The tables must be
     * fresh for the day; the catalog is loaded from them now.
     */
    BothWays bothWays(Long listId, List<Long> storeIds, LocalDate asOfDate, boolean includeUnlocated) {
        if (planFacts.freshStamp(asOfDate) == null) {
            throw new IllegalStateException("The plan's price tables are not fresh for " + asOfDate);
        }
        Market market = markets.forShoppingList(listId);
        List<PlanItem> items = planItems(listId);
        Map<Long, List<VariantWord>> variants = new HashMap<>();
        for (PlanItem item : items) {
            List<VariantWord> named = variantsNamed(market, item.variantWords());
            if (!named.isEmpty()) {
                variants.put(item.id(), named);
            }
        }
        Map<String, Object> params = offerParams(
                items.stream().map(PlanItem::id).toList(), storeIds.stream().sorted().toList(),
                asOfDate, includeUnlocated, boughtFamilyIds(listId), variants);
        List<StoreItemOffer> fromQuery = jdbcClient.sql(OFFERS_FROM_FACTS_SQL)
                .params(params)
                .query(ROW_MAPPER)
                .list();
        return new BothWays(fromQuery, offersFromCatalog(params, priceCatalog.load()));
    }

    /**
     * The same offers, with each shop's price and each line's best offer
     * picked in Java from the price catalog: candidates and shops from the
     * same text of the query, the answer's columns from its last part.
     */
    List<StoreItemOffer> offersFromCatalog(Map<String, Object> params, PlanPriceCatalog.Snapshot catalog) {
        long started = System.nanoTime();
        List<PlanOfferChooser.Candidate> candidates = new ArrayList<>();
        List<PlanOfferChooser.PricingStore> stores = new ArrayList<>();
        Set<PlanOfferChooser.Missing> missing = new java.util.HashSet<>();
        List<Long> requestedStoreIds = new ArrayList<>();
        List<Long> requestedPricingIds = new ArrayList<>();
        boolean inJava = catalog.products() != null;
        jdbcClient.sql(inJava ? SHOPS_FROM_FACTS_SQL : CANDIDATES_FROM_FACTS_SQL)
                .params(params)
                .query(resultSet -> {
                    switch (resultSet.getString("kind")) {
                        case "CANDIDATE" -> candidates.add(candidate(resultSet));
                        case "SHOP" -> stores.add(new PlanOfferChooser.PricingStore(
                                resultSet.getLong("store_id"),
                                resultSet.getLong("retailer_id"),
                                resultSet.getString("format_name_key"),
                                resultSet.getString("format_code_key")));
                        case "MISSING" -> missing.add(new PlanOfferChooser.Missing(
                                resultSet.getLong("store_id"),
                                resultSet.getLong("retailer_product_id")));
                        default -> {
                            requestedStoreIds.add(resultSet.getLong("store_id"));
                            requestedPricingIds.add(resultSet.getLong("pricing_store_id"));
                        }
                    }
                });
        if (inJava) {
            candidates.addAll(candidatesInJava(params, catalog.products()));
        }
        long shopsAt = System.nanoTime();
        List<PlanOfferChooser.Chosen> chosen = PlanOfferChooser.choose(candidates, stores, missing, catalog);
        long chosenAt = System.nanoTime();

        Map<String, Object> answer = new HashMap<>(params);
        answer.put("requestedStoreIds", requestedStoreIds.toArray(Long[]::new));
        answer.put("requestedPricingIds", requestedPricingIds.toArray(Long[]::new));
        answer.put("pricingStoreIds", stores.stream().map(PlanOfferChooser.PricingStore::storeId).toArray(Long[]::new));
        answer.put("chosenStoreIds", column(chosen, PlanOfferChooser.Chosen::storeId, Long[]::new));
        answer.put("chosenItemIds", column(chosen, offer -> offer.candidate().itemId(), Long[]::new));
        answer.put("chosenProductIds", column(chosen, offer -> offer.candidate().retailerProductId(), Long[]::new));
        answer.put("chosenUsual", column(chosen, PlanOfferChooser.Chosen::usualChoice, Boolean[]::new));
        answer.put("chosenWantedRanks", column(chosen, offer -> offer.candidate().wantedRank(), Integer[]::new));
        answer.put("chosenPriceDates", column(chosen, offer -> offer.price().priceDate().toString(), String[]::new));
        answer.put("chosenRegular", column(chosen, offer -> text(offer.price().regularPrice()), String[]::new));
        answer.put("chosenDiscounted", column(chosen, offer -> text(offer.price().discountedPrice()), String[]::new));
        answer.put("chosenEffective", column(chosen, offer -> text(offer.price().effectivePrice()), String[]::new));
        answer.put("chosenScopes", column(chosen, offer -> offer.price().priceScope(), String[]::new));
        answer.put("chosenPackages", column(chosen, offer -> text(offer.candidate().packages()), String[]::new));
        answer.put("chosenPackageSizes", column(chosen, offer -> text(offer.candidate().packageSize()), String[]::new));
        answer.put("chosenPackageUnits", column(chosen, offer -> offer.candidate().packageUnit(), String[]::new));
        answer.put("chosenTargets", column(chosen, offer -> text(offer.candidate().targetAmount()), String[]::new));
        List<StoreItemOffer> offers = jdbcClient.sql(CHOSEN_OFFERS_SQL)
                .params(answer)
                .query(ROW_MAPPER)
                .list();
        long doneAt = System.nanoTime();
        lastSteps.set(String.format(java.util.Locale.ROOT,
                "candidates%s and shops %d ms (%d rows, %d shops), choice %d ms, answer %d ms (%d chosen)",
                inJava ? " in Java" : "", (shopsAt - started) / 1_000_000, candidates.size(), stores.size(),
                (chosenAt - shopsAt) / 1_000_000, (doneAt - chosenAt) / 1_000_000, chosen.size()));
        return offers;
    }

    /** Every candidate of the plan's lines, found in Java from the products in memory. */
    List<PlanOfferChooser.Candidate> candidatesInJava(Map<String, Object> params, PlanProducts products) {
        PlanCandidateFinder.Asked asked = PlanCandidateFinder.ask(jdbcClient, params);
        Long[] bought = (Long[]) params.get("boughtFamilyIds");
        Set<Long> boughtFamilies = bought == null ? Set.of() : new java.util.HashSet<>(Arrays.asList(bought));
        return PlanCandidateFinder.withoutOtherVariants(jdbcClient, products,
                PlanCandidateFinder.find(products, asked, boughtFamilies),
                (Long[]) params.get("variantItemIds"),
                (String[]) params.get("variantCodes"),
                (String[]) params.get("variantValues"));
    }

    /** The candidate rows of the query, as they are. */
    List<PlanOfferChooser.Candidate> candidatesInSql(Map<String, Object> params) {
        List<PlanOfferChooser.Candidate> candidates = new ArrayList<>();
        jdbcClient.sql(CANDIDATES_FROM_FACTS_SQL)
                .params(params)
                .query(resultSet -> {
                    if ("CANDIDATE".equals(resultSet.getString("kind"))) {
                        candidates.add(candidate(resultSet));
                    }
                });
        return candidates;
    }

    private static PlanOfferChooser.Candidate candidate(java.sql.ResultSet resultSet) throws java.sql.SQLException {
        return new PlanOfferChooser.Candidate(
                resultSet.getLong("item_id"),
                resultSet.getLong("retailer_id"),
                resultSet.getLong("retailer_product_id"),
                resultSet.getBigDecimal("package_size"),
                resultSet.getString("package_unit"),
                resultSet.getBigDecimal("packages"),
                resultSet.getBigDecimal("target_amount"),
                resultSet.getObject("kind_rank", Integer.class),
                resultSet.getObject("uncommon_rank", Integer.class),
                resultSet.getObject("wanted_rank", Integer.class),
                resultSet.getObject("loose_rank", Integer.class),
                resultSet.getObject("oversize_rank", Integer.class),
                resultSet.getObject("size_rank", Integer.class),
                resultSet.getBigDecimal("pack_weight"),
                resultSet.getObject("bought_rank", Integer.class),
                resultSet.getBigDecimal("typical_price"));
    }

    /**
     * Where the candidates found in Java part from the query's, as multisets,
     * numbers with their scale; null when they are the same.
     */
    String candidateDifference(Map<String, Object> params, PlanProducts products) {
        Map<String, Integer> counts = new java.util.TreeMap<>();
        for (PlanOfferChooser.Candidate candidate : candidatesInSql(params)) {
            counts.merge(candidate.toString(), 1, Integer::sum);
        }
        for (PlanOfferChooser.Candidate candidate : candidatesInJava(params, products)) {
            counts.merge(candidate.toString(), -1, Integer::sum);
        }
        List<String> parts = new ArrayList<>();
        counts.forEach((row, count) -> {
            if (count != 0 && parts.size() < 6) {
                parts.add((count > 0 ? "only in SQL x" + count : "only in Java x" + -count) + ": " + row);
            }
        });
        long apart = counts.values().stream().filter(count -> count != 0).count();
        log.debug("Plan candidates checked: {} distinct rows, {} apart", counts.size(), apart);
        return apart == 0 ? null : apart + " rows apart; " + String.join(" | ", parts);
    }

    /** Where the catalog way spent its time, last on this thread: for the shadow's log. */
    private static final ThreadLocal<String> lastSteps = new ThreadLocal<>();

    private static <T> T[] column(
            List<PlanOfferChooser.Chosen> chosen,
            Function<PlanOfferChooser.Chosen, T> value,
            java.util.function.IntFunction<T[]> array
    ) {
        T[] values = array.apply(chosen.size());
        for (int index = 0; index < values.length; index++) {
            values[index] = value.apply(chosen.get(index));
        }
        return values;
    }

    /** A NUMERIC as its own digits and scale, so SQL sums it as the query does. */
    private static String text(BigDecimal value) {
        return value == null ? null : value.toPlainString();
    }

    /**
     * Works the same offers out from the catalog beside the plan, and logs
     * whether they are the same and how long each way took. The plan does
     * not wait for it.
     */
    private void compareInShadow(
            Map<String, Object> params,
            PlanPriceCatalog.Snapshot catalog,
            List<StoreItemOffer> fromQuery,
            long queryMs
    ) {
        try {
            shadow.execute(() -> {
                try {
                    long started = System.nanoTime();
                    List<StoreItemOffer> fromCatalog = offersFromCatalog(params, catalog);
                    long catalogMs = (System.nanoTime() - started) / 1_000_000;
                    String difference = firstDifference(fromQuery, fromCatalog);
                    if (catalog.products() != null) {
                        String candidates = candidateDifference(params, catalog.products());
                        if (candidates == null) {
                            log.info("Plan candidates shadow: same");
                        } else {
                            log.warn("Plan candidates shadow: DIFFERENT {}", candidates);
                        }
                    }
                    if (difference == null) {
                        log.info("Plan catalog shadow: same {} offers, query {} ms, catalog {} ms [{}]",
                                fromQuery.size(), queryMs, catalogMs, lastSteps.get());
                    } else {
                        log.warn("Plan catalog shadow: DIFFERENT offers ({} vs {}), query {} ms, catalog {} ms [{}]: {}",
                                fromQuery.size(), fromCatalog.size(), queryMs, catalogMs, lastSteps.get(), difference);
                    }
                } catch (RuntimeException failure) {
                    log.warn("Plan catalog shadow failed", failure);
                }
            });
        } catch (RejectedExecutionException busy) {
            // A comparison is still running: this plan is not compared.
        }
    }

    /** Where two answers part, by ids and prices only; null when they are the same. */
    static String firstDifference(List<StoreItemOffer> expected, List<StoreItemOffer> actual) {
        for (int index = 0; index < Math.max(expected.size(), actual.size()); index++) {
            StoreItemOffer left = index < expected.size() ? expected.get(index) : null;
            StoreItemOffer right = index < actual.size() ? actual.get(index) : null;
            if (!Objects.equals(left, right)) {
                return "row " + index + ": " + describe(left) + " vs " + describe(right);
            }
        }
        return null;
    }

    private static String describe(StoreItemOffer offer) {
        return offer == null ? "none" : "store " + offer.storeId() + " item " + offer.itemId()
                + " product " + offer.retailerProductId() + " price " + offer.effectivePrice()
                + " total " + offer.lineTotal() + " usual " + offer.usualChoice();
    }

    /**
     * Prices a basket against published price lists whose shop location is
     * unknown (see V65). The recommendation asks for these together with the
     * nearby shops; this stays for the tests and for asking on its own.
     */
    public List<StoreItemOffer> findPriceListOffers(
            Long listId,
            List<Long> priceListEntryIds,
            LocalDate asOfDate
    ) {
        return findOffers(listId, priceListEntryIds, asOfDate, true);
    }

    /** Published price lists that no shop location could be attached to. */
    public List<PriceListEntry> findPriceListEntriesWithoutLocation(int marketId) {
        return findPriceListEntriesWithoutLocation(marketId, null, null);
    }

    /**
     * The price lists of chains without shop addresses, each with the town
     * it is for where we can tell (the shop's city, or a town of the market's
     * located shops that the chain's or list's name says) and, with the
     * shopper's position, how far the middle of that town's known shops is.
     * "Cash &amp; Carry Plus Kula" topped a Belgrade shopper's comparison
     * (temeljni test 11.12.2026).
     */
    public List<PriceListEntry> findPriceListEntriesWithoutLocation(
            int marketId,
            Double latitude,
            Double longitude
    ) {
        return jdbcClient.sql("""
                        WITH town AS MATERIALIZED (
                            SELECT LOWER(BTRIM(located.city)) AS town_key,
                                   MIN(BTRIM(located.city)) AS town_name,
                                   ST_Centroid(ST_Collect(located.location::geometry))::geography AS middle
                            FROM app.store AS located
                            JOIN app.retailer AS located_chain
                              ON located_chain.id = located.retailer_id
                            JOIN app.market AS located_market
                              ON located_market.id = located_chain.market_id
                            WHERE located.active = TRUE
                              -- "Srbija" is no town.
                              AND LOWER(BTRIM(located.city)) <> LOWER(located_market.name)
                              AND located.location IS NOT NULL
                              AND located_chain.market_id = :marketId
                              AND NULLIF(BTRIM(located.city), '') IS NOT NULL
                              AND LENGTH(BTRIM(located.city)) >= 3
                            GROUP BY LOWER(BTRIM(located.city))
                        )
                        SELECT store.id AS store_id,
                               retailer.code AS retailer_code,
                               retailer.name AS retailer_name,
                               store.name AS label,
                               place.town_name AS place,
                               CASE
                                   WHEN CAST(:latitude AS DOUBLE PRECISION) IS NULL
                                     OR CAST(:longitude AS DOUBLE PRECISION) IS NULL
                                       THEN NULL
                                   ELSE ST_Distance(
                                       place.middle,
                                       ST_SetSRID(ST_MakePoint(
                                           CAST(:longitude AS DOUBLE PRECISION),
                                           CAST(:latitude AS DOUBLE PRECISION)), 4326)::geography)
                               END AS distance_meters
                        FROM app.store AS store
                        JOIN app.retailer AS retailer
                          ON retailer.id = store.retailer_id
                        JOIN app.store_price_format_mapping AS mapping
                          ON mapping.retailer_id = store.retailer_id
                         AND mapping.store_external_code = store.external_code
                         AND mapping.active = TRUE
                         AND mapping.verification_status = 'VERIFIED'
                        LEFT JOIN LATERAL (
                            SELECT town.town_name, town.middle
                            FROM town
                            WHERE town.town_key = LOWER(BTRIM(store.city))
                               OR (NULLIF(BTRIM(store.city), '') IS NULL
                                   AND (' ' || LOWER(retailer.name) || ' ' || LOWER(store.name) || ' ')
                                       LIKE '% ' || town.town_key || ' %')
                            ORDER BY (town.town_key = LOWER(BTRIM(store.city))) DESC NULLS LAST,
                                     LENGTH(town.town_key) DESC
                            LIMIT 1
                        ) AS place ON TRUE
                        WHERE store.active = TRUE
                          AND store.location IS NULL
                          AND retailer.market_id = :marketId
                        ORDER BY retailer.code, store.name
                        """)
                .param("marketId", marketId)
                .param("latitude", latitude)
                .param("longitude", longitude)
                .query((resultSet, rowNumber) -> new PriceListEntry(
                        resultSet.getLong("store_id"),
                        resultSet.getString("retailer_code"),
                        resultSet.getString("retailer_name"),
                        resultSet.getString("label"),
                        resultSet.getString("place"),
                        resultSet.getObject("distance_meters", Double.class)
                ))
                .list();
    }

    public record PriceListEntry(
            Long storeId,
            String retailerCode,
            String retailerName,
            String label,
            String place,
            Double distanceMeters
    ) {
        public PriceListEntry(Long storeId, String retailerCode, String retailerName, String label) {
            this(storeId, retailerCode, retailerName, label, null, null);
        }
    }
}
