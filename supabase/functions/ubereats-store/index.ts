// Uber Eats step 5a (docs/uber_eats_design.md, docs/migrations/2026-11-28_uber_eats_store_status.sql):
// Ourea reads, pauses and resumes its store on Uber Eats.
//   {action: "status"}                                 -> what Uber says now, per linked Uber store
//   {action: "pause", minutes, staff_name, device_sn}  -> no new Uber orders for that many minutes
//   {action: "resume", staff_name, device_sn}          -> new orders again
// GET / POST /v1/eats/store/{id}/status ("store", not "stores": that one is 404, checked in sandbox).
// Reading works with the orders token; changing needs eats.store.status.write (uberStatusToken).
// The answer's stores are always read back from Uber, and success is true only if Uber took the change
// for every linked store. -> {success, message?, stores: [{id, name, status, offline_reason, error}]}
//
// verify_jwt on: a signed-in terminal; its store comes from device_auth_map, never from the body.

import { corsHeaders } from "../_shared/cors.ts";
import { serviceClient, UBER_API, uberStatusToken, uberToken } from "../_shared/uber.ts";

function json(data: unknown, status = 200): Response {
  return new Response(JSON.stringify(data), { status, headers: { ...corsHeaders, "Content-Type": "application/json" } });
}

function jwtSub(authHeader: string | null): string | null {
  const payload = authHeader?.startsWith("Bearer ") ? authHeader.slice(7).split(".")[1] : undefined;
  if (!payload) return null;
  try {
    const claims = JSON.parse(atob(payload.replace(/-/g, "+").replace(/_/g, "/")));
    return typeof claims.sub === "string" ? claims.sub : null;
  } catch {
    return null;
  }
}

interface Store { id: string; name: string | null }

async function statusCall(token: string, storeId: string, body?: unknown): Promise<{ ok: boolean; http: number; text: string }> {
  try {
    const r = await fetch(`${UBER_API}/v1/eats/store/${encodeURIComponent(storeId)}/status`, {
      method: body ? "POST" : "GET",
      headers: { Authorization: `Bearer ${token}`, ...(body ? { "Content-Type": "application/json" } : {}) },
      body: body ? JSON.stringify(body) : undefined,
      signal: AbortSignal.timeout(8000),
    });
    return { ok: r.ok, http: r.status, text: (await r.text()).slice(0, 300) };
  } catch (e) {
    return { ok: false, http: 0, text: String(e).slice(0, 200) };
  }
}

async function readStatus(token: string | null, s: Store) {
  if (!token) return { ...s, status: null, offline_reason: null, error: "no_token" };
  const r = await statusCall(token, s.id);
  try {
    const d = r.ok ? JSON.parse(r.text) : null;
    if (typeof d?.status === "string") return { ...s, status: d.status, offline_reason: d.offlineReason ?? d.offline_reason ?? null, error: null };
  } catch { /* not JSON */ }
  console.error(`[ubereats-store] status of ${s.id}: ${r.http} ${r.text}`);
  return { ...s, status: null, offline_reason: null, error: `uber_${r.http || "unreachable"}` };
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: corsHeaders });
  if (req.method !== "POST") return json({ success: false, message: "method_not_allowed" }, 405);

  let b: Record<string, unknown>;
  try { b = await req.json(); } catch { return json({ success: false, message: "bad_request" }, 400); }
  const action = b?.action;
  if (action !== "status" && action !== "pause" && action !== "resume") return json({ success: false, message: "bad_request" }, 400);
  const minutes = typeof b.minutes === "number" && Number.isFinite(b.minutes) ? Math.round(b.minutes) : 0;
  if (action === "pause" && (minutes < 5 || minutes > 1440)) return json({ success: false, message: "bad_minutes" }, 400);
  const staff = typeof b.staff_name === "string" ? b.staff_name.slice(0, 40) : null;
  const sn = typeof b.device_sn === "string" ? b.device_sn.slice(0, 64) : null;

  const uid = jwtSub(req.headers.get("Authorization"));
  if (!uid) return json({ success: false, message: "unauthorized" }, 401);
  const db = serviceClient();
  const { data: device } = await db.from("device_auth_map").select("org_id")
    .eq("auth_user_id", uid).not("org_id", "is", null).order("created_at", { ascending: false }).limit(1).maybeSingle();
  const org = device?.org_id as string | undefined;
  if (!org) return json({ success: false, message: "not_a_store_terminal" }, 403);

  const { data, error } = await db.rpc("online_uber_org_stores", { p_org: org });
  if (error) { console.error("[ubereats-store] stores:", error.message); return json({ success: false, message: "db" }, 500); }
  const stores = (data ?? []) as Store[];
  if (!stores.length) return json(action === "status" ? { success: true, stores: [] } : { success: false, message: "no_uber_store", stores: [] });

  let success = true, message: string | undefined;
  if (action !== "status") {
    const t = await uberStatusToken(db);
    const until = action === "pause" ? new Date(Date.now() + minutes * 60000) : null;
    const status = action === "pause" ? "PAUSED" : "ONLINE";
    const body = until
      // Uber's documented format: whole seconds, Z.
      ? { status, paused_until: until.toISOString().replace(/\.\d{3}Z$/, "Z"), reason: "Paused by the store" }
      : { status, reason: "Resumed by the store" };
    await Promise.all(stores.map(async (s) => {
      let ok = false, result: string;
      if (!t.token) {
        result = t.error === "invalid_scope" ? "uber_no_permission" : "uber_no_token";
      } else {
        const r = await statusCall(t.token, s.id, body);
        ok = r.ok;
        result = r.ok ? "ok" : r.http === 401 || r.http === 403 ? `uber_no_permission (${r.http})` : `uber_${r.http || "unreachable"}: ${r.text}`;
      }
      console.log(`[ubereats-store] ${status} ${s.id}: ${result}`);
      if (!ok) { success = false; message = result.slice(0, 160); }
      const { error: le } = await db.rpc("online_uber_status_logged", {
        p_org: org, p_uber_store_id: s.id, p_status: status, p_until: until?.toISOString() ?? null,
        p_ok: ok, p_result: result, p_staff_name: staff, p_device_sn: sn,
      });
      if (le) console.error("[ubereats-store] log:", le.message);
    }));
  }

  const token = await uberToken(db);
  return json({ success, message, stores: await Promise.all(stores.map((s) => readStatus(token, s))) });
});
