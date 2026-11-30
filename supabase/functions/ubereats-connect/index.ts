// Uber Eats step 5b (docs/uber_eats_design.md, docs/migrations/2026-11-29_uber_eats_connect.sql):
// a merchant connects its own Uber stores from Cael.
//   {action: "start", org_id}                        -> {url}: Uber's sign-in page
//   {action: "exchange", state, code}                -> {connect_id, org_id, org_name, stores, more}
//   {action: "activate", connect_id, store_ids, replace_ids} -> {results}
//       replace_ids: stores another app takes the orders of, that the person agreed to move to us
//   {action: "finish", connect_id}                   -> our copy of the merchant's token is deleted
//   {action: "refresh", org_id}                      -> every linked store's state, as Uber says
//   {action: "disconnect", org_id, store_id}         -> turned off on Uber (PATCH; the merchant can connect again)
// Every answer is {success, message?, ...}.
//
// verify_jwt on, then: a real Cael user with catalog.manage for that store (asked as the caller), and, until
// platform_settings 'uber_connect_live' is true, a sys admin. The merchant's token never leaves the server.
// Env: UBER_REDIRECT_URI (default Cael's /uber/callback; must be the one in Uber's dashboard), UBER_AUTHORIZE_URL
// (default UBER_AUTH's; Uber's pages disagree on the host and don't give the sandbox one).

import { createClient, type SupabaseClient } from "https://esm.sh/@supabase/supabase-js@2.45.4";
import { corsHeaders } from "../_shared/cors.ts";
import { serviceClient, UBER_API, UBER_AUTH, UBER_ENV, uberToken } from "../_shared/uber.ts";
import { otherManager, posUrl, syncIntegration, uberCall } from "../_shared/uber-connect.ts";

const REDIRECT_URI = Deno.env.get("UBER_REDIRECT_URI") ?? "https://cael.si-sky.com/uber/callback";
const AUTHORIZE_URL = Deno.env.get("UBER_AUTHORIZE_URL") ?? `${UBER_AUTH}/oauth/v2/authorize`;
const CLIENT_ID = Deno.env.get("UBER_CLIENT_ID")?.trim() ?? "";
const ID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const MAX_PAGES = 10;

function json(data: unknown, status = 200): Response {
  return new Response(JSON.stringify(data), { status, headers: { ...corsHeaders, "Content-Type": "application/json" } });
}
const no = (message: string, extra: Record<string, unknown> = {}) => json({ success: false, message, ...extra });
const text = (v: unknown, max: number) => (typeof v === "string" ? v.trim().slice(0, max) : "");
const ids = (v: unknown) => (Array.isArray(v) ? [...new Set(v.map((x) => text(x, 64).toLowerCase()).filter((x) => ID.test(x)))] : []);

async function sha256(s: string): Promise<string> {
  const d = new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(s)));
  return Array.from(d, (b) => b.toString(16).padStart(2, "0")).join("");
}

interface Listed { id: string; name: string; address: string; other: boolean }
interface Outcome { id: string; ok: boolean; message?: string; detail?: string; integration?: string | null }

