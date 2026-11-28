// deno test supabase/functions/_shared/uber-menu_test.ts
// Our menu -> Uber's menu upload (uber-menu.ts).

import { buildMenu, serviceAvailability, soldOutSuspension, withMarkup } from "./uber-menu.ts";

function eq(a: unknown, b: unknown, what: string) {
  const x = JSON.stringify(a), y = JSON.stringify(b);
  if (x !== y) throw new Error(`${what}: got ${x}, want ${y}`);
}

const P1 = "11111111-1111-4111-8111-111111111111";
const P2 = "22222222-2222-4222-8222-222222222222";

Deno.test("hours: none = all day; past midnight splits into the next day; Sunday wraps to Monday", () => {
  eq(serviceAvailability(null)!.length, 7, "all days");
  eq(serviceAvailability(null)![0], { day_of_week: "monday", time_periods: [{ start_time: "00:00", end_time: "23:59" }] }, "all day");
  const a = serviceAvailability({ "1": [["11:00", "14:00"], ["13:30", "21:30"]], "5": [["17:00", "02:00"]], "7": [["20:00", "01:00"]] })!;
  eq(a, [
    { day_of_week: "monday", time_periods: [{ start_time: "00:00", end_time: "01:00" }, { start_time: "11:00", end_time: "21:30" }] },
    { day_of_week: "friday", time_periods: [{ start_time: "17:00", end_time: "23:59" }] },
    { day_of_week: "saturday", time_periods: [{ start_time: "00:00", end_time: "02:00" }] },
    { day_of_week: "sunday", time_periods: [{ start_time: "20:00", end_time: "23:59" }] },
  ], "split + merge");
  eq(serviceAvailability({ "1": [] }), null, "never open");
  eq(serviceAvailability({ "1": [["9am", "5pm"]] }), null, "unreadable skipped");
});

Deno.test("markup and sold out", () => {
  eq(withMarkup(1299, 0), 1299, "none");
  eq(withMarkup(1299, 1500), 1494, "+15%");
  eq(soldOutSuspension(1000, false), { suspension: { suspend_until: null, reason: null } }, "back");
  eq(soldOutSuspension(1000, true).suspension.suspend_until, 1000 + 365 * 24 * 3600, "a year");
});

Deno.test("menu: dishes, categories, options as items, sold out, nothing empty", () => {
  const m = buildMenu({
    hours: null,
    products: [
      { id: P1, name: "Mapo Tofu", price_cents: 1450, category: "Mains", description: "Spicy", image_url: "https://x/y.jpg",
        tax_rate_bps: 1300, sold_out: false, modifier_groups: [
          { id: "spice", name: "Spice", max_select: 1, required: true, options: [{ id: "s0", name: "Mild" }, { id: "s1", name: "Hot" }] },
          { id: "add on", name: "Add-ons", options: [{ id: "egg", name: "Egg", price_cents: 150 }] },
          { id: "empty", name: "Nothing", options: [] }] },
      { id: P2, name: "Tea", price_cents: 300, category: null, description: null, image_url: "http://insecure",
        tax_rate_bps: 500, sold_out: true, modifier_groups: [] },
    ],
  }, 1000, 5000);
  eq(m.problem, undefined, "ok");
  eq(m.dishes, 2, "dishes");
  const b = m.body;
  eq(b.menus[0].category_ids, ["cat-1", "cat-2"], "categories in order, uncategorised = Menu");
  eq(b.categories[1].entities, [{ type: "ITEM", id: P2 }], "Tea under Menu");
  const tofu = b.items.find((i: { id: string }) => i.id === P1);
  eq(tofu.price_info, { price: 1595, overrides: [] }, "markup 10%");
  eq(tofu.tax_info, { tax_rate: 13 }, "tax %");
  eq(tofu.external_data, P1, "our id");
  eq(tofu.modifier_group_ids.ids, [`mg-${P1}-spice`, `mg-${P1}-add_on`], "empty group dropped, id made safe");
  eq(b.modifier_groups[0].quantity_info, { quantity: { min_permitted: 1, max_permitted: 1 } }, "pick one, required");
  eq(b.modifier_groups[1].quantity_info, { quantity: { min_permitted: 0, max_permitted: 1 } }, "any of 1");
  const egg = b.items.find((i: { id: string }) => i.id === `mo-${P1}-add_on-egg`);
  eq(egg.price_info.price, 165, "option price + markup");
  eq(JSON.parse(egg.external_data), { product_id: P1, group: "add on", option: "egg" }, "option names its dish");
  const tea = b.items.find((i: { id: string }) => i.id === P2);
  eq(tea.image_url, undefined, "only https photos");
  eq(tea.suspension_info.suspension.reason, "Sold out", "sold out goes up suspended");
  eq(tofu.suspension_info, undefined, "available = no suspension");

  eq(buildMenu({ hours: null, products: [] }, 0).problem, "no_dishes", "never an empty menu");
  eq(buildMenu({ hours: { "1": [] }, products: [{ id: P2, name: "Tea", price_cents: 300, category: null, description: null, image_url: null, tax_rate_bps: 500, sold_out: false, modifier_groups: [] }] }, 0).problem, "no_open_hours", "never a never-open menu");
});
