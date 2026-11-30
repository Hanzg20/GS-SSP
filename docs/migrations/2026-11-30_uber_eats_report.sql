-- Uber Eats: how a store's Uber orders went (Cael > Online Ordering > Uber Eats).
--
-- Uber's injection success rate (developer.uber.com/docs/eats/quality-and-performance, read 2026-11-30):
-- accepted orders / total submitted orders. Going live: at least 3 days at 98% or more on the pilot store; the
-- target is 99.9%, under 99% Uber can take API access or stores away. How Uber counts an order its customer
-- cancelled before we answered isn't published: here it counts against us, like one that timed out.
--
--  * Submitted = every order Uber notified us of (online.uber_events), also one that never became an order here.
--    One order can have several notifications: counted once, on the day of the first, in the store's time zone.
--    A notification that never reached us, or for a store not linked then, can't be counted: Uber's own number decides.
--  * Accepted = we accepted it, whatever happened later. Not one staff only closed after Uber had finished it
--    (that also sets accepted_at).
--  * Still inside the 12 minutes we may have to answer = waiting, in neither number.
--  * Sales = accepted and not cancelled or rejected afterwards: the items before tax as Uber sent them on the
--    order. Not what Uber pays out (its fees, promotions and later refunds aren't in it).

BEGIN;

CREATE INDEX IF NOT EXISTS online_uber_events_org_idx ON online.uber_events (org_id, received_at DESC) WHERE org_id IS NOT NULL;

/** Every Uber order of a store first notified since p_since, and how it went. */
CREATE OR REPLACE FUNCTION online.uber_order_outcomes(p_org UUID, p_since TIMESTAMPTZ)
RETURNS TABLE (order_ref TEXT, uber_store_id TEXT, first_at TIMESTAMPTZ, outcome TEXT, later_cancelled BOOLEAN,
               accept_seconds INT, subtotal_cents INT, tax_cents INT, code TEXT, why TEXT)
LANGUAGE sql STABLE SET search_path TO 'public', 'online' AS $$
  WITH sub AS (
    -- A week earlier too: a repeat inside the period doesn't make an old order a new one.
    SELECT e.resource_id, min(e.received_at) AS first_at,
           (array_agg(e.uber_store_id ORDER BY e.received_at))[1] AS uber_store_id,
           (array_agg(e.result ORDER BY e.received_at DESC))[1] AS result
      FROM online.uber_events e
     WHERE e.org_id = p_org AND e.event_type IN ('orders.notification', 'orders.scheduled.notification')
       AND e.resource_id IS NOT NULL AND e.received_at >= p_since - interval '7 days'
     GROUP BY e.resource_id
    HAVING min(e.received_at) >= p_since
  ), o AS (
    SELECT s.*, r.id, r.status, r.accepted_at, r.subtotal_cents AS sub_c, r.tax_cents AS tax_c, r.external_code,
           r.reject_reason, r.cancel_reason,
           r.accepted_at IS NOT NULL AND (r.external_done_at IS NULL OR r.accepted_at < r.external_done_at) AS took
      FROM sub s LEFT JOIN online.orders r ON r.channel = 'UBER_EATS' AND r.external_id = s.resource_id AND r.org_id = p_org
  )
  SELECT o.resource_id, o.uber_store_id, o.first_at,
         CASE WHEN o.took THEN 'accepted'
              WHEN o.status = 'REJECTED' THEN 'denied'
              WHEN o.status = 'CANCELLED' THEN 'cancelled'
              WHEN (o.id IS NULL OR o.status = 'NEW') AND o.first_at > now() - interval '12 minutes' THEN 'waiting'
              WHEN o.id IS NULL THEN 'not_received'
              ELSE 'unanswered' END,
         coalesce(o.took AND o.status IN ('CANCELLED', 'REJECTED'), false),
         CASE WHEN o.took THEN greatest(0, extract(epoch FROM o.accepted_at - o.first_at))::INT END,
         o.sub_c, o.tax_c, coalesce(o.external_code, right(o.resource_id, 5)),
         CASE WHEN o.id IS NULL THEN o.result ELSE coalesce(o.reject_reason, o.cancel_reason) END
    FROM o
$$;

/** The last p_days days (today included): in total, per day, per Uber store, and the orders to look into. */
CREATE OR REPLACE FUNCTION public.cmp_uber_report(p_org UUID, p_days INT DEFAULT 7)
RETURNS JSONB LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path TO 'public', 'online' AS $$
DECLARE v_days INT := greatest(1, least(coalesce(p_days, 7), 90)); v_tz TEXT; v_today DATE; v_since TIMESTAMPTZ; v JSONB;
BEGIN
  IF p_org IS NULL OR NOT (is_sys_admin() OR p_org IN (SELECT member_org_ids())) THEN
    RAISE EXCEPTION 'forbidden' USING ERRCODE = '42501';
  END IF;
  v_tz := apex_tz((SELECT timezone FROM online.stores WHERE org_id = p_org));
  v_today := (now() AT TIME ZONE v_tz)::DATE;
  v_since := (v_today - (v_days - 1))::TIMESTAMP AT TIME ZONE v_tz;

  WITH x AS MATERIALIZED (
    SELECT r.*, (r.first_at AT TIME ZONE v_tz)::DATE AS day FROM online.uber_order_outcomes(p_org, v_since) r
  ), g AS (
    SELECT grouping(x.day) AS no_day, grouping(x.uber_store_id) AS no_store, x.day, x.uber_store_id,
           jsonb_build_object(
             'submitted', count(*) FILTER (WHERE outcome <> 'waiting'),
             'accepted', count(*) FILTER (WHERE outcome = 'accepted'),
             'denied', count(*) FILTER (WHERE outcome = 'denied'),
             'cancelled', count(*) FILTER (WHERE outcome = 'cancelled'),
             'unanswered', count(*) FILTER (WHERE outcome = 'unanswered'),
             'not_received', count(*) FILTER (WHERE outcome = 'not_received'),
             'waiting', count(*) FILTER (WHERE outcome = 'waiting'),
             'later_cancelled', count(*) FILTER (WHERE later_cancelled),
             'accept_seconds', round(percentile_cont(0.5) WITHIN GROUP (ORDER BY accept_seconds)),
             'sales_orders', count(*) FILTER (WHERE outcome = 'accepted' AND NOT later_cancelled),
             'sales_cents', coalesce(sum(subtotal_cents) FILTER (WHERE outcome = 'accepted' AND NOT later_cancelled), 0),
             'tax_cents', coalesce(sum(tax_cents) FILTER (WHERE outcome = 'accepted' AND NOT later_cancelled), 0)) AS n
      FROM x GROUP BY GROUPING SETS ((), (x.day), (x.uber_store_id))
  )
  SELECT jsonb_build_object(
    'days_asked', v_days, 'timezone', v_tz, 'from', v_today - (v_days - 1), 'to', v_today,
    'total', (SELECT n FROM g WHERE no_day = 1 AND no_store = 1),
    'days', coalesce((SELECT jsonb_agg(n || jsonb_build_object('day', day) ORDER BY day DESC) FROM g WHERE no_day = 0), '[]'::jsonb),
    'stores', coalesce((SELECT jsonb_agg(g.n || jsonb_build_object('uber_store_id', g.uber_store_id, 'name', s.name) ORDER BY s.name, g.uber_store_id)
                          FROM g LEFT JOIN online.uber_stores s ON s.uber_store_id = g.uber_store_id AND s.org_id = p_org
                         WHERE g.no_store = 0), '[]'::jsonb),
    -- What to look into, newest first.
    'problems', coalesce((SELECT jsonb_agg(jsonb_build_object('code', p.code, 'at', p.first_at, 'outcome', p.outcome, 'why', p.why,
                                                              'uber_store_id', p.uber_store_id) ORDER BY p.first_at DESC)
                            FROM (SELECT * FROM x WHERE outcome NOT IN ('accepted', 'waiting') ORDER BY first_at DESC LIMIT 20) p), '[]'::jsonb))
    INTO v;
  RETURN v;
END $$;

REVOKE ALL ON FUNCTION online.uber_order_outcomes(UUID, TIMESTAMPTZ) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.cmp_uber_report(UUID, INT) FROM public, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.cmp_uber_report(UUID, INT) TO authenticated, service_role;

COMMIT;