/** Every store the merchant's token sees. more = there were still others after MAX_PAGES. */
async function merchantStores(token: string): Promise<{ stores?: Listed[]; more?: boolean; http: number }> {
  const stores: Listed[] = [];
  let key = "";
  for (let page = 0; page < MAX_PAGES; page++) {
    const r = await uberCall(`${UBER_API}/v1/eats/stores?limit=50${key ? `&start_key=${encodeURIComponent(key)}` : ""}`, token);
    // deno-lint-ignore no-explicit-any
    let d: any = null;
    if (r.http === 200) { try { d = JSON.parse(r.text); } catch { /* not JSON */ } }
    if (!Array.isArray(d?.stores)) {
      console.error(`[ubereats-connect] stores: ${r.http} ${r.text.slice(0, 200)}`);
      return { http: r.http };
    }
    for (const s of d.stores) {
      const id = text(s?.store_id, 64).toLowerCase();
      if (!ID.test(id) || stores.some((x) => x.id === id)) continue;
      const l = s.location ?? {};
      stores.push({
        id,
        name: text(s.name, 80),
        address: [l.address, l.city, l.postal_code].map((x) => text(x, 100)).filter(Boolean).join(", "),
        other: otherManager(s.pos_data, CLIENT_ID),
      });
    }
    key = typeof d.next_key === "string" ? d.next_key : "";
    if (!key) return { stores, more: false, http: 200 };
  }
  return { stores, more: true, http: 200 };
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: corsHeaders });
  if (req.method !== "POST") return json({ success: false, message: "method_not_allowed" }, 405);
  let b: Record<string, unknown>;
  try { b = await req.json(); } catch { return json({ success: false, message: "bad_request" }, 400); }

  const auth = req.headers.get("Authorization") ?? "";
  const caller = createClient(Deno.env.get("SUPABASE_URL")!, Deno.env.get("SUPABASE_ANON_KEY")!, {
    global: { headers: { Authorization: auth } }, auth: { persistSession: false },
  });
  const { data: who } = await caller.auth.getUser(auth.replace(/^Bearer /, ""));
  const user = who?.user;
  // Terminals sign in anonymously: never them.
  if (!user || user.is_anonymous) return json({ success: false, message: "unauthorized" }, 401);
  const db: SupabaseClient = serviceClient();

  /** null = allowed, else why not. Asked again at every step: rights may have changed meanwhile. */
  const refused = async (org: string): Promise<string | null> => {
    if (!ID.test(org)) return "bad_request";
    const { data: can } = await caller.rpc("has_permission_for_org", { target_permission: "catalog.manage", target_org_id: org });
    if (can !== true) return "forbidden";
    const { data: live } = await db.rpc("online_uber_connect_live");
    if (live === true) return null;
    const { data: admin } = await caller.rpc("is_sys_admin");
    return admin === true ? null : "not_live";
  };
  const audit = async (org: string, action: string, storeId: string, details: unknown) => {
    const { error } = await db.rpc("online_uber_connect_audit", {
      p_user: user.id, p_org: org, p_action: action, p_uber_store_id: storeId, p_details: details,
    });
    if (error) console.error("[ubereats-connect] audit:", error.message);
  };

  switch (b.action) {
    case "start": {
      const org = text(b.org_id, 64).toLowerCase();
      const why = await refused(org);
      if (why) return no(why);
      if (!CLIENT_ID) return no("not_configured");
      const state = Array.from(crypto.getRandomValues(new Uint8Array(32)), (x) => x.toString(16).padStart(2, "0")).join("");
      const { error } = await db.rpc("online_uber_connect_start", {
        p_state_hash: await sha256(state), p_user: user.id, p_org: org, p_env: UBER_ENV,
      });
      if (error) { console.error("[ubereats-connect] start:", error.message); return no("db"); }
      const url = new URL(AUTHORIZE_URL);
      const params = { client_id: CLIENT_ID, response_type: "code", redirect_uri: REDIRECT_URI, scope: "eats.pos_provisioning", state };
      for (const [k, v] of Object.entries(params)) url.searchParams.set(k, v);
      return json({ success: true, url: url.toString() });
    }

    case "exchange": {
      const state = text(b.state, 200), code = text(b.code, 4000);
      if (!state || !code) return no("bad_request");
      const { data: c, error } = await db.rpc("online_uber_connect_take", {
        p_state_hash: await sha256(state), p_user: user.id, p_env: UBER_ENV,
      });
      if (error) { console.error("[ubereats-connect] take:", error.message); return no("db"); }
      if (!c) return no("bad_state");
      const why = await refused(c.org_id);
      if (why) return no(why);
      let http = 0, raw = "";
      try {
        const r = await fetch(`${UBER_AUTH}/oauth/v2/token`, {
          method: "POST",
          headers: { "Content-Type": "application/x-www-form-urlencoded" },
          body: new URLSearchParams({
            client_id: CLIENT_ID, client_secret: Deno.env.get("UBER_CLIENT_SECRET") ?? "",
            grant_type: "authorization_code", redirect_uri: REDIRECT_URI, code,
          }),
          signal: AbortSignal.timeout(10000),
        });
        http = r.status;
        raw = await r.text();
      } catch (e) {
        console.error("[ubereats-connect] token:", String(e).slice(0, 200));
        return no("uber_unreachable");
      }
      // deno-lint-ignore no-explicit-any
      let t: any = {};
      try { t = JSON.parse(raw) ?? {}; } catch { /* not JSON */ }
      if (http !== 200 || typeof t.access_token !== "string") {
        // Uber's error code only: the answer itself may carry a token.
        console.error(`[ubereats-connect] token: ${http} ${text(t.error, 80)}`);
        return no("uber_refused", { detail: text(t.error, 80) || `HTTP ${http}` });
      }
      const list = await merchantStores(t.access_token);
      if (!list.stores) return no("stores_failed", { detail: `HTTP ${list.http}` });
      const { data: links, error: el } = await db.rpc("online_uber_links_of", { p_ids: list.stores.map((s) => s.id) });
      if (el) { console.error("[ubereats-connect] links:", el.message); return no("db"); }
      // Nothing to pick: the merchant's token isn't kept at all.
      if (list.stores.length) {
        const { error: es } = await db.rpc("online_uber_connect_save", {
          p_id: c.id, p_token: t.access_token, p_expires_in: Math.round(Number(t.expires_in)) || 1800, p_stores: list.stores,
        });
        if (es) { console.error("[ubereats-connect] save:", es.message); return no("db"); }
      }
      return json({
        success: true, connect_id: c.id, org_id: c.org_id, org_name: c.org_name, more: list.more,
        stores: list.stores.map((s) => ({ ...s, linked: !links?.[s.id] ? null : links[s.id] === c.org_id ? "here" : "elsewhere" })),
      });
    }

    case "activate": {
      const connectId = text(b.connect_id, 64).toLowerCase();
      const wanted = ids(b.store_ids), replace = new Set(ids(b.replace_ids));
      if (!ID.test(connectId) || !wanted.length || wanted.length > 50) return no("bad_request");
      const { data: c, error } = await db.rpc("online_uber_connect_get", { p_id: connectId, p_user: user.id, p_env: UBER_ENV });
      if (error) { console.error("[ubereats-connect] get:", error.message); return no("db"); }
      if (!c) return no("expired");
      const why = await refused(c.org_id);
      if (why) return no(why);
      const listed = new Map(((c.stores ?? []) as Listed[]).map((s) => [s.id, s]));

      const activate = async (id: string): Promise<Outcome> => {
        const s = listed.get(id);
        if (!s) return { id, ok: false, message: "not_yours" };
        if (s.other && !replace.has(id)) return { id, ok: false, message: "other_manager" };
        const { data: l, error: e1 } = await db.rpc("online_uber_connect_link", {
          p_org: c.org_id, p_uber_store_id: id, p_name: s.name, p_user: user.id,
        });
        if (e1) { console.error("[ubereats-connect] link:", e1.message); return { id, ok: false, message: "db" }; }
        if (!l?.success) return { id, ok: false, message: l?.message ?? "db" };
        const r = await uberCall(posUrl(id), c.access_token, "POST", { is_order_manager: true, integrator_store_id: c.org_id });
        const took = r.http >= 200 && r.http < 300;
        console.log(`[ubereats-connect] activate ${id}: ${r.http}${took ? "" : " " + r.text.slice(0, 200)}`);
        if (r.http >= 400 && r.http < 500 && r.http !== 408) {
          // A clear no. Anything else (timeout, 5xx) may have gone through: the link stays until Uber tells.
          if (l.created) {
            const { error: eu } = await db.rpc("online_uber_connect_unlink", { p_org: c.org_id, p_uber_store_id: id });
            if (eu) console.error("[ubereats-connect] unlink:", eu.message);
          }
          await audit(c.org_id, "uber.connect_refused", id, { http: r.http });
          return { id, ok: false, message: "uber_refused", detail: `HTTP ${r.http}` };
        }
        // Uber's own word, not our request's: it may need a moment.
        let now = await syncIntegration(db, id);
        for (let i = 0; i < 2 && (!now.integration || now.integration === "OFF"); i++) {
          await new Promise((f) => setTimeout(f, 1500));
          now = await syncIntegration(db, id);
        }
        await audit(c.org_id, "uber.connect", id, { http: r.http, integration: now.integration, replaced: s.other });
        const ok = now.integration === "ACTIVE" || now.integration === "PENDING";
        return { id, ok, integration: now.integration, ...(ok ? {} : { message: "unconfirmed" }) };
      };

      const results: Outcome[] = [];
      for (let i = 0; i < wanted.length; i += 5) results.push(...await Promise.all(wanted.slice(i, i + 5).map(activate)));
      return json({ success: results.every((r) => r.ok), results });
    }

    case "finish": {
      const connectId = text(b.connect_id, 64).toLowerCase();
      if (!ID.test(connectId)) return no("bad_request");
      const { error } = await db.rpc("online_uber_connect_finish", { p_id: connectId, p_user: user.id });
      return error ? no("db") : json({ success: true });
    }

    case "refresh": {
      const org = text(b.org_id, 64).toLowerCase();
      const why = await refused(org);
      if (why) return no(why);
      const { data: linked, error } = await caller.rpc("cmp_uber_stores", { p_org: org });
      if (error) return no("db");
      const stores = (linked?.stores ?? []) as { uber_store_id: string }[];
      const all = await Promise.all(stores.map((s) => syncIntegration(db, s.uber_store_id)));
      return all.every((x) => x.integration) ? json({ success: true }) : no("unconfirmed");
    }

    case "disconnect": {
      const org = text(b.org_id, 64).toLowerCase(), id = text(b.store_id, 64).toLowerCase();
      const why = await refused(org);
      if (why) return no(why);
      if (!ID.test(id)) return no("bad_request");
      const { data: links, error: e0 } = await db.rpc("online_uber_links_of", { p_ids: [id] });
      if (e0) return no("db");
      if (links?.[id] !== org) return no("not_linked");
      const { data: open, error: e1 } = await db.rpc("online_uber_open_orders", { p_org: org });
      if (e1) return no("db");
      if (open > 0) return no("open_orders", { count: open });
      const token = await uberToken(db);
      if (!token) return no("uber_unreachable");
      const r = await uberCall(posUrl(id), token, "PATCH", { integration_enabled: false });
      console.log(`[ubereats-connect] disconnect ${id}: ${r.http} ${r.text.slice(0, 200)}`);
      const now = await syncIntegration(db, id);
      let off = now.integration === "OFF";
      // Uber lets us neither change nor read it: we have no access to this store any more.
      const gone = (http: number) => http === 403 || http === 404;
      if (!off && gone(r.http) && gone(now.http)) {
        const { error: e2 } = await db.rpc("online_uber_integration_set", { p_uber_store_id: id, p_integration: "OFF" });
        off = !e2;
      }
      await audit(org, "uber.disconnect", id, { http: r.http, integration: off ? "OFF" : now.integration });
      if (off) return json({ success: true });
      return r.http >= 400 && r.http < 500 ? no("uber_refused", { detail: `HTTP ${r.http}` }) : no("unconfirmed");
    }
  }
  return json({ success: false, message: "bad_request" }, 400);
});
