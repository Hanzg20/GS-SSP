// Arke online ordering: the customer pays their order (food + delivery fee + tax, plus a tip) on
// their phone through the store's Nuvei account, before the store sees it.
// Called from web/ourea-scan (?s=<store>) without a login: the order's own link
// token is the credential. Amounts, tax and limits are the database's
// (docs/migrations/2026-11-16_arke_online_orders.sql); card data only ever goes
// to Nuvei (Simply Connect on the phone).
//
// Actions:
//   open    {token, tip_cents, email, lang} -> the Nuvei session the phone renders
//           (email: the customer's, required by Nuvei; kept on the payment so the paid
//           order's link can be mailed -- _shared/arke-mail.ts; lang: that mail's language)
//   confirm {token, id}  -> PAID (+ pickup_code) / FAILED / PENDING / REVIEW
//   cancel  {token, id}  -> the customer closed the payment without paying
// An order is paid only after Nuvei confirmed it to the server (here through
// getPaymentStatus, or arke-pay-dmn) -- never on the phone's word.

import { createClient, type SupabaseClient } from "https://esm.sh/@supabase/supabase-js@2.45.4";
import { corsHeaders } from "../_shared/cors.ts";
import { getPaymentStatus, isEmail, loadAccount, openOrder, toAmount } from "../_shared/nuvei-checkout.ts";
import { inBackground, mailAndRecord } from "../_shared/arke-mail.ts";

const SUPABASE_URL = Deno.env.get("SUPABASE_URL")!;
const SERVICE_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!;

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

async function open(supabase: Supabase, token: string, tipCents: number, email: string, lang: string): Promise<Response> {
  if (!Number.isInteger(tipCents)) return json({ error: "bad_request" }, 400);
  if (!isEmail(email)) return json({ error: "bad_email" }, 400);
  const opened = await rpc(supabase, "online_pay_open", { p_token: token, p_tip_cents: tipCents, p_email: email, p_lang: lang || null });
  if (!opened?.success) return json({ error: opened?.message ?? "failed" }, 409);

  const account = await loadAccount(supabase, opened.acquirer_account_id);
  if (!account) {
    await rpc(supabase, "online_pay_fail", { p_id: opened.id, p_reason: "account_incomplete" });
    console.error(`[arke-pay] Nuvei account ${opened.acquirer_account_id} is not usable (missing ids / secret)`);
    return json({ error: "online_pay_off" }, 409);
  }

  const total = opened.amount_cents + opened.tip_cents;
  try {
    const order = await openOrder(account, opened.id, total, email, `${SUPABASE_URL}/functions/v1/arke-pay-dmn`);
    await rpc(supabase, "online_pay_attach", { p_id: opened.id, p_session_token: order.sessionToken, p_order_id: order.orderId });
    return json({
      id: opened.id,
      session_token: order.sessionToken,
      merchant_id: account.merchantId,
      merchant_site_id: account.merchantSiteId,
      env: account.env,
      amount: toAmount(total),
      amount_cents: opened.amount_cents,
      tax_cents: opened.tax_cents,
      tip_cents: opened.tip_cents,
      currency: "CAD",
      country: "CA",
      email,
    });
  } catch (e) {
    console.error(`[arke-pay] openOrder failed for ${opened.id}:`, e);
    await rpc(supabase, "online_pay_fail", { p_id: opened.id, p_reason: String(e).slice(0, 200) });
    return json({ error: "gateway_error" }, 502);
  }
}

async function confirm(supabase: Supabase, token: string, id: string): Promise<Response> {
  const p = await rpc(supabase, "online_pay_get", { p_id: id, p_token: token, p_claim_status_check: true });
  if (!p) return json({ error: "not_found" }, 404);
  if (p.status === "PAID") return json({ status: "PAID" });
  // FAILED alone is not final: the decline may be an earlier card in the same Nuvei form, with the next one approved.
  // "Not charged" is said only once Nuvei's own status says so, or when there never was a Nuvei session to pay in.
  if (p.status === "FAILED" && (p.declined_at || !p.session_token)) return json({ status: "FAILED" });
  if (!p.claimed) return json({ status: "PENDING" });   // the one check is used up: the DMN has the last word

  const account = await loadAccount(supabase, p.acquirer_account_id);
  if (!account) return json({ status: "PENDING" });
  const outcome = await getPaymentStatus(account, p.session_token, id);
  if (outcome.kind === "approved") {
    const settled = await rpc(supabase, "online_pay_settle", {
      p_id: id, p_transaction_id: outcome.transactionId, p_paid_cents: outcome.paidCents,
      p_auth_code: outcome.authCode, p_card: outcome.card,
    });
    if (settled?.success) {
      // Only the first settle carries `mail`; a repeat (the DMN got there first) has nothing to send.
      if (settled.mail) inBackground(mailAndRecord(supabase, id, settled.mail));
      return json({ status: "PAID", pickup_code: settled.pickup_code });
    }
    // Charged, but not what we asked for (or a second payment): a person sorts it out, the phone says call the store.
    console.error(`[arke-pay] approved but not settled ${id}: ${settled?.message}`);
    return json({ status: "REVIEW" });
  }
  if (outcome.kind === "declined") {
    // An approved DMN may have settled it while we asked: that wins.
    const now = await rpc(supabase, "online_pay_declined", { p_id: id, p_reason: outcome.reason });
    return json({ status: now === "FAILED" || now === "PAID" ? now : "PENDING" });
  }
  console.warn(`[arke-pay] status of ${id} not known yet: ${outcome.reason}`);
  return json({ status: "PENDING" });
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
  const id = typeof body.id === "string" ? body.id : "";

  const supabase = createClient(SUPABASE_URL, SERVICE_KEY);
  try {
    switch (body.action) {
      case "open":
        return await open(supabase, token, Number(body.tip_cents ?? 0),
          typeof body.email === "string" ? body.email.trim() : "",
          typeof body.lang === "string" ? body.lang.slice(0, 5) : "");
      case "confirm":
        return id ? await confirm(supabase, token, id) : json({ error: "bad_request" }, 400);
      case "cancel": {
        if (!id) return json({ error: "bad_request" }, 400);
        const p = await rpc(supabase, "online_pay_get", { p_id: id, p_token: token, p_claim_status_check: false });
        if (p?.status === "OPEN") await rpc(supabase, "online_pay_fail", { p_id: id, p_reason: "cancelled_by_customer" });
        return json({ ok: true });
      }
      default:
        return json({ error: "bad_request" }, 400);
    }
  } catch (e) {
    console.error("[arke-pay]", e);
    return json({ error: "failed" }, 500);
  }
});
