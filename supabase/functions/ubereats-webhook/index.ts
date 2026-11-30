// Uber Eats webhooks (docs/uber_eats_design.md, step 2): new orders into online.orders for Ourea,
// Uber's cancels as CANCELLED. Called by Uber only -- verify_jwt off; the X-Uber-Signature
// (HMAC-SHA256 of the raw body) is the credential, and an unsigned / wrongly signed call is refused.
//
// Uber retries (10 s, 30 s, 60 s ... up to 7 times) whenever we don't answer 2xx, so:
//  * every event is kept once (online.uber_events, by event_id) and an order once (by Uber's id);
//  * if Uber's order API can't be reached we answer 500, the event stays "fetch_failed", and
//    Uber's retry takes it in -- never a 200 for an order we didn't keep;
//  * everything else answers 200 with an empty body, as Uber asks.
// An event for an Uber store no sys admin linked (Cael) is logged, not taken in.

import { eventStoreIds, syncIntegration } from "../_shared/uber-connect.ts";
import { orderUrls, serviceClient, signatureCheck, toOurOrder, uberToken } from "../_shared/uber.ts";

const ok = () => new Response(null, { status: 200 });

Deno.serve(async (req: Request) => {
  if (req.method !== "POST") return new Response("method_not_allowed", { status: 405 });
  const raw = await req.text();
  const given = req.headers.get("x-uber-signature");
  const givenNew = req.headers.get("x-uber-signature-new");
  const sig = await signatureCheck(raw, given, givenNew);
  const headerNames = [...req.headers.keys()].join(",");
  // Every call, refused ones too, into online.uber_webhook_hits (30 days; our logs last 24 h). Never blocks the answer.
  try {
    const { error: eh } = await serviceClient().rpc("online_uber_webhook_hit", {
      p_sig_ok: sig.ok, p_why: sig.why, p_sig_head: (given ?? "").slice(0, 8), p_header_names: headerNames,
      p_user_agent: req.headers.get("user-agent"), p_body_bytes: new TextEncoder().encode(raw).length, p_body: raw,
    });
    if (eh) console.error("[ubereats-webhook] hit log:", eh.message);
  } catch (e) { console.error("[ubereats-webhook] hit log:", e); }
  if (!sig.ok) {
    console.warn(`[ubereats-webhook] refused: ${sig.why}; headers: ${headerNames}`);
    return new Response("unauthorized", { status: 401 });
  }
  // deno-lint-ignore no-explicit-any
  let ev: any;
  try { ev = JSON.parse(raw); } catch { return new Response("bad_json", { status: 400 }); }
  const type = String(ev?.event_type ?? "");
  const eventId = String(ev?.event_id ?? "");
  const orderId = String(ev?.meta?.resource_id ?? "");
  let storeId = String(ev?.meta?.user_id ?? ev?.store_id ?? "").toLowerCase();
  if (!type || !eventId) return new Response("bad_event", { status: 400 });

  const db = serviceClient();
  // Our app was given / lost a store: which field says so isn't published, so any id in it that we know.
  const integration = type === "store.provisioned" || type === "store.deprovisioned";
  let known: string[] = [];
  if (integration) {
    const candidates = eventStoreIds(ev);
    const { data: links, error: el } = await db.rpc("online_uber_links_of", { p_ids: candidates });
    if (el) { console.error("[ubereats-webhook] links_of:", el.message); return new Response("db", { status: 500 }); }
    known = candidates.filter((id) => links?.[id]);
    storeId = known[0] ?? candidates[0] ?? storeId;
  }
  const { data: inn, error } = await db.rpc("online_uber_event_in", {
    p_event_id: eventId, p_type: type, p_resource_id: orderId || null, p_store_id: storeId || null, p_body: ev,
  });
  if (error) { console.error("[ubereats-webhook] event_in:", error.message); return new Response("db", { status: 500 }); }
  if (!inn?.todo) return ok();              // a retry of something handled, or a store we don't know
  const done = (result: string) => db.rpc("online_uber_event_done", { p_event_id: eventId, p_result: result });

  if (type === "orders.notification" || type === "orders.scheduled.notification") {
    // Uber says where the order is, but on api.uber.com even for sandbox stores: read it from OUR API host
    // (the token's own domain), trying the documented paths in turn while the answer is 404.
    const token = await uberToken(db);
    if (!token) { await done("fetch_failed:no_token"); return new Response("no_token", { status: 500 }); }
    let res: Response | null = null;
    let text = "";
    const tried: string[] = [];
    for (const url of orderUrls(typeof ev.resource_href === "string" ? ev.resource_href : "", orderId)) {
      try {
        res = await fetch(url, { headers: { Authorization: `Bearer ${token}` }, signal: AbortSignal.timeout(8000) });
      } catch (e) {
        await done("fetch_failed:network"); console.error("[ubereats-webhook] order fetch:", e);
        return new Response("fetch_failed", { status: 500 });
      }
      text = await res.text();
      tried.push(`${new URL(url).pathname.replace(orderId, ":id")} ${res.status}`);
      if (res.status !== 404) break;
    }
    if (!res) { await done("fetch_failed:no_url"); return new Response("fetch_failed", { status: 500 }); }
    if (!res.ok) {
      await done(`fetch_failed:${res.status} (${tried.join("; ")})`.slice(0, 200));
      console.error(`[ubereats-webhook] order ${orderId}: ${tried.join("; ")} ${text.slice(0, 300)}`);
      return new Response("fetch_failed", { status: res.status >= 500 || res.status === 401 || res.status === 429 ? 500 : 200 });
    }
    // deno-lint-ignore no-explicit-any
    let body: any = null;
    try { body = JSON.parse(text); } catch { /* below */ }
    const ours = toOurOrder(body);
    if (!ours) { await done("unreadable_order"); console.error(`[ubereats-webhook] order ${orderId} unreadable`); return ok(); }
    const { data: r, error: e2 } = await db.rpc("online_uber_order_in", { p_event_id: eventId, p_order: ours, p_raw: body });
    if (e2) { await done("fetch_failed:db"); console.error("[ubereats-webhook] order_in:", e2.message); return new Response("db", { status: 500 }); }
    console.log(`[ubereats-webhook] order ${ours.display_id ?? orderId}: ${r?.success ? (r.duplicate ? "duplicate" : "taken") : r?.message}`);
    return ok();
  }

  if (type === "orders.cancel" || type === "orders.failure") {
    const reason = ev?.meta?.reason ?? ev?.reason ?? (type === "orders.failure" ? "Uber: order failed" : "Uber: cancelled");
    const { error: e3 } = await db.rpc("online_uber_order_cancel", { p_event_id: eventId, p_order_id: orderId, p_reason: String(reason) });
    if (e3) { console.error("[ubereats-webhook] cancel:", e3.message); return new Response("db", { status: 500 }); }
    return ok();
  }

  if (integration) {
    // Uber's pos_data decides, not the event. No clear answer = left for Uber's retry.
    if (!known.length) { await done("unknown_store"); return ok(); }
    const states: string[] = [];
    for (const id of known) {
      const r = await syncIntegration(db, id);
      if (r.integration) { states.push(r.integration); continue; }
      // Refused right after Uber said the store is gone: that is the answer.
      if (type === "store.deprovisioned" && (r.http === 403 || r.http === 404)) {
        const { error: e4 } = await db.rpc("online_uber_integration_set", { p_uber_store_id: id, p_integration: "OFF" });
        if (!e4) { states.push("OFF"); continue; }
        console.error("[ubereats-webhook] integration_set:", e4.message);
      }
      await done(`fetch_failed:pos_data ${r.http}`);
      return new Response("fetch_failed", { status: 500 });
    }
    await done(`integration:${states.join(",")}`);
    return ok();
  }

  await done("ignored");
  return ok();
});
