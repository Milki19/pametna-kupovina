-- Med je vrsta (provera uživo posle deploy-a V177, 12.12.2026): „med“ nije
-- imao reč na spisku ni vrstu, pa se tražio samo po reči u nazivu. U Lidl-u
-- je najjeftiniji naziv sa rečju „med“ bio „Amadori pan. med. od pil. fil.“
-- (medaljoni), jer „med.“ skraćuje „medaljoni“. U katalogu je 1.310 naziva
-- sa celom rečju „med“, a 584 nisu med: četkice „med“ (srednje tvrde),
-- čajevi „kamilica med“, osveživači, sapuni, šamponi, kašika za med.
--
-- Vrsta je pravi med: naziv počinje medom („MED CVETNI 250G KRNJEVAC“,
-- „BIO MED BAGREM“) ili kaže koji je („Bagremov med 900g“, „šumski med“).
-- Medovača, medenjaci, čaj ili sapun sa medom nisu med.

INSERT INTO app.product_type (code, name, product_category_id, domain)
VALUES ('HONEY', 'Med', NULL, 'FOOD')
ON CONFLICT (code) DO NOTHING;

-- Pravilo dolazi posle postojećih (priority 95, kao orasi u V164): proizvod
-- koji već ima užu vrstu (čaj, sapun, meso) zadržava je.
INSERT INTO app.product_type_rule (
    product_type_id,
    include_pattern,
    exclude_pattern,
    priority,
    confidence
)
SELECT type.id,
       '^(bio |pl |organsk[a-z]* |prirodn[a-z]* |domac[a-z]* |pcelinj[a-z]* )*med\M'
           || '|\m(bagremov[a-z]*|livadsk[a-z]*|sumsk[a-z]*|cvetn[a-z]*|suncokretov[a-z]*|lipov[a-z]*'
           || '|kestenov[a-z]*|planinsk[a-z]*|heljdin[a-z]*|manuka|kadulj[a-z]*|zalfij[a-z]*|ruzmarin[a-z]*'
           || '|lavand[a-z]*|uljane repice|repicin[a-z]*|amorf[a-z]*|facelij[a-z]*|vrijes[a-z]*|esparzet[a-z]*) med\M',
       '\m(kasik[a-z]*|cetkic[a-z]*|cetk[a-z]*|zub[a-z]*|blend|caj[a-z]*|tea|senf[a-z]*|sapun[a-z]*|gel|sampon[a-z]*'
           || '|losion[a-z]*|krem[a-z]*|balzam[a-z]*|maram[a-z]*|osvez[a-z]*|airwick|air wick|glade|svec[a-z]*|mirisn[a-z]*'
           || '|pedigree|denta|pas|psa|mack[a-z]*|kikiriki|orah[a-z]*|badem[a-z]*|lesnik[a-z]*|semenk[a-z]*'
           || '|keks[a-z]*|kolac[a-z]*|medenjak[a-z]*|cokol[a-z]*|bombon[a-z]*|lizalic[a-z]*|karamel[a-z]*|ratluk[a-z]*'
           || '|halv[a-z]*|musli|granol[a-z]*|pahuljic[a-z]*|cerealij[a-z]*|corn|flips|bar|plocic[a-z]*'
           || '|jogurt[a-z]*|mlek[a-z]*|sir|kefir[a-z]*|puding[a-z]*|sladoled[a-z]*|napit[a-z]*|sok|pivo|vino|liker[a-z]*'
           || '|rakij[a-z]*|medovac[a-z]*|sirup[a-z]*|bomb[a-z]*|pastil[a-z]*|panir[a-z]*|pil[a-z]*|pilet[a-z]*'
           || '|medaljon[a-z]*|mes[a-z]*|kobasic[a-z]*|slanin[a-z]*|sunk[a-z]*|marinad[a-z]*|sos|preliv[a-z]*'
           || '|hleb[a-z]*|kifl[a-z]*|pecivo|peciva|kroasan[a-z]*|pogac[a-z]*|testo|vitamin[a-z]*|sprej|tablet[a-z]*)\M',
       95,
       0.9700
FROM app.product_type AS type
WHERE type.code = 'HONEY';

-- Pravila su se promenila: predviđanja nose novu verziju (kao V164).
DO $$
DECLARE
    definition TEXT := pg_get_functiondef('app.predict_product_types(bigint)'::regprocedure);
    current_version INTEGER := SUBSTRING(definition FROM 'taxonomy-v([0-9]+)')::INTEGER;
BEGIN
    EXECUTE REPLACE(
        definition,
        'taxonomy-v' || current_version,
        'taxonomy-v' || (current_version + 1)
    );
