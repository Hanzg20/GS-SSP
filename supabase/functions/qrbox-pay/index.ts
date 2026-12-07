// Aegis QR: the customer pays for a machine start on their phone through the store's Nuvei account
// (Simply Connect). Called from web/ourea-scan (?q=<token>) without a login: the sticker's QR secret is
// the credential. Packages, prices and limits are the database's (docs/migrations/2026-12-07_aegis_qr.sql).
//
// Actions:
//   open    {token, product_id, email} -> the Nuvei session the phone renders
//   confirm {token, id} -> the payment's status, after asking Nuvei once if our records don't know yet;
//           a payment whose machine didn't start within 20 s is voided right here (qrbox-sweep does
//           the same every 10 s for phones that went away)
//   cancel  {token, id} -> the customer closed the payment without paying
// A payment is PAID only after Nuvei confirmed it to the server; the machine starts only after that.

import { createClient, type SupabaseClient } from "https://esm.sh/@supabase/supabase-js@2.45.4";
import { corsHeaders } from "../_shared/cors.ts";
import { getPaymentStatus, isEmail, loadAccount, openOrder, toAmount } from "../_shared/nuvei-checkout.ts";
import { type VoidDue, voidPayment } from "../_shared/qrbox.ts";

const SUPABASE_URL = Deno.env.get("SUPABASE_URL")!;
const SERVICE_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!;
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

function json(data: unknown, status = 200): Response {
  return new Response(JSON.stringify(data), { status, headers: { ...corsHeaders, "Content-Type": "application/json" } });
}

// deno-lint-ignore no-explicit-any
type Supabase = SupabaseClient<any, "public", any>;

// deno-lint-ignore no-explicit-any
async function rpc(supabase: Supabase, fn: string, args: Record<string, unknown>): Promise<any> {
  const { data, error } = await supabase.rpc(fn, args);
  if (error) throw new Error(`${fn}: ${error.message}`);
  return data;
}

async function open(supabase: Supabase, token: string, productId: string, email: string): Promise<Response> {
  if (!UUID.test(productId)) return json({ error: "bad_request" }, 400);
  if (!isEmail(email)) return json({ error: "bad_email" }, 400);
  const opened = await rpc(supabase, "qrbox_pay_open", { p_token: token, p_product: productId });
  if (!opened?.success) return json({ error: opened?.message ?? "failed" }, 409);

  const account = await loadAccount(supabase, opened.acquirer_account_id);
  if (!account) {
    await rpc(supabase, "qrbox_pay_fail", { p_id: opened.id, p_reason: "account_incomplete" });
    console.error(`[qrbox-pay] Nuvei account ${opened.acquirer_account_id} is not usable (missing ids / secret)`);
    return json({ error: "online_pay_off" }, 409);
  }
  try {
    const order = await openOrder(account, opened.id, opened.amount_cents, email, `${SUPABASE_URL}/functions/v1/qrbox-pay-dmn`);
    await rpc(supabase, "qrbox_pay_attach", { p_id: opened.id, p_session_token: order.sessionToken, p_order_id: order.orderId });
    return json({
      id: opened.id,
      session_token: order.sessionToken,
      merchant_id: account.merchantId,
      merchant_site_id: account.merchantSiteId,
      env: account.env,
      amount: toAmount(opened.amount_cents),
      amount_cents: opened.amount_cents,
      product_name: opened.product_name,
      currency: "CAD",
      country: "CA",
      email,
    });
  } catch (e) {
    console.error(`[qrbox-pay] openOrder failed for ${opened.id}:`, e);
    await rpc(supabase, "qrbox_pay_fail", { p_id: opened.id, p_reason: String(e).slice(0, 200) });
    return json({ error: "gateway_error" }, 502);
  }
}

/** What the phone is told: the payment's state, never more than our records say. */
function view(p: { status: string; minutes?: number | null; paid_seconds?: number | null }): Response {
  return json({ status: p.status, minutes: p.minutes ?? null, paid_seconds: p.paid_seconds ?? null });
}

async function confirm(supabase: Supabase, token: string, id: string): Promise<Response> {
  let p = await rpc(supabase, "qrbox_pay_get", { p_id: id, p_token: token, p_claim_status_check: true });
  if (!p) return json({ error: "not_found" }, 404);

  if ((p.status === "OPEN" || p.status === "FAILED") && p.claimed) {
    // Our records don't know yet: Nuvei is asked, once per payment.
    const account = await loadAccount(supabase, p.acquirer_account_id);
    if (account) {
      const outcome = await getPaymentStatus(account, p.session_token, id);
      if (outcome.kind === "approved") {
        const settled = await rpc(supabase, "qrbox_pay_settle", {
          p_id: id, p_transaction_id: outcome.transactionId, p_paid_cents: outcome.paidCents,
          p_auth_code: outcome.authCode, p_card: outcome.card,
        });
        if (!settled?.success) console.error(`[qrbox-pay] approved but not settled ${id}: ${settled?.message}`);
      } else if (outcome.kind === "declined") {
        await rpc(supabase, "qrbox_pay_fail", { p_id: id, p_reason: outcome.reason });
      } else {
        console.warn(`[qrbox-pay] status of ${id} not known yet: ${outcome.reason}`);
      }
      p = await rpc(supabase, "qrbox_pay_get", { p_id: id, p_token: token, p_claim_status_check: false });
    }
  }

  // Paid, and the box hasn't said the machine started in 20 s (or said it couldn't): give the money back now.
  if (p.status === "VOID_DUE" || ((p.status === "PAID" || p.status === "SENT") && (p.paid_seconds ?? 0) >= 20)) {
    const { data: due } = await supabase.rpc("qrbox_void_claim_one", { p_id: id });
    for (const d of (due ?? []) as VoidDue[]) await voidPayment(supabase, d, "qrbox-pay");
    p = await rpc(supabase, "qrbox_pay_get", { p_id: id, p_token: token, p_claim_status_check: false });
  }
  return view(p);
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: corsHeaders });
  if (req.method !== "POST") return json({ error: "method_not_allowed" }, 405);

  let body: Record<string, unknown>;
  try {
    body = await req.json();
  } catch {
    return json({ error: "bad_request" }, 400);
  }
  const token = typeof body.token === "string" ? body.token : "";
  if (!token || token.length > 64) return json({ error: "bad_request" }, 400);
  const id = typeof body.id === "string" && UUID.test(body.id) ? body.id : "";

  const supabase = createClient(SUPABASE_URL, SERVICE_KEY);
  try {
    switch (body.action) {
      case "open":
        return await open(supabase, token, typeof body.product_id === "string" ? body.product_id : "",
          typeof body.email === "string" ? body.email.trim() : "");
      case "confirm":
        return id ? await confirm(supabase, token, id) : json({ error: "bad_request" }, 400);
      case "cancel": {
        if (!id) return json({ error: "bad_request" }, 400);
        const p = await rpc(supabase, "qrbox_pay_get", { p_id: id, p_token: token, p_claim_status_check: false });
        if (p?.status === "OPEN") await rpc(supabase, "qrbox_pay_fail", { p_id: id, p_reason: "cancelled_by_customer" });
        return json({ ok: true });
      }
      default:
        return json({ error: "bad_request" }, 400);
    }
  } catch (e) {
    console.error("[qrbox-pay]", e);
    return json({ error: "failed" }, 500);
  }
});
