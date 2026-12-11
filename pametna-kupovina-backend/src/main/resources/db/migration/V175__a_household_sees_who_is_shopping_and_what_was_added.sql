-- Domaćinstvo do sada nije znalo ništa o ukućanima: više telefona deli isti
-- nalog i isti spisak, i to je sve. Ko je šta dodao, ko je trenutno u
-- prodavnici i šta je već kupio, video se tek kad se spisak ponovo otvori.
--
-- Sada:
--  * telefon može da ima ime koje vide samo ukućani („Tata", „Milki"). Nije
--    obavezno i nije pravo ime; server i dalje ne zna ko je ko.
--  * kupovina u radnji je „put": ko je krenuo, u koju radnju (kako je aplikacija
--    nazove), koliko je od koliko kupio i koje stavke. Put bez javljanja duže
--    od pola sata smatra se završenim.
--  * događaji domaćinstva (dodato, obrisano, krenuo, završio) su kratka lista
--    koju ostali telefoni čitaju od poslednjeg viđenog broja. Brišu se posle
--    tri dana; služe samo za obaveštenja, ne za istoriju.

ALTER TABLE app.account_device
    ADD COLUMN member_name VARCHAR(24),
    ADD CONSTRAINT chk_account_device_member_name
        CHECK (member_name IS NULL OR BTRIM(member_name) <> '');

CREATE TABLE app.shopping_trip (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    account_id BIGINT NOT NULL,
    device_id BIGINT NOT NULL,
    shopping_list_id BIGINT NOT NULL,
    store_id BIGINT,
    store_label VARCHAR(120),
    items_total INTEGER NOT NULL DEFAULT 0,
    bought_item_ids BIGINT[] NOT NULL DEFAULT '{}',
    missing_item_ids BIGINT[] NOT NULL DEFAULT '{}',
    started_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    heartbeat_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    ended_at TIMESTAMPTZ,

    CONSTRAINT fk_shopping_trip_account
        FOREIGN KEY (account_id) REFERENCES app.account (id)
            ON DELETE CASCADE,
    CONSTRAINT fk_shopping_trip_device
        FOREIGN KEY (device_id) REFERENCES app.account_device (id)
            ON DELETE CASCADE,
    CONSTRAINT fk_shopping_trip_list
        FOREIGN KEY (shopping_list_id) REFERENCES app.shopping_list (id)
            ON DELETE CASCADE,
    CONSTRAINT chk_shopping_trip_items_total
        CHECK (items_total BETWEEN 0 AND 1000),
    CONSTRAINT chk_shopping_trip_store_label
        CHECK (store_label IS NULL OR BTRIM(store_label) <> '')
);

-- Jedan telefon je u jednom trenutku najviše u jednoj kupovini.
CREATE UNIQUE INDEX uq_shopping_trip_open_per_device
    ON app.shopping_trip (device_id)
    WHERE ended_at IS NULL;

CREATE INDEX idx_shopping_trip_account_open
    ON app.shopping_trip (account_id)
    WHERE ended_at IS NULL;

CREATE TABLE app.household_event (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    account_id BIGINT NOT NULL,
    device_id BIGINT,
    kind VARCHAR(20) NOT NULL,
    shopping_list_id BIGINT,
    item_id BIGINT,
    item_name VARCHAR(500),
    store_label VARCHAR(120),
    bought_count INTEGER,
    items_total INTEGER,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT fk_household_event_account
        FOREIGN KEY (account_id) REFERENCES app.account (id)
            ON DELETE CASCADE,
    CONSTRAINT fk_household_event_device
        FOREIGN KEY (device_id) REFERENCES app.account_device (id)
            ON DELETE SET NULL,
    CONSTRAINT fk_household_event_list
        FOREIGN KEY (shopping_list_id) REFERENCES app.shopping_list (id)
            ON DELETE CASCADE,
    CONSTRAINT chk_household_event_kind
        CHECK (kind IN ('ITEM_ADDED', 'ITEM_REMOVED', 'TRIP_STARTED', 'TRIP_ENDED'))
);

CREATE INDEX idx_household_event_account
    ON app.household_event (account_id, id);

CREATE INDEX idx_household_event_created
    ON app.household_event (created_at);