END $$;

-- Reči na spisku -----------------------------------------------------------

-- Med se prodaje u teglama od 250 do 1.000 g; kesica od 12 g nije „med“.
INSERT INTO app.shopping_intent (
    code,
    name,
    default_min_package_quantity,
    default_max_package_quantity,
    default_base_unit
)
VALUES ('HONEY', 'Med', 250, 1000, 'g')
ON CONFLICT (code) DO NOTHING;

INSERT INTO app.shopping_intent_product_type (
    shopping_intent_id,
    product_type_id,
    substitution_level,
    match_priority,
    enabled_by_default
)
SELECT intent.id, type.id, 'EXACT', 10, TRUE
FROM app.shopping_intent AS intent
JOIN app.product_type AS type
  ON type.code = 'HONEY'
WHERE intent.code = 'HONEY'
ON CONFLICT (shopping_intent_id, product_type_id) DO NOTHING;

-- „med“ je bilo koji med; „bagremov med“ traži bagrem.
INSERT INTO app.shopping_intent_alias (
    shopping_intent_id,
    normalized_alias,
    priority,
    required_name_pattern
)
SELECT intent.id, word.alias, 5, word.required
FROM (
    VALUES
        ('med', NULL),
        ('meda', NULL),
        ('prirodni med', NULL),
        ('domaci med', NULL),
        ('bagremov med', '\mbagrem[a-z]*\M'),
        ('med bagrem', '\mbagrem[a-z]*\M'),
        ('livadski med', '\mlivad[a-z]*\M'),
        ('cvetni med', '\mcvet[a-z]*\M'),
        ('sumski med', '\msum[a-z]*\M'),
        ('lipov med', '\mlip[a-z]*\M'),
        ('suncokretov med', '\msuncokret[a-z]*\M'),
        ('kestenov med', '\mkesten[a-z]*\M'),
        ('manuka med', '\mmanuka\M')
) AS word (alias, required)
JOIN app.shopping_intent AS intent
  ON intent.code = 'HONEY'
ON CONFLICT (normalized_alias) DO NOTHING;

-- Vrste po novom pravilu (kao V164) ------------------------------------------

CREATE TEMPORARY TABLE named_kind ON COMMIT DROP AS
SELECT prediction.retailer_product_id,
       prediction.product_type_id,
       prediction.confidence,
       prediction.prediction_source,
       prediction.evidence,
       prediction.algorithm_version
FROM app.predict_product_types(NULL) AS prediction
JOIN app.product_type AS type
  ON type.id = prediction.product_type_id
 AND type.code = 'HONEY'
WHERE prediction.confidence >= 0.9500
  AND NOT EXISTS (
      SELECT 1
      FROM app.retailer_product_type_rejection AS rejected
      WHERE rejected.retailer_product_id = prediction.retailer_product_id
        AND rejected.product_type_id = prediction.product_type_id
  );

DELETE FROM app.retailer_product_type AS assignment
USING named_kind AS prediction
WHERE assignment.retailer_product_id = prediction.retailer_product_id
  AND assignment.product_type_id <> prediction.product_type_id
  AND assignment.reviewed = FALSE;

INSERT INTO app.retailer_product_type (
    retailer_product_id,
    product_type_id,
    confidence,
    assignment_source,
    evidence,
    algorithm_version,
    retailer_id
)
SELECT kind.retailer_product_id,
       kind.product_type_id,
       kind.confidence,
       kind.prediction_source,
       kind.evidence,
       kind.algorithm_version,
       product.retailer_id
FROM named_kind AS kind
JOIN app.retailer_product AS product
  ON product.id = kind.retailer_product_id
ON CONFLICT (retailer_product_id) DO NOTHING;

UPDATE app.product_family AS family
SET product_type_id = choice.product_type_id,
    updated_at = NOW()
FROM (
    SELECT DISTINCT product.product_family_id AS id
    FROM app.retailer_product AS product
    JOIN named_kind AS assignment
      ON assignment.retailer_product_id = product.id
    WHERE product.product_family_id IS NOT NULL
) AS affected
LEFT JOIN LATERAL (
    SELECT assignment.product_type_id
    FROM app.retailer_product AS product
    JOIN app.retailer_product_type AS assignment
      ON assignment.retailer_product_id = product.id
    WHERE product.product_family_id = affected.id
    GROUP BY assignment.product_type_id
    ORDER BY COUNT(*) DESC,
             MAX(assignment.confidence) DESC,
             assignment.product_type_id
    LIMIT 1
) AS choice ON TRUE
WHERE family.id = affected.id
  AND family.product_type_id IS DISTINCT FROM choice.product_type_id;
