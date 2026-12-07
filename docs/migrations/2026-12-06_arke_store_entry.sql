-- 2026-12-06: Arke's store page as the regulars' one way in (owner OK'd, after the 胖达 reference):
--  * 'popular': the store's best sellers of the last 30 days (counter sales, table rounds, online orders), at most 6,
--    only dishes still on the online menu, each sold at least 3 times; fewer than 3 such dishes = none (a quiet store
--    shows no "Popular" rather than a list of ones). Order = rank.
--  * 'dine_in': the store has QR tables, so the page can offer "Eating here? Scan the QR on your table".
-- online_menu otherwise unchanged from its live definition.

BEGIN;

CREATE INDEX IF NOT EXISTS transaction_items_product_created_idx ON public.transaction_items (product_id, created_at) WHERE product_id IS NOT NULL;

CREATE OR REPLACE FUNCTION online.popular_products(p_org uuid)
 RETURNS jsonb
 LANGUAGE sql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'online', 'dine'
AS $function$
  WITH sold AS (
    -- Counter sales (refunds taken off).
    SELECT ti.product_id AS pid, (ti.quantity - coalesce(ti.refunded_qty, 0))::INT AS qty
      FROM transaction_items ti
      JOIN products p ON p.id = ti.product_id AND p.org_id = p_org
      JOIN transactions t ON t.ecr_ref_num = ti.ecr_ref_num AND t.payment_status = 'PAID'
     WHERE ti.created_at > now() - interval '30 days'
    UNION ALL
    -- Table rounds (voided lines left out).
    SELECT ci.product_id, ci.quantity
      FROM dine.check_items ci JOIN dine.checks c ON c.id = ci.check_id AND c.org_id = p_org
     WHERE ci.product_id IS NOT NULL AND ci.status <> 'VOID' AND ci.sent_at > now() - interval '30 days'
    UNION ALL
    -- Online orders (Arke / Uber), paid and not rejected or cancelled.
    SELECT (e->>'product_id')::uuid, coalesce((e->>'quantity')::INT, 0)
      FROM online.orders o, jsonb_array_elements(o.items) e
     WHERE o.org_id = p_org AND o.paid_at > now() - interval '30 days'
       AND o.status NOT IN ('REJECTED', 'CANCELLED', 'AWAITING_PAYMENT')
       AND (e->>'product_id') ~ '^[0-9a-fA-F-]{36}$'
  ), ranked AS (
    SELECT s.pid, sum(s.qty) AS n
      FROM sold s JOIN products p ON p.id = s.pid
     WHERE p.org_id = p_org AND p.is_active AND p.vertical_type = 'RETAIL'
       AND coalesce((p.attributes->>'online_hidden')::BOOLEAN, false) = false
     GROUP BY s.pid HAVING sum(s.qty) >= 3
     ORDER BY sum(s.qty) DESC, s.pid LIMIT 6
  )
  SELECT CASE WHEN count(*) >= 3 THEN jsonb_agg(jsonb_build_object('id', pid, 'sold', n) ORDER BY n DESC, pid) ELSE '[]'::jsonb END
    FROM ranked
$function$;

REVOKE ALL ON FUNCTION online.popular_products(uuid) FROM public, anon, authenticated;

CREATE OR REPLACE FUNCTION public.online_menu(p_slug text)
 RETURNS jsonb
 LANGUAGE sql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
  SELECT jsonb_build_object(
    'store', jsonb_build_object('name', coalesce(nullif(trim(o.brand_name), ''), o.name), 'logo_url', o.logo_url, 'slug', s.slug,
      'open_now', online.open_now(s), 'is_open', s.is_open, 'hours', s.hours, 'timezone', s.timezone,
      'pickup_minutes', s.pickup_minutes, 'address', s.address, 'phone', coalesce(s.phone, o.support_phone),
      'notice', s.notice,
      -- A paid order nobody accepts in this many minutes is cancelled and refunded (refund policy page).
      'accept_minutes', s.accept_minutes,
      -- Store rewards (loyalty points by phone number), when the store has them on.
      'points', (SELECT jsonb_build_object('per_dollar', ms.points_per_dollar, 'reward_points', ms.reward_points, 'reward_cents', ms.reward_cents)
                   FROM member.settings ms WHERE ms.org_id = s.org_id AND ms.enabled),
      'online_pay', EXISTS (SELECT 1 FROM merchant_acquirer_accounts a
                             WHERE a.org_id = s.org_id AND a.acquirer = 'nuvei' AND a.status = 'ACTIVE'),
      -- Ordering ahead: the bookable slots per way of getting the order (empty = none).
      'schedule_days', s.schedule_days,
      'slots', jsonb_build_object('PICKUP', to_jsonb(online.slot_times(s, 'PICKUP')),
                                  'OWN_DELIVERY', to_jsonb(online.slot_times(s, 'OWN_DELIVERY'))),
      -- Delivery: on only with at least one zone; the cheapest fee / lowest minimum for "from $x".
      'delivery', CASE WHEN s.delivery_enabled AND EXISTS (SELECT 1 FROM online.delivery_zones z WHERE z.org_id = s.org_id)
        THEN jsonb_build_object('minutes', s.delivery_minutes,
          'fee_from_cents', (SELECT min(fee_cents) FROM online.delivery_zones z WHERE z.org_id = s.org_id),
          'min_order_from_cents', (SELECT min(min_order_cents) FROM online.delivery_zones z WHERE z.org_id = s.org_id),
          'tax_bps', s.delivery_tax_bps) END,
      -- Eating in: the store has QR tables (Ourea Scan).
      'dine_in', EXISTS (SELECT 1 FROM dine.tables t WHERE t.org_id = s.org_id AND t.is_active AND t.qr_token IS NOT NULL)),
    'popular', online.popular_products(s.org_id),
    'products', coalesce((
      SELECT jsonb_agg(jsonb_build_object(
               'id', p.id, 'name', p.name, 'price_cents', p.price_cents,
               'names', CASE WHEN jsonb_typeof(p.attributes->'name_i18n') = 'object' THEN p.attributes->'name_i18n' END,
               'image_url', p.attributes->>'image_url',
               'category', p.attributes->>'category',
               'description', p.attributes->>'description',
               'ingredients', p.attributes->>'ingredients',
               'allergens', p.attributes->'allergens',
               'dietary', coalesce(p.attributes->'dietary', '[]'::jsonb),
               'spice_level', (p.attributes->>'spice_level')::INT,
               'guide', p.attributes->>'guide',
               'tax_rate_bps', coalesce((p.attributes->>'tax_rate_bps')::INT, 1300),
               'modifier_groups', coalesce(p.attributes->'modifier_groups', '[]'::jsonb),
               'sold_out', coalesce((p.attributes->>'stock_qty')::INT, 1) <= 0)
             ORDER BY p.attributes->>'category' NULLS LAST, p.name)
        FROM products p
       WHERE p.org_id = s.org_id AND p.is_active AND p.vertical_type = 'RETAIL'
         AND coalesce((p.attributes->>'online_hidden')::BOOLEAN, false) = false), '[]'::jsonb))
    FROM online.stores s JOIN organizations o ON o.id = s.org_id
   WHERE s.slug = lower(trim(p_slug))
$function$;

COMMIT;
