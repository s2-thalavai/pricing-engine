--liquibase formatted sql

--changeset pricing:010-audit-hash-chain context:schema splitStatements:false
-- FR-070 tamper evidence: every audit row carries SHA-256(prev_hash || canonical row). Rows are append-only.
CREATE OR REPLACE FUNCTION pricing.fn_audit_row_digest(r pricing.audit_log, prev char(64)) RETURNS char(64)
LANGUAGE sql IMMUTABLE AS $$
  SELECT encode(sha256(convert_to(
      coalesce(prev, '') || '|' || r.id || '|' || to_char(r.at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US') || '|' ||
      r.actor || '|' || r.action || '|' || r.entity_type || '|' || r.entity_id || '|' || coalesce(r.cr_id, '') || '|' ||
      coalesce(r.summary, '') || '|' || coalesce(r.before::text, '') || '|' || coalesce(r.after::text, ''), 'UTF8')), 'hex')
$$;

CREATE OR REPLACE FUNCTION pricing.trg_audit_chain() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE prev char(64);
BEGIN
  PERFORM pg_advisory_xact_lock(hashtext('pricing.audit_log'));
  SELECT hash INTO prev FROM pricing.audit_log ORDER BY id DESC LIMIT 1;
  NEW.prev_hash := prev;
  NEW.hash := pricing.fn_audit_row_digest(NEW, prev);
  RETURN NEW;
END $$;

CREATE TRIGGER trg_audit_chain BEFORE INSERT ON pricing.audit_log FOR EACH ROW EXECUTE FUNCTION pricing.trg_audit_chain();

CREATE OR REPLACE FUNCTION pricing.trg_audit_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION 'audit_log is append-only' USING ERRCODE = 'insufficient_privilege';
END $$;

CREATE TRIGGER trg_audit_immutable BEFORE UPDATE OR DELETE ON pricing.audit_log FOR EACH ROW EXECUTE FUNCTION pricing.trg_audit_immutable();

-- Returns the first broken row id, or NULL when the whole chain verifies.
CREATE OR REPLACE FUNCTION pricing.fn_verify_audit_chain() RETURNS bigint LANGUAGE plpgsql STABLE AS $$
DECLARE r pricing.audit_log; prev char(64) := NULL;
BEGIN
  FOR r IN SELECT * FROM pricing.audit_log ORDER BY id LOOP
    IF r.prev_hash IS DISTINCT FROM prev OR r.hash <> pricing.fn_audit_row_digest(r, prev) THEN
      RETURN r.id;
    END IF;
    prev := r.hash;
  END LOOP;
  RETURN NULL;
END $$;
--rollback DROP TRIGGER trg_audit_immutable ON pricing.audit_log; DROP TRIGGER trg_audit_chain ON pricing.audit_log; DROP FUNCTION pricing.fn_verify_audit_chain(); DROP FUNCTION pricing.trg_audit_immutable(); DROP FUNCTION pricing.trg_audit_chain(); DROP FUNCTION pricing.fn_audit_row_digest(pricing.audit_log, char);

--changeset pricing:011-approval-sod context:schema splitStatements:false
-- BR-13 defence in depth: the creator of a change request can never approve it, even if the service check is bypassed.
CREATE OR REPLACE FUNCTION pricing.trg_approval_sod() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF NEW.decision = 'APPROVED' AND EXISTS (SELECT 1 FROM pricing.change_request c WHERE c.id = NEW.cr_id AND c.created_by = NEW.decided_by) THEN
    RAISE EXCEPTION 'SOD_VIOLATION: % created % and cannot approve it', NEW.decided_by, NEW.cr_id USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER trg_approval_sod BEFORE INSERT ON pricing.approval FOR EACH ROW EXECUTE FUNCTION pricing.trg_approval_sod();
--rollback DROP TRIGGER trg_approval_sod ON pricing.approval; DROP FUNCTION pricing.trg_approval_sod();

--changeset pricing:012-query-functions context:schema splitStatements:false
-- FR-056 as-of list price (zone → national, channel → ALL fallback, then priority).
CREATE OR REPLACE FUNCTION pricing.fn_list_price(p_sku text, p_zone text, p_channel text, p_as_of timestamptz)
RETURNS TABLE (price_id uuid, price_list_code text, amount numeric, currency text) LANGUAGE sql STABLE AS $$
  SELECT p.id, pl.code::text, p.amount, pl.currency::text
    FROM pricing.price p
    JOIN pricing.price_list pl ON pl.id = p.price_list_id
    JOIN pricing.price_zone z ON z.code = p_zone
   WHERE p.sku = p_sku AND pl.type = 'LIST'
     AND p.status IN ('ACTIVE','SCHEDULED','EXPIRED','SUPERSEDED')
     AND p.effective_from <= p_as_of AND (p.effective_to IS NULL OR p.effective_to > p_as_of)
     AND (pl.zone_code = p_zone OR (pl.zone_code IS NULL AND pl.country = z.country))
     AND (pl.channel = p_channel OR pl.channel = 'ALL')
     AND pl.currency = z.currency
   ORDER BY (pl.zone_code IS NOT NULL) DESC, (pl.channel = p_channel) DESC, pl.priority
   LIMIT 1
$$;

-- FR-072 / BR-11 Omnibus: lowest price applied in the 30 days before the current reduction started.
-- p_date is the day being priced; the reduction start is the effective_from of the PROMO price live on that day.
CREATE OR REPLACE FUNCTION pricing.fn_lowest_prior_30d(p_sku text, p_zone text, p_channel text, p_date date)
RETURNS numeric LANGUAGE sql STABLE AS $$
  WITH z AS (SELECT * FROM pricing.price_zone WHERE code = p_zone),
  live AS (
    SELECT p.*, pl.type AS list_type FROM pricing.price p
      JOIN pricing.price_list pl ON pl.id = p.price_list_id, z
     WHERE p.sku = p_sku AND p.status IN ('ACTIVE','SCHEDULED','EXPIRED','SUPERSEDED')
       AND (pl.zone_code = z.code OR (pl.zone_code IS NULL AND pl.country = z.country))
       AND (pl.channel = p_channel OR pl.channel = 'ALL') AND pl.currency = z.currency
  ),
  reduction AS (
    SELECT coalesce(min(effective_from), (p_date::timestamp AT TIME ZONE 'UTC')) AS starts_at FROM live
     WHERE list_type = 'PROMO'
       AND effective_from <= (p_date::timestamp AT TIME ZONE 'UTC') + interval '1 day'
       AND (effective_to IS NULL OR effective_to > (p_date::timestamp AT TIME ZONE 'UTC'))
  )
  SELECT min(l.amount) FROM live l, reduction r
   WHERE l.effective_from < r.starts_at
     AND (l.effective_to IS NULL OR l.effective_to > r.starts_at - interval '30 days')
$$;
--rollback DROP FUNCTION pricing.fn_lowest_prior_30d(text,text,text,date); DROP FUNCTION pricing.fn_list_price(text,text,text,timestamptz);
