-- 2026-12-06: "Regular · order 14" on Ourea's online order notes (owner, after the 胖达 reference: staff see a
-- regular at a glance). online_store_orders adds customer_orders to each order: how many paid orders the same
-- phone has placed at this org up to and including this one (rejected / cancelled not counted). Arke orders
-- only: Uber's numbers are relay numbers, never the same customer twice. Null = unknown.

CREATE INDEX IF NOT EXISTS online_orders_org_phone_idx
    ON online.orders (org_id, customer_phone) WHERE paid_at IS NOT NULL AND customer_phone IS NOT NULL;

CREATE OR REPLACE FUNCTION public.online_store_orders()
 RETURNS jsonb
 LANGUAGE sql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
  SELECT coalesce(jsonb_agg(
           online.order_json(o, true) || jsonb_build_object('customer_orders',
             CASE WHEN o.channel = 'ARKE' AND nullif(o.customer_phone, '') IS NOT NULL THEN
               (SELECT count(*) FROM online.orders p
                 WHERE p.org_id = o.org_id
                   AND p.channel = 'ARKE'
                   AND p.customer_phone = o.customer_phone
                   AND p.paid_at IS NOT NULL
                   AND p.paid_at <= coalesce(o.paid_at, now())
                   AND p.status NOT IN ('REJECTED', 'CANCELLED'))
             END)
           ORDER BY o.paid_at DESC), '[]'::jsonb)
    FROM online.orders o
   WHERE o.org_id = dine_device_org()
     AND (o.status IN ('NEW', 'ACCEPTED', 'READY', 'OUT_FOR_DELIVERY')
          OR o.status IN ('PICKED_UP', 'DELIVERED', 'REJECTED', 'CANCELLED') AND o.paid_at > now() - interval '12 hours'
          OR online.cancel_alert(o))
$function$;
