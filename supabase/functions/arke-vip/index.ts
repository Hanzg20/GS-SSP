// Arke: a signed-in customer buys / tops up the store's VIP card on their phone, paid on the store's own Nuvei
// account (Simply Connect). docs/migrations/2026-12-01_arke_vip_online.sql. Off unless the store turned it on.
// The arke-login session token is the credential; card data only ever goes to Nuvei.
//
// Actions:
//   open    {slug, session, plan_id, email} -> the Nuvei session the phone renders
//   confirm {session, id}  -> PAID (+ balance) / FAILED / PENDING / REVIEW
//   cancel  {session, id}  -> closed without paying
//   pay_order {session, token, tip_cents, email?, lang} -> pays an Arke order (its link token) from the account's VIP
//           balance: PAID + pickup_code + balance, or why not (2026-12-01_arke_wallet.sql; one database transaction)
// The card is credited only after Nuvei confirmed the payment to the server (getPaymentStatus here, once per
// payment, or arke-vip-dmn) -- never on the phone's word.

import { createClient, type SupabaseClient } from "https://esm.sh/@supabase/supabase-js@2.45.4";
import { corsHeaders } from "../_shared/cors.ts";
import { getPaymentStatus, isEmail, loadAccount, openOrder, toAmount } from "../_shared/nuvei-checkout.ts";
import { inBackground, mailAndRecord } from "../_shared/arke-mail.ts";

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
  if (error) throw new Error(`${fn}: ${error.code ?? "error"}`);   // the message may quote values: not logged
  return data;
}

async function open(supabase: Supabase, slug: string, session: string, planId: string, email: string): Promise<Response> {
  if (!slug || !UUID.test(planId)) return json({ error: "bad_request" }, 400);
  if (!isEmail(email)) return json({ error: "bad_email" }, 400);
  const opened = await rpc(supabase, "online_vip_open", { p_slug: slug, p_session: session, p_plan_id: planId, p_email: email });
  if (!opened?.success) return json({ error: opened?.message ?? "failed" }, opened?.message === "signed_out" ? 401 : 409);

  const account = await loadAccount(supabase, opened.acquirer_account_id);
  if (!account) {
    await rpc(supabase, "online_vip_fail", { p_id: opened.id, p_reason: "account_incomplete" });
    console.error(`[arke-vip] Nuvei account ${opened.acquirer_account_id} is not usable`);
    return json({ error: "online_pay_off" }, 409);
  }
  try {
    const order = await openOrder(account, opened.id, opened.amount_cents, email, `${SUPABASE_URL}/functions/v1/arke-vip-dmn`);
    await rpc(supabase, "online_vip_attach", { p_id: opened.id, p_session_token: order.sessionToken, p_order_id: order.orderId });
    return json({
      id: opened.id,
      session_token: order.sessionToken,
      merchant_id: account.merchantId,
      merchant_site_id: account.merchantSiteId,
      env: account.env,
      amount: toAmount(opened.amount_cents),
      amount_cents: opened.amount_cents,
      bonus_cents: opened.bonus_cents,
      currency: "CAD",
      country: "CA",
      email,
    });
  } catch (e) {
    console.error(`[arke-vip] openOrder failed for ${opened.id}:`, String(e).slice(0, 200));
    await rpc(supabase, "online_vip_fail", { p_id: opened.id, p_reason: String(e).slice(0, 200) });
    return json({ error: "gateway_error" }, 502);
  }
}

