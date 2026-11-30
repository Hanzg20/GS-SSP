// Uber Eats: open orders checked with Uber (docs/migrations/2026-11-30_uber_eats_live_fixes.sql). Uber can finish
// an order without telling us, and a cancel webhook can get lost; either left the order open on Ourea.
// For each order the database hands out (online_uber_orders_claim): read it from Uber, and pass Uber's
// current_state to online_uber_order_state, which decides. No clear answer = nothing changes; asked again later.
// First the delivery statuses Uber hasn't taken yet (_shared/uber-delivery.ts).
//
// Woken by pg_cron (online.uber_orders_kick) only when something is due. verify_jwt off and no secret on
// purpose, like ubereats-menu: a call from anyone else only does what is due anyway.

import { orderUrls, serviceClient, uberToken } from "../_shared/uber.ts";
import { pushDeliveryStatuses } from "../_shared/uber-delivery.ts";

const json = (data: unknown, status = 200) => new Response(JSON.stringify(data), { status, headers: { "Content-Type": "application/json" } });

/** Uber's current_state, or why it couldn't be read. Only an answer about this very order counts. */
async function stateOf(token: string, orderId: string): Promise<{ state?: string; why?: string }> {
  let why = "no_url";
  for (const url of orderUrls("", orderId)) {
    try {
      const r = await fetch(url, { headers: { Authorization: `Bearer ${token}` }, signal: AbortSignal.timeout(8000) });
      if (r.status === 404) { await r.body?.cancel(); why = "http 404"; continue; }
      if (!r.ok) { await r.body?.cancel(); return { why: `http ${r.status}` }; }
      const body = await r.json();
      const o = body?.order ?? body;
      if (o?.id !== orderId) return { why: "another order" };
      return typeof o.current_state === "string" ? { state: o.current_state } : { why: "no current_state" };
    } catch (e) {
      return { why: String(e).slice(0, 120) };
    }
  }
  return { why };
}

Deno.serve(async (req: Request) => {
  if (req.method !== "POST") return json({ error: "method_not_allowed" }, 405);
  const db = serviceClient();
  const told = await pushDeliveryStatuses(db);
  const { data, error } = await db.rpc("online_uber_orders_claim");
  if (error) { console.error("[ubereats-orders] claim:", error.message); return json({ error: "db" }, 500); }
  const orders = (data ?? []) as { id: string; external_id: string; external_code: string | null }[];
  if (!orders.length) return json({ told, checked: 0 });
  const token = await uberToken(db);
  if (!token) { console.error("[ubereats-orders] no Uber token"); return json({ error: "no_token" }, 500); }

  let changed = 0;
  const check = async (o: typeof orders[number]) => {
    const r = await stateOf(token, o.external_id);
    if (!r.state) { console.warn(`[ubereats-orders] ${o.external_code}: not read (${r.why})`); return; }
    const { data: did, error: e } = await db.rpc("online_uber_order_state", { p_id: o.id, p_state: r.state });
    if (e) { console.error(`[ubereats-orders] ${o.external_code}:`, e.message); return; }
    if (did !== "none") { changed++; console.log(`[ubereats-orders] ${o.external_code}: Uber says ${r.state} -> ${did}`); }
  };
  for (let i = 0; i < orders.length; i += 5) await Promise.all(orders.slice(i, i + 5).map(check));
  return json({ told, checked: orders.length, changed });
});
