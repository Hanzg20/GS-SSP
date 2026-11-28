// Uber Eats step 4 (docs/uber_eats_design.md, docs/migrations/2026-11-28_uber_eats_menu.sql): keeps the menu
// on Uber the store's Cael menu, for Uber stores a sys admin turned "menu from Cael" on.
//   1. each store whose menu changed (claimed by online_uber_menu_claim): the whole menu,
//      PUT /v2/eats/stores/{id}/menus (Uber replaces everything; 204 = taken);
//   2. each dish that only ran out / came back (online_uber_items_claim): one item update,
//      POST /v2/eats/stores/{id}/menus/items/{product id} with its suspension (204 = taken).
// Outcomes go back to the database (online_uber_menu_done / online_uber_item_done), which retries what failed.
//
// Woken every minute by pg_cron (online.uber_menu_kick) when something is due, and by Cael's "push now".
// verify_jwt off and no secret on purpose, like arke-sweep: it only does what the database says is due.

import { serviceClient, UBER_API, uberToken } from "../_shared/uber.ts";
import { buildMenu, soldOutSuspension, type MenuSource } from "../_shared/uber-menu.ts";

const json = (data: unknown, status = 200) => new Response(JSON.stringify(data), { status, headers: { "Content-Type": "application/json" } });

async function uberCall(token: string, method: string, path: string, body: unknown): Promise<{ ok: boolean; http: number; text: string }> {
  try {
    const r = await fetch(`${UBER_API}${path}`, {
      method,
      headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(20000),
    });
    return { ok: r.ok, http: r.status, text: (await r.text()).slice(0, 400) };
  } catch (e) {
    return { ok: false, http: 0, text: String(e).slice(0, 200) };
  }
}

Deno.serve(async (req: Request) => {
  if (req.method !== "POST") return json({ error: "method_not_allowed" }, 405);
  const db = serviceClient();
  const out: { menus: Record<string, string>; items: Record<string, string> } = { menus: {}, items: {} };

  const { data: stores, error: e1 } = await db.rpc("online_uber_menu_claim");
  if (e1) { console.error("[ubereats-menu] menu claim:", e1.message); return json({ error: "db" }, 500); }
  const { data: dishes, error: e2 } = await db.rpc("online_uber_items_claim");
  if (e2) console.error("[ubereats-menu] items claim:", e2.message);
  const storeList = (stores ?? []) as { uber_store_id: string; org_id: string; price_markup_bps: number; claimed_at: string }[];
  const itemList = (dishes ?? []) as { uber_store_id: string; product_id: string; sold_out: boolean; queued_at: string }[];
  if (!storeList.length && !itemList.length) return json(out);

  const token = await uberToken(db);
  if (!token) {
    for (const s of storeList) await db.rpc("online_uber_menu_done", { p_uber_store_id: s.uber_store_id, p_claimed_at: s.claimed_at, p_ok: false, p_result: "no Uber token", p_items: null });
    for (const i of itemList) await db.rpc("online_uber_item_done", { p_uber_store_id: i.uber_store_id, p_product_id: i.product_id, p_queued_at: i.queued_at, p_ok: false, p_http: 0, p_result: "no Uber token" });
    return json({ error: "no_token" }, 500);
  }

  // 1. whole menus
  for (const s of storeList) {
    let ok = false, result = "", count: number | null = null;
    const { data: src, error } = await db.rpc("online_uber_menu_source", { p_org: s.org_id });
    if (error || !src) {
      result = `source: ${error?.message ?? "none"}`;
    } else {
      const built = buildMenu(src as MenuSource, s.price_markup_bps ?? 0);
      if (built.problem) {
        // Never upload an empty / never-open menu: Uber would replace the store's menu with nothing.
        result = built.problem;
      } else {
        const r = await uberCall(token, "PUT", `/v2/eats/stores/${encodeURIComponent(s.uber_store_id)}/menus`, built.body);
        ok = r.ok;
        count = built.dishes;
        result = r.ok ? `ok: ${built.dishes} dishes` : `http ${r.http}: ${r.text}`;
      }
    }
    console.log(`[ubereats-menu] menu ${s.uber_store_id}: ${result}`);
    out.menus[s.uber_store_id] = result;
    const { error: ed } = await db.rpc("online_uber_menu_done", { p_uber_store_id: s.uber_store_id, p_claimed_at: s.claimed_at, p_ok: ok, p_result: result, p_items: ok ? count : null });
    if (ed) console.error("[ubereats-menu] menu done:", ed.message);
  }

  // 2. dishes out / back
  const nowS = Math.floor(Date.now() / 1000);
  for (const i of itemList) {
    const r = await uberCall(token, "POST", `/v2/eats/stores/${encodeURIComponent(i.uber_store_id)}/menus/items/${encodeURIComponent(i.product_id)}`,
      { suspension_info: soldOutSuspension(nowS, i.sold_out) });
    const result = r.ok ? (i.sold_out ? "sold out" : "back") : `http ${r.http}: ${r.text}`;
    console.log(`[ubereats-menu] item ${i.uber_store_id}/${i.product_id}: ${result}`);
    out.items[`${i.uber_store_id}/${i.product_id}`] = result;
    const { error: ed } = await db.rpc("online_uber_item_done", { p_uber_store_id: i.uber_store_id, p_product_id: i.product_id, p_queued_at: i.queued_at, p_ok: r.ok, p_http: r.http, p_result: result });
    if (ed) console.error("[ubereats-menu] item done:", ed.message);
  }
  return json(out);
});
