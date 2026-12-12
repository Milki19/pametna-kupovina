-- Obična stavka uzima običan proizvod (temeljni test, 11.12.2026): „coca cola“
-- je postala Coca Cola LIME, „nutella“ Nutella Biscuits, „šampon“ muški gel
-- 3u1, „vegeta“ Vegeta za svinjetinu, „pileća prsa“ narezak. V160 filtrira
-- varijantu koju spisak navede; ovde je obrnuto: proizvod sa rečju varijante
-- koju stavka NE navodi ide posle običnog. Rang, ne filter: radnja koja ima
-- samo varijantu i dalje je nudi.
--
-- Izraz je nad retailer_product.normalized_name (latinica, mala slova, bez
-- kvačica), po tržištu ili jeziku kao app.attribute_value_rule (V160), da bi
-- drugo tržište dodalo svoje redove bez koda.

CREATE TABLE app.variant_name_rule (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    -- NULL: svako tržište na ovom jeziku.
    market_id SMALLINT,
    language VARCHAR(35) NOT NULL,
    name_pattern VARCHAR(1000) NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT fk_variant_name_rule_market
        FOREIGN KEY (market_id) REFERENCES app.market (id),
    CONSTRAINT chk_variant_name_rule_language CHECK (BTRIM(language) <> ''),
    CONSTRAINT chk_variant_name_rule_pattern CHECK (BTRIM(name_pattern) <> '')
);

CREATE INDEX idx_variant_name_rule_lookup
    ON app.variant_name_rule (language, market_id)
    WHERE active;

COMMENT ON TABLE app.variant_name_rule IS
    'Reči varijante: proizvod koji ih ima ide posle običnog kad ih stavka ne navodi (V177).';

-- Ukusi i dodaci jednog brenda, ne ukusi same vrste: „sok višnja“ i „džem
-- jagoda“ su sama vrsta, pa voće nije ovde. Dečje izdanje (šampon Barbie,
-- pileća prsa KIDS) ide posle običnog (proba na kopiji 12.12.2026).
INSERT INTO app.variant_name_rule (language, name_pattern)
VALUES (
    'sr-Latn',
    '\m(lime|limeta|cherry|zero|light|max|biscuits?|b ready|mini|3 ?u ?1|2 ?u ?1|popcorn|narezak|za (svinjetinu|piletinu|ribu|rostilj)|kids|junior|barbie|disney|paw patrol|decij[a-z]*|za decu)\M'
);
