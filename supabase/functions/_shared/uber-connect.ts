// Uber Eats integration of a store (step 5b): pos_data read with our own token, and what it means.
import { type SupabaseClient } from "https://esm.sh/@supabase/supabase-js@2.45.4";
import { UBER_API, uberToken } from "./uber.ts";

export type Integration = "PENDING" | "ACTIVE" | "NOT_MANAGER" | "OFF";

const UUID = /[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/gi;

/** Uber's pos_data as our state; null = not an answer we can read. Only a clear "it's us" is ACTIVE. */
// deno-lint-ignore no-explicit-any
export function integrationOf(d: any, clientId: string): Integration | null {
  if (!d || typeof d !== "object" || typeof d.integration_enabled !== "boolean") return null;
  if (!d.integration_enabled) return "OFF";
  if (d.is_order_manager_pending === true) return "PENDING";
  return !!clientId && d.order_manager_client_id === clientId ? "ACTIVE" : "NOT_MANAGER";
}

/** Another app takes this store's orders: connecting us replaces it (pos_data as the merchant's store list shows it). */
// deno-lint-ignore no-explicit-any
export function otherManager(pos: any, clientId: string): boolean {
  const id = pos?.order_manager_client_id;
  return typeof id === "string" && id.trim() !== "" && id !== clientId;
}

/**
 * The store ids a store.* webhook may be about, most likely first. Its payload isn't published, so every
 * place Uber puts ids elsewhere is looked at; the caller only acts on ids we know, after asking Uber.
 */
// deno-lint-ignore no-explicit-any
export function eventStoreIds(ev: any): string[] {
  const m = ev?.meta ?? {};
  const out: string[] = [];
  for (const v of [m.user_id, ev?.store_id, m.store_id, m.resource_id, ev?.resource_id, ev?.user_id, ev?.resource_href, m.resource_href]) {
    if (typeof v !== "string") continue;
    for (const id of v.match(UUID) ?? []) if (!out.includes(id.toLowerCase())) out.push(id.toLowerCase());
  }
  return out;
}

export const posUrl = (storeId: string) => `${UBER_API}/v1/eats/stores/${encodeURIComponent(storeId)}/pos_data`;

/** One call to Uber; http 0 = no answer. */
export async function uberCall(url: string, token: string, method = "GET", body?: unknown): Promise<{ http: number; text: string }> {
  try {
    const r = await fetch(url, {
      method,
      headers: { Authorization: `Bearer ${token}`, ...(body ? { "Content-Type": "application/json" } : {}) },
      body: body ? JSON.stringify(body) : undefined,
      signal: AbortSignal.timeout(10000),
    });
    return { http: r.status, text: await r.text() };
  } catch (e) {
    return { http: 0, text: String(e).slice(0, 200) };
  }
}

/** Asks Uber what a store's integration is and keeps the answer; null = Uber couldn't tell (nothing changed). */
export async function syncIntegration(db: SupabaseClient, storeId: string): Promise<{ integration: Integration | null; http: number }> {
  const token = await uberToken(db);
  if (!token) return { integration: null, http: 0 };
  const r = await uberCall(posUrl(storeId), token);
  let integration: Integration | null = null;
  if (r.http === 200) {
    try { integration = integrationOf(JSON.parse(r.text), Deno.env.get("UBER_CLIENT_ID")?.trim() ?? ""); } catch { /* not JSON */ }
  }
  if (!integration) {
    console.error(`[uber] pos_data of ${storeId}: ${r.http} ${r.text.slice(0, 200)}`);
    return { integration: null, http: r.http };
  }
  const { error } = await db.rpc("online_uber_integration_set", { p_uber_store_id: storeId, p_integration: integration });
  if (error) {
    console.error("[uber] integration_set:", error.message);
    return { integration: null, http: r.http };
  }
  return { integration, http: r.http };
}
