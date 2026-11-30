// Uber Eats, merchant-delivered orders: tells Uber "started" / "delivered"
// (docs/migrations/2026-11-30_uber_eats_delivery_status.sql). Called by ubereats-action right after the
// driver's tap, and by ubereats-orders (cron) for what Uber hasn't taken yet. The database says what is
// due and claims it, so the two never send one status twice. Uber's "arriving" isn't used: nobody here
// taps it, and Uber doesn't require every status.

import type { SupabaseClient } from "https://esm.sh/@supabase/supabase-js@2.45.4";
import { UBER_API, uberDeliveryToken } from "./uber.ts";

/**
 * Whether Uber's answer is a refusal no retry can change. Not: no answer, 401 / 403 (a token or a scope
 * Uber may still give us), 408, 429, anything 5xx.
 */
export const refusedForGood = (http: number): boolean => http >= 400 && http < 500 && ![401, 403, 408, 429].includes(http);

interface Due { id: string; external_id: string; external_code: string | null; status: string }

/** Sends every delivery status that is due; how many Uber took. Never throws. */
export async function pushDeliveryStatuses(db: SupabaseClient): Promise<number> {
  let taken = 0;
  try {
    const { data, error } = await db.rpc("online_uber_delivery_claim");
    if (error) { console.error("[uber-delivery] claim:", error.message); return 0; }
    const due = (data ?? []) as Due[];
    if (!due.length) return 0;
    const token = await uberDeliveryToken(db);

    const send = async (d: Due) => {
      let http = 0, text = "";
      if (!token.token) {
        text = `no permission: ${token.error ?? "no token"}`;
      } else {
        try {
          const r = await fetch(`${UBER_API}/v1/eats/orders/${encodeURIComponent(d.external_id)}/restaurantdelivery/status`, {
            method: "POST",
            headers: { Authorization: `Bearer ${token.token}`, "Content-Type": "application/json" },
            body: JSON.stringify({ status: d.status }),
            signal: AbortSignal.timeout(10000),
          });
          http = r.status;
          text = `http ${http}: ${(await r.text()).slice(0, 150)}`;
        } catch (e) {
          http = 0;
          text = `no answer: ${String(e).slice(0, 150)}`;
        }
      }
      const ok = http >= 200 && http < 300;
      if (ok) taken++;
      console.log(`[uber-delivery] ${d.external_code ?? d.external_id} ${d.status}: ${ok ? "ok" : text}`);
      const { error: e } = await db.rpc("online_uber_delivery_done", {
        p_id: d.id, p_status: d.status, p_ok: ok, p_final: !ok && refusedForGood(http), p_result: ok ? null : text,
      });
      if (e) console.error("[uber-delivery] done:", e.message);
    };
    for (let i = 0; i < due.length; i += 5) await Promise.all(due.slice(i, i + 5).map(send));
  } catch (e) {
    console.error("[uber-delivery]", e);
  }
  return taken;
}
