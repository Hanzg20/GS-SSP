// deno test --allow-env --allow-net supabase/functions/_shared/uber-connect_test.ts
import { eventStoreIds, integrationOf, otherManager } from "./uber-connect.ts";

function eq(a: unknown, b: unknown, what: string) {
  const x = JSON.stringify(a), y = JSON.stringify(b);
  if (x !== y) throw new Error(`${what}: got ${x}, want ${y}`);
}
const A = "e71251ce-41be-4822-a76a-b395f4be72bf", B = "7e973b58-40b7-4bd8-b01c-c7d1cbd194f6";

Deno.test("pos_data: only a clear 'it's us' is ACTIVE", () => {
  eq(integrationOf({ integration_enabled: true, order_manager_client_id: "us" }, "us"), "ACTIVE", "ours");
  eq(integrationOf({ integration_enabled: true, order_manager_client_id: "us", is_order_manager_pending: true }, "us"), "PENDING", "pending");
  eq(integrationOf({ integration_enabled: true, order_manager_client_id: "XxXx" }, "us"), "NOT_MANAGER", "somebody else");
  eq(integrationOf({ integration_enabled: true }, "us"), "NOT_MANAGER", "nobody named");
  eq(integrationOf({ integration_enabled: true, order_manager_client_id: "" }, ""), "NOT_MANAGER", "no client id of ours");
  eq(integrationOf({ integration_enabled: false, order_manager_client_id: "us" }, "us"), "OFF", "off");
  eq(integrationOf({}, "us"), null, "unreadable, never OFF");
  eq(integrationOf(null, "us"), null, "nothing");
});

Deno.test("another app takes the orders", () => {
  eq(otherManager({ order_manager_client_id: "XxXx" }, "us"), true, "other, even when redacted");
  eq(otherManager({ order_manager_client_id: "us" }, "us"), false, "us");
  eq(otherManager({ order_manager_client_id: "" }, "us"), false, "nobody");
  eq(otherManager(undefined, "us"), false, "no pos_data");
});

Deno.test("store.* webhooks: the store id wherever it is, once, lowercase", () => {
  eq(eventStoreIds({ meta: { user_id: A.toUpperCase(), resource_id: A } }), [A], "meta, once");
  eq(eventStoreIds({ store_id: B, resource_href: `https://api.uber.com/v1/eats/stores/${A}/pos_data` }), [B, A], "top level, then the link");
  eq(eventStoreIds({ event_id: A, meta: { status: "pos" } }), [], "never the event's own id");
  eq(eventStoreIds(null), [], "nothing");
});