async function confirm(supabase: Supabase, session: string, id: string): Promise<Response> {
  const p = await rpc(supabase, "online_vip_get", { p_id: id, p_session: session, p_claim: true });
  if (!p) return json({ error: "not_found" }, 404);
  if (p.status === "PAID") return json({ status: "PAID", balance_cents: p.balance_cents });
  if (p.status === "REVIEW") return json({ status: "REVIEW" });
  // A decline may be an earlier card in the same form; "not charged" only on Nuvei's own word or with no session.
  if (p.status === "FAILED" && (p.declined_at || !p.session_token)) return json({ status: "FAILED" });
  if (!p.claimed) return json({ status: "PENDING" });   // the one check is used up: the DMN has the last word

  const account = await loadAccount(supabase, p.acquirer_account_id);
  if (!account) return json({ status: "PENDING" });
  const outcome = await getPaymentStatus(account, p.session_token, id);
  if (outcome.kind === "approved") {
    const settled = await rpc(supabase, "online_vip_settle", {
      p_id: id, p_transaction_id: outcome.transactionId, p_paid_cents: outcome.paidCents,
      p_auth_code: outcome.authCode, p_card: outcome.card,
    });
    if (settled?.success) return json({ status: "PAID", balance_cents: settled.balance_cents });
    console.error(`[arke-vip] approved but not credited ${id}: ${settled?.message}`);
    return json({ status: "REVIEW" });
  }
  if (outcome.kind === "declined") {
    const now = await rpc(supabase, "online_vip_declined", { p_id: id, p_reason: outcome.reason });
    return json({ status: now === "FAILED" ? "FAILED" : now === "PAID" ? "PAID" : now === "REVIEW" ? "REVIEW" : "PENDING" });
  }
  console.warn(`[arke-vip] status of ${id} not known yet: ${outcome.reason}`);
  return json({ status: "PENDING" });
}

async function payOrder(supabase: Supabase, session: string, token: string, tipCents: number, email: string, lang: string): Promise<Response> {
  if (!token || token.length > 64 || !Number.isInteger(tipCents)) return json({ error: "bad_request" }, 400);
  if (email && !isEmail(email)) return json({ error: "bad_email" }, 400);
  const paid = await rpc(supabase, "online_vip_pay_order", {
    p_session: session, p_token: token, p_tip_cents: tipCents, p_email: email || null, p_lang: lang || null,
  });
  if (!paid?.success) {
    const status = paid?.message === "signed_out" ? 401 : 409;
    return json({ error: paid?.message ?? "failed", ...(paid?.balance_cents != null ? { balance_cents: paid.balance_cents } : {}) }, status);
  }
  if (paid.mail && paid.payment_id) inBackground(mailAndRecord(supabase, paid.payment_id, paid.mail));
  return json({ status: "PAID", pickup_code: paid.pickup_code, balance_cents: paid.balance_cents });
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: corsHeaders });
  if (req.method !== "POST") return json({ error: "method_not_allowed" }, 405);

  let body: Record<string, unknown>;
  try {
    body = await req.json();
    if (!body || typeof body !== "object") throw new Error();
  } catch {
    return json({ error: "bad_request" }, 400);
  }
  const session = typeof body.session === "string" ? body.session : "";
  if (session.length < 32 || session.length > 100) return json({ error: "signed_out" }, 401);
  const id = typeof body.id === "string" && UUID.test(body.id) ? body.id : "";

  const supabase = createClient(SUPABASE_URL, SERVICE_KEY);
  try {
    switch (body.action) {
      case "open":
        return await open(supabase, typeof body.slug === "string" ? body.slug.slice(0, 80) : "", session,
          typeof body.plan_id === "string" ? body.plan_id : "", typeof body.email === "string" ? body.email.trim() : "");
      case "confirm":
        return id ? await confirm(supabase, session, id) : json({ error: "bad_request" }, 400);
      case "pay_order":
        return await payOrder(supabase, session, typeof body.token === "string" ? body.token : "", Number(body.tip_cents ?? 0),
          typeof body.email === "string" ? body.email.trim() : "", typeof body.lang === "string" ? body.lang.slice(0, 5) : "");
      case "cancel": {
        if (!id) return json({ error: "bad_request" }, 400);
        const p = await rpc(supabase, "online_vip_get", { p_id: id, p_session: session, p_claim: false });
        if (p?.status === "OPEN") await rpc(supabase, "online_vip_fail", { p_id: id, p_reason: "cancelled_by_customer" });
        return json({ ok: true });
      }
      default:
        return json({ error: "bad_request" }, 400);
    }
  } catch (e) {
    console.error("[arke-vip]", String(e).slice(0, 200));
    return json({ error: "failed" }, 500);
  }
});
