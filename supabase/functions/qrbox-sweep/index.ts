// Aegis QR sweep: gives back the money of payments whose machine never started (no "started" from
// the box within 20 s of Nuvei's approval, the box said it couldn't, a second payment while one was
// running, or an approval that came too late), and settles payments the phone left behind: an OPEN
// payment 6 minutes old is asked about at Nuvei once (its DMN may never come); approved = recorded, and
// being past the start window it is voided like the rest. Woken every 10 s by pg_cron (qrbox.sweep_kick) only
// when something is due. docs/migrations/2026-12-07_aegis_qr.sql.
//
// verify_jwt off and no secret on purpose: it only acts on what the database says is due (each void
// at most 5 tries, 30 s apart), so anyone calling it can at most make that happen a few seconds early.

import { createClient } from "https://esm.sh/@supabase/supabase-js@2.45.4";
import { corsHeaders } from "../_shared/cors.ts";
import { getPaymentStatus, loadAccount } from "../_shared/nuvei-checkout.ts";
import { type VoidDue, voidPayment } from "../_shared/qrbox.ts";

const SUPABASE_URL = Deno.env.get("SUPABASE_URL")!;
const SERVICE_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!;

function json(data: unknown, status = 200): Response {
  return new Response(JSON.stringify(data), { status, headers: { ...corsHeaders, "Content-Type": "application/json" } });
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: corsHeaders });
  if (req.method !== "POST") return json({ error: "method_not_allowed" }, 405);
  const supabase = createClient(SUPABASE_URL, SERVICE_KEY);

  const abandoned: Record<string, string> = {};
  const { data: open, error: openError } = await supabase.rpc("qrbox_sweep_open_claim");
  if (openError) console.error("[qrbox-sweep] open claim failed:", openError);
  for (const o of (open ?? []) as { id: string; acquirer_account_id: string; session_token: string }[]) {
    const account = await loadAccount(supabase, o.acquirer_account_id);
    const outcome = account ? await getPaymentStatus(account, o.session_token, o.id) : { kind: "unknown" as const, reason: "no account" };
    if (outcome.kind === "approved") {
      const { data: s, error: e } = await supabase.rpc("qrbox_pay_settle", {
        p_id: o.id, p_transaction_id: outcome.transactionId, p_paid_cents: outcome.paidCents,
        p_auth_code: outcome.authCode, p_card: outcome.card,
      });
      abandoned[o.id] = e ? `settle failed: ${e.message}` : `approved -> ${s?.status ?? s?.message}`;
    } else {
      await supabase.rpc("qrbox_pay_fail", { p_id: o.id, p_reason: `abandoned: ${outcome.kind} ${"reason" in outcome ? outcome.reason : ""}`.trim() });
      abandoned[o.id] = outcome.kind;
    }
  }

  const { data: due, error } = await supabase.rpc("qrbox_sweep_claim");
  if (error) {
    console.error("[qrbox-sweep] claim failed:", error);
    return json({ error: "failed" }, 500);
  }
  const voids: Record<string, string> = {};
  for (const d of (due ?? []) as VoidDue[]) voids[d.id] = await voidPayment(supabase, d, "qrbox-sweep");
  if (Object.keys(voids).length || Object.keys(abandoned).length) console.log("[qrbox-sweep]", JSON.stringify({ abandoned, voids }));
  return json({ abandoned, voids });
});
