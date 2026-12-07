-- 2026-12-06: the store's close-out by tender (Ourea / Iris day report, owner: "1" from the next-steps list).
--
-- The day report so far is ONE terminal's counter sales. Closing the store needs every way money came in that day,
-- each on its own line, with where it lands:
--   * public.transactions on every terminal of the store, by payment_method (CASH, CREDIT_CARD, DEBIT_CARD, QR_CODE,
--     VIP_CARD, COUPON, ...; a table paid by card or cash on a terminal is already here). Sales = PAID / REFUNDED /
--     VOIDED created in the range (the drawer's rule); refunds = whole refunds / voids by refunded_at (what was left
--     after partial refunds) + partial refunds (transaction_refunds) by refunded_at, a partial refund paid in cash
--     counted against CASH.
--   * SCAN_PAY: Ourea Scan pay-at-the-table (dine.payments method ONLINE; amount + tip; refunds by refunded_at).
--   * ARKE: online orders paid through the store's Nuvei (online.payments PAID / VOIDED by paid_at; charged = amount
--     + tip, see arke-pay; a VOIDED one is refunded at refunded_at).
--   * UBER_EATS: Uber orders not cancelled / rejected, subtotal + tax + tip (Uber collects; paid out later).
-- Plus the drawers: every drawer session of the store that was open at some point in the range (retail_drawer_summary:
-- float, expected, counted, over / short).
-- Read only; nothing is written. Terminal callers only (kitchen_device()).

BEGIN;

CREATE OR REPLACE FUNCTION public.retail_day_close(p_start TIMESTAMPTZ, p_end TIMESTAMPTZ)
 RETURNS jsonb
 LANGUAGE plpgsql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'retail', 'dine', 'online'
AS $function$
DECLARE d RECORD; tenders JSONB; drawers JSONB;
BEGIN
  SELECT * INTO d FROM kitchen_device();
  IF d.org_id IS NULL THEN RETURN jsonb_build_object('success', false, 'message', 'not_a_terminal'); END IF;
  IF p_start IS NULL OR p_end IS NULL OR p_end <= p_start OR p_end - p_start > interval '36 hours' THEN
    RETURN jsonb_build_object('success', false, 'message', 'bad_range');
  END IF;

  WITH devs AS (SELECT sn FROM devices WHERE org_id = d.org_id),
  sales AS (
    SELECT coalesce(nullif(t.payment_method, ''), 'OTHER') AS tender, t.amount::BIGINT AS cents, coalesce(t.tip_cents, 0)::BIGINT AS tip
      FROM transactions t
     WHERE t.device_sn IN (SELECT sn FROM devs) AND t.payment_status IN ('PAID', 'REFUNDED', 'VOIDED')
       AND t.created_at >= p_start AND t.created_at < p_end
    UNION ALL
    SELECT 'SCAN_PAY', (p.amount_cents + p.tip_cents)::BIGINT, p.tip_cents::BIGINT
      FROM dine.payments p JOIN dine.checks c ON c.id = p.check_id
     WHERE c.org_id = d.org_id AND p.method = 'ONLINE' AND p.created_at >= p_start AND p.created_at < p_end
    UNION ALL
    SELECT 'ARKE', (p.amount_cents + p.tip_cents)::BIGINT, p.tip_cents::BIGINT
      FROM online.payments p
     WHERE p.org_id = d.org_id AND p.status IN ('PAID', 'VOIDED') AND p.paid_at >= p_start AND p.paid_at < p_end
    UNION ALL
    SELECT 'UBER_EATS', (coalesce(o.subtotal_cents, 0) + coalesce(o.tax_cents, 0) + coalesce(o.tip_cents, 0))::BIGINT, coalesce(o.tip_cents, 0)::BIGINT
      FROM online.orders o
     WHERE o.org_id = d.org_id AND o.channel = 'UBER_EATS' AND o.status NOT IN ('CANCELLED', 'REJECTED')
       AND o.created_at >= p_start AND o.created_at < p_end),
  refunds AS (
    SELECT coalesce(nullif(t.payment_method, ''), 'OTHER') AS tender, (t.amount - coalesce(t.refunded_cents, 0))::BIGINT AS cents
      FROM transactions t
     WHERE t.device_sn IN (SELECT sn FROM devs) AND t.payment_status IN ('REFUNDED', 'VOIDED')
       AND t.refunded_at >= p_start AND t.refunded_at < p_end
    UNION ALL
    SELECT CASE WHEN r.how = 'CASH' THEN 'CASH' ELSE coalesce(nullif(t.payment_method, ''), 'OTHER') END, r.amount_cents::BIGINT
      FROM transaction_refunds r JOIN transactions t ON t.ecr_ref_num = r.ecr_ref_num
     WHERE t.device_sn IN (SELECT sn FROM devs) AND r.refunded_at >= p_start AND r.refunded_at < p_end
    UNION ALL
    SELECT 'SCAN_PAY', (p.amount_cents + p.tip_cents)::BIGINT
      FROM dine.payments p JOIN dine.checks c ON c.id = p.check_id
     WHERE c.org_id = d.org_id AND p.method = 'ONLINE' AND p.refunded_at >= p_start AND p.refunded_at < p_end
    UNION ALL
    SELECT 'ARKE', (p.amount_cents + p.tip_cents)::BIGINT
      FROM online.payments p
     WHERE p.org_id = d.org_id AND p.status = 'VOIDED' AND p.refunded_at >= p_start AND p.refunded_at < p_end),
  s AS (SELECT tender, count(*) AS n, sum(cents) AS cents, sum(tip) AS tips FROM sales GROUP BY tender),
  r AS (SELECT tender, count(*) AS n, sum(cents) AS cents FROM refunds GROUP BY tender)
  SELECT coalesce(jsonb_agg(jsonb_build_object(
           'tender', coalesce(s.tender, r.tender),
           'sales_n', coalesce(s.n, 0), 'sales_cents', coalesce(s.cents, 0), 'tips_cents', coalesce(s.tips, 0),
           'refunds_n', coalesce(r.n, 0), 'refunds_cents', coalesce(r.cents, 0),
           'net_cents', coalesce(s.cents, 0) - coalesce(r.cents, 0))
         ORDER BY coalesce(s.cents, 0) DESC, coalesce(s.tender, r.tender)), '[]'::jsonb)
    INTO tenders
    FROM s FULL JOIN r ON r.tender = s.tender;

  SELECT coalesce(jsonb_agg(retail_drawer_summary(ds.id) ORDER BY ds.opened_at), '[]'::jsonb) INTO drawers
    FROM retail.drawer_sessions ds
   WHERE ds.org_id = d.org_id AND ds.opened_at < p_end AND coalesce(ds.closed_at, 'infinity'::timestamptz) >= p_start;

  RETURN jsonb_build_object('success', true, 'now', now(), 'tenders', tenders, 'drawers', drawers);
END;
$function$;

REVOKE ALL ON FUNCTION public.retail_day_close(TIMESTAMPTZ, TIMESTAMPTZ) FROM public, anon;
GRANT EXECUTE ON FUNCTION public.retail_day_close(TIMESTAMPTZ, TIMESTAMPTZ) TO authenticated;

COMMIT;
