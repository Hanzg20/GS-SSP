// Nuvei's server notification (DMN) for VIP cards bought on the Arke page (arke-vip): credits the card even when
// the customer's phone closed before arke-vip's confirm ran. docs/migrations/2026-12-01_arke_vip_online.sql.
//
// verify_jwt is off (the caller is Nuvei); the advanceResponseChecksum, signed with the store's own Nuvei secret,
// is the only thing that makes a DMN count. Answers 200 to anything it has read, so Nuvei stops resending it.

import { createClient } from "https://esm.sh/@supabase/supabase-js@2.45.4";
import { DmnParams, loadAccount, toCents, verifyDmn } from "../_shared/nuvei-checkout.ts";

const SUPABASE_URL = Deno.env.get("SUPABASE_URL")!;
const SERVICE_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!;
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

Deno.serve(async (req: Request) => {
  const params = new URLSearchParams(new URL(req.url).search);
  if (req.method === "POST") {
    for (const [k, v] of new URLSearchParams(await req.text())) params.set(k, v);
  }
  const p = new DmnParams(params);

  const id = p.get("clientUniqueId") || p.get("merchant_unique_id") || p.get("clientRequestId");
  if (!UUID.test(id)) {
    console.warn(`[arke-vip-dmn] not one of ours ppp=${p.get("PPP_TransactionID")}`);
    return new Response("OK", { status: 200 });
  }

  const supabase = createClient(SUPABASE_URL, SERVICE_KEY);
  const { data: attempt, error } = await supabase.rpc("online_vip_get", { p_id: id, p_session: null, p_claim: false });
  if (error) {
    console.error("[arke-vip-dmn] lookup failed:", error.code);
    return new Response("db_error", { status: 500 });
  }
  if (!attempt) {
    console.warn(`[arke-vip-dmn] unknown payment ${id}`);
    return new Response("OK", { status: 200 });
  }

  const account = await loadAccount(supabase, attempt.acquirer_account_id);
  if (!account || !(await verifyDmn(p, account.secret))) {
    console.warn(`[arke-vip-dmn] checksum failed for ${id}`);
    return new Response("invalid checksum", { status: 401 });
  }

  const status = p.get("Status").toUpperCase();
  const type = p.get("transactionType").toLowerCase();
  if (type && type !== "sale" && type !== "auth") {
    console.log(`[arke-vip-dmn] ${id}: ${type} ${status}, ignored`);   // a refund / void: recorded by whoever did it
    return new Response("OK", { status: 200 });
  }

  if (status === "APPROVED") {
    if (p.get("currency") && p.get("currency") !== "CAD") {
      console.error(`[arke-vip-dmn] ${id} approved in ${p.get("currency")}`);
      return new Response("OK", { status: 200 });
    }
    const { data: settled, error: settleError } = await supabase.rpc("online_vip_settle", {
      p_id: id,
      p_transaction_id: p.get("TransactionID") || p.get("PPP_TransactionID"),
      p_paid_cents: toCents(p.get("totalAmount")),
      p_auth_code: p.get("AuthCode"),
      p_card: [p.get("cardCompany"), p.get("cardNumber").slice(-4)].filter(Boolean).join(" "),
    });
    if (settleError) {
      console.error("[arke-vip-dmn] settle failed:", settleError.code);
      return new Response("db_error", { status: 500 });
    }
    if (!settled?.success) console.error(`[arke-vip-dmn] approved but not credited ${id}: ${settled?.message}`);
  } else if (status === "DECLINED" || status === "ERROR") {
    // Like arke-pay-dmn: the same form may still approve another card, which settles it from FAILED.
    await supabase.rpc("online_vip_fail", { p_id: id, p_reason: `${status} ${p.get("Reason") || p.get("gwErrorReason")}`.trim() });
  } else {
    console.log(`[arke-vip-dmn] ${id}: status ${status || "(none)"}`);
  }
  return new Response("OK", { status: 200 });
});
