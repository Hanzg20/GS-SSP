// Nuvei's server notification (DMN) for Aegis QR (qrbox-pay): records a payment Nuvei approved even
// when the customer's phone closed before qrbox-pay's confirm ran -- the box then starts the machine
// (or, if it is too late, qrbox-sweep gives the money back). openOrder points notificationUrl here.
//
// verify_jwt is off (the caller is Nuvei); the advanceResponseChecksum, signed with the store's own
// Nuvei secret, is the only thing that makes a DMN count. Answers 200 to anything it has read.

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
    console.warn(`[qrbox-pay-dmn] not one of ours: ${id || "(no id)"} ppp=${p.get("PPP_TransactionID")}`);
    return new Response("OK", { status: 200 });
  }

  const supabase = createClient(SUPABASE_URL, SERVICE_KEY);
  const { data: payment, error } = await supabase.rpc("qrbox_pay_get", { p_id: id, p_token: null, p_claim_status_check: false });
  if (error) {
    console.error("[qrbox-pay-dmn] lookup failed:", error);
    return new Response("db_error", { status: 500 });
  }
  if (!payment) {
    console.warn(`[qrbox-pay-dmn] unknown payment ${id}`);
    return new Response("OK", { status: 200 });
  }

  const account = await loadAccount(supabase, payment.acquirer_account_id);
  if (!account || !(await verifyDmn(p, account.secret))) {
    console.warn(`[qrbox-pay-dmn] checksum failed for ${id}`);
    return new Response("invalid checksum", { status: 401 });
  }

  const status = p.get("Status").toUpperCase();
  const type = p.get("transactionType").toLowerCase();
  if (type && type !== "sale" && type !== "auth") {
    console.log(`[qrbox-pay-dmn] ${id}: ${type} ${status}, ignored`);   // our own void / refund
    return new Response("OK", { status: 200 });
  }

  if (status === "APPROVED") {
    if (p.get("currency") && p.get("currency") !== "CAD") {
      console.error(`[qrbox-pay-dmn] ${id} approved in ${p.get("currency")}`);
      return new Response("OK", { status: 200 });
    }
    const { data: settled, error: settleError } = await supabase.rpc("qrbox_pay_settle", {
      p_id: id,
      p_transaction_id: p.get("TransactionID") || p.get("PPP_TransactionID"),
      p_paid_cents: toCents(p.get("totalAmount")),
      p_auth_code: p.get("AuthCode"),
      p_card: [p.get("cardCompany"), p.get("cardNumber").slice(-4)].filter(Boolean).join(" "),
    });
    if (settleError) {
      console.error("[qrbox-pay-dmn] settle failed:", settleError);
      return new Response("db_error", { status: 500 });
    }
    if (!settled?.success) console.error(`[qrbox-pay-dmn] approved but not settled ${id}: ${settled?.message}`);
  } else if (status === "DECLINED" || status === "ERROR") {
    // Not the end: the customer may try another card in the same form.
    await supabase.rpc("qrbox_pay_note", { p_id: id, p_reason: `${status} ${p.get("Reason") || p.get("gwErrorReason")}`.trim() });
  } else {
    console.log(`[qrbox-pay-dmn] ${id}: status ${status || "(none)"}`);
  }
  return new Response("OK", { status: 200 });
});
