// Uber Eats step 4 (docs/uber_eats_design.md): a store's Cael menu in the shape of Uber's menu upload
// (PUT /v2/eats/stores/{store_id}/menus). Pure -- no network, no database -- so it can be tested alone.
//
// Ours -> Uber's:
//   product          -> item (id = our product id, external_data = the same, so an Uber order line names it)
//   attributes.category -> category (no category = "Menu")
//   modifier_groups  -> one Uber modifier group per dish and group; each option is an Uber item of its own
//                       (Uber's options are items), ids derived from ours so they stay the same upload to upload
//   stock_qty <= 0   -> the item suspended ("Sold out") for a year; it comes back by an item update
//   online hours     -> the menu's service_availability (Arke's hours; none = all day, every day)
// Prices are cents, + the store's Uber markup; tax_rate is on top of the price (Canada: tax-exclusive).

const DAYS = ["monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday"];
const LOCALE = "en_us";
const YEAR_S = 365 * 24 * 3600;

// deno-lint-ignore no-explicit-any
type Any = any;

export interface MenuProduct {
  id: string; name: string; price_cents: number; category: string | null; description: string | null;
  image_url: string | null; tax_rate_bps: number; modifier_groups: Any[]; sold_out: boolean;
}
export interface MenuSource { store_name?: string | null; hours: Any; products: MenuProduct[] }

const text = (s: string) => ({ translations: { [LOCALE]: s } });
/** Uber's ids end up in URL paths: letters, digits, "-" and "_" only. */
const safe = (s: string) => String(s).replace(/[^A-Za-z0-9_-]/g, "_").slice(0, 60);

export function withMarkup(cents: number, bps: number): number {
  const c = Math.max(0, Math.round(Number(cents) || 0));
  return bps > 0 ? Math.round(c * (10000 + bps) / 10000) : c;
}

/** A dish sold out on Uber until a year from now (cleared by an item update when it is back). */
export function soldOutSuspension(nowS: number, soldOut: boolean) {
  return soldOut
    ? { suspension: { suspend_until: nowS + YEAR_S, reason: "Sold out" } }
    : { suspension: { suspend_until: null, reason: null } };
}

const HHMM = /^([01]\d|2[0-3]):[0-5]\d$/;

/**
 * Arke's hours {"1": [["11:00","21:30"]], ... } (ISO weekday, 1 = Monday) -> Uber's service_availability.
 * A range ending before it starts runs past midnight: it is split at 23:59 into the next day.
 * No hours = all day every day. Unreadable ranges are skipped; a week with no hours left is null
 * (the caller refuses to upload a menu that is never open).
 */
export function serviceAvailability(hours: Any): { day_of_week: string; time_periods: { start_time: string; end_time: string }[] }[] | null {
  if (!hours || typeof hours !== "object" || Array.isArray(hours)) {
    return DAYS.map((d) => ({ day_of_week: d, time_periods: [{ start_time: "00:00", end_time: "23:59" }] }));
  }
  const perDay: [string, string][][] = DAYS.map(() => []);
  for (let iso = 1; iso <= 7; iso++) {
    const ranges = hours[String(iso)];
    if (!Array.isArray(ranges)) continue;
    for (const r of ranges) {
      if (!Array.isArray(r) || !HHMM.test(String(r[0])) || !HHMM.test(String(r[1]))) continue;
      const [s, e] = [String(r[0]), String(r[1])];
      if (s === e) continue;
      if (e > s) perDay[iso - 1].push([s, e]);
      else {
        perDay[iso - 1].push([s, "23:59"]);
        if (e !== "00:00") perDay[iso % 7].push(["00:00", e]);
      }
    }
  }
  const out = [];
  for (let i = 0; i < 7; i++) {
    const sorted = perDay[i].sort((a, b) => a[0].localeCompare(b[0]));
    const merged: [string, string][] = [];
    for (const [s, e] of sorted) {
      const last = merged[merged.length - 1];
      if (last && s <= last[1]) { if (e > last[1]) last[1] = e; } else merged.push([s, e]);
    }
    if (merged.length) out.push({ day_of_week: DAYS[i], time_periods: merged.map(([s, e]) => ({ start_time: s, end_time: e })) });
  }
  return out.length ? out : null;
}

