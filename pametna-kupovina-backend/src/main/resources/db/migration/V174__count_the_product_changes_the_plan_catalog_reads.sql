-- The plan's products in memory (arhitektura, faza 3) are a copy of the
-- products, their types, brands and typical prices. A copy is used only
-- while nothing it read has changed since: every transaction that writes
-- one of those tables leaves one row here, seen by a reader exactly when
-- its changes are, so the count read with a copy belongs to that copy.
-- Writers only add rows, one per transaction, and never wait for each
-- other; rows already counted are folded into the total by the reader.

CREATE TABLE app.plan_product_change (
    transaction_id XID8 PRIMARY KEY
);

CREATE TABLE app.plan_product_change_total (
    only_row BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (only_row),
    folded BIGINT NOT NULL
);

INSERT INTO app.plan_product_change_total (only_row, folded) VALUES (TRUE, 0);

CREATE FUNCTION app.note_plan_product_change()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $function$
BEGIN
    INSERT INTO app.plan_product_change (transaction_id)
    VALUES (pg_current_xact_id())
    ON CONFLICT (transaction_id) DO NOTHING;
    RETURN NULL;
END
$function$;

CREATE FUNCTION app.plan_product_changes()
RETURNS BIGINT
LANGUAGE sql
STABLE
AS $function$
    SELECT total.folded + (SELECT COUNT(*) FROM app.plan_product_change)
    FROM app.plan_product_change_total AS total
$function$;

-- Folds the rows into the total, in one transaction, so the count stays
-- the same for every reader. Returns how many rows were folded.
CREATE FUNCTION app.fold_plan_product_changes()
RETURNS BIGINT
LANGUAGE sql
AS $function$
    WITH gone AS (
        DELETE FROM app.plan_product_change
        RETURNING 1
    ),
    folded AS (
        UPDATE app.plan_product_change_total
        SET folded = folded + (SELECT COUNT(*) FROM gone)
        RETURNING 1
    )
    SELECT COUNT(*) FROM gone
$function$;

CREATE TRIGGER plan_product_change
AFTER INSERT OR UPDATE OR DELETE OR TRUNCATE ON app.retailer_product
FOR EACH STATEMENT EXECUTE FUNCTION app.note_plan_product_change();

CREATE TRIGGER plan_product_change
AFTER INSERT OR UPDATE OR DELETE OR TRUNCATE ON app.canonical_product
FOR EACH STATEMENT EXECUTE FUNCTION app.note_plan_product_change();

CREATE TRIGGER plan_product_change
AFTER INSERT OR UPDATE OR DELETE OR TRUNCATE ON app.retailer_product_type
FOR EACH STATEMENT EXECUTE FUNCTION app.note_plan_product_change();

CREATE TRIGGER plan_product_change
AFTER INSERT OR UPDATE OR DELETE OR TRUNCATE ON app.product_family_typical_price
FOR EACH STATEMENT EXECUTE FUNCTION app.note_plan_product_change();

CREATE TRIGGER plan_product_change
AFTER INSERT OR UPDATE OR DELETE OR TRUNCATE ON app.product_type_required_attribute
FOR EACH STATEMENT EXECUTE FUNCTION app.note_plan_product_change();

CREATE TRIGGER plan_product_change
AFTER INSERT OR UPDATE OR DELETE OR TRUNCATE ON app.product_attribute_definition
FOR EACH STATEMENT EXECUTE FUNCTION app.note_plan_product_change();

CREATE TRIGGER plan_product_change
AFTER INSERT OR UPDATE OR DELETE OR TRUNCATE ON app.retailer
FOR EACH STATEMENT EXECUTE FUNCTION app.note_plan_product_change();