export interface BuiltMenu { body: Any; dishes: number; problem?: string }

export function buildMenu(src: MenuSource, markupBps: number, nowS = Math.floor(Date.now() / 1000)): BuiltMenu {
  const products = (src.products ?? []).filter((p) => p && typeof p.id === "string" && String(p.name ?? "").trim());
  if (!products.length) return { body: null, dishes: 0, problem: "no_dishes" };
  const availability = serviceAvailability(src.hours);
  if (!availability) return { body: null, dishes: 0, problem: "no_open_hours" };

  const items: Any[] = [];
  const groups: Any[] = [];
  const cats = new Map<string, { id: string; title: string; ids: string[] }>();
  for (const p of products) {
    const taxInfo = { tax_rate: Math.min(100, Math.max(0, (Number(p.tax_rate_bps) || 0) / 100)) };
    const groupIds: string[] = [];
    (Array.isArray(p.modifier_groups) ? p.modifier_groups : []).forEach((g: Any, gi: number) => {
      const opts = (Array.isArray(g?.options) ? g.options : []).filter((o: Any) => String(o?.name ?? "").trim());
      if (!opts.length) return;
      const gid = `mg-${p.id}-${safe(g.id ?? `g${gi}`)}`;
      const optionIds: string[] = [];
      opts.forEach((o: Any, oi: number) => {
        const oid = `mo-${p.id}-${safe(g.id ?? `g${gi}`)}-${safe(o.id ?? `o${oi}`)}`;
        optionIds.push(oid);
        items.push({
          id: oid,
          external_data: JSON.stringify({ product_id: p.id, group: g.id ?? null, option: o.id ?? null }),
          title: text(String(o.name).trim()),
          price_info: { price: withMarkup(o.price_cents ?? 0, markupBps), overrides: [] },
          quantity_info: { quantity: { min_permitted: 0, max_permitted: 1 } },
          tax_info: taxInfo,
        });
      });
      const max = Number.isInteger(g.max_select) && g.max_select > 0 ? Math.min(g.max_select, opts.length) : opts.length;
      const min = g.required ? 1 : 0;
      groups.push({
        id: gid,
        title: text(String(g.name ?? "Options").trim() || "Options"),
        quantity_info: { quantity: { min_permitted: min, max_permitted: Math.max(min, max) } },
        modifier_options: optionIds.map((id) => ({ type: "ITEM", id })),
      });
      groupIds.push(gid);
    });

    const item: Any = {
      id: p.id,
      external_data: p.id,
      title: text(String(p.name).trim()),
      price_info: { price: withMarkup(p.price_cents, markupBps), overrides: [] },
      tax_info: taxInfo,
    };
    if (p.description) item.description = text(String(p.description).slice(0, 500));
    if (typeof p.image_url === "string" && /^https:\/\//i.test(p.image_url)) item.image_url = p.image_url;
    if (groupIds.length) item.modifier_group_ids = { ids: groupIds, overrides: [] };
    if (p.sold_out) item.suspension_info = soldOutSuspension(nowS, true);
    items.push(item);

    const catTitle = (p.category ?? "").trim() || "Menu";
    let cat = cats.get(catTitle.toLowerCase());
    if (!cat) {
      cat = { id: `cat-${cats.size + 1}`, title: catTitle, ids: [] };
      cats.set(catTitle.toLowerCase(), cat);
    }
    cat.ids.push(p.id);
  }

  const categories = [...cats.values()].map((c) => ({ id: c.id, title: text(c.title), entities: c.ids.map((id) => ({ type: "ITEM", id })) }));
  return {
    dishes: products.length,
    body: {
      menus: [{ id: "cael-menu", title: text("Menu"), service_availability: availability, category_ids: categories.map((c) => c.id) }],
      categories,
      items,
      modifier_groups: groups,
    },
  };
}
